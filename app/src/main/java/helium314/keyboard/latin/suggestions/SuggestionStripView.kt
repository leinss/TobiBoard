/*
 * Copyright (C) 2011 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */
package helium314.keyboard.latin.suggestions

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.widget.Toast
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.GestureDetector.SimpleOnGestureListener
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.View.OnLongClickListener
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.core.view.isVisible
import helium314.keyboard.compat.isDeviceLocked
import helium314.keyboard.event.HapticEvent
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.internal.KeyboardIconsSet
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.AudioAndHapticFeedbackManager
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.R
import helium314.keyboard.latin.ReportConfig
import helium314.keyboard.latin.SuggestedWords
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo
import helium314.keyboard.latin.common.ColorType
import helium314.keyboard.latin.common.Colors
import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.define.DebugFlags
import helium314.keyboard.latin.settings.DebugSettings
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.ToolbarKey
import helium314.keyboard.latin.utils.ToolbarMode
import helium314.keyboard.latin.utils.addPinnedKey
import helium314.keyboard.latin.utils.createToolbarKey
import helium314.keyboard.latin.utils.dpToPx
import helium314.keyboard.latin.utils.getCodeForToolbarKey
import helium314.keyboard.latin.utils.getCodeForToolbarKeyLongClick
import helium314.keyboard.latin.utils.getEnabledToolbarKeys
import helium314.keyboard.latin.utils.getPinnedToolbarKeys
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.utils.removeFirst
import helium314.keyboard.latin.utils.removePinnedKey
import helium314.keyboard.latin.utils.setToolbarButtonsActivatedStateOnPrefChange
import helium314.keyboard.latin.voice.RecordingOverlayView
import helium314.keyboard.latin.voice.TextFixExpandedPopup
import helium314.keyboard.latin.voice.TextFixOverlayView
import helium314.keyboard.latin.voice.UndoBarView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min
import androidx.core.view.isGone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@SuppressLint("InflateParams")
class SuggestionStripView(context: Context, attrs: AttributeSet?, defStyle: Int) :
    RelativeLayout(context, attrs, defStyle), View.OnClickListener, OnLongClickListener, OnSharedPreferenceChangeListener {

    /** Construct a [SuggestionStripView] for showing suggestions to be picked by the user. */
    constructor(context: Context, attrs: AttributeSet?) : this(context, attrs, R.attr.suggestionStripViewStyle)

    interface Listener {
        fun pickSuggestionManually(word: SuggestedWordInfo?)
        fun onCodeInput(primaryCode: Int, x: Int, y: Int, isKeyRepeat: Boolean)
        fun removeSuggestion(word: String?)
        fun addToDictionary(word: String?)
        fun removeExternalSuggestions()
        fun onSwipeDownOnToolbar()
    }

    private val moreSuggestionsContainer: View
    private val wordViews = ArrayList<TextView>()
    private val debugInfoViews = ArrayList<TextView>()
    private val dividerViews = ArrayList<View>()

    // View-scoped coroutines so updateKeys() callbacks don't outlive the view (avoids leaking
    // a strong reference to LatinIME via GlobalScope). Recreated on each attach so the view can
    // be reattached after detach.
    private var viewScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    init {
        val inflater = LayoutInflater.from(context)
        inflater.inflate(R.layout.suggestions_strip, this)
        moreSuggestionsContainer = inflater.inflate(R.layout.more_suggestions, null)

        val colors = Settings.getValues().mColors
        colors.setBackground(this, ColorType.STRIP_BACKGROUND)
        val customTypeface = Settings.getInstance().customTypeface
        repeat(SuggestedWords.MAX_SUGGESTIONS) {
            val word = TextView(context, null, R.attr.suggestionWordStyle)
            word.contentDescription = resources.getString(R.string.spoken_empty_suggestion)
            word.setOnClickListener(this)
            word.setOnLongClickListener(this)
            if (customTypeface != null)
                word.typeface = customTypeface
            colors.setBackground(word, ColorType.STRIP_BACKGROUND)
            wordViews.add(word)
            val divider = inflater.inflate(R.layout.suggestion_divider, null)
            dividerViews.add(divider)
            val info = TextView(context, null, R.attr.suggestionWordStyle)
            info.setTextColor(colors.get(ColorType.KEY_TEXT))
            info.setTextSize(TypedValue.COMPLEX_UNIT_DIP, DEBUG_INFO_TEXT_SIZE_IN_DIP)
            debugInfoViews.add(info)
        }

        DEBUG_SUGGESTIONS = context.prefs().getBoolean(DebugSettings.PREF_SHOW_SUGGESTION_INFOS, Defaults.PREF_SHOW_SUGGESTION_INFOS)
    }

    // toolbar views, drawables and setup
    private val toolbar: ViewGroup = findViewById(R.id.toolbar)
    private val toolbarContainer: View = findViewById(R.id.toolbar_container)
    private val pinnedKeys: ViewGroup = findViewById(R.id.pinned_keys)
    private val suggestionsStrip: ViewGroup = findViewById(R.id.suggestions_strip)
    private val toolbarExpandKey = findViewById<ImageButton>(R.id.suggestions_strip_toolbar_key)
    private val incognitoIcon = KeyboardIconsSet.instance.getNewDrawable(ToolbarKey.INCOGNITO.name, context)
    private val toolbarArrowIcon = KeyboardIconsSet.instance.getNewDrawable(KeyboardIconsSet.NAME_TOOLBAR_KEY, context)
    private val defaultToolbarBackground: Drawable = toolbarExpandKey.background
    private val enabledToolKeyBackground = GradientDrawable()
    private var direction = 1 // 1 if LTR, -1 if RTL

    private val toolbarKeyLayoutParams = LinearLayout.LayoutParams(
        resources.getDimensionPixelSize(R.dimen.config_suggestions_strip_edge_key_width),
        LinearLayout.LayoutParams.MATCH_PARENT
    )

    init {
        val colors = Settings.getValues().mColors

        // expand key
        // weird way of setting size (default is config_suggestions_strip_edge_key_width)
        // but better not change it or people will complain
        val toolbarHeight = min(toolbarExpandKey.layoutParams.height, resources.getDimension(R.dimen.config_suggestions_strip_height).toInt())
        toolbarExpandKey.layoutParams.height = toolbarHeight
        toolbarExpandKey.layoutParams.width = toolbarHeight // we want it square
        colors.setBackground(toolbarExpandKey, ColorType.STRIP_BACKGROUND) // necessary because background is re-used for defaultToolbarBackground
        colors.setColor(toolbarExpandKey, ColorType.TOOL_BAR_EXPAND_KEY)
        colors.setColor(toolbarExpandKey.background, ColorType.TOOL_BAR_EXPAND_KEY_BACKGROUND)

        // background indicator for pinned keys
        val color = colors.get(ColorType.TOOL_BAR_KEY_ENABLED_BACKGROUND) or -0x1000000 // ignore alpha (in Java this is more readable 0xFF000000)
        enabledToolKeyBackground.colors = intArrayOf(color, Color.TRANSPARENT)
        enabledToolKeyBackground.gradientType = GradientDrawable.RADIAL_GRADIENT
        enabledToolKeyBackground.gradientRadius = resources.getDimensionPixelSize(R.dimen.config_suggestions_strip_height) / 2.1f

        val mToolbarMode = if (isGone) ToolbarMode.HIDDEN else Settings.getValues().mToolbarMode
        if (mToolbarMode == ToolbarMode.TOOLBAR_KEYS) {
            setToolbarVisibility(true)
        }

        // toolbar keys setup
        if (mToolbarMode == ToolbarMode.TOOLBAR_KEYS || mToolbarMode == ToolbarMode.EXPANDABLE) {
            for (key in getEnabledToolbarKeys(context.prefs())) {
                val button = createToolbarKey(context, key)
                button.layoutParams = toolbarKeyLayoutParams
                setupKey(button, colors)
                toolbar.addView(button)
            }
        }
        if (!isGone && !Settings.getValues().mSuggestionStripHiddenPerUserSettings) {
            for (pinnedKey in getPinnedToolbarKeys(context.prefs())) {
                val button = createToolbarKey(context, pinnedKey)
                button.layoutParams = toolbarKeyLayoutParams
                setupKey(button, colors)
                pinnedKeys.addView(button)
                val pinnedKeyInToolbar = toolbar.findViewWithTag<View>(pinnedKey)
                if (pinnedKeyInToolbar != null && Settings.getValues().mQuickPinToolbarKeys)
                    pinnedKeyInToolbar.background = enabledToolKeyBackground
            }
        }

        updateKeys()
    }

    private lateinit var listener: Listener
    private var suggestedWords = SuggestedWords.getEmptyInstance()
    private var startIndexOfMoreSuggestions = 0
    private var isExternalSuggestionVisible = false // Required to disable the more suggestions if other suggestions are visible
    private val layoutHelper = SuggestionStripLayoutHelper(context, attrs, defStyle, wordViews, dividerViews, debugInfoViews)
    private val moreSuggestionsView = moreSuggestionsContainer.findViewById<MoreSuggestionsView>(R.id.more_suggestions_view).apply {
        val slidingListener = object : SimpleOnGestureListener() {
            override fun onScroll(down: MotionEvent?, me: MotionEvent, deltaX: Float, deltaY: Float): Boolean {
                if (down == null) return false
                val dy = me.y - down.y
                val dx = me.x - down.x

                if (Settings.getValues().mToolbarSwipeDownToHide && dy > 50.dpToPx(resources) && abs(dy) > abs(dx)) {
                    listener.onSwipeDownOnToolbar()
                    return true
                }

                return if (!isExternalSuggestionVisible && toolbarContainer.visibility != VISIBLE && deltaY > 0 && dy < (-10).dpToPx(resources)) showMoreSuggestions()
                else false
            }
        }
        gestureDetector = GestureDetector(context, slidingListener)
    }

    // public stuff

    val isShowingMoreSuggestionPanel get() = moreSuggestionsView.isShowingInParent

    /** A connection back to the input method. */
    fun setListener(newListener: Listener, inputView: View) {
        listener = newListener
        moreSuggestionsView.listener = newListener
        moreSuggestionsView.mainKeyboardView = inputView.findViewById(R.id.keyboard_view)
    }

    fun setRtl(isRtlLanguage: Boolean) {
        val newLayoutDirection: Int
        if (!Settings.getValues().mVarToolbarDirection)
            newLayoutDirection = LAYOUT_DIRECTION_LOCALE
        else {
            newLayoutDirection = if (isRtlLanguage) LAYOUT_DIRECTION_RTL else LAYOUT_DIRECTION_LTR
            direction = if (isRtlLanguage) -1 else 1
            toolbarExpandKey.scaleX = (if (toolbarContainer.visibility != VISIBLE) 1f else -1f) * direction
        }
        layoutDirection = newLayoutDirection
        suggestionsStrip.layoutDirection = newLayoutDirection
    }

    fun setToolbarVisibility(toolbarVisible: Boolean) {
        toolbarWanted = toolbarVisible
        // avoid showing toolbar keys when locked
        val locked = isDeviceLocked(context)
        pinnedKeys.isVisible = !locked && !toolbarVisible
        suggestionsStrip.isVisible = locked || !toolbarVisible
        toolbarContainer.isVisible = !locked && toolbarVisible

        if (DEBUG_SUGGESTIONS) {
            for (view in debugInfoViews) {
                view.visibility = suggestionsStrip.visibility
            }
        }

        toolbarExpandKey.scaleX = (if (toolbarVisible && !locked) -1f else 1f) * direction
    }

    fun setSuggestions(suggestions: SuggestedWords, isRtlLanguage: Boolean) {
        clear()
        setRtl(isRtlLanguage)
        suggestedWords = suggestions
        startIndexOfMoreSuggestions = layoutHelper.layoutAndReturnStartIndexOfMoreSuggestions(
            context, suggestedWords, suggestionsStrip, this
        )
        isExternalSuggestionVisible = false
        updateKeys()
        // Typing refreshes the strip on every keystroke; fading each of those refreshes
        // allocates an animator plus a hardware layer in the most latency-sensitive path in
        // the app, and mostly animates flicker since every word changes anyway. Fade only
        // non-typing updates (predictions after commit, recorrection, batch results). The
        // gesture updates come about each 100 ms during a glide, so they do not fade (R-06).
        if (suggestions.mInputStyle != SuggestedWords.INPUT_STYLE_TYPING
            && suggestions.mInputStyle != SuggestedWords.INPUT_STYLE_UPDATE_BATCH) animateSuggestionsIn()
    }

    // Gentle, fast fade so refreshed suggestions ease in instead of hard-swapping on every keystroke.
    // Kept short and subtle to stay smooth during fast typing.
    private fun animateSuggestionsIn() {
        if (!suggestionsStrip.isVisible) return // don't animate while the toolbar covers the strip
        suggestionsStrip.animate().cancel()
        suggestionsStrip.alpha = SUGGESTIONS_FADE_IN_START_ALPHA
        suggestionsStrip.animate()
            .alpha(1f)
            .withLayer() // composite the strip once per frame instead of per child
            .setDuration(SUGGESTIONS_FADE_IN_DURATION)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { suggestionsStrip.alpha = 1f } // a cancelled fade must not leave the strip translucent
            .start()
    }

    fun setExternalSuggestionView(view: View?, addCloseButton: Boolean) {
        clear()
        isExternalSuggestionVisible = true

        if (addCloseButton) {
            val wrapper = LinearLayout(context)
            wrapper.layoutParams = LinearLayout.LayoutParams(suggestionsStrip.width - 30.dpToPx(resources), LayoutParams.MATCH_PARENT)
            wrapper.addView(view)
            suggestionsStrip.addView(wrapper)

            val closeButton = createToolbarKey(context, ToolbarKey.CLOSE_HISTORY)
            closeButton.layoutParams = toolbarKeyLayoutParams
            setupKey(closeButton, Settings.getValues().mColors)
            closeButton.setOnClickListener {
                listener.removeExternalSuggestions()
            }
            suggestionsStrip.addView(closeButton)
        } else {
            suggestionsStrip.addView(view)
        }

        if (Settings.getValues().mAutoHideToolbar) setToolbarVisibility(false)
    }

    private var recordingOverlay: RecordingOverlayView? = null
    private var onStopRecording: Runnable? = null
    private var onCancelRecording: Runnable? = null
    private var voiceTelemetryProvider: (() -> Pair<Double, Long>)? = null
    private var voiceMaxDurationProvider: (() -> Long)? = null
    // The voice and text-fix overlays force the toolbar closed so the overlay (which lives
    // inside `suggestionsStrip`) is actually visible. Capture the prior state so we can
    // restore it when the overlay dismisses — users who had the toolbar pinned open expect
    // it back after a voice round-trip.
    private var toolbarVisibilityBeforeOverlay: Boolean? = null
    /** The toolbar state last asked for. On a locked device the container stays hidden whatever this says. */
    private var toolbarWanted = false

    fun setOnStopRecording(callback: Runnable?) {
        onStopRecording = callback
    }

    fun setOnCancelRecording(callback: Runnable?) {
        onCancelRecording = callback
    }

    fun setVoiceTelemetryProvider(provider: (() -> Pair<Double, Long>)?) {
        voiceTelemetryProvider = provider
    }

    /** Recording ceiling in ms, so the overlay timer can read "0:30 / 1:30". Null hides the limit. */
    fun setVoiceMaxDurationProvider(provider: (() -> Long)?) {
        voiceMaxDurationProvider = provider
    }

    fun showRecordingOverlay() {
        // The overlay is hosted inside `suggestionsStrip`. If the user opened the toolbar (the
        // chevron), `suggestionsStrip` is hidden behind `toolbarContainer` — and the overlay
        // would render into an invisible parent. Force the strip back into view so the overlay
        // is always seen, regardless of which mic button triggered the recording.
        captureToolbarStateForOverlay()
        setToolbarVisibility(false)
        val overlay = RecordingOverlayView(context)
        overlay.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
        overlay.onStopClick = { onStopRecording?.run() }
        overlay.onCancelClick = { onCancelRecording?.run() }
        overlay.telemetryProvider = voiceTelemetryProvider
        overlay.maxDurationMsProvider = voiceMaxDurationProvider
        // Attach before setting the state: announceForAccessibility is a no-op on a detached
        // view, so ordering it the other way round means TalkBack never says "recording started".
        setExternalSuggestionView(overlay, false)
        overlay.showRecording()
        recordingOverlay = overlay
    }

    fun showTranscribingOverlay() {
        recordingOverlay?.showTranscribing()
    }

    /** On-device recognizer is still loading; see [RecordingOverlayView.showPreparing]. */
    fun showPreparingOverlay() {
        recordingOverlay?.showPreparing()
    }

    fun hideRecordingOverlay() {
        recordingOverlay?.stopAnimation()
        recordingOverlay = null
        clear()
        isExternalSuggestionVisible = false
        restoreToolbarStateAfterOverlay()
    }

    // --- Text fix overlay ---

    private var textFixOverlay: TextFixOverlayView? = null
    private var onReplaceTextFix: Runnable? = null
    private var onDiscardTextFix: Runnable? = null
    private var textFixProposedText: String? = null
    private var textFixExpandedPopup: PopupWindow? = null

    fun setOnReplaceTextFix(callback: Runnable?) {
        onReplaceTextFix = callback
    }

    fun setOnDiscardTextFix(callback: Runnable?) {
        onDiscardTextFix = callback
    }

    /** On-device model is still loading; see [TextFixOverlayView.showPreparing]. */
    fun showTextFixPreparing() = showTextFixOverlay(preparing = true)

    fun showTextFixWorking() = showTextFixOverlay(preparing = false)

    private fun showTextFixOverlay(preparing: Boolean) {
        // Same reason as showRecordingOverlay(): if the toolbar is open the strip is hidden and
        // our overlay would be invisible. Force the strip back to make the working state visible.
        captureToolbarStateForOverlay()
        setToolbarVisibility(false)
        val overlay = textFixOverlay ?: TextFixOverlayView(context).also {
            it.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
            it.onReplaceClick = { onReplaceTextFix?.run() }
            it.onDiscardClick = { onDiscardTextFix?.run() }
            it.onExpandClick = { showTextFixExpandedPopup() }
            it.onReportClick = { textFixProposedText?.let { proposed -> launchAiOutputReport(proposed) } }
        }
        if (preparing) overlay.showPreparing() else overlay.showWorking()
        if (textFixOverlay == null) {
            setExternalSuggestionView(overlay, false)
            textFixOverlay = overlay
        }
    }

    fun showTextFixResult(original: String, proposed: String) {
        textFixProposedText = proposed
        textFixOverlay?.showResult(original, proposed)
    }

    fun showTextFixError(message: String) {
        val overlay = textFixOverlay ?: TextFixOverlayView(context).also {
            it.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
            captureToolbarStateForOverlay()
            setToolbarVisibility(false)
            setExternalSuggestionView(it, false)
            textFixOverlay = it
        }
        overlay.showError(message)
    }

    fun hideTextFixOverlay() {
        textFixExpandedPopup?.dismiss()
        textFixExpandedPopup = null
        textFixProposedText = null
        textFixOverlay = null
        clear()
        isExternalSuggestionVisible = false
        restoreToolbarStateAfterOverlay()
    }

    /** Snapshot the toolbar's visibility on first overlay open; nested re-opens preserve the original. */
    private fun captureToolbarStateForOverlay() {
        if (toolbarVisibilityBeforeOverlay == null) {
            // Not toolbarContainer.isVisible: on a locked device it is false, and the restore would
            // then keep the toolbar hidden after the unlock.
            toolbarVisibilityBeforeOverlay = toolbarWanted
        }
    }

    private fun restoreToolbarStateAfterOverlay() {
        val previous = toolbarVisibilityBeforeOverlay ?: return
        toolbarVisibilityBeforeOverlay = null
        setToolbarVisibility(previous)
    }

    private fun showTextFixExpandedPopup() {
        val proposed = textFixProposedText ?: return
        // Diagnostic: a user report claims the popup renders the originally-selected text
        // instead of the model's proposed replacement. The code path here clearly reads from
        // `textFixProposedText`, which is only ever set in `showTextFixResult(proposed)`. Log
        // the prefix so we can correlate with the strip's contents from a real reproduction.
        Log.i(TAG, "showTextFixExpandedPopup proposed.len=${proposed.length} head=\"${proposed.take(60)}\"")
        textFixExpandedPopup?.dismiss()
        textFixExpandedPopup = TextFixExpandedPopup.show(
            anchor = this,
            proposed = proposed,
            textColor = Settings.getValues().mColors.get(ColorType.KEY_TEXT),
            onReplace = { onReplaceTextFix?.run() },
            onDiscard = { onDiscardTextFix?.run() },
        )
    }

    // --- Undo bar (post AI-insertion) ---

    private var undoBar: UndoBarView? = null

    fun showUndoBar(labelText: String, onUndo: Runnable, aiOutput: String) {
        val bar = UndoBarView(context)
        bar.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
        bar.setLabel(labelText)
        bar.onUndoClick = { onUndo.run() }
        bar.onReportClick = { launchAiOutputReport(aiOutput) }
        setExternalSuggestionView(bar, false)
        undoBar = bar
    }

    /**
     * Shows a failed-transcription message with a Retry action, reusing the undo bar's layout and
     * teardown (so [hideUndoBar] clears either one). A toast alone was not enough here: the user has
     * just lost a dictation and needs somewhere to tap, not a message that fades.
     */
    fun showRetryBar(labelText: String, onRetry: Runnable) {
        val bar = UndoBarView(context)
        bar.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
        bar.setLabel(labelText)
        bar.setPrimaryAction(
            context.getString(R.string.voice_retry),
            context.getString(R.string.voice_retry_a11y),
            showReport = false,
        )
        bar.onUndoClick = { onRetry.run() }
        setExternalSuggestionView(bar, false)
        undoBar = bar
    }

    /**
     * Shows a message about a recording that produced no usable audio, with an offer to record
     * again. Same layout and teardown as [showRetryBar]; the action re-records rather than re-running
     * a transcription, because there is no clip left to re-run.
     */
    fun showRecordAgainBar(labelText: String, onRecordAgain: Runnable) {
        val bar = UndoBarView(context)
        bar.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
        bar.setLabel(labelText)
        bar.setPrimaryAction(
            context.getString(R.string.voice_record_again),
            context.getString(R.string.voice_record_again_a11y),
            showReport = false,
        )
        bar.onUndoClick = { onRecordAgain.run() }
        setExternalSuggestionView(bar, false)
        undoBar = bar
    }

    /**
     * Open the user's mail app pre-filled to report a piece of AI output (Google Play Generative AI
     * policy). Launched from the IME's context, so it needs FLAG_ACTIVITY_NEW_TASK (set in
     * [ReportConfig.reportIntent]). The user reviews before sending.
     */
    private fun launchAiOutputReport(aiOutput: String) {
        try {
            context.startActivity(ReportConfig.reportIntent(context, aiOutput))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.report_ai_no_mail_app, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            // A click handler in the IME process must not crash the keyboard if the mail app
            // launch fails for any other reason (e.g. SecurityException on a guarded compose
            // activity). Surface a toast and log instead.
            Log.w(TAG, "Failed to launch AI-output report", e)
            Toast.makeText(context, R.string.report_ai_no_mail_app, Toast.LENGTH_SHORT).show()
        }
    }

    fun hideUndoBar() {
        if (undoBar == null) return
        undoBar = null
        clear()
        isExternalSuggestionVisible = false
    }

    fun setMoreSuggestionsHeight(remainingHeight: Int) {
        layoutHelper.setMoreSuggestionsHeight(remainingHeight)
    }

    fun dismissMoreSuggestionsPanel() {
        moreSuggestionsView.dismissPopupKeysPanel()
    }

    // overrides: necessarily public, but not used from outside

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        setToolbarButtonsActivatedStateOnPrefChange(pinnedKeys, key)
        setToolbarButtonsActivatedStateOnPrefChange(toolbar, key)
        if (key == Settings.PREF_ALWAYS_INCOGNITO_MODE)
            viewScope.launch { delay(10); updateKeys() }
    }

    override fun onVisibilityChanged(view: View, visibility: Int) {
        super.onVisibilityChanged(view, visibility)
        // workaround for a bug with inline suggestions views that just keep showing up otherwise, https://github.com/HeliBorg/HeliBoard/pull/386
        if (view === this)
            suggestionsStrip.visibility = visibility
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!viewScope.isActive) viewScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        dismissMoreSuggestionsPanel()
        viewScope.cancel()
        // a fade cancelled by detaching must not leave the strip translucent on reattach
        suggestionsStrip.animate().cancel()
        suggestionsStrip.alpha = 1f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Called by the framework when the size is known. Show the important notice if applicable.
        // This may be overridden by showing suggestions later, if applicable.
    }

    override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent): Boolean {
        // Don't populate accessibility event with suggested words and voice key.
        return true
    }

    override fun onInterceptTouchEvent(motionEvent: MotionEvent): Boolean {
        // Detecting sliding up finger to show MoreSuggestionsView.
        return moreSuggestionsView.shouldInterceptTouchEvent(motionEvent)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(motionEvent: MotionEvent): Boolean {
        moreSuggestionsView.touchEvent(motionEvent)
        return true
    }

    override fun onClick(view: View) {
        AudioAndHapticFeedbackManager.getInstance().performHapticAndAudioFeedback(KeyCode.NOT_SPECIFIED, this, HapticEvent.KEY_PRESS)
        val tag = view.tag
        if (tag is ToolbarKey) {
            val code = getCodeForToolbarKey(tag)
            if (code != KeyCode.UNSPECIFIED) {
                Log.d(TAG, "click toolbar key $tag")
                listener.onCodeInput(code, Constants.SUGGESTION_STRIP_COORDINATE, Constants.SUGGESTION_STRIP_COORDINATE, false)
                return
            }
        }
        if (view === toolbarExpandKey) {
            setToolbarVisibility(toolbarContainer.visibility != VISIBLE)
        }

        // tag for word views is set in SuggestionStripLayoutHelper (setupWordViewsTextAndColor, layoutPunctuationSuggestions)
        if (tag is Int) {
            if (tag >= suggestedWords.size()) {
                return
            }
            val wordInfo = suggestedWords.getInfo(tag)
            listener.pickSuggestionManually(wordInfo)
        }
    }

    override fun onLongClick(view: View): Boolean {
        if (view.tag is ToolbarKey) {
            onLongClickToolbarKey(view)
            return true
        }
        return if (view is TextView && wordViews.contains(view)) {
            onLongClickSuggestion(view)
        } else {
            showMoreSuggestions()
        }
    }

    // actually private stuff

    private fun onLongClickToolbarKey(view: View) {
        val tag = view.tag as? ToolbarKey ?: return
        if (!Settings.getValues().mQuickPinToolbarKeys || view.parent === pinnedKeys) {
            val longClickCode = getCodeForToolbarKeyLongClick(tag)
            if (longClickCode != KeyCode.UNSPECIFIED) {
                listener.onCodeInput(longClickCode, Constants.SUGGESTION_STRIP_COORDINATE, Constants.SUGGESTION_STRIP_COORDINATE, false)
            }
        } else if (view.parent === toolbar) {
            val pinnedKeyView = pinnedKeys.findViewWithTag<View>(tag)
            if (pinnedKeyView == null) {
                addKeyToPinnedKeys(tag)
                toolbar.findViewWithTag<View>(tag).background = enabledToolKeyBackground
                addPinnedKey(context.prefs(), tag)
            } else {
                removePinnedKey(context.prefs(), tag)
                toolbar.findViewWithTag<View>(tag).background = defaultToolbarBackground.constantState?.newDrawable(resources)
                pinnedKeys.removeView(pinnedKeyView)
            }
        }
    }

    private fun onLongClickSuggestion(wordView: TextView): Boolean {
        val index = wordView.tag as? Int
        val info = if (index != null && index < suggestedWords.size()) suggestedWords.getInfo(index) else null
        var showIcon = false
        if (info != null) {
            if (info.mSourceDict == Dictionary.DICTIONARY_USER_TYPED) {
                // The word is in no dictionary: offer to add it to the personal dictionary.
                if (wordView.text.isNotBlank()) {
                    showWordActionIcon(wordView, KeyboardIconsSet.NAME_ADD_TO_DICTIONARY) { addToDictionary(wordView) }
                    showIcon = true
                }
            } else {
                // The word comes from a dictionary: offer to remove it (existing behavior).
                showWordActionIcon(wordView, KeyboardIconsSet.NAME_BIN) { removeSuggestion(wordView) }
                showIcon = true
            }
        }
        if (DebugFlags.DEBUG_ENABLED && (isShowingMoreSuggestionPanel || !showMoreSuggestions())) {
            showSourceDict(wordView)
            return true
        }
        // Consume the long press when the bin shows. If not, the release picks the word.
        return showMoreSuggestions() || showIcon
    }

    /** Draws [iconName] at the start of [wordView] and runs [action] when the icon area is tapped. */
    @SuppressLint("ClickableViewAccessibility") // no need for View#performClick, we only return false mostly anyway
    private fun showWordActionIcon(wordView: TextView, iconName: String, action: () -> Unit) {
        val icon = KeyboardIconsSet.instance.getNewDrawable(iconName, context)!!
        Settings.getValues().mColors.setColor(icon, ColorType.REMOVE_SUGGESTION_ICON)
        val w = icon.intrinsicWidth
        val h = icon.intrinsicHeight
        wordView.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
        wordView.ellipsize = TextUtils.TruncateAt.END
        val downOk = AtomicBoolean(false)
        wordView.setOnTouchListener { _, motionEvent ->
            if (motionEvent.action == MotionEvent.ACTION_UP && downOk.get()) {
                val x = motionEvent.x
                val y = motionEvent.y
                if (0 < x && x < w && 0 < y && y < h) {
                    action()
                    wordView.cancelLongPress()
                    wordView.isPressed = false
                    return@setOnTouchListener true
                }
            } else if (motionEvent.action == MotionEvent.ACTION_DOWN) {
                val x = motionEvent.x
                val y = motionEvent.y
                if (0 < x && x < w && 0 < y && y < h) {
                    downOk.set(true)
                }
            }
            false
        }
    }

    private fun showMoreSuggestions(): Boolean {
        if (suggestedWords.size() <= startIndexOfMoreSuggestions) {
            return false
        }
        if (!moreSuggestionsView.show(
                suggestedWords, startIndexOfMoreSuggestions, moreSuggestionsContainer, layoutHelper, this
        ))
            return false
        for (i in 0..<startIndexOfMoreSuggestions) {
            wordViews[i].isPressed = false
        }
        return true
    }

    private fun showSourceDict(wordView: TextView) {
        val word = wordView.text.toString()
        val index = wordView.tag as? Int ?: return
        if (index >= suggestedWords.size()) return
        val info = suggestedWords.getInfo(index)
        if (info.word != word) return

        val text = info.mSourceDict.mDictType + ":" + info.mSourceDict.mLocale
        if (isShowingMoreSuggestionPanel) {
            moreSuggestionsView.dismissPopupKeysPanel()
        }
        KeyboardSwitcher.getInstance().showToast(text, true)
    }

    private fun addToDictionary(wordView: TextView) {
        // Not wordView.text: the layout can shorten it with an ellipsis.
        val index = wordView.tag as? Int ?: return
        if (index >= suggestedWords.size()) return
        val word = suggestedWords.getInfo(index).word
        listener.addToDictionary(word)
        moreSuggestionsView.dismissPopupKeysPanel()
        // Drop the "+" icon and its tap handler; the word becomes valid on the next suggestions query.
        wordView.setOnTouchListener(null)
        wordView.setCompoundDrawables(null, null, null, null)
        KeyboardSwitcher.getInstance().showToast(resources.getString(R.string.added_word_to_dictionary, word), false)
    }

    private fun removeSuggestion(wordView: TextView) {
        // Not wordView.text: the layout can shorten it with an ellipsis.
        val index = wordView.tag as? Int ?: return
        if (index >= suggestedWords.size()) return
        val word = suggestedWords.getInfo(index).word
        listener.removeSuggestion(word)
        moreSuggestionsView.dismissPopupKeysPanel()
        // show suggestions, but without the removed word
        val suggestedWordInfos = ArrayList<SuggestedWordInfo>()
        for (i in 0..<suggestedWords.size()) {
            val info = suggestedWords.getInfo(i)
            if (info.word != word) suggestedWordInfos.add(info)
        }
        suggestedWords.mRawSuggestions?.removeFirst { it.word == word }

        val newSuggestedWords = SuggestedWords(
            suggestedWordInfos, suggestedWords.mRawSuggestions, suggestedWords.typedWordInfo, suggestedWords.mTypedWordValid,
            suggestedWords.mWillAutoCorrect, suggestedWords.mIsObsoleteSuggestions, suggestedWords.mInputStyle, suggestedWords.mSequenceNumber
        )
        setSuggestions(newSuggestedWords, direction != 1)
        suggestionsStrip.isVisible = true

        // Show the toolbar if no suggestions are left and the "Auto show toolbar" setting is enabled
        if (this.suggestedWords.isEmpty && Settings.getValues().mAutoShowToolbar) {
            setToolbarVisibility(true)
        }
    }

    private fun clear() {
        suggestionsStrip.removeAllViews()
        if (DEBUG_SUGGESTIONS) removeAllDebugInfoViews()
        if (!toolbarContainer.isVisible)
            suggestionsStrip.isVisible = true
        dismissMoreSuggestionsPanel()
        for (word in wordViews) {
            word.setOnTouchListener(null)
        }
    }

    private fun removeAllDebugInfoViews() {
        for (debugInfoView in debugInfoViews) {
            val parent = debugInfoView.parent
            if (parent is ViewGroup) {
                parent.removeView(debugInfoView)
            }
        }
    }

    fun updateVoiceKey() {
        val show = Settings.getValues().mShowsVoiceInputKey
        toolbar.findViewWithTag<View>(ToolbarKey.VOICE)?.isVisible = show
        pinnedKeys.findViewWithTag<View>(ToolbarKey.VOICE)?.isVisible = show
    }

    private fun updateKeys() {
        updateVoiceKey()
        val settingsValues = Settings.getValues()

        val toolbarIsExpandable = settingsValues.mToolbarMode == ToolbarMode.EXPANDABLE
        if (settingsValues.mIncognitoModeEnabled) {
            toolbarExpandKey.setImageDrawable(incognitoIcon)
            toolbarExpandKey.isVisible = true
        } else {
            toolbarExpandKey.setImageDrawable(toolbarArrowIcon)
            toolbarExpandKey.isVisible = toolbarIsExpandable
        }

        // hide pinned keys if device is locked, and avoid expanding toolbar
        val hideToolbarKeys = isDeviceLocked(context)
        toolbarExpandKey.setOnClickListener(if (hideToolbarKeys || !toolbarIsExpandable) null else this)
        pinnedKeys.visibility = if (hideToolbarKeys) GONE else suggestionsStrip.visibility
        isExternalSuggestionVisible = false
    }

    private fun addKeyToPinnedKeys(pinnedKey: ToolbarKey) {
        val original = toolbar.findViewWithTag<ImageButton>(pinnedKey) ?: return
        // copy the original key to a new ImageButton
        val copy = ImageButton(context, null, R.attr.suggestionWordStyle)
        copy.tag = pinnedKey
        copy.scaleType = original.scaleType
        copy.scaleX = original.scaleX
        copy.scaleY = original.scaleY
        copy.contentDescription = original.contentDescription
        copy.setImageDrawable(original.drawable)
        copy.layoutParams = original.layoutParams
        copy.isActivated = original.isActivated
        setupKey(copy, Settings.getValues().mColors)
        pinnedKeys.addView(copy)
    }

    private fun setupKey(view: ImageButton, colors: Colors) {
        view.setOnClickListener(this)
        view.setOnLongClickListener(this)
        colors.setColor(view, ColorType.TOOL_BAR_KEY)
        colors.setBackground(view, ColorType.STRIP_BACKGROUND)
    }

    companion object {
        @JvmField
        var DEBUG_SUGGESTIONS = false
        private const val DEBUG_INFO_TEXT_SIZE_IN_DIP = 6.5f
        private const val SUGGESTIONS_FADE_IN_DURATION = 80L
        private const val SUGGESTIONS_FADE_IN_START_ALPHA = 0.65f
        private val TAG = SuggestionStripView::class.java.simpleName
    }
}
