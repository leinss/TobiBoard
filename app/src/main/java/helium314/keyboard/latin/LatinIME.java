/*
 * Copyright (C) 2008 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */

package helium314.keyboard.latin;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.inputmethodservice.InputMethodService;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Message;
import android.os.Process;
import android.util.PrintWriterPrinter;
import android.util.Printer;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InlineSuggestion;
import android.view.inputmethod.InlineSuggestionsRequest;
import android.view.inputmethod.InlineSuggestionsResponse;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.Toast;

import helium314.keyboard.accessibility.AccessibilityUtils;
import helium314.keyboard.compat.ConfigurationCompatKt;
import helium314.keyboard.compat.EditorInfoCompatUtils;
import helium314.keyboard.compat.ImeCompat;
import helium314.keyboard.compat.IsLockedCompatKt;
import helium314.keyboard.event.HapticEvent;
import helium314.keyboard.keyboard.KeyboardActionListener;
import helium314.keyboard.keyboard.KeyboardActionListenerImpl;
import helium314.keyboard.keyboard.emoji.EmojiPalettesView;
import helium314.keyboard.keyboard.emoji.EmojiSearchActivity;
import helium314.keyboard.keyboard.internal.KeyboardIconsSet;
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode;
import helium314.keyboard.latin.common.InsetsOutlineProvider;
import helium314.keyboard.dictionarypack.DictionaryPackConstants;
import helium314.keyboard.event.Event;
import helium314.keyboard.event.InputTransaction;
import helium314.keyboard.keyboard.Keyboard;
import helium314.keyboard.keyboard.KeyboardId;
import helium314.keyboard.keyboard.KeyboardLayoutSet;
import helium314.keyboard.keyboard.KeyboardSwitcher;
import helium314.keyboard.keyboard.MainKeyboardView;
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo;
import helium314.keyboard.latin.common.ColorType;
import helium314.keyboard.latin.common.Constants;
import helium314.keyboard.latin.common.CoordinateUtils;
import helium314.keyboard.latin.common.InputPointers;
import helium314.keyboard.latin.common.ViewOutlineProviderUtilsKt;
import helium314.keyboard.latin.define.DebugFlags;
import helium314.keyboard.latin.inputlogic.EarlyInputBuffer;
import helium314.keyboard.latin.inputlogic.InputLogic;
import helium314.keyboard.latin.personalization.PersonalizationHelper;
import helium314.keyboard.latin.settings.Defaults;
import helium314.keyboard.latin.settings.Settings;
import helium314.keyboard.latin.utils.DeviceProtectedUtils;
import helium314.keyboard.latin.settings.SettingsValues;
import helium314.keyboard.latin.suggestions.SuggestionStripView;
import helium314.keyboard.latin.suggestions.SuggestionStripViewAccessor;
import helium314.keyboard.latin.touchinputconsumer.GestureConsumer;
import helium314.keyboard.latin.utils.ColorUtilKt;
import helium314.keyboard.latin.utils.GestureDataGatheringKt;
import helium314.keyboard.latin.utils.InlineAutofillUtils;
import helium314.keyboard.latin.utils.InputMethodPickerKt;
import helium314.keyboard.latin.utils.JniUtils;
import helium314.keyboard.latin.utils.KtxKt;
import helium314.keyboard.latin.utils.LeakGuardHandlerWrapper;
import helium314.keyboard.latin.utils.Log;
import helium314.keyboard.latin.utils.RecapitalizeMode;
import helium314.keyboard.latin.utils.StatsUtils;
import helium314.keyboard.latin.utils.StatsUtilsManager;
import helium314.keyboard.latin.utils.SubtypeLocaleUtils;
import helium314.keyboard.latin.utils.SubtypeSettings;
import helium314.keyboard.latin.utils.SubtypeState;
import helium314.keyboard.latin.utils.ToolbarMode;
import helium314.keyboard.latin.voice.TextFixManager;
import helium314.keyboard.latin.voice.TextReplaceGuard;
import helium314.keyboard.latin.voice.VoiceInputManager;
import helium314.keyboard.latin.voice.local.LocalLiteRtEngine;
import helium314.keyboard.latin.voice.local.LocalSherpaEngine;
import helium314.keyboard.settings.SettingsActivity2;
import kotlin.Unit;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

/**
 * Input method implementation for Qwerty'ish keyboard.
 */
public class LatinIME extends InputMethodService implements
        SuggestionStripView.Listener, SuggestionStripViewAccessor,
        DictionaryFacilitator.DictionaryInitializationListener {
    static final String TAG = LatinIME.class.getSimpleName();
    private static final boolean TRACE = false;

    private static final int EXTENDED_TOUCHABLE_REGION_HEIGHT = 100;
    private static final int PERIOD_FOR_AUDIO_AND_HAPTIC_FEEDBACK_IN_KEY_REPEAT = 2;
    private static final int PENDING_IMS_CALLBACK_DURATION_MILLIS = 800;
    /** Spacing between the 5 input-connection reset retries, so they span ~250 ms, not ~0. */
    static final long RESET_CACHES_RETRY_DELAY_MILLIS = 50;
    static final long DELAY_WAIT_FOR_DICTIONARY_LOAD_MILLIS = TimeUnit.SECONDS.toMillis(2);
    static final long DELAY_DEALLOCATE_MEMORY_MILLIS = TimeUnit.SECONDS.toMillis(10);

    /**
     * The name of the scheme used by the Package Manager to warn of a new package installation,
     * replacement or removal.
     */
    private static final String SCHEME_PACKAGE = "package";

    final Settings mSettings;
    public final KeyboardActionListener mKeyboardActionListener;
    private int mOriginalNavBarColor = 0;
    private int mOriginalNavBarFlags = 0;

    // UIHandler is needed when creating InputLogic
    public final UIHandler mHandler = new UIHandler(this);
    // volatile + synchronized swap below: gesture data gathering replaces this on the main
    // thread while suggestion workers read it from the IME pipeline on another thread. Field
    // stays non-final for the duration of the gesture data gathering phase (end of 2026).
    private volatile DictionaryFacilitator mDictionaryFacilitator =
            DictionaryFacilitatorProvider.getDictionaryFacilitator(false);
    private final DictionaryFacilitator mOriginalDictionaryFacilitator = mDictionaryFacilitator;
    final InputLogic mInputLogic = new InputLogic(this, this, mDictionaryFacilitator);

    // TODO: Move these {@link View}s to {@link KeyboardSwitcher}.
    private View mInputView;
    private InsetsOutlineProvider mInsetsUpdater;
    private SuggestionStripView mSuggestionStripView;
    private VoiceInputManager mVoiceInputManager;
    private TextFixManager mTextFixManager;
    private String mPendingTextFixOriginal;
    private String mPendingTextFixProposed;
    // True when the pending fix operates on the whole field (nothing was selected) rather than a
    // selection. Set when the text to fix is read; consumed when the replacement is committed.
    private boolean mPendingTextFixWholeField;
    private final android.os.Handler mTextFixOverlayHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable mTextFixErrorOverlayHideRunnable;
    // Undo-last-AI-insertion state. mUndoInserted is the text now sitting before the cursor that an
    // undo would remove; mUndoRestore is what to put back in its place ("" for voice = just delete).
    private String mUndoInserted;
    private String mUndoRestore;
    private Runnable mUndoHideRunnable;
    private static final long UNDO_BAR_HIDE_MS = 5000L;

    private RichInputMethodManager mRichImm;
    final KeyboardSwitcher mKeyboardSwitcher;
    private final SubtypeState mSubtypeState = new SubtypeState((InputMethodSubtype subtype) -> { switchToSubtype(subtype); return Unit.INSTANCE; });
    private final StatsUtilsManager mStatsUtilsManager;
    // Working variable for {@link #startShowingInputView()} and
    // {@link #onEvaluateInputViewShown()}.
    private boolean mIsExecutingStartShowingInputView;

    // Used for re-initialize keyboard layout after onConfigurationChange.
    @Nullable
    private Context mDisplayContext;

    // Object for reacting to adding/removing a dictionary pack.
    private final BroadcastReceiver mDictionaryPackInstallReceiver =
            new DictionaryPackInstallBroadcastReceiver(this);

    private final BroadcastReceiver mDictionaryDumpBroadcastReceiver =
            new DictionaryDumpBroadcastReceiver(this);

    private final BroadcastReceiver mDebugTextFixReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            Log.d(TAG, "mDebugTextFixReceiver: triggering startTextFix, state=" + (mTextFixManager != null ? mTextFixManager.getState() : "null"));
            if (mTextFixManager != null && mTextFixManager.getState() == TextFixManager.State.IDLE) {
                mTextFixManager.startTextFix(TextFixManager.Variant.PRIMARY);
            }
        }
    };

    final static class RestartAfterDeviceUnlockReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            // Restart the keyboard if credential encrypted storage is unlocked. This reloads the
            // dictionary and other data from credential-encrypted storage (with the onCreate()
            // method).
            if (Intent.ACTION_USER_UNLOCKED.equals(action)) {
                final int myPid = Process.myPid();
                Log.i(TAG, "Killing my process: pid=" + myPid);
                Process.killProcess(myPid);
            } else {
                Log.e(TAG, "Unexpected intent " + intent);
            }
        }
    }
    final RestartAfterDeviceUnlockReceiver mRestartAfterDeviceUnlockReceiver = new RestartAfterDeviceUnlockReceiver();

    private AlertDialog mOptionsDialog;

    private final boolean mIsHardwareAcceleratedDrawingEnabled;

    private GestureConsumer mGestureConsumer = GestureConsumer.NULL_GESTURE_CONSUMER;

    private final ClipboardHistoryManager mClipboardHistoryManager = new ClipboardHistoryManager(this);

    // --- Early-keystroke buffering -------------------------------------------------------------
    // Taps can arrive in the brief window after onStartInputView while the input connection caches
    // are still being (re)established (the resetCaches-failed path in onStartInputViewInternal).
    // Committing then would write to a broken connection and silently drop the character — the
    // reported "first few keystrokes don't respond" bug. We buffer those events and replay them
    // once the connection is ready. See onEvent() (the gate), onInputConnectionReady() (the flush
    // trigger), replayPendingInputs() (re-dispatch) and EarlyInputBuffer (tested FIFO/cap policy).
    // TODO: pick the cap. How many early taps are worth preserving before we start dropping?
    //  Too small loses a fast typer's leading characters; too large risks replaying a stale burst.
    private static final int MAX_PENDING_EARLY_EVENTS = 8;
    private final EarlyInputBuffer<Event> mPendingEarlyEvents =
            new EarlyInputBuffer<>(MAX_PENDING_EARLY_EVENTS);
    // Whether the input connection is ready to accept commits. Driven by onStartInputViewInternal's
    // resetCaches branches and the MSG_RESET_CACHES retry (see onInputConnectionReady/NotReady).
    // Default true: before any onStartInputView there is nothing to buffer.
    private boolean mInputConnectionReady = true;

    public static final class UIHandler extends LeakGuardHandlerWrapper<LatinIME> {
        private static final int MSG_UPDATE_SHIFT_STATE = 0;
        private static final int MSG_PENDING_IMS_CALLBACK = 1;
        private static final int MSG_UPDATE_SUGGESTION_STRIP = 2;
        private static final int MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS = 3;
        private static final int MSG_RESUME_SUGGESTIONS = 4;
        private static final int MSG_REOPEN_DICTIONARIES = 5;
        private static final int MSG_UPDATE_TAIL_BATCH_INPUT_COMPLETED = 6;
        private static final int MSG_RESET_CACHES = 7;
        private static final int MSG_WAIT_FOR_DICTIONARY_LOAD = 8;
        private static final int MSG_DEALLOCATE_MEMORY = 9;
        private static final int MSG_SWITCH_LANGUAGE_AUTOMATICALLY = 10;
        // Update this when adding new messages
        private static final int MSG_LAST = MSG_SWITCH_LANGUAGE_AUTOMATICALLY;

        private static final int ARG1_NOT_GESTURE_INPUT = 0;
        private static final int ARG1_DISMISS_GESTURE_FLOATING_PREVIEW_TEXT = 1;
        private static final int ARG1_SHOW_GESTURE_FLOATING_PREVIEW_TEXT = 2;
        private static final int ARG2_UNUSED = 0;
        private static final int ARG1_TRUE = 1;

        private int mDelayInMillisecondsToUpdateSuggestions;
        private int mDelayInMillisecondsToUpdateShiftState;
        private int mSuggestionStripSequenceNumber;

        public UIHandler(@NonNull final LatinIME ownerInstance) {
            super(ownerInstance);
        }

        public void onCreate() {
            final LatinIME latinIme = getOwnerInstance();
            if (latinIme == null) {
                return;
            }
            final Resources res = latinIme.getResources();
            mDelayInMillisecondsToUpdateSuggestions = res.getInteger(
                    R.integer.config_delay_in_milliseconds_to_update_suggestions);
            mDelayInMillisecondsToUpdateShiftState = res.getInteger(
                    R.integer.config_delay_in_milliseconds_to_update_shift_state);
        }

        @Override
        public void handleMessage(@NonNull final Message msg) {
            final LatinIME latinIme = getOwnerInstance();
            if (latinIme == null) {
                return;
            }
            switch (msg.what) {
                case MSG_UPDATE_SUGGESTION_STRIP:
                    removeMessages(MSG_UPDATE_SUGGESTION_STRIP);
                    if (msg.arg2 != mSuggestionStripSequenceNumber) {
                        break;
                    }
                    latinIme.mInputLogic.performUpdateSuggestionStripAsync(
                            latinIme.mSettings.getCurrent(), msg.arg1 /* inputStyle */, msg.arg2);
                    break;
                case MSG_UPDATE_SHIFT_STATE:
                    latinIme.mKeyboardSwitcher.requestUpdatingShiftState(latinIme.getCurrentAutoCapsState(),
                            latinIme.getCurrentRecapitalizeState());
                    break;
                case MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS:
                    if (msg.arg1 == ARG1_NOT_GESTURE_INPUT) {
                        final SuggestedWords suggestedWords = (SuggestedWords) msg.obj;
                        if (msg.arg2 != ARG2_UNUSED && msg.arg2 != mSuggestionStripSequenceNumber) {
                            break;
                        }
                        if (!(suggestedWords.mInputStyle == SuggestedWords.INPUT_STYLE_BEGINNING_OF_SENTENCE_PREDICTION
                                && latinIme.tryShowClipboardSuggestion())) {
                            latinIme.setSuggestions(suggestedWords);
                        }
                        if (!suggestedWords.isEmpty()
                                && latinIme.mSettings.getCurrent().isSuggestionsEnabledPerUserSettings()
                                && latinIme.mInputLogic.isInlineEmojiSearchAction()) {
                            latinIme.showSuggestionStrip();
                        }
                    } else {
                        latinIme.showGesturePreviewAndSetSuggestions((SuggestedWords) msg.obj,
                                msg.arg1 == ARG1_DISMISS_GESTURE_FLOATING_PREVIEW_TEXT);
                    }
                    break;
                case MSG_RESUME_SUGGESTIONS:
                    // The suggestions would replace the voice overlay, and with it Stop and Cancel.
                    if (latinIme.isVoiceInputActive()) break;
                    latinIme.mInputLogic.restartSuggestionsOnWordTouchedByCursor(
                            latinIme.mSettings.getCurrent(),
                            latinIme.mKeyboardSwitcher.getCurrentKeyboardScript());
                    break;
                case MSG_REOPEN_DICTIONARIES:
                    // We need to re-evaluate the currently composing word in case the script has
                    // changed.
                    postWaitForDictionaryLoad();
                    latinIme.resetDictionaryFacilitatorIfNecessary();
                    break;
                case MSG_UPDATE_TAIL_BATCH_INPUT_COMPLETED:
                    final SuggestedWords suggestedWords = (SuggestedWords) msg.obj;
                    latinIme.mInputLogic.onUpdateTailBatchInputCompleted(
                            latinIme.mSettings.getCurrent(),
                            suggestedWords, latinIme.mKeyboardSwitcher);
                    latinIme.onTailBatchInputResultShown(suggestedWords);
                    break;
                case MSG_RESET_CACHES:
                    final SettingsValues settingsValues = latinIme.mSettings.getCurrent();
                    if (latinIme.mInputLogic.retryResetCachesAndReturnSuccess(
                            msg.arg1 == ARG1_TRUE /* tryResumeSuggestions */,
                            msg.arg2 /* remainingTries */, this /* handler */)) {
                        // If we were able to reset the caches, then we can reload the keyboard.
                        // Otherwise, we'll do it when we can.
                        latinIme.mKeyboardSwitcher.reloadMainKeyboard();
                        // Connection is back: flush keystrokes buffered during the not-ready window.
                        latinIme.onInputConnectionReady();
                    } else if (msg.arg2 == 0) {
                        // All retries exhausted and the input connection is still broken. Fail OPEN:
                        // ungate input and flush the buffer through the normal path. Worst case a
                        // keystroke is lost, exactly as upstream behaves.
                        //
                        // We used to requestHideSelf(0) here to force the framework into a fresh
                        // onStartInput. That assumed the user must re-tap the field to get the
                        // keyboard back. False for a composer that keeps focus while the IME hides
                        // (e.g. an in-app chat bubble): Android does not re-show the IME on its own
                        // and an app that only calls showSoftInput on a focus *change* never asks
                        // again, so the keyboard was gone for good. Leaving it up is recoverable;
                        // hiding it is not.
                        Log.w(TAG, "Input connection reset failed after all retries; ungating input and keeping the keyboard visible.");
                        latinIme.onInputConnectionReady();
                    }
                    break;
                case MSG_WAIT_FOR_DICTIONARY_LOAD:
                    Log.i(TAG, "Timeout waiting for dictionary load");
                    break;
                case MSG_DEALLOCATE_MEMORY:
                    latinIme.deallocateMemory();
                    break;
                case MSG_SWITCH_LANGUAGE_AUTOMATICALLY:
                    latinIme.switchToSubtype((InputMethodSubtype) msg.obj);
                    break;
            }
        }

        public void postUpdateSuggestionStrip(final int inputStyle) {
            final int updateSequenceNumber = ++mSuggestionStripSequenceNumber;
            sendMessageDelayed(obtainMessage(MSG_UPDATE_SUGGESTION_STRIP, inputStyle,
                    updateSequenceNumber), mDelayInMillisecondsToUpdateSuggestions);
        }

        public void postReopenDictionaries() {
            sendMessage(obtainMessage(MSG_REOPEN_DICTIONARIES));
        }

        public void postResumeSuggestions(final boolean shouldDelay) {
            final LatinIME latinIme = getOwnerInstance();
            if (latinIme == null) {
                return;
            }
            if (!latinIme.mSettings.getCurrent().needsToLookupSuggestions()) {
                return;
            }
            removeMessages(MSG_RESUME_SUGGESTIONS);
            final int message = MSG_RESUME_SUGGESTIONS;
            if (shouldDelay) {
                sendMessageDelayed(obtainMessage(message),
                        mDelayInMillisecondsToUpdateSuggestions);
            } else {
                sendMessage(obtainMessage(message));
            }
        }

        public void postResetCaches(final boolean tryResumeSuggestions, final int remainingTries) {
            removeMessages(MSG_RESET_CACHES);
            // Delayed, not immediate: retryResetCachesAndReturnSuccess reposts on failure, so with
            // sendMessage all remaining tries drained in a single message-loop burst microseconds
            // apart and a connection that needed a few tens of ms to come back was declared dead.
            sendMessageDelayed(obtainMessage(MSG_RESET_CACHES, tryResumeSuggestions ? 1 : 0,
                    remainingTries, null), RESET_CACHES_RETRY_DELAY_MILLIS);
        }

        public void postWaitForDictionaryLoad() {
            sendMessageDelayed(obtainMessage(MSG_WAIT_FOR_DICTIONARY_LOAD),
                    DELAY_WAIT_FOR_DICTIONARY_LOAD_MILLIS);
        }

        public void cancelWaitForDictionaryLoad() {
            removeMessages(MSG_WAIT_FOR_DICTIONARY_LOAD);
        }

        public boolean hasPendingWaitForDictionaryLoad() {
            return hasMessages(MSG_WAIT_FOR_DICTIONARY_LOAD);
        }

        public void cancelUpdateSuggestionStrip() {
            ++mSuggestionStripSequenceNumber;
            removeMessages(MSG_UPDATE_SUGGESTION_STRIP);
        }

        public void cancelResumeSuggestions() {
            removeMessages(MSG_RESUME_SUGGESTIONS);
        }

        public boolean hasPendingUpdateSuggestions() {
            return hasMessages(MSG_UPDATE_SUGGESTION_STRIP);
        }

        /**
         * True while a suggestions result has been posted but not yet applied. The in-flight
         * counter is decremented by the worker as soon as it posts, so it does not cover this
         * interval, and input events are dispatched ahead of queued messages: a fast space really
         * can land inside it and commit the raw typed word instead of the correction.
         */
        public boolean hasPendingSetSuggestions() {
            return hasMessages(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS);
        }

        public boolean hasPendingResumeSuggestions() {
            return hasMessages(MSG_RESUME_SUGGESTIONS);
        }

        public boolean hasPendingReopenDictionaries() {
            return hasMessages(MSG_REOPEN_DICTIONARIES);
        }

        public void postUpdateShiftState() {
            removeMessages(MSG_UPDATE_SHIFT_STATE);
            sendMessageDelayed(obtainMessage(MSG_UPDATE_SHIFT_STATE),
                    mDelayInMillisecondsToUpdateShiftState);
        }

        public void postDeallocateMemory() {
            sendMessageDelayed(obtainMessage(MSG_DEALLOCATE_MEMORY),
                    DELAY_DEALLOCATE_MEMORY_MILLIS);
        }

        public void cancelDeallocateMemory() {
            removeMessages(MSG_DEALLOCATE_MEMORY);
        }

        public boolean hasPendingDeallocateMemory() {
            return hasMessages(MSG_DEALLOCATE_MEMORY);
        }

        public void removeAllMessages() {
            ++mSuggestionStripSequenceNumber;
            for (int i = 0; i <= MSG_LAST; ++i) {
                removeMessages(i);
            }
        }

        public void showGesturePreviewAndSetSuggestions(final SuggestedWords suggestedWords,
                                                        final boolean dismissGestureFloatingPreviewText) {
            removeMessages(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS);
            final int arg1 = dismissGestureFloatingPreviewText
                    ? ARG1_DISMISS_GESTURE_FLOATING_PREVIEW_TEXT
                    : ARG1_SHOW_GESTURE_FLOATING_PREVIEW_TEXT;
            obtainMessage(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS, arg1,
                    ARG2_UNUSED, suggestedWords).sendToTarget();
        }

        public void setSuggestions(final SuggestedWords suggestedWords) {
            setSuggestions(suggestedWords, ARG2_UNUSED);
        }

        public void setSuggestions(final SuggestedWords suggestedWords,
                                   final int suggestionStripSequenceNumber) {
            removeMessages(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS);
            obtainMessage(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS,
                    ARG1_NOT_GESTURE_INPUT, suggestionStripSequenceNumber, suggestedWords).sendToTarget();
        }

        public void showTailBatchInputResult(final SuggestedWords suggestedWords) {
            obtainMessage(MSG_UPDATE_TAIL_BATCH_INPUT_COMPLETED, suggestedWords).sendToTarget();
        }

        public void postSwitchLanguage(final InputMethodSubtype subtype) {
            obtainMessage(MSG_SWITCH_LANGUAGE_AUTOMATICALLY, subtype).sendToTarget();
        }

        // Working variables for the following methods.
        private boolean mIsOrientationChanging;
        private boolean mPendingSuccessiveImsCallback;
        private boolean mHasPendingStartInput;
        private boolean mHasPendingFinishInputView;
        private boolean mHasPendingFinishInput;
        private EditorInfo mAppliedEditorInfo;

        public void startOrientationChanging() {
            removeMessages(MSG_PENDING_IMS_CALLBACK);
            resetPendingImsCallback();
            mIsOrientationChanging = true;
            final LatinIME latinIme = getOwnerInstance();
            if (latinIme == null) {
                return;
            }
            if (latinIme.isInputViewShown()) {
                latinIme.mKeyboardSwitcher.saveKeyboardState();
            }
        }

        private void resetPendingImsCallback() {
            mHasPendingFinishInputView = false;
            mHasPendingFinishInput = false;
            mHasPendingStartInput = false;
        }

        private void executePendingImsCallback(final LatinIME latinIme, final EditorInfo editorInfo,
                                               boolean restarting) {
            if (mHasPendingFinishInputView) {
                latinIme.onFinishInputViewInternal(mHasPendingFinishInput);
            }
            if (mHasPendingFinishInput) {
                latinIme.onFinishInputInternal();
            }
            if (mHasPendingStartInput) {
                latinIme.onStartInputInternal(editorInfo, restarting);
            }
            resetPendingImsCallback();
        }

        public void onStartInput(final EditorInfo editorInfo, final boolean restarting) {
            if (hasMessages(MSG_PENDING_IMS_CALLBACK)) {
                // Typically this is the second onStartInput after orientation changed.
                mHasPendingStartInput = true;
            } else {
                if (mIsOrientationChanging && restarting) {
                    // This is the first onStartInput after orientation changed.
                    mIsOrientationChanging = false;
                    mPendingSuccessiveImsCallback = true;
                }
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) {
                    executePendingImsCallback(latinIme, editorInfo, restarting);
                    latinIme.onStartInputInternal(editorInfo, restarting);
                }
            }
        }

        public void onStartInputView(final EditorInfo editorInfo, final boolean restarting) {
            if (hasMessages(MSG_PENDING_IMS_CALLBACK)
                    && KeyboardId.equivalentEditorInfoForKeyboard(editorInfo, mAppliedEditorInfo)) {
                // Typically this is the second onStartInputView after orientation changed.
                resetPendingImsCallback();
                // This drops the finish call too, and two fields can be equivalent for the keyboard.
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) latinIme.cancelVoiceInputOfAnotherEditor(editorInfo);
            } else {
                if (mPendingSuccessiveImsCallback) {
                    // This is the first onStartInputView after orientation changed.
                    mPendingSuccessiveImsCallback = false;
                    resetPendingImsCallback();
                    sendMessageDelayed(obtainMessage(MSG_PENDING_IMS_CALLBACK),
                            PENDING_IMS_CALLBACK_DURATION_MILLIS);
                }
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) {
                    executePendingImsCallback(latinIme, editorInfo, restarting);
                    latinIme.onStartInputViewInternal(editorInfo, restarting);
                    mAppliedEditorInfo = editorInfo;
                }
                cancelDeallocateMemory();
            }
        }

        public void onFinishInputView(final boolean finishingInput) {
            if (hasMessages(MSG_PENDING_IMS_CALLBACK)) {
                // Typically this is the first onFinishInputView after orientation changed.
                mHasPendingFinishInputView = true;
            } else {
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) {
                    latinIme.onFinishInputViewInternal(finishingInput);
                    mAppliedEditorInfo = null;
                }
                if (!hasPendingDeallocateMemory()) {
                    postDeallocateMemory();
                }
            }
        }

        public void onFinishInput() {
            if (hasMessages(MSG_PENDING_IMS_CALLBACK)) {
                // Typically this is the first onFinishInput after orientation changed.
                mHasPendingFinishInput = true;
            } else {
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) {
                    executePendingImsCallback(latinIme, null, false);
                    latinIme.onFinishInputInternal();
                }
            }
        }
    }

    // Loading the native library eagerly to avoid unexpected UnsatisfiedLinkError at the initial
    // JNI call as much as possible.
    static {
        JniUtils.loadNativeLibrary();
    }

    public LatinIME() {
        super();
        mSettings = Settings.getInstance();
        mKeyboardSwitcher = KeyboardSwitcher.getInstance();
        mStatsUtilsManager = StatsUtilsManager.getInstance();
        mKeyboardActionListener = new KeyboardActionListenerImpl(this, mInputLogic);
        mIsHardwareAcceleratedDrawingEnabled = this.enableHardwareAcceleration();
        Log.i(TAG, "Hardware accelerated drawing: " + mIsHardwareAcceleratedDrawingEnabled);
    }

    @Override
    public void onCreate() {
        mSettings.startListener();
        KeyboardIconsSet.Companion.getInstance().loadIcons(this);
        mRichImm = RichInputMethodManager.getInstance();
        AudioAndHapticFeedbackManager.init(this);
        AccessibilityUtils.init(this);
        mStatsUtilsManager.onCreate(this, mDictionaryFacilitator);
        mDisplayContext = KtxKt.getDisplayContext(this);
        KeyboardSwitcher.init(this);
        super.onCreate();

        loadSettings();
        mClipboardHistoryManager.onCreate();
        mHandler.onCreate();

        // Register to receive ringer mode change.
        final IntentFilter filter = new IntentFilter();
        filter.addAction(AudioManager.RINGER_MODE_CHANGED_ACTION);
        registerReceiver(mRingerModeChangeReceiver, filter);

        // Debug-only: broadcast receiver to trigger text fix from adb without keyboard UI.
        if (BuildConfig.DEBUG) {
            final IntentFilter debugFilter = new IntentFilter("helium314.keyboard.DEBUG_TEXT_FIX");
            ContextCompat.registerReceiver(this, mDebugTextFixReceiver, debugFilter, ContextCompat.RECEIVER_EXPORTED);
        }

        // Register to receive installation and removal of a dictionary pack.
        final IntentFilter packageFilter = new IntentFilter();
        packageFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        packageFilter.addDataScheme(SCHEME_PACKAGE);
        registerReceiver(mDictionaryPackInstallReceiver, packageFilter);

        final IntentFilter newDictFilter = new IntentFilter();
        newDictFilter.addAction(DictionaryPackConstants.NEW_DICTIONARY_INTENT_ACTION);
        // Keep dictionary refresh broadcasts internal to the app to avoid exposing a public
        // dictionary-reset trigger to other packages.
        ContextCompat.registerReceiver(this, mDictionaryPackInstallReceiver, newDictFilter, ContextCompat.RECEIVER_NOT_EXPORTED);

        final IntentFilter dictDumpFilter = new IntentFilter();
        dictDumpFilter.addAction(DictionaryDumpBroadcastReceiver.DICTIONARY_DUMP_INTENT_ACTION);
        ContextCompat.registerReceiver(this, mDictionaryDumpBroadcastReceiver, dictDumpFilter, ContextCompat.RECEIVER_NOT_EXPORTED);

        final IntentFilter restartAfterUnlockFilter = new IntentFilter();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
            restartAfterUnlockFilter.addAction(Intent.ACTION_USER_UNLOCKED);
        registerReceiver(mRestartAfterDeviceUnlockReceiver, restartAfterUnlockFilter);

        StatsUtils.onCreate(mSettings.getCurrent(), mRichImm);

        mVoiceInputManager = new VoiceInputManager(this, new VoiceInputManager.Callbacks() {
            @Override
            public void onRecordingStarted() {
                if (isVoiceHapticEnabled()) AudioAndHapticFeedbackManager.getInstance().vibrate(25L);
                showVoiceOverlay();
                // The strip can exist and be hidden (emoji keyboard). Then the overlay is not
                // visible, and the toast is the only sign that the microphone is on.
                if (!isSuggestionStripShown()) mKeyboardSwitcher.showToast(R.string.voice_recording, true);
            }

            @Override
            public void onTranscribing() {
                if (isVoiceHapticEnabled()) AudioAndHapticFeedbackManager.getInstance().vibrate(15L);
                if (mSuggestionStripView != null) mSuggestionStripView.showTranscribingOverlay();
                if (!isSuggestionStripShown()) mKeyboardSwitcher.showToast(R.string.voice_transcribing, true);
            }

            @Override
            public void onPreparing() {
                if (mSuggestionStripView != null) mSuggestionStripView.showPreparingOverlay();
            }

            @Override
            public void onFinished() {
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.setVoiceTelemetryProvider(null);
                    mSuggestionStripView.setVoiceMaxDurationProvider(null);
                    mSuggestionStripView.hideRecordingOverlay();
                }
            }

            @Override
            public void onTranscriptionResult(@NonNull final String text) {
                if (isVoiceHapticEnabled())
                    AudioAndHapticFeedbackManager.getInstance().vibrateVoiceSuccess();
                // Copy before inserting: if the insert lands in the wrong field or the connection is
                // gone, the clipboard is the user's remaining copy of what they dictated.
                copyTranscriptionToClipboardIfEnabled(text);
                onTextInput(text);
                armUndo(text, "", getString(R.string.voice_undo_inserted));
            }

            @Override
            public void onTranscriptionDiscarded(@NonNull final String text) {
                // The insert is refused, so the clipboard is the only place the dictation survives.
                copyTranscriptionToClipboardIfEnabled(text);
            }

            @Override
            public void onError(@NonNull final String message, final boolean canRetry) {
                if (isVoiceHapticEnabled())
                    AudioAndHapticFeedbackManager.getInstance().vibrateVoiceError();
                Toast.makeText(LatinIME.this, message, Toast.LENGTH_LONG).show();
                // A toast fades; a lost dictation needs something to tap. Offer Retry on the strip
                // for as long as the failed clip is retained.
                if (canRetry && mSuggestionStripView != null) {
                    mSuggestionStripView.showRetryBar(message, LatinIME.this::retryVoiceTranscription);
                }
            }

            @Override
            public void onRecordingRejected(@NonNull final String message) {
                if (isVoiceHapticEnabled())
                    AudioAndHapticFeedbackManager.getInstance().vibrateVoiceError();
                Toast.makeText(LatinIME.this, message, Toast.LENGTH_LONG).show();
                // The overlay vanishes at the same moment, so a toast on its own is easy to miss:
                // the screen goes back to looking exactly as it did before the user spoke.
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.showRecordAgainBar(message, LatinIME.this::recordVoiceAgain);
                }
            }

            @Override
            public void onMaxDurationReached() {
                if (isVoiceHapticEnabled()) AudioAndHapticFeedbackManager.getInstance().vibrate(50L);
                Toast.makeText(LatinIME.this, R.string.voice_max_duration_reached, Toast.LENGTH_LONG).show();
            }

            @Override
            public void onWaitingForNetwork() {
                Toast.makeText(LatinIME.this, R.string.voice_waiting_for_network, Toast.LENGTH_SHORT).show();
            }

            @Override
            public boolean isSensitiveField() {
                return LatinIME.this.isSensitiveField();
            }

            @Nullable
            @Override
            public String getEditorSessionId() {
                return LatinIME.this.getEditorSessionId();
            }

            @Nullable
            @Override
            public Locale getLocaleHint() {
                try {
                    final Locale locale = mRichImm.getCurrentSubtypeLocale();
                    // "zz" is the No language layout, not a spoken language. Recognizers reject it.
                    return SubtypeLocaleUtils.NO_LANGUAGE.equals(locale.getLanguage()) ? null : locale;
                } catch (Exception e) {
                    return null;
                }
            }

            @Nullable
            @Override
            public VoiceInputManager.SpacingContext getSpacingContext() {
                try {
                    final int cp = mInputLogic.mConnection.getCodePointBeforeCursor();
                    final Integer before = cp <= 0 ? null : Integer.valueOf(cp);
                    // Fetch up to 2 chars so we can reconstruct a surrogate pair if present.
                    final CharSequence after = mInputLogic.mConnection.getTextAfterCursor(2, 0);
                    final Integer afterCp;
                    if (after != null && after.length() > 0) {
                        afterCp = Integer.valueOf(Character.codePointAt(after, 0));
                    } else {
                        afterCp = null;
                    }
                    return new VoiceInputManager.SpacingContext(before, afterCp);
                } catch (Exception e) {
                    return null;
                }
            }

            @Override
            public void onOpenSettings(@NonNull final String settingsDestination, @NonNull final String reason) {
                // Say what is missing before the keyboard disappears. Hiding and opening settings
                // with no message is indistinguishable from a crash.
                Toast.makeText(LatinIME.this, reason, Toast.LENGTH_LONG).show();
                requestHideSelf(0);
                final Intent intent = new Intent();
                intent.setClass(LatinIME.this, SettingsActivity2.class);
                intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                intent.putExtra("start_destination", settingsDestination);
                startActivity(intent);
            }
        });

        mTextFixManager = new TextFixManager(this, new TextFixManager.Callbacks() {
            @Nullable
            @Override
            public Integer getBlockedErrorResId() {
                final SettingsValues settingsValues = mSettings.getCurrent();
                if (settingsValues == null) {
                    Log.d(TAG, "getBlockedErrorResId: settingsValues=null → unsupported_field");
                    return R.string.text_fix_error_unsupported_field;
                }
                final int imeOptions = settingsValues.mInputAttributes.getImeOptions();
                Log.d(TAG, String.format("getBlockedErrorResId: inputType=0x%08X isPassword=%b noLearning=%b incognito=%b imeOptions=0x%08X",
                        settingsValues.mInputAttributes.mInputType,
                        settingsValues.mInputAttributes.mIsPasswordField,
                        settingsValues.mInputAttributes.mNoLearning,
                        settingsValues.mIncognitoModeEnabled,
                        imeOptions));
                return TextFixManager.getBlockedErrorResId(
                        settingsValues.mInputAttributes.mInputType,
                        settingsValues.mInputAttributes.mIsPasswordField,
                        settingsValues.mInputAttributes.mNoLearning,
                        settingsValues.mIncognitoModeEnabled,
                        imeOptions);
            }

            @Nullable
            @Override
            public CharSequence getTextToFix() {
                try {
                    final CharSequence selected = mInputLogic.mConnection.getSelectedText(0);
                    if (selected != null && selected.length() > 0) {
                        mPendingTextFixWholeField = false;
                        return selected;
                    }
                    // Nothing selected: fall back to the entire field so the user doesn't have to
                    // select anything. The commit path replaces the whole field in this mode.
                    final CharSequence whole = mInputLogic.mConnection.getWholeFieldText(0);
                    mPendingTextFixWholeField = whole != null && whole.length() > 0;
                    return whole;
                } catch (Exception e) {
                    mPendingTextFixWholeField = false;
                    return null;
                }
            }

            @Override
            public void onWorking() {
                cancelPendingTextFixErrorOverlayHide();
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.setOnReplaceTextFix(LatinIME.this::commitTextFixReplacement);
                    mSuggestionStripView.setOnDiscardTextFix(LatinIME.this::discardTextFix);
                    mSuggestionStripView.showTextFixWorking();
                }
            }

            @Override
            public void onPreparing() {
                cancelPendingTextFixErrorOverlayHide();
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.setOnReplaceTextFix(LatinIME.this::commitTextFixReplacement);
                    mSuggestionStripView.setOnDiscardTextFix(LatinIME.this::discardTextFix);
                    mSuggestionStripView.showTextFixPreparing();
                }
            }

            @Override
            public void onFinished() {
                // Keep overlay visible until the user replaces or discards — only hide on error/cancel.
            }

            @Override
            public void onResult(@NonNull final String originalText, @NonNull final String proposedText) {
                cancelPendingTextFixErrorOverlayHide();
                mPendingTextFixOriginal = originalText;
                mPendingTextFixProposed = proposedText;
                if (mSuggestionStripView != null) mSuggestionStripView.showTextFixResult(originalText, proposedText);
            }

            @Override
            public void onError(@NonNull final String message) {
                cancelPendingTextFixErrorOverlayHide();
                Toast.makeText(LatinIME.this, message, Toast.LENGTH_LONG).show();
                // Surface the error in the overlay too — the toast can flash by before the user
                // notices, while the overlay was the surface they were already watching. Auto-hide
                // a few seconds later so it doesn't linger after they move on.
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.showTextFixError(message);
                    final SuggestionStripView strip = mSuggestionStripView;
                    final Runnable hideRunnable = new Runnable() {
                        @Override
                        public void run() {
                            if (mTextFixErrorOverlayHideRunnable != this) return;
                            mTextFixErrorOverlayHideRunnable = null;
                            if (mSuggestionStripView == strip) {
                                mSuggestionStripView.hideTextFixOverlay();
                            }
                        }
                    };
                    mTextFixErrorOverlayHideRunnable = hideRunnable;
                    mTextFixOverlayHandler.postDelayed(hideRunnable, TEXT_FIX_ERROR_OVERLAY_HIDE_MS);
                }
            }

            @Override
            public void onOpenSettings(@NonNull final String settingsDestination, @NonNull final String reason) {
                // Say what is missing before the keyboard disappears. Hiding and opening settings
                // with no message is indistinguishable from a crash.
                Toast.makeText(LatinIME.this, reason, Toast.LENGTH_LONG).show();
                requestHideSelf(0);
                final Intent intent = new Intent();
                intent.setClass(LatinIME.this, SettingsActivity2.class);
                intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                intent.putExtra("start_destination", settingsDestination);
                startActivity(intent);
            }
        });
    }

    private static final long TEXT_FIX_ERROR_OVERLAY_HIDE_MS = 3500L;

    private void cancelPendingTextFixErrorOverlayHide() {
        if (mTextFixErrorOverlayHideRunnable == null) return;
        mTextFixOverlayHandler.removeCallbacks(mTextFixErrorOverlayHideRunnable);
        mTextFixErrorOverlayHideRunnable = null;
    }

    private void commitTextFixReplacement() {
        cancelPendingTextFixErrorOverlayHide();
        final String original = mPendingTextFixOriginal;
        final String proposed = mPendingTextFixProposed;
        final boolean wholeField = mPendingTextFixWholeField;
        mPendingTextFixOriginal = null;
        mPendingTextFixProposed = null;
        mPendingTextFixWholeField = false;
        if (mSuggestionStripView != null) mSuggestionStripView.hideTextFixOverlay();
        if (proposed == null || original == null) return;

        // Re-read the source text and verify it still matches what we sent — the user may have
        // typed or moved the cursor while the model was working. Bail with the same warning in
        // both modes if it changed.
        final CharSequence current;
        try {
            current = wholeField
                    ? mInputLogic.mConnection.getWholeFieldText(0)
                    : mInputLogic.mConnection.getSelectedText(0);
        } catch (Exception e) {
            Toast.makeText(this, R.string.text_fix_error_selection_changed, Toast.LENGTH_LONG).show();
            return;
        }
        if (!TextReplaceGuard.liveTextStillMatches(original, current)) {
            Toast.makeText(this, R.string.text_fix_error_selection_changed, Toast.LENGTH_LONG).show();
            return;
        }
        // commitText would replace only the word that is still composing
        mInputLogic.finishInput();
        if (wholeField) {
            // No selection was made: select the entire field, then commitText replaces it.
            mInputLogic.mConnection.setSelection(0, current.length());
        }
        // Selection (real or just-applied whole-field) is live — commitText replaces it.
        mInputLogic.mConnection.commitText(proposed, 1);
        armUndo(proposed, original, getString(R.string.voice_undo_fixed));
    }

    private void discardTextFix() {
        clearPendingTextFixState();
    }

    private void clearPendingTextFixState() {
        cancelPendingTextFixErrorOverlayHide();
        mPendingTextFixOriginal = null;
        mPendingTextFixProposed = null;
        mPendingTextFixWholeField = false;
        if (mTextFixManager != null) mTextFixManager.cancel();
        if (mSuggestionStripView != null) mSuggestionStripView.hideTextFixOverlay();
        clearUndo();
    }

    /**
     * Re-runs transcription over the clip retained by the last failed attempt. If the retention
     * window already expired the clip is gone, so say so rather than failing silently.
     */
    private void retryVoiceTranscription() {
        if (mSuggestionStripView != null) mSuggestionStripView.hideUndoBar();
        if (mVoiceInputManager == null || !mVoiceInputManager.retryLastTranscription()) {
            Toast.makeText(this, R.string.voice_retry_unavailable, Toast.LENGTH_SHORT).show();
        }
    }

    /** Starts a fresh recording from the "Record again" bar after an unusable one. */
    private void recordVoiceAgain() {
        if (mSuggestionStripView != null) mSuggestionStripView.hideUndoBar();
        if (mVoiceInputManager != null) mVoiceInputManager.startRecording(false);
    }

    /**
     * Opt-in safety net for dictation: also place the finished transcription on the system
     * clipboard, so a long dictation is not lost if the insert goes somewhere unexpected. Off by
     * default because it overwrites whatever the user had copied.
     */
    private void copyTranscriptionToClipboardIfEnabled(final String text) {
        if (text == null || text.isEmpty()) return;
        try {
            // Read straight from prefs, matching how the other voice options are consumed
            // (VoiceInputManager does the same) rather than widening SettingsValues for one flag.
            if (!DeviceProtectedUtils.getSharedPreferences(this)
                    .getBoolean(Settings.PREF_VOICE_COPY_TO_CLIPBOARD, Defaults.PREF_VOICE_COPY_TO_CLIPBOARD)) {
                return;
            }
            final ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            cm.setPrimaryClip(ClipData.newPlainText("TobiBoard", text));
            Toast.makeText(this, R.string.voice_copied_to_clipboard, Toast.LENGTH_SHORT).show();
        } catch (final Exception e) {
            // Some OEM/managed profiles refuse clipboard writes from an IME. Never let the safety
            // net take down the insertion it was meant to protect.
            Log.w(TAG, "Could not copy transcription to clipboard", e);
        }
    }

    /**
     * Offer a one-tap undo of an AI insertion. [inserted] is the text now before the cursor;
     * [restore] is what to put back ("" for a plain voice insertion — undo just deletes). The
     * offer auto-expires after a few seconds and is cleared by any subsequent user input.
     */
    private void armUndo(final String inserted, final String restore, final String label) {
        if (inserted == null || inserted.isEmpty()) return;
        mUndoInserted = inserted;
        mUndoRestore = restore != null ? restore : "";
        // `inserted` is the AI output (voice transcript or text-fix result); pass it so the undo
        // bar can offer a "Report" action per Google Play's Generative AI policy.
        if (mSuggestionStripView != null) mSuggestionStripView.showUndoBar(label, this::performUndo, inserted);
        if (mUndoHideRunnable != null) mTextFixOverlayHandler.removeCallbacks(mUndoHideRunnable);
        final Runnable hide = new Runnable() {
            @Override
            public void run() {
                if (mUndoHideRunnable != this) return;
                clearUndo();
            }
        };
        mUndoHideRunnable = hide;
        mTextFixOverlayHandler.postDelayed(hide, UNDO_BAR_HIDE_MS);
    }

    private void performUndo() {
        final String inserted = mUndoInserted;
        final String restore = mUndoRestore;
        clearUndo();
        if (inserted == null) return;
        // Only undo if the field still ends with exactly what we inserted — the user may have typed
        // or moved the cursor since. Mirrors the text-fix replacement guard.
        final CharSequence before;
        try {
            before = mInputLogic.mConnection.getTextBeforeCursor(inserted.length(), 0);
        } catch (Exception e) {
            Toast.makeText(this, R.string.voice_undo_nothing, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!TextReplaceGuard.liveTextStillMatches(inserted, before)) {
            Toast.makeText(this, R.string.voice_undo_nothing, Toast.LENGTH_SHORT).show();
            return;
        }
        // the last word can be composing again, and the text field deletes only text before that word
        mInputLogic.finishInput();
        mInputLogic.mConnection.deleteTextBeforeCursor(inserted.length());
        if (restore != null && !restore.isEmpty()) {
            mInputLogic.mConnection.commitText(restore, 1);
        }
    }

    private void clearUndo() {
        mUndoInserted = null;
        mUndoRestore = null;
        if (mUndoHideRunnable != null) {
            mTextFixOverlayHandler.removeCallbacks(mUndoHideRunnable);
            mUndoHideRunnable = null;
        }
        if (mSuggestionStripView != null) mSuggestionStripView.hideUndoBar();
    }

    private boolean isVoiceHapticEnabled() {
        try {
            return DeviceProtectedUtils.getSharedPreferences(this)
                .getBoolean(Settings.PREF_VOICE_HAPTIC_FEEDBACK, Defaults.PREF_VOICE_HAPTIC_FEEDBACK);
        } catch (Exception e) {
            return true;
        }
    }

    private void loadSettings() {
        final Locale locale = mRichImm.getCurrentSubtypeLocale();
        final EditorInfo editorInfo = getCurrentInputEditorInfo();
        final InputAttributes inputAttributes = new InputAttributes(
                editorInfo, isFullscreenMode(), getPackageName());
        mSettings.loadSettings(this, locale, inputAttributes);
        final SettingsValues currentSettingsValues = mSettings.getCurrent();
        AudioAndHapticFeedbackManager.getInstance().onSettingsChanged(currentSettingsValues);
        // This method is called on startup and language switch, before the new layout has
        // been displayed. Opening dictionaries never affects responsivity as dictionaries are
        // asynchronously loaded.
        if (!mHandler.hasPendingReopenDictionaries()) {
            resetDictionaryFacilitatorIfNecessary();
        }
        refreshPersonalizationDictionarySession(currentSettingsValues);
        mInputLogic.mSuggest.clearNextWordSuggestionsCache();
        mInputLogic.updateEmojiDictionary(locale);
        mStatsUtilsManager.onLoadSettings(this, currentSettingsValues);
    }

    private void refreshPersonalizationDictionarySession(
            final SettingsValues currentSettingsValues) {
        if (!currentSettingsValues.mUsePersonalizedDicts) {
            // Remove user history dictionaries.
            PersonalizationHelper.removeAllUserHistoryDictionaries(this);
            mDictionaryFacilitator.clearUserHistoryDictionary(this);
        }
    }

    // Note that this method is called from a non-UI thread.
    @Override
    public void onUpdateMainDictionaryAvailability(final boolean isMainDictionaryAvailable) {
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (mainKeyboardView != null) {
            mainKeyboardView.setMainDictionaryAvailability(isMainDictionaryAvailable);
        }
        if (mHandler.hasPendingWaitForDictionaryLoad()) {
            mHandler.cancelWaitForDictionaryLoad();
            mHandler.postResumeSuggestions(false /* shouldDelay */);
        }
    }

    void resetDictionaryFacilitatorIfNecessary() {
        final Locale subtypeSwitcherLocale = mRichImm.getCurrentSubtypeLocale();
        final Locale subtypeLocale;
        if (subtypeSwitcherLocale == null) {
            // This happens in very rare corner cases - for example, immediately after a switch
            // to LatinIME has been requested, about a frame later another switch happens. In this
            // case, we are about to go down but we still don't know it, however the system tells
            // us there is no current subtype.
            Log.e(TAG, "System is reporting no current subtype.");
            subtypeLocale = ConfigurationCompatKt.locale(getResources().getConfiguration());
        } else {
            subtypeLocale = subtypeSwitcherLocale;
        }
        final ArrayList<Locale> locales = new ArrayList<>();
        locales.add(subtypeLocale);
        locales.addAll(mSettings.getCurrent().mSecondaryLocales);
        if (mDictionaryFacilitator.usesSameSettings(
                locales,
                mSettings.getCurrent().mUseContactsDictionary,
                mSettings.getCurrent().mUseAppsDictionary,
                mSettings.getCurrent().mUsePersonalizedDicts
        )) {
            return;
        }
        resetDictionaryFacilitator(subtypeLocale);
    }

    /**
     * Reset the facilitator by loading dictionaries for the given locale and
     * the current settings values.
     *
     * @param locale the locale
     */
    // TODO: make sure the current settings always have the right locales, and read from them.
    private void resetDictionaryFacilitator(@NonNull final Locale locale) {
        final SettingsValues settingsValues = mSettings.getCurrent();
        try {
            mDictionaryFacilitator.resetDictionaries(this, locale,
                settingsValues.mUseContactsDictionary, settingsValues.mUseAppsDictionary,
                settingsValues.mUsePersonalizedDicts, false, "", this);
        } catch (Throwable e) {
            // this should not happen, but in case it does we at least want to show a keyboard
            Log.e(TAG, "Could not reset dictionary facilitator, please fix ASAP", e);
        }
        mInputLogic.mSuggest.setAutoCorrectionThreshold(settingsValues.mAutoCorrectionThreshold);
    }

    /**
     * Reset suggest by loading the main dictionary of the current locale.
     */
    /* package private */ void resetSuggestMainDict() {
        final SettingsValues settingsValues = mSettings.getCurrent();
        mDictionaryFacilitator.resetDictionaries(this, mDictionaryFacilitator.getMainLocale(),
                settingsValues.mUseContactsDictionary, settingsValues.mUseAppsDictionary,
                settingsValues.mUsePersonalizedDicts, true, "", this);
        mKeyboardSwitcher.setThemeNeedsReload(); // necessary for emoji search
        EmojiPalettesView.closeDictionaryFacilitator();
        EmojiSearchActivity.Companion.closeDictionaryFacilitator();
    }

    // used for debug
    public String getLocaleAndConfidenceInfo() {
        return mDictionaryFacilitator.localesAndConfidences();
    }

    @Override
    public void onDestroy() {
        if (BuildConfig.DEBUG) unregisterReceiver(mDebugTextFixReceiver);
        mVoiceInputManager.release();
        if (mTextFixManager != null) mTextFixManager.release();
        // Hand both on-device models back. The IME service dies here but the application process
        // does not, so without this the recognizer's ~660 MB and the LLM's ~1 GB stay resident
        // until the system kills the process. Async because freeing that much native memory is
        // slow and onDestroy runs on the main thread; both rebuild lazily on the next request.
        LocalLiteRtEngine.releaseSharedAsync();
        LocalSherpaEngine.releaseSharedAsync();
        mClipboardHistoryManager.onDestroy();
        mDictionaryFacilitator.closeDictionaries();
        mInputLogic.onDestroy();
        mSettings.onDestroy();
        unregisterReceiver(mRingerModeChangeReceiver);
        unregisterReceiver(mDictionaryPackInstallReceiver);
        unregisterReceiver(mDictionaryDumpBroadcastReceiver);
        unregisterReceiver(mRestartAfterDeviceUnlockReceiver);
        mStatsUtilsManager.onDestroy(this /* context */);
        super.onDestroy();
        mHandler.removeCallbacksAndMessages(null);
        mTextFixOverlayHandler.removeCallbacksAndMessages(null);
        deallocateMemory();
    }

    private boolean isImeSuppressedByHardwareKeyboard() {
        final KeyboardSwitcher switcher = KeyboardSwitcher.getInstance();
        return !onEvaluateInputViewShown() && switcher.isImeSuppressedByHardwareKeyboard(
                mSettings.getCurrent(), switcher.getKeyboardSwitchState());
    }

    @Override
    public void onConfigurationChanged(final Configuration conf) {
        SettingsValues settingsValues = mSettings.getCurrent();
        Log.i(TAG, "onConfigurationChanged");
        // The suggestion strip (and its text-fix overlay) is recreated on orientation change, so any
        // in-flight text-fix request would resolve onto a stale strip and its result would be lost.
        // Cancel it instead of leaving the user with a silently dropped Replace/Discard.
        clearPendingTextFixState();
        SubtypeSettings.INSTANCE.reloadSystemLocales(this);
        if (settingsValues.mDisplayOrientation != conf.orientation) {
            mHandler.startOrientationChanging();
            mInputLogic.onOrientationChange(mSettings.getCurrent());
        }
        if (settingsValues.mHasHardwareKeyboard != Settings.readHasHardwareKeyboard(conf)) {
            // If the state of having a hardware keyboard changed, then we want to reload the
            // settings to adjust for that.
            // TODO: we should probably do this unconditionally here, rather than only when we
            // have a change in hardware keyboard configuration.
            loadSettings();
            if (isImeSuppressedByHardwareKeyboard()) {
                // We call cleanupInternalStateForFinishInput() because it's the right thing to do;
                // however, it seems at the moment the framework is passing us a seemingly valid
                // but actually non-functional InputConnection object. So if this bug ever gets
                // fixed we'll be able to remove the composition, but until it is this code is
                // actually not doing much.
                cleanupInternalStateForFinishInput();
            }
        }
        // KeyboardSwitcher will check by itself if theme update is necessary
        mKeyboardSwitcher.updateKeyboardTheme(KtxKt.getDisplayContext(this));
        super.onConfigurationChanged(conf);
    }

    @Override
    public void onInitializeInterface() {
        mDisplayContext = KtxKt.getDisplayContext(this);
        Log.d(TAG, "onInitializeInterface");
        mKeyboardSwitcher.updateKeyboardTheme(mDisplayContext);
    }

    @Override
    public View onCreateInputView() {
        StatsUtils.onCreateInputView();
        return mKeyboardSwitcher.onCreateInputView(KtxKt.getDisplayContext(this), mIsHardwareAcceleratedDrawingEnabled);
    }

    @Override
    public void setInputView(final View view) {
        super.setInputView(view);
        mInputView = view;
        mInsetsUpdater = ViewOutlineProviderUtilsKt.setInsetsOutlineProvider(view);
        KtxKt.updateSoftInputWindowLayoutParameters(this, mInputView);
        updateSuggestionStripView(view);
    }

    public void updateSuggestionStripView(View view) {
        mSuggestionStripView = mSettings.getCurrent().mToolbarMode == ToolbarMode.HIDDEN || isEmojiSearch()?
                        null : view.findViewById(R.id.suggestion_strip_view);
        if (hasSuggestionStripView()) {
            mSuggestionStripView.setRtl(mRichImm.getCurrentSubtype().isRtlSubtype());
            mSuggestionStripView.setListener(this, view);
            mSuggestionStripView.setOnStopRecording(() -> {
                if (mVoiceInputManager != null) mVoiceInputManager.stopRecording();
            });
            mSuggestionStripView.setOnCancelRecording(() -> {
                if (mVoiceInputManager != null) mVoiceInputManager.cancelRecording();
            });
        }
    }

    @Override
    public void setCandidatesView(final View view) {
        // To ensure that CandidatesView will never be set.
    }

    @Override
    public void onStartInput(final EditorInfo editorInfo, final boolean restarting) {
        mHandler.onStartInput(editorInfo, restarting);
    }

    @Override
    public void onStartInputView(final EditorInfo editorInfo, final boolean restarting) {
        mHandler.onStartInputView(editorInfo, restarting);
        mStatsUtilsManager.onStartInputView();
    }

    @Override
    public void onFinishInputView(final boolean finishingInput) {
        StatsUtils.onFinishInputView();
        mHandler.onFinishInputView(finishingInput);
        mStatsUtilsManager.onFinishInputView();
        mGestureConsumer = GestureConsumer.NULL_GESTURE_CONSUMER;
    }

    @Override
    public void onFinishInput() {
        mHandler.onFinishInput();
    }

    @Override
    public void onCurrentInputMethodSubtypeChanged(final InputMethodSubtype subtype) {
        // Note that the calling sequence of onCreate() and onCurrentInputMethodSubtypeChanged()
        // is not guaranteed. It may even be called at the same time on a different thread.
        if (subtype.hashCode() == 0x7000000f) {
            // For some reason sometimes the system wants to set the dummy subtype, which messes with the currently enabled subtype.
            // Now that the dummy subtype has a fixed id, we can easily avoid enabling it.
            return;
        }
        InputMethodSubtype oldSubtype = mRichImm.getCurrentSubtype().getRawSubtype();
        if (subtype.equals(oldSubtype)) {
            // onStartInput may be called more than once, resulting in duplicate subtype switches
            return;
        }

        mSubtypeState.onSubtypeChanged(oldSubtype, subtype);
        StatsUtils.onSubtypeChanged(oldSubtype, subtype);
        mRichImm.onSubtypeChanged(subtype);
        mInputLogic.onSubtypeChanged(SubtypeLocaleUtils.getCombiningRulesExtraValue(subtype),
                mSettings.getCurrent());
        loadKeyboard();
        if (hasSuggestionStripView()) {
            mSuggestionStripView.setRtl(mRichImm.getCurrentSubtype().isRtlSubtype());
        }
        final EditorInfo currentEditorInfo = getCurrentInputEditorInfo();
        if (currentEditorInfo != null && currentEditorInfo.packageName != null) {
            mSettings.saveSubtypeForApp(mRichImm.getCurrentSubtype(), currentEditorInfo.packageName);
        }
    }

    /** alias to onCurrentInputMethodSubtypeChanged with a better name, as it's also used for internal switching */
    public void switchToSubtype(final InputMethodSubtype subtype) {
        onCurrentInputMethodSubtypeChanged(subtype);
    }

    private void onStartInputInternal(final EditorInfo editorInfo, final boolean restarting) {
        super.onStartInput(editorInfo, restarting);

        final RichInputMethodSubtype subtypeForApp = editorInfo == null
            ? null :
            mSettings.getSubtypeForApp(editorInfo.packageName);
        final List<Locale> hintLocales = EditorInfoCompatUtils.getHintLocales(editorInfo);
        final InputMethodSubtype subtypeForLocales = mSubtypeState.getSubtypeForLocales(mRichImm, hintLocales, subtypeForApp);
        if (subtypeForLocales != null) {
            // found a better subtype using hint locales and saved-per-app subtype, that we should switch to.
            mHandler.postSwitchLanguage(subtypeForLocales);
        }
    }

    void onStartInputViewInternal(final EditorInfo editorInfo, final boolean restarting) {
        super.onStartInputView(editorInfo, restarting);
        clearPendingTextFixState();

        if (BuildConfig.ENABLE_GESTURE_DATA_GATHERING
                && GestureDataGatheringKt.isInActiveGatheringMode(editorInfo)) {
            mDictionaryFacilitator = GestureDataGatheringKt.getGestureDataActiveFacilitator();
        } else {
            mDictionaryFacilitator = mOriginalDictionaryFacilitator;
        }
        if (BuildConfig.ENABLE_GESTURE_DATA_GATHERING) {
            GestureDataGatheringKt.showEndNotificationIfNecessary(this);
        }
        mInputLogic.setFacilitator(mDictionaryFacilitator);

        mDictionaryFacilitator.onStartInput();
        // Switch to the null consumer to handle cases leading to early exit below, for which we
        // also wouldn't be consuming gesture data.
        mGestureConsumer = GestureConsumer.NULL_GESTURE_CONSUMER;
        mRichImm.refreshSubtypeCaches();
        final KeyboardSwitcher switcher = mKeyboardSwitcher;
        switcher.updateKeyboardTheme(mDisplayContext);
        final MainKeyboardView mainKeyboardView = switcher.getMainKeyboardView();
        // If we are starting input in a different text field from before, we'll have to reload
        // settings, so currentSettingsValues can't be final.
        SettingsValues currentSettingsValues = mSettings.getCurrent();

        if (editorInfo == null) {
            Log.e(TAG, "Null EditorInfo in onStartInputView()");
            if (DebugFlags.DEBUG_ENABLED) {
                throw new NullPointerException("Null EditorInfo in onStartInputView()");
            }
            return;
        }
        Log.i(TAG, (restarting ? "Res" : "S") +"tarting input. Cursor position = " + editorInfo.initialSelStart + "," + editorInfo.initialSelEnd);
        if (DebugFlags.DEBUG_ENABLED) {
            EditorInfoCompatUtils.INSTANCE.debugLog(editorInfo, TAG);
        }

        // In landscape mode, this method gets called without the input view being created.
        if (mainKeyboardView == null) {
            return;
        }

        // Update to a gesture consumer with the current editor and IME state.
        mGestureConsumer = GestureConsumer.newInstance(editorInfo,
                mInputLogic.getPrivateCommandPerformer(),
                mRichImm.getCurrentSubtypeLocale(),
                switcher.getKeyboard());

        // Forward this event to the accessibility utilities, if enabled.
        final AccessibilityUtils accessUtils = AccessibilityUtils.Companion.getInstance();
        if (accessUtils.isTouchExplorationEnabled()) {
            accessUtils.onStartInputViewInternal(mainKeyboardView, editorInfo, restarting);
        }

        final boolean inputTypeChanged = !currentSettingsValues.isSameInputType(editorInfo);
        final boolean isDifferentTextField = !restarting || inputTypeChanged;

        if (isDifferentTextField) {
            // A different field is starting: drop any keystrokes buffered for the previous field
            // (the connection-not-ready buffer is per-session) so they can never replay into this
            // one. Must run before the resetCaches success branch below calls onInputConnectionReady.
            discardPendingEarlyInputs();
            // A restart on another field does not call onFinishInputView, so without this the
            // microphone stays open and records for a field the user has left (R-18).
            cancelVoiceInputOfAnotherEditor(editorInfo);
        }

        StatsUtils.onStartInputView(editorInfo.inputType,
                Settings.getValues().mDisplayOrientation,
                !isDifferentTextField);

        // The EditorInfo might have a flag that affects fullscreen mode.
        // Note: This call should be done by InputMethodService?
        updateFullscreenMode();

        // we need to reload the setting before using them, e.g. in startInput or in postResumeSuggestions
        if (isDifferentTextField || !currentSettingsValues.hasSameOrientation(getResources().getConfiguration())) {
            loadSettings();
            currentSettingsValues = mSettings.getCurrent();
            if (hasSuggestionStripView())
                mSuggestionStripView.updateVoiceKey();
        }
        // ALERT: settings have not been reloaded and there is a chance they may be stale.
        // In the practice, if it is, we should have gotten onConfigurationChanged so it should
        // be fine, but this is horribly confusing and must be fixed AS SOON AS POSSIBLE.

        // In some cases the input connection has not been reset yet and we can't access it. In
        // this case we will need to call loadKeyboard() later, when it's accessible, so that we
        // can go into the correct mode, so we need to do some housekeeping here.
        final boolean needToCallLoadKeyboardLater;
        final Suggest suggest = mInputLogic.mSuggest;
        if (!isImeSuppressedByHardwareKeyboard()) {
            // The app calling setText() has the effect of clearing the composing
            // span, so we should reset our state unconditionally, even if restarting is true.
            // We also tell the input logic about the combining rules for the current subtype, so
            // it can adjust its combiners if needed.
            mInputLogic.startInput(mRichImm.getCombiningRulesExtraValueOfCurrentSubtype(), currentSettingsValues);

            resetDictionaryFacilitatorIfNecessary();

            // TODO[IL]: Can the following be moved to InputLogic#startInput?
            if (!mInputLogic.mConnection.resetCachesUponCursorMoveAndReturnSuccess(
                    editorInfo.initialSelStart, editorInfo.initialSelEnd,
                    false /* shouldFinishComposition */)) {
                // Sometimes, while rotating, for some reason the framework tells the app we are not
                // connected to it and that means we can't refresh the cache. In this case, schedule
                // a refresh later.
                // We try resetting the caches up to 5 times before giving up.
                mHandler.postResetCaches(isDifferentTextField, 5 /* remainingTries */);
                // mLastSelection{Start,End} are reset later in this method, no need to do it here
                needToCallLoadKeyboardLater = true;
                // Caches couldn't be established (mIC may be non-null but inert here, so this is the
                // signal — not isConnected()). Keystrokes that arrive now are buffered in onEvent()
                // and replayed once retryResetCaches reconnects (or discarded if it gives up).
                onInputConnectionNotReady();
            } else {
                // When rotating, and when input is starting again in a field from where the focus
                // didn't move (the keyboard having been closed with the back key),
                // initialSelStart and initialSelEnd sometimes are lying. Make a best effort to
                // work around this bug.
                mInputLogic.mConnection.tryFixIncorrectCursorPosition();
                if (mInputLogic.mConnection.isCursorTouchingWord(currentSettingsValues.mSpacingAndPunctuations, true)) {
                    mHandler.postResumeSuggestions(true /* shouldDelay */);
                }
                needToCallLoadKeyboardLater = false;
                // Connection is ready immediately; flush anything buffered from a prior not-ready
                // window (normally empty).
                onInputConnectionReady();
            }
        } else {
            // If we have a hardware keyboard we don't need to call loadKeyboard later anyway.
            needToCallLoadKeyboardLater = false;
            // No software-connection reset path here; treat the connection as ready so software
            // events (if any) are not buffered, and flush anything left over.
            onInputConnectionReady();
        }

        if (isDifferentTextField) {
            mainKeyboardView.closing();
            suggest.setAutoCorrectionThreshold(currentSettingsValues.mAutoCorrectionThreshold);
            switcher.reloadMainKeyboard();
            if (needToCallLoadKeyboardLater) {
                // If we need to call loadKeyboard again later, we need to save its state now. The
                // later call will be done in #retryResetCaches.
                switcher.saveKeyboardState();
            }
        } else if (restarting) {
            // TODO: Come up with a more comprehensive way to reset the keyboard layout when
            // a keyboard layout set doesn't get reloaded in this method.
            switcher.resetKeyboardStateToAlphabet(getCurrentAutoCapsState(), getCurrentRecapitalizeState());
            // In apps like Talk, we come here when the text is sent and the field gets emptied and
            // we need to re-evaluate the shift state, but not the whole layout which would be
            // disruptive.
            // Space state must be updated before calling updateShiftState
            switcher.requestUpdatingShiftState(getCurrentAutoCapsState(), getCurrentRecapitalizeState());
        }
        // Set neutral suggestions and show the toolbar if the "Auto show toolbar" setting is enabled.
        if (!mHandler.hasPendingResumeSuggestions()) {
            mHandler.cancelUpdateSuggestionStrip();
            setNeutralSuggestionStrip();
            if (hasSuggestionStripView() && currentSettingsValues.mAutoShowToolbar && !tryShowClipboardSuggestion()) {
                mSuggestionStripView.setToolbarVisibility(true);
            }
        }
        // The strip is new after a rotation, and the calls above clear it in any case.
        showVoiceOverlay();

        mainKeyboardView.setMainDictionaryAvailability(mDictionaryFacilitator.hasAtLeastOneInitializedMainDictionary());
        mainKeyboardView.setKeyPreviewPopupEnabled(currentSettingsValues.mKeyPreviewPopupOn);
        mainKeyboardView.setSlidingKeyInputPreviewEnabled(currentSettingsValues.mSlidingKeyInputPreviewEnabled);
        mainKeyboardView.setKeyPressRippleEnabled(currentSettingsValues.mKeyPressRippleEnabled);
        mainKeyboardView.setGestureHandlingEnabledByUser(
                currentSettingsValues.mGestureInputEnabled,
                currentSettingsValues.mGestureTrailEnabled,
                currentSettingsValues.mGestureFloatingPreviewTextEnabled);

        if (TRACE) Debug.startMethodTracing("/data/trace/latinime");
    }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        if (isInputViewShown()) {
            setNavigationBarColor();
            workaroundForHuaweiStatusBarIssue();
            // The keyboard just became the focused IME, so it may now read the clipboard (Android
            // 10+ blocks background reads). Catch up on any clip copied while it was hidden — the
            // live OnPrimaryClipChanged callback can't read those. No-op unless history is enabled.
            mClipboardHistoryManager.captureCurrentClipIfEnabled();
        }
    }

    @Override
    public void onWindowHidden() {
        super.onWindowHidden();
        Log.i(TAG, "onWindowHidden");
        cancelVoiceRecordingIfCapturing();
        clearPendingTextFixState();
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (mainKeyboardView != null) {
            mainKeyboardView.closing();
        }
        clearNavigationBarColor();
    }

    void onFinishInputInternal() {
        super.onFinishInput();
        Log.i(TAG, "onFinishInput");

        clearPendingTextFixState();
        mDictionaryFacilitator.onFinishInput();
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (mainKeyboardView != null) {
            mainKeyboardView.closing();
        }
    }

    void onFinishInputViewInternal(final boolean finishingInput) {
        super.onFinishInputView(finishingInput);
        Log.i(TAG, "onFinishInputView");
        cancelVoiceRecordingIfCapturing();
        cleanupInternalStateForFinishInput();
    }

    private void cleanupInternalStateForFinishInput() {
        // Remove pending messages related to update suggestions
        mHandler.cancelUpdateSuggestionStrip();
        clearPendingTextFixState();
        // The input session is ending: drop any keystrokes buffered for it so they can't replay
        // into a later, unrelated field, and re-open the gate. A not-ready flag left set here would
        // outlive the session and silently swallow every keystroke of the next one, because the
        // only thing that clears it is a full onStartInputViewInternal, which does not always run
        // (early returns on a null EditorInfo / keyboard view, or the MSG_PENDING_IMS_CALLBACK skip
        // in UIHandler.onStartInputView).
        discardPendingEarlyInputs();
        mInputConnectionReady = true;
        // Should do the following in onFinishInputInternal but until JB MR2 it's not called :(
        mInputLogic.finishInput();
        mKeyboardActionListener.resetMetaState();
        mKeyboardSwitcher.clearShiftLock();
    }

    protected void deallocateMemory() {
        mKeyboardSwitcher.deallocateMemory();
    }

    @Override
    public void onUpdateSelection(final int oldSelStart, final int oldSelEnd,
                                  final int newSelStart, final int newSelEnd,
                                  final int composingSpanStart, final int composingSpanEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                composingSpanStart, composingSpanEnd);
        if (DebugFlags.DEBUG_ENABLED) {
            Log.i(TAG, "onUpdateSelection: oss=" + oldSelStart + ", ose=" + oldSelEnd
                    + ", nss=" + newSelStart + ", nse=" + newSelEnd
                    + ", cs=" + composingSpanStart + ", ce=" + composingSpanEnd);
        }

        // This call happens whether our view is displayed or not, but if it's not then we should
        // not attempt recorrection. This is true even with a hardware keyboard connected: if the
        // view is not displayed we have no means of showing suggestions anyway, and if it is then
        // we want to show suggestions anyway.
        final SettingsValues settingsValues = mSettings.getCurrent();
        if (isInputViewShown()
                && mInputLogic.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                composingSpanStart, composingSpanEnd, settingsValues)) {
            // we don't want to update a manually set shift state if selection changed towards one side
            // because this may end the manual shift, which is unwanted in case of shift + arrow keys for changing selection
            // todo: this is not fully implemented yet, and maybe should be behind a setting
            if (mKeyboardSwitcher.getKeyboard() != null && mKeyboardSwitcher.getKeyboard().mId.isAlphabetShiftedManually()
                && ((oldSelEnd == newSelEnd && oldSelStart != newSelStart) || (oldSelEnd != newSelEnd && oldSelStart == newSelStart)))
                return;
            mKeyboardSwitcher.requestUpdatingShiftState(getCurrentAutoCapsState(), getCurrentRecapitalizeState());
        }
    }

    /**
     * This is called when the user has clicked on the extracted text view,
     * when running in fullscreen mode.  The default implementation hides
     * the suggestions view when this happens, but only if the extracted text
     * editor has a vertical scroll bar because its text doesn't fit.
     * Here we override the behavior due to the possibility that a re-correction could
     * cause the suggestions strip to disappear and re-appear.
     */
    @Override
    public void onExtractedTextClicked() {
        if (mSettings.getCurrent().needsToLookupSuggestions()) {
            return;
        }

        super.onExtractedTextClicked();
    }

    /**
     * This is called when the user has performed a cursor movement in the
     * extracted text view, when it is running in fullscreen mode.  The default
     * implementation hides the suggestions view when a vertical movement
     * happens, but only if the extracted text editor has a vertical scroll bar
     * because its text doesn't fit.
     * Here we override the behavior due to the possibility that a re-correction could
     * cause the suggestions strip to disappear and re-appear.
     */
    @Override
    public void onExtractedCursorMovement(final int dx, final int dy) {
        if (mSettings.getCurrent().needsToLookupSuggestions()) {
            return;
        }

        super.onExtractedCursorMovement(dx, dy);
    }

    @Override
    public void hideWindow() {
        Log.i(TAG, "hideWindow");
        if (hasSuggestionStripView() && mSettings.getCurrent().mToolbarMode == ToolbarMode.EXPANDABLE)
            mSuggestionStripView.setToolbarVisibility(false);
        mKeyboardSwitcher.onHideWindow();

        if (TRACE) Debug.stopMethodTracing();
        if (isShowingOptionDialog()) {
            mOptionsDialog.dismiss();
            mOptionsDialog = null;
        }
        super.hideWindow();
    }

    @Override
    public void requestHideSelf(int flags) {
        super.requestHideSelf(flags);
        Log.i(TAG, "requestHideSelf: " + flags);
    }

    @Override
    public void onSwipeDownOnToolbar() {
        requestHideSelf(0);
    }

    @Override
    public void onDisplayCompletions(final CompletionInfo[] applicationSpecifiedCompletions) {
        if (DebugFlags.DEBUG_ENABLED) {
            Log.i(TAG, "Received completions:");
            if (applicationSpecifiedCompletions != null) {
                // Log only the length: the completions hold text from the host app.
                for (int i = 0; i < applicationSpecifiedCompletions.length; i++) {
                    final CompletionInfo ci = applicationSpecifiedCompletions[i];
                    final CharSequence t = ci == null ? null : ci.getText();
                    final int len = t == null ? 0 : t.length();
                    Log.i(TAG, "  #" + i + ": " + len + " chars");
                }
            }
        }
        if (!mSettings.getCurrent().isApplicationSpecifiedCompletionsOn()) {
            return;
        }
        // If we have an update request in flight, we need to cancel it so it does not override
        // these completions.
        mHandler.cancelUpdateSuggestionStrip();
        if (applicationSpecifiedCompletions == null) {
            setNeutralSuggestionStrip();
            return;
        }

        final ArrayList<SuggestedWords.SuggestedWordInfo> applicationSuggestedWords =
                SuggestedWords.getFromApplicationSpecifiedCompletions(
                        applicationSpecifiedCompletions);
        final SuggestedWords suggestedWords = new SuggestedWords(applicationSuggestedWords,
                null /* rawSuggestions */,
                null /* typedWord */,
                false /* typedWordValid */,
                false /* willAutoCorrect */,
                false /* isObsoleteSuggestions */,
                SuggestedWords.INPUT_STYLE_APPLICATION_SPECIFIED /* inputStyle */,
                SuggestedWords.NOT_A_SEQUENCE_NUMBER);
        // When in fullscreen mode, show completions generated by the application forcibly
        setSuggestedWords(suggestedWords);
    }

    @Override
    public void onComputeInsets(final InputMethodService.Insets outInsets) {
        super.onComputeInsets(outInsets);
        // This method may be called before {@link #setInputView(View)}.
        if (mInputView == null) {
            return;
        }
        final View visibleKeyboardView = mKeyboardSwitcher.getWrapperView();
        if (visibleKeyboardView == null) {
            return;
        }
        final int inputHeight = mInputView.getHeight();
        if (isImeSuppressedByHardwareKeyboard() && !visibleKeyboardView.isShown()) {
            // If there is a hardware keyboard and a visible software keyboard view has been hidden,
            // no visual element will be shown on the screen.
            // for some reason setting contentTopInsets and visibleTopInsets broke somewhere along the
            // way from OpenBoard to HeliBoard (GH-702, GH-1455), but not setting anything seems to work
            mInsetsUpdater.setInsets(outInsets);
            return;
        }
        final int stripHeight = mKeyboardSwitcher.isShowingStripContainer() ? mKeyboardSwitcher.getStripContainer().getHeight() : 0;
        int visibleTopY = inputHeight - visibleKeyboardView.getHeight() - stripHeight;

        if (hasSuggestionStripView()) {
            mSuggestionStripView.setMoreSuggestionsHeight(visibleTopY);
        }

        // Need to set expanded touchable region only if a keyboard view is being shown.
        if (visibleKeyboardView.isShown()) {
            final int touchLeft = 0;
            final int touchTop = mKeyboardSwitcher.isShowingPopupKeysPanel() ? 0 : visibleTopY;
            final int touchRight = visibleKeyboardView.getWidth();
            final int touchBottom = inputHeight
                    // Extend touchable region below the keyboard.
                    + EXTENDED_TOUCHABLE_REGION_HEIGHT;
            outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION;
            outInsets.touchableRegion.set(touchLeft, touchTop, touchRight, touchBottom);
        }

        // Has to be subtracted after calculating touchableRegion
        visibleTopY -= getEmojiSearchActivityHeight();

        outInsets.contentTopInsets = visibleTopY;
        outInsets.visibleTopInsets = visibleTopY;
        mInsetsUpdater.setInsets(outInsets);
    }

    public void startShowingInputView(final boolean needsToLoadKeyboard) {
        mIsExecutingStartShowingInputView = true;
        // This {@link #showWindow(boolean)} will eventually call back
        // {@link #onEvaluateInputViewShown()}.
        showWindow(true /* showInput */);
        mIsExecutingStartShowingInputView = false;
        if (needsToLoadKeyboard) {
            loadKeyboard();
        }
    }

    public void stopShowingInputView() {
        showWindow(false /* showInput */);
    }

    @Override
    public boolean onShowInputRequested(final int flags, final boolean configChange) {
        if (isImeSuppressedByHardwareKeyboard()) {
            return true;
        }
        return super.onShowInputRequested(flags, configChange);
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        if (mIsExecutingStartShowingInputView) {
            return true;
        }
        return super.onEvaluateInputViewShown();
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        if (isImeSuppressedByHardwareKeyboard()) {
            // If there is a hardware keyboard, disable full screen mode.
            return false;
        }
        // Reread resource value here, because this method is called by the framework as needed.
        final boolean isFullscreenModeAllowed = Settings.readFullscreenModeAllowed(getResources());
        if (super.onEvaluateFullscreenMode() && isFullscreenModeAllowed) {
            // TODO: Remove this hack. Actually we should not really assume NO_EXTRACT_UI
            // implies NO_FULLSCREEN. However, the framework mistakenly does.  i.e. NO_EXTRACT_UI
            // without NO_FULLSCREEN doesn't work as expected. Because of this we need this
            // hack for now.  Let's get rid of this once the framework gets fixed.
            final EditorInfo ei = getCurrentInputEditorInfo();
            if (ei == null) return false;
            final boolean noExtractUi = (ei.imeOptions & EditorInfo.IME_FLAG_NO_EXTRACT_UI) != 0;
            final boolean noFullscreen = (ei.imeOptions & EditorInfo.IME_FLAG_NO_FULLSCREEN) != 0;
            if (noExtractUi || noFullscreen) return false;
            if (mKeyboardSwitcher.getVisibleKeyboardView() == null || mSuggestionStripView == null) return false;
            final int usedHeight = mKeyboardSwitcher.getVisibleKeyboardView().getHeight() + mSuggestionStripView.getHeight();
            final int availableHeight = getResources().getDisplayMetrics().heightPixels;
            return usedHeight > availableHeight * 0.6; // if we have less than 40% available, use fullscreen mode
        }
        return false;
    }

    @Override
    public void updateFullscreenMode() {
        super.updateFullscreenMode();
        KtxKt.updateSoftInputWindowLayoutParameters(this, mInputView);
    }

    @Override
    @RequiresApi(api = Build.VERSION_CODES.R)
    public InlineSuggestionsRequest onCreateInlineSuggestionsRequest(@NonNull Bundle uiExtras) {
        Log.d(TAG,"onCreateInlineSuggestionsRequest called");
        if (Settings.getValues().mSuggestionStripHiddenPerUserSettings) {
            return null;
        }

        return InlineAutofillUtils.createInlineSuggestionRequest(mDisplayContext);
    }

    @Override
    @RequiresApi(api = Build.VERSION_CODES.R)
    public boolean onInlineSuggestionsResponse(InlineSuggestionsResponse response) {
        Log.d(TAG,"onInlineSuggestionsResponse called");
        // There is no strip view during emoji search.
        if (Settings.getValues().mSuggestionStripHiddenPerUserSettings || !hasSuggestionStripView()) {
            return false;
        }

        final List<InlineSuggestion> inlineSuggestions = response.getInlineSuggestions();
        if (inlineSuggestions.isEmpty()) {
            return false;
        }

        final View inlineSuggestionView = InlineAutofillUtils.createView(inlineSuggestions, mDisplayContext);

        // Without this function the inline autofill suggestions will not be visible
        mHandler.cancelResumeSuggestions();

        mSuggestionStripView.setExternalSuggestionView(inlineSuggestionView, true);

        return true;
    }

    public int getCurrentAutoCapsState() {
        return mInputLogic.getCurrentAutoCapsState(mSettings.getCurrent());
    }

    @Nullable
    public RecapitalizeMode getCurrentRecapitalizeState() {
        return mInputLogic.getCurrentRecapitalizeState();
    }

    /**
     * @param codePoints code points to get coordinates for.
     * @return x,y coordinates for this keyboard, as a flattened array.
     */
    public int[] getCoordinatesForCurrentKeyboard(final int[] codePoints) {
        final Keyboard keyboard = mKeyboardSwitcher.getKeyboard();
        if (null == keyboard) {
            return CoordinateUtils.newCoordinateArray(codePoints.length,
                    Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE);
        }
        return keyboard.getCoordinates(codePoints);
    }

    public void displaySettingsDialog() {
        launchSettings();
    }

    public boolean showInputPickerDialog() {
        if (isShowingOptionDialog()) return false;
        if (mRichImm.hasMultipleEnabledIMEsOrSubtypes(true)) {
            mOptionsDialog = InputMethodPickerKt.createInputMethodPickerDialog(this, mRichImm, mKeyboardSwitcher.getMainKeyboardView().getWindowToken());
            mOptionsDialog.show();
            return true;
        }
        return false;
    }

    private boolean isShowingOptionDialog() {
        return mOptionsDialog != null && mOptionsDialog.isShowing();
    }

    // called when language switch key is pressed (either the keyboard key, or long-press comma)
    public void switchToNextSubtype() {
        final boolean switchSubtype = mSettings.getCurrent().mLanguageSwitchKeyToOtherSubtypes;
        final boolean switchIme = mSettings.getCurrent().mLanguageSwitchKeyToOtherImes;

        // switch IME if wanted and possible
        if (switchIme && !switchSubtype && ImeCompat.INSTANCE.switchInputMethod(this))
            return;
        final boolean hasMoreThanOneSubtype = mRichImm.hasMultipleEnabledSubtypesInThisIme(true);
        // switch subtype if wanted, do nothing if no other subtype is available
        if (switchSubtype && !switchIme) {
            if (hasMoreThanOneSubtype)
                // switch to previous subtype if current one was used, otherwise cycle through list
                mSubtypeState.switchSubtype(mRichImm);
            return;
        }
        // language key set to switch both, or language key is not shown on keyboard -> switch both
        if (hasMoreThanOneSubtype && mSubtypeState.getCurrentSubtypeHasBeenUsed()) {
            mSubtypeState.switchSubtype(mRichImm);
            return;
        }
        if (ImeCompat.INSTANCE.shouldSwitchToOtherInputMethods(this)) {
            final InputMethodSubtype nextSubtype = mRichImm.getNextSubtypeInThisIme(false);
            if (nextSubtype != null) {
                switchToSubtype(nextSubtype);
                return;
            } else if (ImeCompat.INSTANCE.switchInputMethod(this)) {
                return;
            }
        }
        mSubtypeState.switchSubtype(mRichImm);
    }

    // Implementation of {@link SuggestionStripView.Listener}.
    @Override
    public void onCodeInput(final int codePoint, final int x, final int y, final boolean isKeyRepeat) {
        mKeyboardActionListener.onCodeInput(codePoint, x, y, isKeyRepeat);
    }

    /**
     * The input connection's caches could not be (re)established yet — the resetCaches-failed window
     * in onStartInputViewInternal. We must use this explicit flag, NOT mConnection.isConnected():
     * in that window reloadTextCache() has already set mIC to a non-null but inert connection
     * (RichInputConnection#reloadTextCache), so isConnected() is true even though commits silently
     * no-op. Keystrokes arriving while this is false are buffered (see onEvent) and replayed once
     * onInputConnectionReady() fires.
     */
    private void onInputConnectionNotReady() {
        mInputConnectionReady = false;
    }

    /** The input connection is (re)established; flush any keystrokes buffered while it was not. */
    private void onInputConnectionReady() {
        mInputConnectionReady = true;
        replayPendingInputs();
    }

    /** Buffer a keystroke that arrived before the connection was ready (cap policy in the buffer). */
    private void enqueueEarlyEvent(@NonNull final Event event) {
        mPendingEarlyEvents.add(event);
    }

    /**
     * Replay keystrokes buffered while the input connection was not ready, in press order, now that
     * it is. Re-dispatches through onEvent() — the same path a live tap takes — so composing and
     * suggestions apply as if typed now; onEvent() re-checks mInputConnectionReady, so any event
     * re-buffers itself if the connection drops again mid-replay. Ordering / drain semantics live in
     * EarlyInputBuffer.drain() (unit-tested); the gate + replay wiring is covered by InputLogicTest.
     */
    private void replayPendingInputs() {
        for (final Event event : mPendingEarlyEvents.drain()) {
            onEvent(event);
        }
    }

    /**
     * Drop buffered keystrokes that can no longer be delivered. Called when the keyboard is hiding
     * (reset gave up) and when a different text field starts — so input typed into field A while its
     * connection was not ready can never replay into an unrelated field B.
     */
    private void discardPendingEarlyInputs() {
        mPendingEarlyEvents.clear();
    }

    // This method is public for testability of LatinIME, but also in the future it should
    // completely replace #onCodeInput.
    public void onEvent(@NonNull final Event event) {
        // Buffer text-producing keystrokes that arrive before the input connection is ready (the
        // resetCaches-failed window) and replay them on reconnect — committing now is a silent no-op
        // that loses the character. Voice / text-fix are connection-independent toggles, so they are
        // never buffered. The gate sits before clearUndo() so a deferred keystroke does not dismiss a
        // pending undo offer until it is actually applied on replay.
        final int keyCode = event.getKeyCode();
        final boolean isConnectionIndependentAction = keyCode == KeyCode.VOICE_INPUT
                || keyCode == KeyCode.VOICE_STT_INPUT || keyCode == KeyCode.TEXT_FIX
                || keyCode == KeyCode.TEXT_FIX_2;
        if (!isConnectionIndependentAction && !mInputConnectionReady) {
            // Logged at warn so a stuck gate is visible in a plain logcat on a release build.
            Log.w(TAG, "input connection not ready, buffering keystroke (pending="
                    + mPendingEarlyEvents.getSize() + ")");
            enqueueEarlyEvent(event);
            return;
        }
        // Any real key event dismisses a pending "undo last insertion" offer.
        clearUndo();
        if (KeyCode.VOICE_INPUT == event.getKeyCode() || KeyCode.VOICE_STT_INPUT == event.getKeyCode()) {
            if (mVoiceInputManager != null) {
                if (mVoiceInputManager.getState() == VoiceInputManager.State.RECORDING) {
                    mVoiceInputManager.stopRecording();
                } else {
                    mVoiceInputManager.startRecording(KeyCode.VOICE_STT_INPUT == event.getKeyCode());
                }
            }
            return;
        }
        if (KeyCode.TEXT_FIX == event.getKeyCode()) {
            Log.d(TAG, "onEvent: TEXT_FIX received, mTextFixManager=" + mTextFixManager + " state=" + (mTextFixManager != null ? mTextFixManager.getState() : "null"));
            if (mTextFixManager != null && mTextFixManager.getState() == TextFixManager.State.IDLE) {
                mTextFixManager.startTextFix(TextFixManager.Variant.PRIMARY);
            }
            return;
        }
        if (KeyCode.TEXT_FIX_2 == event.getKeyCode()) {
            if (mTextFixManager != null && mTextFixManager.getState() == TextFixManager.State.IDLE) {
                mTextFixManager.startTextFix(TextFixManager.Variant.SECONDARY);
            }
            return;
        }
        // No clipboard history on a locked device. This also covers custom layouts with a
        // clipboard key. A paste key is refused in ClipboardHistoryManager.retrieveClipboardContent.
        if (event.getKeyCode() == KeyCode.CLIPBOARD && IsLockedCompatKt.isDeviceLocked(this)) return;
        final InputTransaction completeInputTransaction =
                mInputLogic.onCodeInput(mSettings.getCurrent(), event,
                        mKeyboardSwitcher.getKeyboardShiftMode(),
                        mKeyboardSwitcher.getCurrentKeyboardScript(), mHandler);
        updateStateAfterInputTransaction(completeInputTransaction);
        mKeyboardSwitcher.onEvent(event, getCurrentAutoCapsState(), getCurrentRecapitalizeState());
    }

    public void onTextInput(@Nullable final String rawText) {
        if (rawText == null) return;
        // Clears any pending undo offer before this insert; AI insertions re-arm it immediately after.
        clearUndo();
        // TODO: have the keyboard pass the correct key code when we need it.
        final Event event = Event.createSoftwareTextEvent(rawText, KeyCode.MULTIPLE_CODE_POINTS, null);
        final InputTransaction completeInputTransaction =
                mInputLogic.onTextInput(mSettings.getCurrent(), event,
                        mKeyboardSwitcher.getKeyboardShiftMode(), mHandler);
        updateStateAfterInputTransaction(completeInputTransaction);
        mInputLogic.restartSuggestionsOnWordTouchedByCursor(mSettings.getCurrent(), mKeyboardSwitcher.getCurrentKeyboardScript());
        mKeyboardSwitcher.onEvent(event, getCurrentAutoCapsState(), getCurrentRecapitalizeState());
    }

    public void onStartBatchInput() {
        // A glide is typing input too. Like a key press, it only stops the dictation. The batch
        // input is not started, so the updates and the end of this glide do nothing.
        if (isVoiceRecording()) {
            stopVoiceRecording();
            return;
        }
        mInputLogic.onStartBatchInput(mSettings.getCurrent(), mKeyboardSwitcher, mHandler);
        mGestureConsumer.onGestureStarted(mRichImm.getCurrentSubtypeLocale(), mKeyboardSwitcher.getKeyboard());
    }

    public void onUpdateBatchInput(final InputPointers batchPointers) {
        mInputLogic.onUpdateBatchInput(batchPointers);
    }

    public void onEndBatchInput(final InputPointers batchPointers) {
        mInputLogic.onEndBatchInput(batchPointers);
        mGestureConsumer.onGestureCompleted(batchPointers);
    }

    public void onCancelBatchInput() {
        mInputLogic.onCancelBatchInput(mHandler);
        mGestureConsumer.onGestureCanceled();
    }

    /**
     * To be called after the InputLogic has gotten a chance to act on the suggested words by the
     * IME for the full gesture, possibly updating the TextView to reflect the first suggestion.
     * <p>
     * This method must be run on the UI Thread.
     * @param suggestedWords suggested words by the IME for the full gesture.
     */
    public void onTailBatchInputResultShown(final SuggestedWords suggestedWords) {
        mGestureConsumer.onImeSuggestionsProcessed(suggestedWords,
                mInputLogic.getComposingStart(), mInputLogic.getComposingLength(),
                mDictionaryFacilitator);
    }

    // This method must run on the UI Thread.
    private void showGesturePreviewAndSetSuggestions(@NonNull final SuggestedWords suggestedWords,
                                              final boolean dismissGestureFloatingPreviewText) {
        setSuggestions(suggestedWords);
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        mainKeyboardView.showGestureFloatingPreviewText(suggestedWords,
                dismissGestureFloatingPreviewText /* dismissDelayed */);
    }

    public boolean hasSuggestionStripView() {
        return null != mSuggestionStripView;
    }

    /**
     * The voice overlay shows only in the strip. In emoji mode and with the toolbar hidden the strip
     * exists but is GONE, so a dictation there had no visible sign that the microphone is on.
     */
    private boolean isSuggestionStripShown() {
        return mSuggestionStripView != null && mSuggestionStripView.isShown();
    }

    private void setSuggestedWords(final SuggestedWords suggestedWords) {
        final SettingsValues currentSettingsValues = mSettings.getCurrent();
        mInputLogic.setSuggestedWords(suggestedWords);
        // TODO: Modify this when we support suggestions with hard keyboard
        if (!hasSuggestionStripView()) {
            return;
        }
        if (!onEvaluateInputViewShown()) {
            return;
        }

        final boolean isEmptyApplicationSpecifiedCompletions =
                currentSettingsValues.isApplicationSpecifiedCompletionsOn()
                        && suggestedWords.isEmpty();
        final boolean noSuggestionsFromDictionaries = suggestedWords.isEmpty()
                || suggestedWords.isPunctuationSuggestions()
                || isEmptyApplicationSpecifiedCompletions;

        if (currentSettingsValues.isSuggestionsEnabledPerUserSettings()
                || currentSettingsValues.isApplicationSpecifiedCompletionsOn()
                // We should clear the contextual strip if there is no suggestion from dictionaries.
                || noSuggestionsFromDictionaries) {
            mSuggestionStripView.setSuggestions(suggestedWords,
                    mRichImm.getCurrentSubtype().isRtlSubtype());
            // Auto hide the toolbar if dictionary suggestions are available
            if (currentSettingsValues.mAutoHideToolbar && !noSuggestionsFromDictionaries) {
                mSuggestionStripView.setToolbarVisibility(false);
            }
        }
    }

    @Override
    public void setSuggestions(final SuggestedWords suggestedWords) {
        if (suggestedWords.isEmpty()) {
            // avoids showing clipboard suggestion when starting gesture typing
            // should be fine, as there will be another suggestion in a few ms
            // (but not a great style to avoid this visual glitch, maybe revert this commit and replace with sth better)
            if (suggestedWords.mInputStyle != SuggestedWords.INPUT_STYLE_UPDATE_BATCH)
                setNeutralSuggestionStrip();
        } else {
            setSuggestedWords(suggestedWords);
        }
        // Cache the auto-correction in accessibility code so we can speak it if the user
        // touches a key that will insert it.
        AccessibilityUtils.Companion.getInstance().setAutoCorrection(suggestedWords);
    }

    @Override
    public void showSuggestionStrip() {
        if (hasSuggestionStripView()) {
            mSuggestionStripView.setToolbarVisibility(false);
        }
    }

    // Called from {@link SuggestionStripView} through the {@link SuggestionStripView#Listener}
    // interface
    @Override
    public void pickSuggestionManually(final SuggestedWordInfo suggestionInfo) {
        final InputTransaction completeInputTransaction = mInputLogic.onPickSuggestionManually(
                mSettings.getCurrent(), suggestionInfo,
                mKeyboardSwitcher.getKeyboardShiftMode(),
                mKeyboardSwitcher.getCurrentKeyboardScript(),
                mHandler);
        updateStateAfterInputTransaction(completeInputTransaction);
    }

    /**
     *  Checks if a recent clipboard suggestion is available. If available, it is set in suggestion strip.
     *  returns whether a clipboard suggestion has been set.
     */
    public boolean tryShowClipboardSuggestion() {
        final View clipboardView = mClipboardHistoryManager.getClipboardSuggestionView(getCurrentInputEditorInfo(), mSuggestionStripView);
        if (clipboardView != null && hasSuggestionStripView()) {
            mSuggestionStripView.setExternalSuggestionView(clipboardView, false);
            return true;
        }
        return false;
    }

    // This will first try showing a clipboard suggestion. On success, the toolbar will be hidden
    // if the "Auto hide toolbar" is enabled. Otherwise, an empty suggestion strip (if prediction
    // is enabled) or punctuation suggestions (if it's disabled) will be set.
    // Then, the toolbar will be shown automatically if the relevant setting is enabled
    // and there is a selection of text or it's the start of a line.
    @Override
    public void setNeutralSuggestionStrip() {
        final SettingsValues currentSettings = mSettings.getCurrent();
        if (tryShowClipboardSuggestion()) {
            // clipboard suggestion has been set
            if (hasSuggestionStripView() && currentSettings.mAutoHideToolbar)
                mSuggestionStripView.setToolbarVisibility(false);
            return;
        }
        final SuggestedWords neutralSuggestions = currentSettings.mSuggestPunctuation
                ? currentSettings.mSpacingAndPunctuations.mSuggestPuncList
                : SuggestedWords.getEmptyInstance();
        setSuggestedWords(neutralSuggestions);
        if (hasSuggestionStripView() && currentSettings.mAutoShowToolbar) {
            final int codePointBeforeCursor = mInputLogic.mConnection.getCodePointBeforeCursor();
            if (mInputLogic.mConnection.hasSelection()
                    || codePointBeforeCursor == Constants.NOT_A_CODE
                    || codePointBeforeCursor == Constants.CODE_ENTER) {
                mSuggestionStripView.setToolbarVisibility(true);
            }
        }
    }

    @Override
    public void removeSuggestion(final String word) {
        mDictionaryFacilitator.removeWord(word);
    }

    @Override
    public void addToDictionary(final String word) {
        if (word == null || word.isEmpty()) return;
        mDictionaryFacilitator.addToUserDictionary(this, word);
    }

    @Override
    public void removeExternalSuggestions() {
        setNeutralSuggestionStrip();
        mHandler.postResumeSuggestions(false);
    }

    private void loadKeyboard() {
        // Since we are switching languages, the most urgent thing is to let the keyboard graphics
        // update. LoadKeyboard does that, but we need to wait for buffer flip for it to be on
        // the screen. Anything we do right now will delay this, so wait until the next frame
        // before we do the rest, like reopening dictionaries and updating suggestions. So we
        // post a message.
        mHandler.postReopenDictionaries();
        loadSettings();
        if (mKeyboardSwitcher.getMainKeyboardView() != null) {
            // Reload keyboard because the current language has been changed.
            mKeyboardSwitcher.reloadMainKeyboard();
        }
    }

    /**
     * After an input transaction has been executed, some state must be updated. This includes
     * the shift state of the keyboard and suggestions. This method looks at the finished
     * inputTransaction to find out what is necessary and updates the state accordingly.
     * @param inputTransaction The transaction that has been executed.
     */
    private void updateStateAfterInputTransaction(final InputTransaction inputTransaction) {
        switch (inputTransaction.getRequiredShiftUpdate()) {
            case InputTransaction.SHIFT_UPDATE_LATER -> mHandler.postUpdateShiftState();
            case InputTransaction.SHIFT_UPDATE_NOW -> mKeyboardSwitcher
                    .requestUpdatingShiftState(getCurrentAutoCapsState(), getCurrentRecapitalizeState());
            default -> {
            } // SHIFT_NO_UPDATE
        }
        if (inputTransaction.requiresUpdateSuggestions()) {
            final int inputStyle;
            if (inputTransaction.getEvent().isSuggestionStripPress()) {
                // Suggestion strip press: no input.
                inputStyle = SuggestedWords.INPUT_STYLE_NONE;
            } else if (inputTransaction.getEvent().isGesture()) {
                inputStyle = SuggestedWords.INPUT_STYLE_TAIL_BATCH;
            } else {
                inputStyle = SuggestedWords.INPUT_STYLE_TYPING;
            }
            mHandler.postUpdateSuggestionStrip(inputStyle);
        }
        if (inputTransaction.didAffectContents()) {
            mSubtypeState.setCurrentSubtypeHasBeenUsed();
        }
    }

    public void hapticAndAudioFeedback(final int code, final int repeatCount,
                                       final HapticEvent hapticEvent) {
        final MainKeyboardView keyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (keyboardView != null && keyboardView.isInDraggingFinger()) {
            // No need to feedback while finger is dragging.
            return;
        }
        if (repeatCount > 0) {
            // No need to feedback when repeat delete/cursor keys will have no effect.
            switch (code) {
            case KeyCode.DELETE, KeyCode.ARROW_LEFT, KeyCode.ARROW_UP, KeyCode.WORD_LEFT, KeyCode.PAGE_UP:
                if (!mInputLogic.mConnection.canDeleteCharacters())
                    return;
                break;
            case KeyCode.ARROW_RIGHT, KeyCode.ARROW_DOWN, KeyCode.WORD_RIGHT, KeyCode.PAGE_DOWN:
                if (!mInputLogic.mConnection.hasTextAfterCursor())
                    return;
                break;
            }
            // TODO: Use event time that the last feedback has been generated instead of relying on
            // a repeat count to thin out feedback.
            if (repeatCount % PERIOD_FOR_AUDIO_AND_HAPTIC_FEEDBACK_IN_KEY_REPEAT == 0) {
                return;
            }
        }
        final AudioAndHapticFeedbackManager feedbackManager =
                AudioAndHapticFeedbackManager.getInstance();

        feedbackManager.performHapticFeedback(keyboardView, hapticEvent);
        feedbackManager.performAudioFeedback(code, hapticEvent);
    }

    // Hooks for hardware keyboard
    @Override
    public boolean onKeyDown(final int keyCode, final KeyEvent keyEvent) {
        if (mKeyboardActionListener.onKeyDown(keyCode, keyEvent))
            return true;
        return super.onKeyDown(keyCode, keyEvent);
    }

    @Override
    public boolean onKeyUp(final int keyCode, final KeyEvent keyEvent) {
        if (mKeyboardActionListener.onKeyUp(keyCode, keyEvent))
            return true;
        return super.onKeyUp(keyCode, keyEvent);
    }

    // onKeyDown and onKeyUp are the main events we are interested in. There are two more events
    // related to handling of hardware key events that we may want to implement in the future:
    // boolean onKeyLongPress(final int keyCode, final KeyEvent event);
    // boolean onKeyMultiple(final int keyCode, final int count, final KeyEvent event);

    // receive ringer mode change.
    private final BroadcastReceiver mRingerModeChangeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(final Context context, final Intent intent) {
            final String action = intent.getAction();
            if (AudioManager.RINGER_MODE_CHANGED_ACTION.equals(action)) {
                boolean dnd;
                try {
                    dnd = android.provider.Settings.Global.getInt(context.getContentResolver(), "zen_mode") != 0;
                } catch (android.provider.Settings.SettingNotFoundException e) {
                    dnd = false;
                    Log.w(TAG, "zen_mode setting not found, assuming disabled");
                }
                Log.i(TAG, "ringer mode changed, zen_mode on: "+dnd);
                AudioAndHapticFeedbackManager.getInstance().onRingerModeChanged(dnd);
            }
        }
    };

    public ClipboardHistoryManager getClipboardHistoryManager() {
        return mClipboardHistoryManager;
    }

    void launchSettings() {
        mInputLogic.commitTyped(mSettings.getCurrent(), LastComposedWord.NOT_A_SEPARATOR);
        requestHideSelf(0);
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (mainKeyboardView != null) {
            mainKeyboardView.closing();
        }
        final Intent intent = new Intent();
        intent.setClass(LatinIME.this, SettingsActivity2.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(intent);
    }

    public void launchEmojiSearch() {
        Log.d("emoji-search", "before activity launch");
        startActivity(new Intent().setClass(this, EmojiSearchActivity.class)
                          .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && EmojiSearchActivity.EMOJI_SEARCH_DONE_ACTION.equals(intent.getAction()) && ! isEmojiSearch()) {
            if (intent.getBooleanExtra(EmojiSearchActivity.IME_CLOSED_KEY, false)) {
                requestHideSelf(0);
            } else {
                mHandler.postDelayed(() -> KeyboardSwitcher.getInstance().setEmojiKeyboard(), 100);
                if (intent.hasExtra(EmojiSearchActivity.EMOJI_KEY)) {
                     onTextInput(intent.getStringExtra(EmojiSearchActivity.EMOJI_KEY));
                }
            }

            stopSelf(startId); // Allow the service to be destroyed when unbound
            return START_NOT_STICKY;
        }

        return super.onStartCommand(intent, flags, startId);
    }

    public boolean isEmojiSearch() {
        return getEmojiSearchActivityHeight() > 0;
    }

    private int getEmojiSearchActivityHeight() {
        return EmojiSearchActivity.Companion.decodePrivateImeOptions(getCurrentInputEditorInfo()).height();
    }

    public void dumpDictionaryForDebug(final String dictName) {
        if (!mDictionaryFacilitator.isActive()) {
            resetDictionaryFacilitatorIfNecessary();
        }
        mDictionaryFacilitator.dumpDictionaryForDebug(dictName);
    }

    public void debugDumpStateAndCrashWithException(final String context) {
        final SettingsValues settingsValues = mSettings.getCurrent();
        String s = settingsValues.toString() + "\nAttributes : " + settingsValues.mInputAttributes +
                "\nContext : " + context;
        throw new RuntimeException(s);
    }

    @Override
    protected void dump(final FileDescriptor fd, final PrintWriter fout, final String[] args) {
        super.dump(fd, fout, args);

        final Printer p = new PrintWriterPrinter(fout);
        p.println("LatinIME state :");
        p.println("  VersionCode = " + BuildConfig.VERSION_CODE);
        p.println("  VersionName = " + BuildConfig.VERSION_NAME);
        final Keyboard keyboard = mKeyboardSwitcher.getKeyboard();
        final int keyboardMode = keyboard != null ? keyboard.mId.mMode : -1;
        p.println("  Keyboard mode = " + keyboardMode);
        final SettingsValues settingsValues = mSettings.getCurrent();
        p.println(settingsValues.dump());
        p.println(mDictionaryFacilitator.dump(this));
    }

    // slightly modified from Simple Keyboard: https://github.com/rkkr/simple-keyboard/blob/master/app/src/main/java/rkr/simplekeyboard/inputmethod/latin/LatinIME.java
    @SuppressWarnings("deprecation")
    private void setNavigationBarColor() {
        final SettingsValues settingsValues = mSettings.getCurrent();
        if (!settingsValues.mCustomNavBarColor)
            return;
        final int color = settingsValues.mColors.get(ColorType.NAVIGATION_BAR);
        final Window window = getWindow().getWindow();
        if (window == null)
            return;
        mOriginalNavBarColor = window.getNavigationBarColor();
        window.setNavigationBarColor(color);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return;
        final View view = window.getDecorView();
        mOriginalNavBarFlags = view.getSystemUiVisibility();
        if (ColorUtilKt.isBrightColor(color)) {
            view.setSystemUiVisibility(mOriginalNavBarFlags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } else {
            view.setSystemUiVisibility(mOriginalNavBarFlags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    @SuppressWarnings("deprecation")
    private void clearNavigationBarColor() {
        final SettingsValues settingsValues = mSettings.getCurrent();
        if (!settingsValues.mCustomNavBarColor)
            return;
        final Window window = getWindow().getWindow();
        if (window == null) {
            return;
        }
        window.setNavigationBarColor(mOriginalNavBarColor);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return;
        final View view = window.getDecorView();
        view.setSystemUiVisibility(mOriginalNavBarFlags);
    }

    // On HUAWEI devices with Android 12: a white bar may appear in landscape mode (issue #231)
    // We therefore need to make the color of the status bar transparent
    private void workaroundForHuaweiStatusBarIssue() {
        final Window window = getWindow().getWindow();
        if (window == null) {
            return;
        }
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.S && Build.MANUFACTURER.equals("HUAWEI")) {
            window.setStatusBarColor(Color.TRANSPARENT);
        }
    }

    @SuppressLint("SwitchIntDef")
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        switch (level) {
            case TRIM_MEMORY_RUNNING_LOW, TRIM_MEMORY_RUNNING_CRITICAL, TRIM_MEMORY_COMPLETE -> {
                KeyboardLayoutSet.onSystemLocaleChanged(); // clears caches, nothing else
                mKeyboardSwitcher.trimMemory();
            }
            // deallocateMemory always called on hiding, and should not be called when showing
        }
        // Free the on-device models under real memory pressure (the text-fix LLM is ~1 GB of
        // native memory, the speech recognizer ~660 MB) so the IME process is not killed for
        // holding them; both reload lazily on the next request.
        LocalLiteRtEngine.onTrimMemory(level);
        LocalSherpaEngine.onTrimMemory(level);
    }

    public boolean isVoiceRecording() {
        return mVoiceInputManager != null
            && mVoiceInputManager.getState() == VoiceInputManager.State.RECORDING;
    }

    /**
     * True when the focused field is a password / no-learning / incognito field. Text fix and voice
     * input both refuse there, through the same predicate, so the two cannot drift apart.
     * Returns true when the settings snapshot is missing: unknown means refuse.
     */
    public boolean isSensitiveField() {
        final SettingsValues settingsValues = mSettings.getCurrent();
        return settingsValues == null || settingsValues.mSensitiveField;
    }

    /**
     * Identifies the editor the user is typing in, for
     * {@link VoiceInputManager#transcriptionMayCommit}.
     * The package name plus the view id plus the input type is what the framework gives us; the view
     * id is View.NO_ID for web fields, so two web fields in one page in one app read as the same
     * editor. That is a deliberate fail-open. The cases this is here to stop are a dictation landing
     * in a different app or in a password box, and each of those changes at least one of the three
     * parts; two ordinary fields that share all three are not distinguished.
     */
    @Nullable
    public String getEditorSessionId() {
        return editorSessionId(getCurrentInputEditorInfo());
    }

    @Nullable
    private static String editorSessionId(@Nullable final EditorInfo ei) {
        return ei == null ? null : ei.packageName + "/" + ei.fieldId + "/" + ei.inputType;
    }

    private boolean isVoiceInputActive() {
        return mVoiceInputManager != null
                && mVoiceInputManager.getState() != VoiceInputManager.State.IDLE;
    }

    /** Draws the overlay for the recording or the transcription that is in progress, if any. */
    private void showVoiceOverlay() {
        if (mSuggestionStripView == null || !isVoiceInputActive()) return;
        mSuggestionStripView.setVoiceTelemetryProvider(() ->
                new kotlin.Pair<>(mVoiceInputManager.getCurrentAmplitude(),
                        mVoiceInputManager.getCurrentDurationMs()));
        mSuggestionStripView.setVoiceMaxDurationProvider(() -> mVoiceInputManager.getMaxDurationMs());
        mSuggestionStripView.showRecordingOverlay();
        switch (mVoiceInputManager.getState()) {
            case PREPARING -> mSuggestionStripView.showPreparingOverlay();
            case TRANSCRIBING -> mSuggestionStripView.showTranscribingOverlay();
            default -> { }
        }
    }

    /**
     * Input starts in the field of {@code editorInfo}: stops a dictation that belongs to another
     * field. {@code restarting} cannot tell: after a rotation the framework starts the same field
     * again with {@code restarting == false} and without a finish call.
     */
    private void cancelVoiceInputOfAnotherEditor(@Nullable final EditorInfo editorInfo) {
        if (mVoiceInputManager != null
                && mVoiceInputManager.startedInAnotherEditor(editorSessionId(editorInfo))) {
            cancelVoiceRecordingIfCapturing();
        }
    }

    private void cancelVoiceRecordingIfCapturing() {
        // Abort an in-flight cloud upload: when the user dismisses the keyboard mid-transcription
        // (Back key, app switch, finishInputView), they expect the network request to stop, not to
        // insert text into a stale field a few seconds later. An on-device transcription is spared
        // by cancelForLifecycle — it's fast and offline, so a transient window-hide must not silently
        // drop the user's utterance. Explicit cancel (the X button) and onDestroy still abort it.
        if (isVoiceInputActive()) {
            mVoiceInputManager.cancelForLifecycle();
        }
    }

    public void stopVoiceRecording() {
        if (mVoiceInputManager != null) {
            mVoiceInputManager.stopRecording();
        }
    }
}
