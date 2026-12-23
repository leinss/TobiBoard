// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.text.InputFilter
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.*
import android.widget.EditText
import androidx.core.content.edit
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.event.Event
import helium314.keyboard.keyboard.KeyboardActionListener
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.MainKeyboardView
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.ShadowFacilitator2.Companion.dictionaryWords
import helium314.keyboard.latin.ShadowFacilitator2.Companion.lastAddedWord
import helium314.keyboard.latin.ShadowFacilitator2.Companion.learnedWords
import helium314.keyboard.latin.ShadowFacilitator2.Companion.unlearnedWords
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo
import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.common.LocaleUtils.constructLocale
import helium314.keyboard.latin.common.StringUtils
import helium314.keyboard.latin.common.looksLikeAddress
import helium314.keyboard.latin.inputlogic.InputLogic
import helium314.keyboard.latin.inputlogic.SpaceState
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.suggestions.SuggestionStripView
import helium314.keyboard.latin.utils.ScriptUtils
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.getTimestampFormatter
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.voice.VoiceInputManager
import kotlinx.coroutines.Dispatchers
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import java.util.*
import kotlin.math.min
import kotlin.random.Random
import kotlin.streams.asSequence
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [
    ShadowLocaleManagerCompat::class,
    ShadowInputMethodManager2::class,
    ShadowInputMethodService::class,
    ShadowKeyboardSwitcher::class,
    ShadowHandler::class,
    ShadowFacilitator2::class,
])
class InputLogicTest {
    init {
        // Run the clipboard background cache-load synchronously so its main-thread continuation
        // doesn't race this test's manual message pump (handleMessages) and leave stray messages.
        // This has to happen before the service below is created.
        ClipboardHistoryManager.loadDispatcher = Dispatchers.Unconfined
        ClipboardHistoryManager.applyDispatcher = Dispatchers.Unconfined
    }
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    private val settingsValues get() = Settings.getValues()
    private val inputLogic get() = latinIME.mInputLogic
    private val connection: RichInputConnection get() = inputLogic.mConnection
    private val composerReader = InputLogic::class.java.getDeclaredField("mWordComposer").apply { isAccessible = true }
    private val composer get() = composerReader.get(inputLogic) as WordComposer
    private val spaceStateReader = InputLogic::class.java.getDeclaredField("mSpaceState").apply { isAccessible = true }
    private val spaceState get() = spaceStateReader.get(inputLogic) as Int
    private val beforeComposingReader = RichInputConnection::class.java.getDeclaredField("mCommittedTextBeforeComposingText").apply { isAccessible = true }
    private val connectionTextBeforeComposingText get() = (beforeComposingReader.get(connection) as CharSequence).toString()
    private val composingReader = RichInputConnection::class.java.getDeclaredField("mComposingText").apply { isAccessible = true }
    private val connectionComposingText get() = (composingReader.get(connection) as CharSequence).toString()
    // early-keystroke buffer (the "first few keystrokes don't respond" fix) — private LatinIME state
    private val readyField = LatinIME::class.java.getDeclaredField("mInputConnectionReady").apply { isAccessible = true }
    private var inputConnectionReady: Boolean
        get() = readyField.getBoolean(latinIME)
        set(value) = readyField.setBoolean(latinIME, value)
    private val pendingBufferField = LatinIME::class.java.getDeclaredField("mPendingEarlyEvents").apply { isAccessible = true }
    private val pendingBufferSize: Int get() {
        val buffer = pendingBufferField.get(latinIME)
        return buffer.javaClass.getMethod("getSize").invoke(buffer) as Int
    }
    private val onInputConnectionReadyMethod = LatinIME::class.java.getDeclaredMethod("onInputConnectionReady").apply { isAccessible = true }

    init {
        ShadowLog.setupLogging()
        ShadowLog.stream = System.out
    }

    @Test fun inputCode() {
        input('c')
        assertEquals("c", textBeforeCursor)
        assertEquals("c", getText())
        assertEquals("", textAfterCursor)
        assertEquals("c", composingText)
        latinIME.mHandler.onFinishInput()
        assertEquals("", composingText)
    }

    // --- early-keystroke buffering (the "first few keystrokes don't respond" fix) ---

    @Test fun earlyKeystrokesBufferWhileNotReadyThenReplayInOrder() {
        reset()
        // Simulate the resetCaches-failed window. The gate MUST use this flag, not isConnected():
        // in that window mIC is non-null-but-inert, so isConnected() would wrongly read true and the
        // keystrokes would commit into a broken connection and be lost (the original bug).
        inputConnectionReady = false
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('a'.code))
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('b'.code))
        handleMessages()
        assertEquals("", getText()) // nothing committed while not ready
        assertEquals(2, pendingBufferSize)

        // Connection becomes ready -> buffered keystrokes replay in press order.
        onInputConnectionReadyMethod.invoke(latinIME)
        handleMessages()
        assertEquals("ab", getText())
        assertEquals(0, pendingBufferSize)
    }

    @Test fun normalTypingIsNotBufferedWhenConnectionReady() {
        reset()
        assertEquals(true, inputConnectionReady) // onStartInputView success marks the connection ready
        input('x') // input() asserts the commit actually happened
        assertEquals("x", getText())
        assertEquals(0, pendingBufferSize)
    }

    @Test fun bufferedKeystrokesAreDiscardedWhenADifferentFieldStarts() {
        reset()
        inputConnectionReady = false
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('a'.code))
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('b'.code))
        handleMessages()
        assertEquals(2, pendingBufferSize)

        // A different field starts (restarting=false): the buffer must be dropped, never replayed
        // into the new field — the cross-field-leak guard.
        setText("")
        handleMessages()
        assertEquals("", getText())
        assertEquals(0, pendingBufferSize)
    }

    // --- a dictation belongs to the field it was started in ---

    @Test fun aRestartOnAnotherFieldTypeStopsTheRecording() {
        val voice = startDictation()

        restartInput()
        assertEquals(VoiceInputManager.State.RECORDING, voice.getState()) // the same field again

        // One view that hosts more than one field restarts the input without finishing it first.
        currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        restartInput()
        assertEquals(VoiceInputManager.State.IDLE, voice.getState())
    }

    @Test fun aRotationInTheSameFieldKeepsTheDictation() {
        listOf(VoiceInputManager.State.RECORDING, VoiceInputManager.State.TRANSCRIBING).forEach { state ->
            val voice = startDictation(state)
            rotate()
            assertEquals(state, voice.getState())
            voice.cancelRecording()
        }
    }

    @Test fun aStartInAnotherFieldStopsTheDictationWithoutAFinishCall() {
        val otherFields = listOf(
            EditorInfo().apply { inputType = InputType.TYPE_CLASS_NUMBER },
            EditorInfo().apply { inputType = currentInputType; fieldId = 7 },
            EditorInfo().apply { inputType = currentInputType; packageName = "org.mozilla.firefox" },
        )
        for (state in listOf(VoiceInputManager.State.RECORDING, VoiceInputManager.State.TRANSCRIBING)) {
            for (other in otherFields) {
                val voice = startDictation(state)
                latinIME.mHandler.onStartInput(other, false)
                latinIME.mHandler.onStartInputView(other, false)
                handleMessages()
                assertEquals(VoiceInputManager.State.IDLE, voice.getState(), "$state ${other.inputType} ${other.fieldId} ${other.packageName}")
            }
        }
    }

    @Test fun anotherFieldRightAfterARotationStopsTheDictation() {
        val voice = startDictation()
        rotate()
        // For a short time after a rotation the handler drops the calls for an equivalent field.
        // ShadowHandler keeps the message out of the queue that hasMessages() reads.
        latinIME.mHandler.sendMessageAtTime(Message.obtain(latinIME.mHandler, 1 /* MSG_PENDING_IMS_CALLBACK */), Long.MAX_VALUE)

        fun startAgain(ei: EditorInfo) {
            latinIME.mHandler.onFinishInputView(true)
            latinIME.mHandler.onStartInput(ei, false)
            latinIME.mHandler.onStartInputView(ei, false)
        }
        startAgain(EditorInfo().apply { inputType = currentInputType })
        assertEquals(VoiceInputManager.State.RECORDING, voice.getState())
        startAgain(EditorInfo().apply { inputType = currentInputType; fieldId = 7 })
        assertEquals(VoiceInputManager.State.IDLE, voice.getState())
        latinIME.mHandler.removeAllMessages()
        handleMessages()
    }

    @Test fun afterARotationTheVoiceOverlayIsTheLastThingDrawn() {
        // The cursor touches a word, so the start of input also asks for the suggestions of that word.
        setText("hello")
        startDictation()
        val drawn = mutableListOf<String>()
        val strip = Mockito.mock(SuggestionStripView::class.java) { call ->
            if (call.method.name == "setSuggestions" || call.method.name == "showRecordingOverlay") drawn += call.method.name
            Mockito.RETURNS_DEFAULTS.answer(call)
        }
        LatinIME::class.java.getDeclaredField("mSuggestionStripView").apply { isAccessible = true }.set(latinIME, strip)

        rotate()

        assertTrue("setSuggestions" in drawn, "$drawn")
        assertEquals("showRecordingOverlay", drawn.last())
    }

    @Test fun exhaustedResetRetriesUngateInputInsteadOfHidingTheKeyboard() {
        reset()
        inputConnectionReady = false
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('a'.code))
        handleMessages()
        assertEquals(1, pendingBufferSize)

        // The last retry (remainingTries == 0) still finds the connection inert. We must NOT
        // requestHideSelf here: a composer that keeps focus while the IME hides never asks for the
        // keyboard back, so it was gone for good. Fail open instead.
        failingTextReads = 1
        latinIME.mHandler.postResetCaches(false, 0)
        handleMessages()

        assertEquals(true, inputConnectionReady)
        assertEquals(0, pendingBufferSize)
        assertEquals("a", getText()) // the buffered keystroke landed rather than being dropped
    }

    @Test fun finishingTheInputViewClearsAStaleNotReadyGate() {
        reset()
        inputConnectionReady = false
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('a'.code))
        handleMessages()
        assertEquals(1, pendingBufferSize)

        // A not-ready flag left set past the end of the session would silently swallow every
        // keystroke of the next one, because only a full onStartInputViewInternal clears it and that
        // does not always run.
        latinIME.onFinishInputViewInternal(true)
        assertEquals(true, inputConnectionReady)
        assertEquals(0, pendingBufferSize)

        setText("")
        input('b')
        assertEquals("b", getText())
    }

    @Test fun delete() {
        setText("hello there ")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hello there", text)
        assertEquals("there", composingText)
    }

    @Test fun deleteMultiCodepointText() {
        setText("hello there \uD83E\uDF00")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hello there ", text)
    }

    @Test fun deleteCombinedText() {
        setText("hello there э́")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hello there ", text)

        setText("hello there H̵̛͕̞̦̰̜͍̰̥̟͆̏͂̌͑́ͅ")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hello there ", text)
    }

    @Test fun deleteInsideWord() {
        setText("hello you there")
        setCursorPosition(8) // after o in you
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hello yu there", text)
        assertEquals("yu", composingText)
    }

    @Test fun insertLetterIntoWord() {
        setText("hello")
        setCursorPosition(3) // after first l
        input('i')
        assertEquals("helilo", getWordAtCursor())
        assertEquals("helilo", getText())
        assertEquals(4, getCursorPosition())
        assertEquals(4, cursor)
        assertEquals("", composingText)
    }

    @Test fun insertLetterIntoWordWithWeirdEditor() {
        currentInputType = 180225 // should not change much, but just to be sure
        setText("hello")
        setCursorPosition(3, weirdTextField = true) // after first l
        input('i')
        assertEquals("helilo", getWordAtCursor())
        assertEquals("helilo", getText())
        assertEquals(4, getCursorPosition())
        assertEquals(4, cursor)
    }

    @Test fun insertLetterIntoOneOfSeveralWords() {
        setText("hello my friend")
        setCursorPosition(7) // between m and y
        input('a')
        assertEquals("may", getWordAtCursor())
        assertEquals("hello may friend", getText())
        assertEquals(8, getCursorPosition())
        assertEquals(8, cursor)
    }

    @Test fun combineHangul() {
        val ko = SubtypeSettings.getResourceSubtypesForLocale("ko".constructLocale()).first()
        latinIME.switchToSubtype(ko)
        chainInput("ㅂㄱㅑ")
        assertEquals("ㅂ갸", text)
    }

    @Test fun emojiHangul() {
        val ko = SubtypeSettings.getResourceSubtypesForLocale("ko".constructLocale()).first()
        latinIME.switchToSubtype(ko)
        input(0x1F970)
        assertEquals("\uD83E\uDD70", text)
    }

    // todo: make it work, but it might not be that simple because adding is done in combiner
    //  https://github.com/HeliBorg/HeliBoard/issues/214
    @org.junit.Ignore("Known Hangul mid-word insertion bug, see issue #214.")
    @Test fun insertLetterIntoWordHangulFails() {
        reset()
        latinIME.switchToSubtype(SubtypeSettings.getResourceSubtypesForLocale("ko".constructLocale()).first())
        chainInput("ㅛㅎㄹㅎㅕㅛ")
        setCursorPosition(3)
        input('ㄲ') // fails, as expected from the hangul issue when processing the event in onCodeInput
        assertEquals("ㅛㅎㄹㄲ혀ㅛ", getWordAtCursor())
        assertEquals("ㅛㅎㄹㄲ혀ㅛ", getText())
        assertEquals("ㅛㅎㄹㄲ혀ㅛ", textBeforeCursor + textAfterCursor)
        assertEquals(4, getCursorPosition())
        assertEquals(4, cursor)
    }

    // see issue 1447
    @Test fun separatorAfterHangul() {
        latinIME.switchToSubtype(SubtypeSettings.getResourceSubtypesForLocale("ko".constructLocale()).first())
        chainInput("ㅛ.")
        assertEquals("ㅛ.", text)
    }

    @Test fun deleteHangulInDebugMode() { // issue 1551, later only happened on phone
        latinIME.switchToSubtype(SubtypeSettings.getResourceSubtypesForLocale("ko".constructLocale()).first())
        setText("ㅛㅛ ")
        functionalKeyPress(KeyCode.DELETE)
        functionalKeyPress(KeyCode.DELETE)
        functionalKeyPress(KeyCode.DELETE)
    }

    @Test fun separatorUnselectsWord() {
        setText("hello")
        assertEquals("hello", composingText)
        input('.')
        assertEquals("", composingText)
    }

    @Test fun autospace() {
        setText("hello")
        input('.')
        input('a')
        assertEquals("hello.a", textBeforeCursor)
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        setText("hello")
        input('.')
        input('a')
        assertEquals("hello. a", textBeforeCursor)
    }

    @Test fun autospaceButWithTextAfter() {
        setText("hello there")
        setCursorPosition(5) // after hello
        input('.')
        input('a')
        assertEquals("hello.a", textBeforeCursor)
        assertEquals("hello.a there", text)
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        setText("hello there")
        setCursorPosition(5) // after hello
        input('.')
        input('a')
        assertEquals("hello. a", textBeforeCursor)
        assertEquals("hello. a there", text)
    }

    @Test fun noAutospaceInUrlField() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        chainInput("example.net")
        assertEquals("example. net", text)
        lastAddedWord = ""
        setText("")
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        chainInput("example.net")
        assertEquals("", lastAddedWord)
        assertEquals("example.net", text)
        assertEquals("example.net", composingText)
    }

    @Test fun noAutospaceInUrlFieldWhenPickingSuggestion() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        chainInput("exam")
        pickSuggestion("example")
        assertEquals("example", text)
        input('.')
        assertEquals("example.", text)
    }

    @Test fun noAutospaceForDetectedUrl() { // "light" version, should work without url detection
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        chainInput("http://example.net")
        assertEquals("http://example.net", text)
        assertEquals("http://example.net", composingText)
        setText("")
        chainInput("www.example.net")
        assertEquals("www.example.net", text)
        assertEquals("www.example.net", composingText)
    }

    @Test fun noAutospaceForDetectedEmail() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        chainInput("mail@example.com")
        assertEquals("mail@example.com", text)
        assertEquals("", lastAddedWord)
        assertEquals("mail@example.com", composingText)
        setText("")
        lastAddedWord = ""
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("mail@example.com")
        assertEquals("", lastAddedWord)
        assertEquals("mail@example.com", composingText)
    }

    // --- an e-mail address is one word from "mail@" on, with URL detection off ---

    @Test fun anAddressIsOneWordFromTheAtSignOn() {
        chainInput("mail@")
        assertEquals("mail@", composingText)
        chainInput("example.")
        assertEquals("mail@example.", composingText)
        chainInput("co.uk")
        assertEquals("mail@example.co.uk", composingText)
        assertEquals("", lastAddedWord)
        input(' ')
        assertEquals("mail@example.co.uk ", text)
        assertEquals("mail@example.co.uk", lastAddedWord)
    }

    @Test fun wordsWithAPeriodAndNoAtSignAreSplitAsBefore() {
        chainInput("hallo.wie gehts")
        assertEquals("gehts", composingText)
        assertEquals("wie", lastAddedWord)
        setText("")
        chainInput("bla.comma")
        assertEquals("comma", composingText)
        assertEquals("bla", lastAddedWord)
    }

    @Test fun aMentionStaysAWordAfterTheAtSign() {
        chainInput("hi @tobias")
        assertEquals("tobias", composingText)
        input('.')
        assertEquals("", composingText)
        assertEquals("tobias", lastAddedWord)
    }

    @Test fun theWordsBeforeTheAtSignBelongToTheAddress() {
        chainInput("an max.muster")
        assertEquals("muster", composingText)
        input('@')
        assertEquals("max.muster@", composingText)
        assertEquals(listOf("max"), unlearnedWords)
        lastAddedWord = ""
        chainInput("example.com")
        assertEquals("an max.muster@example.com", text)
        assertEquals("max.muster@example.com", composingText)
        assertEquals("", lastAddedWord)

        for (address in listOf("max_muster@example.com", "max+tag@example.com", "a.b-c.d@example.com", "123@example.com", "2max.m@example.com")) {
            setText("")
            chainInput(address)
            assertEquals(address, composingText)
            assertEquals(address, text)
        }
    }

    @Test fun anAddressInAnEmailFieldIsOneWord() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        chainInput("max.muster@example.com")
        assertEquals("max.muster@example.com", composingText)
        assertEquals("", lastAddedWord)
    }

    @Test fun autocorrectionsBeforeTheAtSignAreTakenBack() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        chainInput("an max")
        getAutocorrectedWithSeparatorAfter("Max", "max", '.')
        chainInput("peter")
        getAutocorrectedWithSeparatorAfter("Peter", "peter", '.')
        chainInput("muster")
        assertEquals("an Max.Peter.muster", text)
        input('@'.code, changesTextBefore = true)
        assertEquals("an max.peter.muster@", text)
        assertEquals("max.peter.muster@", composingText)
        assertEquals(listOf("Peter", "Max"), unlearnedWords)

        // The correction is gone for good: a backspace must not revert it a second time.
        repeat("max.peter.muster@".length + 2) { functionalKeyPress(KeyCode.DELETE) }
        assertEquals("a", text)
    }

    @Test fun aWordThatChangedAfterItsAutocorrectionIsTakenAsItIs() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        chainInput("max")
        getAutocorrectedWithSeparatorAfter("Max", "max", '.')
        // the same text at another place, typed by somebody else
        setText("Max.")
        chainInput("muster@")
        assertEquals("Max.muster@", text)
        assertEquals("Max.muster@", composingText)
    }

    @Test fun anAutocorrectionWithoutAnAtSignCanStillBeReverted() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        chainInput("hullo")
        getAutocorrectedWithSeparatorAfter("hello", "hullo", '.')
        assertEquals("hello.", text)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hullo.", text)
    }

    @Test fun aPartOfAnAddressIsNotLearned() {
        for (part in listOf("mail@", "mail@example", "max.muster@example", "mail@example.c", "3@2.50")) {
            setText("")
            lastAddedWord = ""
            chainInput("$part ")
            assertEquals("$part ", text)
            assertEquals("", lastAddedWord.filter { it == '@' }, part)
            assertTrue(lastAddedWord in listOf("", "max"), "$part: $lastAddedWord")
        }
    }

    @Test fun theEndOfASentenceIsNoPartOfTheLearnedAddress() {
        chainInput("mail@example.com. ")
        assertEquals("mail@example.com. ", text)
        assertEquals("mail@example.com", lastAddedWord)
        setText("")
        lastAddedWord = ""
        chainInput("mail@example.com, ")
        assertEquals("mail@example.com", lastAddedWord)
        setText("")
        chainInput("mail@example..") // no domain has two periods in a row
        assertEquals("mail@example..", text)
        assertEquals("", composingText)
    }

    @Test fun comingBackToAnAddressSelectsAllOfIt() {
        chainInput("max.muster@example.com ")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("max.muster@example.com", composingText)

        val before = "an "
        val address = "max.muster@example.com"
        setText("$before$address, hallo.wie")
        for (i in 1..address.length) {
            setCursorPosition(before.length + i)
            assertEquals(address, composingText, "cursor after $i characters")
        }
        setCursorPosition("$before$address, hallo.w".length)
        assertEquals("wie", composingText)

        setText("an 123@example.com")
        setCursorPosition(5)
        assertEquals("123@example.com", composingText)

        val longAddress = "somebody.with-a-very-long-name@department.of.many.words.example.com"
        setText("an $longAddress")
        setCursorPosition("an $longAddress".length - 2)
        assertEquals(longAddress, composingText)
    }

    @Test fun typingGoesOnWithAnAddressThatIsNotComposed() {
        for (start in listOf("mail@", "mail@example.", "max.muster@example.")) {
            setText("an $start")
            assertEquals("", composingText.filter { it == '.' })
            input('c')
            assertEquals("an ${start}c", text)
            assertEquals("${start}c", composingText)
        }
    }

    @Test fun withoutTheAtSignTheWordsAreSplitAgain() {
        chainInput("max.muster@")
        lastAddedWord = ""
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("max.muster", text)
        assertEquals("muster", composingText)
        input(' ')
        assertEquals("max.muster ", text)
        assertEquals("muster", lastAddedWord)

        setText("")
        chainInput("max_@")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("max_", text)
        chainInput("a")
        assertEquals("max_a", text)

        setText("")
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        chainInput("max.muster@")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("max.muster", composingText) // this field takes the whole text as one word anyway
    }

    @Test fun aKeyWithMoreThanOneCharacterGoesOnWithTheAddress() {
        chainInput("mail@example")
        input(".com")
        assertEquals("mail@example.com", text)
        assertEquals("mail@example.com", composingText)
        assertEquals("", lastAddedWord)
        setText("")
        chainInput("max.muster")
        input("@example.com")
        assertEquals("max.muster@example.com", text)
        assertEquals("max.muster@example.com", composingText)
        setText("")
        chainInput("bla")
        input(".com")
        assertEquals("bla.com", composingText)
        setText("")
        chainInput("www2.bla")
        input(".com")
        assertEquals("www2.bla.com", composingText)
        chainInput("ma")
        assertEquals("www2.bla.comma", text)
        assertEquals("comma", composingText)
        setText("")
        chainInput("bla")
        input(".wie")
        assertEquals("wie", composingText)
    }

    @Test fun theTypedAddressIsNotInsertedTwice() {
        chainInput("an max.muster@example.com")
        pickSuggestion("max.muster@example.com")
        assertEquals("an max.muster@example.com", text)
        input('u')
        assertEquals("an max.muster@example.com u", text) // the space after a picked word stays
    }

    // --- a link is one word from "http://", "https://" or "www." on, with URL detection off ---

    @Test fun aLinkIsOneWordFromItsStartOn() {
        for (start in listOf("http://", "https://", "www.", "Www.")) {
            setText("")
            lastAddedWord = ""
            chainInput("an $start")
            assertEquals(start, composingText)
            lastAddedWord = ""
            chainInput("example.com/a_b?c=1&d=2")
            assertEquals("${start}example.com/a_b?c=1&d=2", composingText)
            assertEquals("", lastAddedWord)
            input(' ')
            assertEquals("an ${start}example.com/a_b?c=1&d=2 ", text)
            assertEquals("", lastAddedWord) // the part after the "?" can be a secret
        }
        assertEquals(listOf("http", "https"), unlearnedWords)

        // more characters than a word in the dictionary can have
        val long = "https://www.example.com/a/very/long/path/with-many-characters/and/still/more"
        setText("")
        chainInput(long)
        assertEquals(long, text)
        assertEquals(long, composingText)
    }

    // --- "example.com" is one word because of its ending ---

    @Test fun aDomainIsOneWordAsSoonAsItsEndingIsComplete() {
        for (domain in listOf("leinss.xyz", "Leinss.xyz", "consulting.leinss.xyz", "bbc.co.uk", "münchen-2.de", "a1.b2.org")) {
            setText("")
            chainInput("auf $domain")
            assertEquals("auf $domain", text)
            assertEquals(domain, composingText)
            lastAddedWord = ""
            input(' ')
            assertEquals("auf $domain ", text)
            assertEquals(domain, lastAddedWord)
        }
        // what was typed before the ending is no word of its own
        assertEquals(listOf("leinss", "Leinss", "leinss", "consulting", "bbc.co", "münchen-2", "b2", "a1"), unlearnedWords.filter { it != "bbc" })

        setText("")
        chainInput("leinss.xyz/blog/a_b?c=1&d=2")
        assertEquals("leinss.xyz/blog/a_b?c=1&d=2", composingText)
        lastAddedWord = ""
        input(' ')
        assertEquals("", lastAddedWord)
        setText("")
        chainInput("leinss.xyz/blog/a_b ")
        assertEquals("leinss.xyz", lastAddedWord)
        for (end in listOf(". ", "? ", ", ", ") ", "! ", ": ")) {
            setText("")
            lastAddedWord = ""
            chainInput("(leinss.xyz$end")
            assertEquals("(leinss.xyz$end", text)
            assertEquals("leinss.xyz", lastAddedWord)
        }
    }

    @Test fun anAutocorrectionBeforeTheEndingIsTakenBack() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        chainInput("auf consultin")
        getAutocorrectedWithSeparatorAfter("consulting", "consultin", '.')
        chainInput("leinss")
        getAutocorrectedWithSeparatorAfter("leins", "leinss", '.')
        chainInput("xy")
        assertEquals("auf consulting.leins.xy", text)
        assertEquals("xy", composingText)
        input('z'.code, changesTextBefore = true)
        assertEquals("auf consultin.leinss.xyz", text)
        assertEquals("consultin.leinss.xyz", composingText)
        assertEquals(listOf("leins", "consulting"), unlearnedWords)
        input(' ')
        assertEquals("auf consultin.leinss.xyz ", text)
        assertEquals("consultin.leinss.xyz", lastAddedWord)
    }

    @Test fun anAutocorrectionComesBackIfTheEndingGoesOnAsAWord() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        chainInput("na gzt")
        getAutocorrectedWithSeparatorAfter("gut", "gzt", '.')
        input('d')
        input('e'.code, changesTextBefore = true)
        assertEquals("na gzt.de", text)
        assertEquals("gzt.de", composingText)
        lastAddedWord = ""
        input('n'.code, changesTextBefore = true)
        assertEquals("na gut.den", text)
        assertEquals("den", composingText)
        assertEquals("gut", lastAddedWord)
        assertFalse(composer.isResumed) // a resumed word is never corrected
        input('m')
        getAutocorrectedWithSpaceAfter("denn", "denm")
        assertEquals("na gut.denn ", text)
        assertEquals("denn", lastAddedWord)

        // a second ending takes the correction back again
        setText("")
        chainInput("gzt")
        getAutocorrectedWithSeparatorAfter("gut", "gzt", '.')
        input('d')
        input('e'.code, changesTextBefore = true)
        input('n'.code, changesTextBefore = true)
        chainInput(".xy")
        assertEquals("gut.den.xy", text)
        input('z'.code, changesTextBefore = true)
        assertEquals("gzt.den.xyz", text)

        setText("")
        chainInput("bbc.co.uk")
        assertEquals("bbc.co.uk", composingText)
        input('r')
        assertEquals("bbc.co.ukr", text)
        assertEquals("ukr", composingText)
        setText("")
        chainInput("max.com@example.com") // still an address
        assertEquals("max.com@example.com", composingText)
    }

    @Test fun anAutocorrectionDoesNotComeBackInADomainThatIsDone() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        fun typeCorrectedDomain() {
            chainInput("gzt")
            getAutocorrectedWithSeparatorAfter("gut", "gzt", '.')
            input('d')
            input('e'.code, changesTextBefore = true)
            assertEquals("gzt.de", composingText)
        }
        typeCorrectedDomain()
        input(' ')
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("gzt.de", composingText)
        input('n')
        assertEquals("gzt.den", text)

        setText("foo.de ")
        typeCorrectedDomain()
        setCursorPosition(6)
        assertEquals("foo.de", composingText)
        input('n')
        assertEquals("foo.den gzt.de", text)
        assertEquals("den", composingText)
    }

    @Test fun aDomainSplitsTwiceIfTwoEndingsGoOnAsWords() {
        for (typed in listOf("gut.denn.dem", "gut.Danke", "gut.danke", "gut.wie", "gut.com-", "gut.comic.com")) {
            setText("")
            chainInput("na $typed")
            assertEquals("na $typed", text)
        }
        assertEquals("comic.com", composingText.removePrefix("gut."))
        setText("")
        chainInput("gut.denn.dem")
        assertEquals("dem", composingText)
        setText("")
        chainInput("gut.danke")
        assertEquals("danke", composingText)
        assertEquals("gut", lastAddedWord)
        setText("")
        chainInput("gut.Danke")
        assertEquals("Danke", composingText)
    }

    @Test fun anEndingThatIsAWordNeedsAMarkOfALink() {
        // these are in the German main dictionary
        dictionaryWords = setOf("so", "in", "es", "am", "it", "is", "to", "me", "do", "no", "be", "im", "man", "jetzt", "com", "net", "org", "de", "info")
        for (typed in listOf("ja.so", "ok.in", "gut.es", "da.am", "ja.it", "ja.is", "ja.to", "ja.me", "ja.do", "ja.no", "ja.be", "ja.im", "ja.man", "ja.jetzt", "ja.info")) {
            setText("")
            unlearnedWords.clear()
            chainInput(typed)
            assertEquals(typed.substringAfter('.'), composingText)
            assertEquals(typed.substringBefore('.'), lastAddedWord)
            input(' ')
            assertEquals("$typed ", text)
            assertEquals(typed.substringAfter('.'), lastAddedWord)
            assertEquals(listOf<String>(), unlearnedWords)
        }
        for (typed in listOf("ja.so/", "ja.so/a", "www.ja.so", "https://ja.so")) {
            setText("")
            chainInput(typed)
            assertEquals(typed, composingText)
        }
        for (typed in listOf("leinss.de", "leinss.com", "leinss.org", "leinss.net", "leinss.xyz", "leinss.app", "leinss.ch", "leinss.at")) {
            setText("")
            chainInput(typed)
            assertEquals(typed, composingText)
        }
        setText("")
        chainInput("ja.so/")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("so", composingText)
        // "at" is an English word
        dictionaryWords = setOf("at", "app")
        setText("")
        chainInput("leinss.at")
        assertEquals("at", composingText)
        setText("")
        chainInput("leinss.app")
        assertEquals("leinss.app", composingText)
        // without a dictionary nobody knows whether the ending is a word
        dictionaryWords = null
        setText("")
        chainInput("leinss.at")
        assertEquals("at", composingText)
        setText("")
        chainInput("leinss.xyz")
        assertEquals("leinss.xyz", composingText)
    }

    @Test fun abbreviationsNumbersAndFilesAreTypedAsBefore() {
        for (typed in listOf("z.B.", "d.h.", "u.a.", "3.5", "12.30", "main.rs", "readme.md", "z.b. so", "i.d.R.", "1.de", "a..de")) {
            setText("")
            lastAddedWord = ""
            unlearnedWords.clear()
            chainInput("na $typed")
            assertEquals("na $typed", text)
            assertEquals(typed.takeLastWhile { it.isLetter() }, composingText.takeLastWhile { it.isLetter() }, typed)
            if (typed != "1.de") {
                assertFalse('.' in composingText, "$typed: $composingText")
                assertEquals(listOf<String>(), unlearnedWords)
            }
        }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        for ((typed, corrected) in listOf("reedme.md" to "readme", "mian.rs" to "main")) {
            setText("")
            chainInput(typed.substringBefore('.'))
            getAutocorrectedWithSeparatorAfter(corrected, typed.substringBefore('.'), '.')
            chainInput(typed.substringAfter('.') + " ")
            assertEquals(corrected + typed.substring(typed.indexOf('.')) + " ", text)
        }
    }

    @Test fun comingBackToADomainSelectsAllOfIt() {
        val domain = "consulting.leinss.xyz"
        setText("auf $domain. Dann")
        for (i in 1..domain.length) {
            setCursorPosition(4 + i)
            assertEquals(domain, composingText, "cursor after $i characters")
        }
        setText("")
        chainInput("$domain ")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals(domain, composingText)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("consulting.leinss.xy", text)
        assertEquals("xy", composingText)
        input('z')
        assertEquals(domain, composingText)
        input('a')
        assertEquals("consulting.leinss.xyza", text)
        assertEquals("xyza", composingText)

        setText("foo.de")
        setCursorPosition(2)
        input('x')
        assertEquals("foxo.de", text)

        dictionaryWords = setOf("so")
        setText("ja.so gut")
        setCursorPosition(4)
        assertEquals("so", composingText)
    }

    @Test fun aDomainIsNotTouchedWhereItWasOneWordBefore() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        chainInput("leinss.development")
        assertEquals("leinss.development", composingText)
        setInputType(InputType.TYPE_CLASS_TEXT)
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setText("")
        chainInput("leinss.development")
        assertEquals("leinss.development", text)
        assertEquals("leinss.development", composingText)
    }

    @Test fun aLinkWithAnIpAddressIsOneWord() { // https://github.com/HeliBorg/HeliBoard/issues/2082
        chainInput("http://142.2")
        assertEquals("http://142.2", composingText)
        chainInput("51.223.142")
        assertEquals("http://142.251.223.142", text)
        assertEquals("http://142.251.223.142", composingText)
        setText("")
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("http://142.251.223.142")
        assertEquals("http://142.251.223.142", text)
    }

    @Test fun aPartOfALinkIsNotLearned() {
        for (part in listOf("http://", "https://example", "www.", "www.example", "https://www.example", "http://142.2", "http://localhost:3000/a")) {
            setText("")
            chainInput(part)
            lastAddedWord = ""
            input(' ')
            assertEquals("$part ", text)
            assertEquals("", lastAddedWord, part)
        }
        for (end in listOf(". ", "? ", ", ", ") ", "! ", ": ")) {
            setText("")
            lastAddedWord = ""
            chainInput("www.example.com$end")
            assertEquals("www.example.com$end", text)
            assertEquals("www.example.com", lastAddedWord)
        }
    }

    @Test fun anAutocorrectionBeforeTheSlashesIsTakenBackOnlyIfALinkRemains() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        chainInput("http")
        getAutocorrectedWithSeparatorAfter("HTTP", "http", ':')
        assertEquals("HTTP:", text)
        input('/')
        input('/'.code, changesTextBefore = true)
        assertEquals("http://", text)
        assertEquals("http://", composingText)

        setText("")
        chainInput("htp")
        getAutocorrectedWithSeparatorAfter("http", "htp", ':')
        chainInput("//a")
        assertEquals("http://a", text)
        assertEquals("http://a", composingText)
    }

    @Test fun theWordsBeforeAnAutomaticSpaceAreForgotten() {
        repeat(3) {
            glideTypingInput("word")
            chainInput("next.")
            chainInput("one")
        }
        val words = InputLogic::class.java.getDeclaredField("mWordsSinceSpace").apply { isAccessible = true }.get(inputLogic) as List<*>
        assertTrue(words.size <= 2, "$text: ${words.size} words")
    }

    @Test fun comingBackToALinkSelectsAllOfIt() {
        val link = "https://www.example.com/a-b?c=d"
        setText("an $link. Next")
        for (i in 1..link.length) {
            setCursorPosition(3 + i)
            assertEquals(link, composingText, "cursor after $i characters")
        }
        for (i in 1..link.length) {
            setCursorPosition(0)
            setCursorPosition(3 + i)
            // between the ":" and the two "/" the cursor touches no word
            assertEquals(if (i in 6..7) "" else link, composingText, "cursor after $i characters")
        }
        setText("")
        chainInput("$link ")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals(link, composingText)
    }

    @Test fun withoutItsStartALinkIsSplitAgain() {
        chainInput("http://")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("http:/", text)
        assertEquals("", composingText)
        input('/')
        assertEquals("http://", composingText)

        setText("")
        chainInput("www.e")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("www.", composingText)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("www", composingText)
        input(' ')
        assertEquals("www ", text)
    }

    @Test fun aKeyWithMoreThanOneCharacterStartsALink() {
        for (start in listOf("www.", "https://")) {
            setText("")
            chainInput("an ")
            input(start)
            chainInput("example")
            input(".com")
            assertEquals("an ${start}example.com", text)
            assertEquals("${start}example.com", composingText)
        }
    }

    @Test fun aCursorThatMovedAndCameBackDoublesNoText() {
        for ((before, after) in listOf("mail" to "@ex", "Hallo example" to ".com", "Hallo www" to ".ex", "na gut.de" to "nn ", "max" to " so")) {
            for (steps in 1..3) {
                val field = RealField()
                field.type(before)
                field.act { swipeSpaceBar(-steps) }
                field.act { swipeSpaceBar(steps) }
                field.type(after)
                assertEquals(before + after, field.text)
                assertEquals(field.text, connection.getTextBeforeCursor(100, 0).toString())
                assertEquals(field.cursor, connection.expectedSelectionStart)
                field.close()
            }
        }
        // the user touches the word instead of the space bar, and the words with an "@" are not resumed then
        for (urlDetection in listOf(false, true)) {
            latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, urlDetection) }
            for (word in listOf("mail", "@abc", "@a.b@c", "www..")) {
                val field = RealField()
                field.type(word)
                field.moveCursor(word.length - 1)
                handleMessages()
                field.moveCursor(word.length)
                handleMessages()
                field.type("de")
                assertEquals("${word}de", field.text)
                field.close()
            }
        }
        val field = RealField()
        field.type("mail")
        field.moveCursor(2)
        field.moveCursor(4)
        field.type("@ex")
        assertEquals("mail@ex", field.text)
        field.close()
    }

    @Test fun aLateCorrectionDoesNotMoveTheCursor() {
        currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        val field = RealField()
        field.type("wrod")
        field.act { swipeSpaceBar(-2) }
        val typed = SuggestedWordInfo("wrod", "", 0, 0, null, 0, 0)
        val corrected = SuggestedWordInfo("word", "", 0, 0, null, 0, 0)
        inputLogic.setSuggestedWords(SuggestedWords(ArrayList(listOf(typed, corrected)), null, typed, false, true, false, 0, 0))
        assertEquals(2, field.cursor)
        field.type("a")
        assertEquals("wraod", field.text)
        field.close()
    }

    @Test fun aTextThatTheAppChangedIsNotDoubled() {
        val field = RealField()
        field.type("Hallo example.c")
        field.changeText("Hallo exam.c") // without a report to the keyboard
        field.type("om")
        assertEquals("Hallo exam.com", field.text)
        field.close()

        val shorter = RealField()
        shorter.type("mail")
        shorter.changeText("m")
        shorter.act { swipeSpaceBar(-1) }
        assertEquals("m", connection.getTextBeforeCursor(100, 0).toString())
        shorter.close()
    }

    @Test fun anEmptyTextAfterAnAddressChangesNothing() {
        val field = RealField()
        field.type("max@example.com")
        field.act { latinIME.onTextInput("") } // a key without a text, or an empty format for the time
        assertEquals("max@example.com", field.text)
        field.type(" so")
        assertEquals("max@example.com so", field.text)
        field.close()
    }

    @Test fun aLateFieldKeepsTheOrderOfTheLetters() {
        for (typed in listOf("l.e@ax", "an max.muster@so.de ", "www.example.com/a so", "gut.denn ", "http://a.de ")) {
            val slow = RealField(wrap = ::oneCallBehind)
            slow.type(typed)
            assertEquals(typed, slow.text)
            slow.close()
            val fast = RealField(wrap = ::oneCallBehind) // before the field reports a new cursor position
            for (char in typed) latinIME.onEvent(Event.createEventForCodePointFromUnknownSource(char.code))
            assertEquals(typed, fast.text)
            fast.close()
        }
        val field = RealField(wrap = ::oneCallBehind)
        field.type("l.ex")
        field.act { pressDelete() }
        field.type("@ax")
        assertEquals("l.e@ax", field.text)
        field.close()
    }

    @Test fun aBackspaceIntoATakenBackWordForgetsItsOldText() {
        fun typeAfterPick(typed: String, steps: List<String>): String {
            val field = RealField()
            field.type(typed)
            field.act { latinIME.pickSuggestionManually(SuggestedWordInfo(typed + "zz", "", 0, 0, null, 0, 0)) }
            for (step in steps) when (step) {
                "DEL" -> field.act { pressDelete() }
                ".com" -> field.act { latinIME.onTextInput(step) }
                else -> field.type(step)
            }
            return field.text.also { field.close() }
        }
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_SUGGESTION, false) }
        currentInputType = InputType.TYPE_CLASS_TEXT
        assertEquals("oz.c", typeAfterPick("o", listOf("@", "DEL", "DEL", ".com", "DEL", "DEL")))
        assertEquals("o.den", typeAfterPick("o", listOf("@", "DEL", "DEL", "DEL", ".den")))
        assertEquals("oza.den", typeAfterPick("o", listOf("@", "DEL", "DEL", "a.den")))
        assertEquals("oza.c", typeAfterPick("o", listOf("@", "DEL", "DEL", "a", ".com", "DEL", "DEL")))
        assertEquals("ozz.c", typeAfterPick("o", listOf("@", "DEL", ".com", "DEL", "DEL"))) // nothing of the word is deleted
    }

    @Test fun aPickedSuggestionStaysInAnAddress() {
        chainInput("lein")
        pickSuggestion("leinss")
        input(".com")
        assertEquals("leinss.com", text)
        assertEquals("leinss.com", composingText)

        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_SUGGESTION, false) }
        setText("")
        chainInput("must")
        pickSuggestion("muster")
        input('@')
        assertEquals("muster@", text)
        setText("")
        chainInput("must")
        pickSuggestion("muster")
        chainInput(".de")
        assertEquals("muster.de", text)
        assertEquals("muster.de", composingText)

        // a correction before a picked word is still taken back
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        setText("")
        chainInput("max")
        getAutocorrectedWithSeparatorAfter("Max", "max", '.')
        chainInput("must")
        pickSuggestion("muster")
        input('@'.code, changesTextBefore = true)
        assertEquals("max.muster@", text)
    }

    @Test fun anAutocorrectionComesBackAfterABackspace() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        chainInput("na gzt")
        getAutocorrectedWithSeparatorAfter("gut", "gzt", '.')
        input('d')
        input('e'.code, changesTextBefore = true)
        assertEquals("na gzt.de", text)
        lastAddedWord = ""
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("na gut.d", text)
        assertEquals("d", composingText)
        assertEquals("gut", lastAddedWord)
        assertFalse(composer.isResumed)
        chainInput("ann ")
        assertEquals("na gut.dann ", text)

        setText("")
        chainInput("max")
        getAutocorrectedWithSeparatorAfter("Max", "max", '.')
        chainInput("muster")
        input('@'.code, changesTextBefore = true)
        assertEquals("max.muster@", text)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("Max.muster", text)
        assertEquals("muster", composingText)
        input('@'.code, changesTextBefore = true)
        assertEquals("max.muster@", text)

        setText("")
        chainInput("http")
        getAutocorrectedWithSeparatorAfter("HTTP", "http", ':')
        input('/')
        input('/'.code, changesTextBefore = true)
        assertEquals("http://", text)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("HTTP:/", text)
        assertEquals("", composingText)
    }

    @Test fun aFieldThatRefusesTheAtSignKeepsTheWord() {
        val onlyLetters = InputFilter { source, start, end, _, _, _ -> if (source.substring(start, end).all { it.isLetterOrDigit() || it == ' ' }) null else "" }
        val field = RealField(onlyLetters)
        field.type("an max")
        field.type("@")
        assertEquals("an max", field.text)
        field.type("a so")
        assertEquals("an maxa so", field.text)
        field.close()

        val noAtSign = RealField(InputFilter { source, start, end, _, _, _ -> if ('@' in source.substring(start, end)) "" else null })
        noAtSign.type("an max.muster@so")
        assertEquals("an max.musterso", noAtSign.text) // also what was committed before
        noAtSign.close()

        for ((typed, kept) in listOf("@n@" to "n", "an @n@ so" to "an n so", "@max.muster@so" to "max.musterso")) {
            val again = RealField(InputFilter { source, start, end, _, _, _ -> if ('@' in source.substring(start, end)) "" else null })
            again.type(typed)
            assertEquals(kept, again.text, typed)
            again.close()
        }

        val removesAtSign = RealField(InputFilter { source, start, end, _, _, _ ->
            source.substring(start, end).let { if ('@' in it) it.replace("@", "") else null }
        })
        removesAtSign.type("an max@so ")
        assertEquals("an maxso ", removesAtSign.text)
        removesAtSign.close()

        // the next field starts with the same text
        val refused = RealField(InputFilter { source, start, end, _, _, _ -> source.substring(start, end).let { if ('@' in it) it.replace("@", "") else null } })
        refused.type("max@")
        refused.close()
        val next = RealField(text = "max")
        next.type("s")
        assertEquals("maxs", next.text)
        assertEquals("maxs", composer.typedWord)
        next.close()

        val upperCase = RealField(InputFilter.AllCaps())
        upperCase.type("max@so.de max.muster@so ")
        assertEquals("MAX@SO.DE MAX.MUSTER@SO ", upperCase.text)
        upperCase.close()

        val withoutAnswers = RealField(wrap = {
            object : InputConnectionWrapper(it, false) { override fun getTextBeforeCursor(n: Int, flags: Int) = "" }
        })
        withoutAnswers.type("max@so ")
        assertEquals("max@so ", withoutAnswers.text)
        withoutAnswers.close()
    }

    @Test fun anOldWordAfterADomainIsNotCorrected() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        setText("foo.de")
        setCursorPosition(6)
        input('n')
        assertEquals("den", composingText)
        assertTrue(composer.isResumed)
        setText("")
        chainInput("foo.den")
        assertEquals("den", composingText)
        assertFalse(composer.isResumed)
    }

    @Test fun aLinkOrAnAddressWithASecretIsNotLearned() {
        val login = "user:hunter2"
        for (secret in listOf(
            "https://example.com/reset?token=abc", "https://example.com/a#abc", "https://$login@example.com", "example.com/?a=b",
            "www.example.com?a", "postgres://$login@example.com", "smb://hunter2@example.com", "$login@example.com",
        )) {
            setText("")
            learnedWords.clear()
            chainInput("an $secret ")
            assertEquals("an $secret ", text)
            assertEquals(listOf("an"), learnedWords - setOf("postgres", "smb", "user"), secret)
        }
        // only the domain of a link
        for ((link, learned) in listOf(
            "https://www.example.com/a/b" to "www.example.com", "http://example.com:8080" to "example.com",
            "example.com/d/abc" to "example.com", "www.example.com" to "www.example.com", "max@example.com" to "max@example.com",
            "(max@example.com" to "max@example.com",
        )) {
            setText("")
            chainInput("$link ")
            assertEquals(learned, lastAddedWord)
            unlearnedWords.clear()
            functionalKeyPress(KeyCode.DELETE)
            assertTrue(learned in unlearnedWords, "$link: $unlearnedWords")
        }
        // a comma or a "*" ends the link, but what follows can still be a part of it
        for (link in listOf("https://example.com/?k=ab", "www.example.com/ab", "example.com/ab", "example.com", "ftp://example.com/ab")) {
            for (separator in ",*;)") {
                setText("")
                learnedWords.clear()
                chainInput("an $link${separator}hunter ")
                assertEquals("an $link${separator}hunter ", text)
                assertFalse("hunter" in learnedWords, "$link$separator: $learnedWords")
                chainInput("so ")
                assertEquals("so", learnedWords.last())
            }
        }
        setText("")
        learnedWords.clear()
        chainInput("und/oder,dann max@example.com,anna ")
        assertEquals(listOf("und", "oder", "dann", "max@example.com", "anna"), learnedWords)
        // a word that gets a letter inside is learned when the cursor moves away
        for ((text, learned) in listOf("https://example.com/?k=ab,huner" to "", "example.com*huner" to "", "an huner" to "hunter", "example.com huner" to "hunter")) {
            val field = RealField()
            field.type(text)
            field.moveCursor(text.length - 2)
            handleMessages()
            lastAddedWord = ""
            field.type("t")
            assertTrue(field.text.endsWith("hunter"), field.text)
            field.moveCursor(0)
            assertEquals(learned, lastAddedWord, text)
            field.close()
        }
        // in fields and with settings that keep more in one word
        currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        for (typed in listOf("localhost:3000/reset?token=abc", "ftp://$login@example.com", "example.com/reset?token=abc")) {
            setText("")
            learnedWords.clear()
            chainInput("$typed ")
            assertEquals(listOf(), learnedWords - setOf("ftp"), typed)
        }
        setInputType(InputType.TYPE_CLASS_TEXT)
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        for (typed in listOf("ftp://$login@example.com", "example.com/reset?token=abc")) {
            setText("")
            learnedWords.clear()
            chainInput("$typed ")
            assertEquals(listOf(), learnedWords - setOf("ftp", "example"), typed)
        }
    }

    // --- random typing into a real text field ---

    /**
     * Types random keys, moves the cursor and picks suggestions, and compares the field with a plain string
     * after each step. A correction only changes the case here, so nothing else may differ.
     * TOBIBOARD_RANDOM_SECONDS sets how long it runs, TOBIBOARD_RANDOM_SEED the first seed.
     */
    @Test fun randomTypingLosesAndDoublesNothing() {
        ShadowLog.stream = null
        val seconds = System.getenv("TOBIBOARD_RANDOM_SECONDS")?.toLong()
        val end = System.nanoTime() + (seconds ?: 0) * 1_000_000_000
        val firstSeed = System.getenv("TOBIBOARD_RANDOM_SEED")?.toInt() ?: 0
        var seed = firstSeed
        val found = linkedMapOf<String, String>()
        while (if (seconds == null) seed - firstSeed < 3000 else System.nanoTime() < end) {
            val random = Random(seed++)
            val setup = RandomSetup(random)
            var steps = randomSteps(random)
            // in a late field a word that is taken up again is read from the older text, so only type there
            if (setup.isLate) steps = steps.filter { it.length == 1 }
            var fault = typeRandomSteps(setup, steps) ?: continue
            // drop all steps that the fault does not need
            var i = 0
            while (i < steps.size) {
                val fewer = steps.filterIndexed { index, _ -> index != i }
                val sameFault = typeRandomSteps(setup, fewer)
                if (sameFault == null) ++i
                else {
                    steps = fewer
                    fault = sameFault
                }
            }
            found.putIfAbsent(steps.joinToString(" "), "$setup: $fault")
        }
        val count = seed - firstSeed
        println("random typing: $count sequences, ${found.size} different faults")
        assertTrue(found.isEmpty(), found.entries.take(40).joinToString("\n", "$count sequences, ${found.size} faults\n") { "${it.key}   ${it.value}" })
    }

    private class RandomSetup(random: Random) {
        val inputType = listOf(
            InputType.TYPE_CLASS_TEXT, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT, noSuggestionsField,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        ).random(random)
        val autospaceAfterSuggestion = random.nextBoolean()
        val urlDetection = random.nextInt(6) == 0
        val typesFast = random.nextBoolean() // delayed messages of the keyboard come after some more keys
        val isLate = random.nextInt(6) == 0
        override fun toString() = "[type ${inputType.toString(16)}, autospace $autospaceAfterSuggestion, url $urlDetection, fast $typesFast, late $isLate]"
    }

    private fun randomSteps(random: Random): List<String> {
        val parts = listOf("mail", "example", "max", "www", "http://", ".de", ".xyz", "so", "nn", "gut.de")
        val steps = mutableListOf<String>()
        while (steps.size < 14) when (random.nextInt(12)) {
            0, 1, 2 -> parts.random(random).forEach { steps += it.toString() }
            3 -> steps += "abcdemno3".random(random).toString()
            4 -> steps += "@"
            5 -> steps += "."
            6 -> steps += listOf("/", " ", " ").random(random)
            7 -> repeat(random.nextInt(1, 4)) { steps += "DEL" }
            8 -> random.nextInt(1, 4).let { count -> // go back to where the cursor was in half of the cases
                val move = listOf("", "", "TAP_").random(random) // by a swipe on the space bar or a tap into the field
                steps += "${move}LEFT$count"
                if (random.nextBoolean()) steps += "${move}RIGHT$count"
            }
            9 -> steps += "PICK"
            10 -> steps += "CORRECT"
            11 -> steps += ".com"
        }
        return steps
    }

    /** @return what is wrong, or null */
    private fun typeRandomSteps(setup: RandomSetup, steps: List<String>): String? {
        latinIME.prefs().edit {
            putBoolean(Settings.PREF_AUTOSPACE_AFTER_SUGGESTION, setup.autospaceAfterSuggestion)
            putBoolean(Settings.PREF_URL_DETECTION, setup.urlDetection)
            putBoolean(Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, false)
            putBoolean(Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD, false)
        }
        dictionaryWords = setOf("so")
        currentInputType = setup.inputType
        val field = if (setup.isLate) RealField(wrap = ::oneCallBehind) else RealField()
        try {
            var before = ""
            var after = ""
            var mayInsertSpace = false
            for ((index, step) in steps.withIndex()) {
                if (!setup.typesFast) handleMessages()
                var keepsSpace = false
                val fault = try {
                    when {
                        step == "DEL" -> {
                            field.act { pressDelete() }
                            before = before.dropLast(1)
                        }
                        "LEFT" in step || "RIGHT" in step -> {
                            val left = "LEFT" in step
                            val count = step.last().digitToInt().coerceAtMost(if (left) before.length else after.length)
                            if (count == 0) continue
                            val text = before + after
                            val cursor = before.length + if (left) -count else count
                            if (step.startsWith("TAP")) field.moveCursor(cursor) else field.act { swipeSpaceBar(cursor - before.length) }
                            before = text.take(cursor)
                            after = text.drop(cursor)
                        }
                        step == "PICK" -> {
                            if (!composer.isComposingWord) continue
                            val start = field.composingStart
                            val word = field.text.substring(start, field.composingEnd) + "zz"
                            after = field.text.drop(field.composingEnd)
                            before = before.take(start) + word
                            field.act { latinIME.pickSuggestionManually(SuggestedWordInfo(word, "", 0, 0, null, 0, 0)) }
                        }
                        step == "CORRECT" -> {
                            if (!composer.isComposingWord || composer.isResumed || !settingsValues.mAutoCorrectEnabled
                                || looksLikeAddress(composer.typedWord)) continue
                            val typed = SuggestedWordInfo(composer.typedWord, "", 0, 0, null, 0, 0)
                            val corrected = SuggestedWordInfo(composer.typedWord.uppercase(), "", 0, 0, null, 0, 0)
                            inputLogic.setSuggestedWords(SuggestedWords(ArrayList(listOf(typed, corrected)), null, typed, false, true, false, 0, 0))
                        }
                        else -> {
                            field.act { if (step.length == 1) latinIME.onEvent(Event.createEventForCodePointFromUnknownSource(step[0].code)) else latinIME.onTextInput(step) }
                            // the automatic space after a picked word comes before the next word, also after a "."
                            if (mayInsertSpace && field.text.equals("$before $step$after", true)) before += " "
                            else if (step == ".") keepsSpace = mayInsertSpace
                            // the ".com" key adds no second "."
                            before += if (step == ".com" && before.endsWith('.')) "com" else step
                        }
                    }
                    if (step != "CORRECT") mayInsertSpace = keepsSpace || (step == "PICK" && setup.autospaceAfterSuggestion)
                    when {
                        !field.text.equals(before + after, true) -> "'${field.text}' instead of '$before$after'"
                        field.cursor != before.length -> "cursor ${field.cursor} instead of ${before.length} in '${field.text}'"
                        else -> null
                    }
                } catch (e: Throwable) {
                    e.toString()
                }
                if (fault != null) return "after ${steps.take(index + 1).joinToString(" ")}: $fault"
            }
            return null
        } finally {
            field.close()
        }
    }

    private fun swipeSpaceBar(steps: Int) {
        val listener = LatinIME::class.java.getDeclaredField("mKeyboardActionListener").apply { isAccessible = true }.get(latinIME)
        (listener as KeyboardActionListener).onHorizontalSpaceSwipe(steps)
    }

    private fun pressDelete() =
        latinIME.onEvent(Event.createSoftwareKeypressEvent(Event.NOT_A_CODE_POINT, KeyCode.DELETE, 0, Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE, false))

    /** a field that answers with the text and the cursor from before the last change */
    private fun oneCallBehind(connection: InputConnection) = object : InputConnectionWrapper(connection, false) {
        private var text: CharSequence = ""
        private var extracted: ExtractedText? = null
        private fun <T> change(action: () -> T): T {
            text = super.getTextBeforeCursor(5000, 0) ?: ""
            extracted = super.getExtractedText(ExtractedTextRequest(), 0)
            return action()
        }
        override fun commitText(text: CharSequence?, newCursorPosition: Int) = change { super.commitText(text, newCursorPosition) }
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int) = change { super.setComposingText(text, newCursorPosition) }
        override fun deleteSurroundingText(before: Int, after: Int) = change { super.deleteSurroundingText(before, after) }
        override fun getTextBeforeCursor(n: Int, flags: Int) = text.takeLast(n)
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) = extracted
    }

    /** An EditText with the connection that Android makes for it. Replaces the simulated field until [close]. */
    private inner class RealField(vararg filters: InputFilter, text: String = "", wrap: (InputConnection) -> InputConnection = { it }) {
        private val view = EditText(latinIME).apply { this.filters = filters }
        val text get() = view.text.toString()
        val cursor get() = view.selectionStart
        val composingStart get() = BaseInputConnection.getComposingSpanStart(view.text)
        val composingEnd get() = BaseInputConnection.getComposingSpanEnd(view.text)

        init {
            messages.clear()
            delayedMessages.clear()
            view.setText(text)
            view.setSelection(text.length)
            realConnection = wrap(view.onCreateInputConnection(EditorInfo()))
            val ei = EditorInfo()
            ei.inputType = currentInputType
            latinIME.mHandler.onStartInput(ei, false)
            latinIME.mHandler.onStartInputView(ei, false)
            handleMessages()
        }

        /** runs [action] and reports the new cursor position, as the text field does */
        fun act(action: () -> Unit) {
            val old = cursor
            action()
            handleMessages(false)
            latinIME.onUpdateSelection(old, old, cursor, cursor, composingStart, composingEnd)
            handleMessages(false)
        }

        fun moveCursor(position: Int) {
            val old = cursor
            view.setSelection(position)
            latinIME.onUpdateSelection(old, old, cursor, cursor, composingStart, composingEnd)
            handleMessages(false)
        }

        fun changeText(newText: String) = view.setText(newText).also { view.setSelection(newText.length) }

        fun type(text: String) = text.forEach { act { latinIME.onEvent(Event.createEventForCodePointFromUnknownSource(it.code)) } }

        fun close() {
            messages.clear()
            delayedMessages.clear()
            realConnection = null
        }
    }

    // --- text fix and dictation ---

    @Test fun aTextFixReplacesTheWholeFieldWhileAWordIsComposing() {
        val field = RealField()
        field.type("Hallo Wlt")
        assertEquals("Wlt", composer.typedWord)
        setPrivateField("mPendingTextFixOriginal", "Hallo Wlt")
        setPrivateField("mPendingTextFixProposed", "Hallo Welt")
        setPrivateField("mPendingTextFixWholeField", true)
        field.act { callPrivateMethod("commitTextFixReplacement") }
        assertEquals("Hallo Welt", field.text)
        field.type(" so")
        assertEquals("Hallo Welt so", field.text)
        field.close()
    }

    @Test fun undoRemovesADictationThatEndsInAWord() {
        for ((before, restored) in listOf("so " to "", "" to "", "so " to "drei")) {
            val field = RealField()
            field.type(before)
            field.act { latinIME.onTextInput("eins zwei") }
            handleMessages()
            assertEquals("zwei", composer.typedWord) // it can be corrected, like any word before the cursor
            setPrivateField("mUndoInserted", "eins zwei")
            setPrivateField("mUndoRestore", restored)
            field.act { callPrivateMethod("performUndo") }
            assertEquals(before + restored, field.text)
            field.type("a")
            assertEquals(before + restored + "a", field.text)
            field.close()
        }
    }

    private fun setPrivateField(name: String, value: Any) =
        LatinIME::class.java.getDeclaredField(name).apply { isAccessible = true }.set(latinIME, value)

    private fun callPrivateMethod(name: String) {
        LatinIME::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(latinIME)
    }

    // --- a field that asks for no suggestions ---

    @Test fun aFieldThatAsksForNoSuggestionsShowsThemByDefault() {
        setInputType(noSuggestionsField)
        assertTrue(settingsValues.isSuggestionsEnabledPerUserSettings)
        chainInput("hello")
        assertEquals("hello", text)
        assertEquals("hello", composingText)

        val withoutSuggestions = listOf(
            InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, // a page in a browser
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        )
        for (variation in withoutSuggestions) {
            setText("")
            setInputType(noSuggestionsField or variation)
            assertFalse(settingsValues.needsToLookupSuggestions(), "variation $variation")
            chainInput("hello")
            assertEquals("hello", text)
            assertEquals("", composingText)
        }
        // a page that does not ask for it has suggestions as before
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT)
        assertTrue(settingsValues.isSuggestionsEnabledPerUserSettings)
    }

    @Test fun suggestionsThatWereSwitchedOffByHandStayOff() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_SHOW_SUGGESTIONS, false) }
        setInputType(noSuggestionsField)
        assertFalse(settingsValues.needsToLookupSuggestions())
        chainInput("hello")
        assertEquals("hello", text)
        assertEquals("", composingText)
        setInputType(InputType.TYPE_CLASS_TEXT)
        assertTrue(settingsValues.needsToLookupSuggestions())
    }

    @Test fun nothingIsLearnedInAFieldThatAsksForNoSuggestions() {
        setInputType(noSuggestionsField)
        chainInput("tobi42 hello, ")
        assertEquals("tobi42 hello, ", text)
        pickSuggestion("example")
        input(' ')
        glideTypingInput("glide")
        input(' ')
        input(0x1F36D) // an emoji after a word is learned as the next word
        assertEquals("", lastAddedWord)
        // a word that is changed after the cursor moved to it is learned when the cursor leaves it
        setText("hello you")
        setCursorPosition(5)
        input('w')
        setCursorPosition(0)
        assertEquals("", lastAddedWord)

        setText("")
        setInputType(InputType.TYPE_CLASS_TEXT)
        chainInput("hello ")
        assertEquals("hello", lastAddedWord)
    }

    @Test fun nothingIsCorrectedInAFieldThatAsksForNoSuggestions() {
        for (moreAutoCorrection in listOf(false, true)) {
            latinIME.prefs().edit {
                putBoolean(Settings.PREF_AUTO_CORRECTION, true)
                putBoolean(Settings.PREF_MORE_AUTO_CORRECTION, moreAutoCorrection)
            }
            for (flag in listOf(0, InputType.TYPE_TEXT_FLAG_MULTI_LINE, InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)) {
                setText("")
                setInputType(noSuggestionsField or flag)
                assertFalse(settingsValues.mAutoCorrectEnabled, "flag $flag, more auto-correction $moreAutoCorrection")
                chainInput("hullo")
                getAutocorrectedWithSpaceAfter("hello", "hullo")
                assertEquals("hullo ", text)
            }
            setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
            assertTrue(settingsValues.mAutoCorrectEnabled)
        }
    }

    @Test fun aFieldThatLosesTheComposingTextGetsNoSuggestionsAnyMore() {
        setInputType(noSuggestionsField)
        losesComposingText = true
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('h'.code))
        handleMessages()
        assertTrue(settingsValues.needsToLookupSuggestions()) // the field may only be late
        assertEquals("", text)

        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('e'.code)) // brings the lost letter back
        handleMessages()
        assertEquals("he", text)
        chainInput("llo you")
        assertFalse(settingsValues.needsToLookupSuggestions())
        assertFalse(settingsValues.isSuggestionsEnabledPerUserSettings)
        assertEquals("hello you", text)
        assertEquals("", composingText)
        functionalKeyPress(KeyCode.DELETE)
        input(".com")
        assertEquals("hello yo.com", text)
        restartInput() // for example after a rotation
        chainInput("a")
        assertEquals("", composingText)

        losesComposingText = false
        setText("") // another field
        chainInput("hello")
        assertEquals("hello", composingText)

        setText("")
        setInputType(InputType.TYPE_CLASS_TEXT) // did not ask for no suggestions
        losesComposingText = true
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('h'.code))
        handleMessages()
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('i'.code))
        handleMessages()
        assertTrue(settingsValues.needsToLookupSuggestions())
        assertTrue(settingsValues.isSuggestionsEnabledPerUserSettings)
    }

    @Test fun aLateFieldKeepsItsSuggestions() {
        setInputType(noSuggestionsField)
        for (word in listOf("hello", "you", "there")) {
            lateTextReads = 1 // the check right after the first letter still gets the old text
            chainInput(word)
            assertTrue(settingsValues.needsToLookupSuggestions())
            input(' ')
        }
        assertEquals("hello you there ", text)
        chainInput("again")
        assertEquals("again", composingText)
    }

    @Test fun aFieldThatChangesTheComposingTextDoublesNothing() {
        currentInputType = noSuggestionsField
        val field = RealField(wrap = {
            object : InputConnectionWrapper(it, false) {
                override fun setComposingText(text: CharSequence, newCursorPosition: Int) = super.commitText(text.toString().uppercase(), newCursorPosition)
            }
        })
        // fast, before the field reports a new cursor position
        for (char in "hello you") latinIME.onEvent(Event.createEventForCodePointFromUnknownSource(char.code))
        assertEquals("Hello you", field.text)
        field.close()
    }

    @Test fun aVeryLateFieldDoublesNothing() {
        setInputType(noSuggestionsField)
        lateTextReads = 2 // also the check at the next key gets the old text
        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource('h'.code))
        handleMessages()
        chainInput("ello")
        assertEquals("hello", text)
    }

    @Test fun noCapitalLetterInsideAnAddress() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        chainInput("max.muster@example.")
        assertEquals(0, inputLogic.getCurrentAutoCapsState(settingsValues))
        chainInput("com")
        assertEquals(0, inputLogic.getCurrentAutoCapsState(settingsValues))
    }

    @Test fun urlDetectionThings() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("...h")
        assertEquals("...h", text)
        assertEquals("h", composingText)
        reset()
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("bla..")
        assertEquals("bla..", text)
        assertEquals("", composingText)
        reset()
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("bla.c")
        assertEquals("bla.c", text)
        assertEquals("bla.c", composingText)
        reset()
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        latinIME.prefs().edit { putBoolean(Settings.PREF_SHIFT_REMOVES_AUTOSPACE, true) }
        input("bla")
        input('.')
        functionalKeyPress(KeyCode.SHIFT) // should remove the phantom space (in addition to normal effect)
        input('c')
        assertEquals("bla.c", text)
        assertEquals("bla.c", composingText)
    }

    @Test fun stripSeparatorsBeforeAddingToHistoryWithURLDetection() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("example.com.")
        assertEquals("example.com.", composingText)
        input(' ')
        assertEquals("example.com", lastAddedWord)
    }

    @Test fun dontSelectConsecutiveSeparatorsWithURLDetection() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("bla..")
        assertEquals("", composingText)
        assertEquals("bla..", text)
    }

    @Test fun selectDoesSelect() {
        setText("this is some text")
        setCursorPosition(3, 8)
        assertEquals("s is ", text.substring(3, 8))
    }

    @Test fun noComposingForPasswordFields() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        input('a')
        input('b')
        assertEquals("", composingText)
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        input('.')
        input('c')
        assertEquals("", composingText)
    }

    @Test fun sameFirefoxFieldIsTheSameInputType() {
        // The input type of a Firefox web field is adjusted. A restart of the same field must not
        // look like a field change.
        for (type in listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT,
        )) {
            val ei = EditorInfo().apply { packageName = "org.mozilla.firefox"; inputType = type }
            assertTrue(InputAttributes(ei, false, "x").isSameInputType(ei))
        }
    }

    @Test fun `select only a link with its start as composing word if URL detection disabled`() {
        setText("http://example.com")
        setCursorPosition(13) // between l and e
        assertEquals("http://example.com", composingText)
        setText("bla.example.com")
        setCursorPosition(10)
        assertEquals("bla.example.com", composingText)
        setText("bla.example.txt")
        setCursorPosition(10)
        assertEquals("example", composingText)
    }

    @Test fun `select whole thing except http(s) as composing word if URL detection enabled and selecting`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setText("http://example.com")
        setCursorPosition(13) // between l and e
        assertEquals("example.com", composingText)
        setText("http://bla.com http://example.com ")
        setCursorPosition(29) // between l and e
        assertEquals("example.com", composingText)
    }

    @Test fun `select whole thing except http(s) as composing word if URL detection enabled and typing`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("http://example.com")
        assertEquals("example.com", composingText)
    }

    @Test fun `don't add partial URL to history`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setText("http:/") // just so lastAddedWord isn't set to http
        chainInput("/bla.com")
        assertEquals("", lastAddedWord)
    }

    @Test fun urlProperlySelected() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        setText("http://example.com/here")
        setCursorPosition(18) // after .com
        functionalKeyPress(KeyCode.DELETE)
        functionalKeyPress(KeyCode.DELETE)
        functionalKeyPress(KeyCode.DELETE) // delete com
        // todo: do we really want no composing text?
        //  probably not... try not to break composing
        assertEquals("", composingText)
        chainInput("net")
        assertEquals("example.net", composingText)
    }

    @Test fun urlProperlySelectedWhenNotDeletingFullTld() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setText("http://example.com/here")
        setCursorPosition(18) // after .com
        functionalKeyPress(KeyCode.DELETE)
        functionalKeyPress(KeyCode.DELETE) // delete om
        // todo: this is a weird difference to deleting the full TLD (see urlProperlySelected)
        //  what do we want here? (probably consistency)
        assertEquals("example.c/here", composingText)
        chainInput("z")
        assertEquals("", composingText) // todo: this is a weird difference to deleting the full TLD
//        assertEquals("example.cz", composingText) // fails, but probably would be better than above
    }

    @Test fun dontCommitPartialUrlBeforeFirstPeriod() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        // type http://bla. -> bla not selected, but clearly url, also means http://bla is committed which we probably don't want
        chainInput("http://bla.")
        assertEquals("bla.", composingText)
    }

    @Test fun `intermediate commits in text field without protocol`() {
        chainInput("bla.")
        assertEquals("bla", lastAddedWord)
        chainInput("txt/")
        assertEquals("txt", lastAddedWord)
        chainInput("img.jpg")
        assertEquals("img", lastAddedWord)
        assertEquals("jpg", composingText)
        setText("")
        chainInput("bla.com/img.jpg") // a domain, so this is a link
        assertEquals("bla.com/img.jpg", composingText)
    }

    @Test fun `intermediate commit in text field without protocol and with URL detection`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("bla.com/img.jpg")
        assertEquals("bla", lastAddedWord)
        assertEquals("bla.com/img.jpg", composingText)
    }

    @Test fun `only protocol commit in text field with protocol and URL detection`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("http://bla.com/img.jpg")
        assertEquals("http", lastAddedWord)
        assertEquals("bla.com/img.jpg", composingText)
    }

    @Test fun `no intermediate commit in URL field with protocol`() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        chainInput("http://bla.com/img.jpg")
        assertEquals("", lastAddedWord)
        assertEquals("http://bla.com/img.jpg", text)
        assertEquals("http://bla.com/img.jpg", composingText)
    }

    @Test fun `no intermediate commit in URL field with protocol and URL detection`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        chainInput("http://bla.com/img.jpg")
        assertEquals("http", lastAddedWord) // todo: somehow avoid?
        assertEquals("http://bla.com/img.jpg", text)
        assertEquals("bla.com/img.jpg", composingText)
    }

    @Test fun `no intermediate commit in URL field without protocol`() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        chainInput("bla.com/img.jpg")
        assertEquals("", lastAddedWord)
        assertEquals("bla.com/img.jpg", text)
        assertEquals("bla.com/img.jpg", composingText)
    }

    @Test fun `no intermediate commit in URL field without protocol and with URL detection`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        chainInput("bla.com/img.jpg")
        assertEquals("", lastAddedWord)
        assertEquals("bla.com/img.jpg", text)
        assertEquals("bla.com/img.jpg", composingText)
    }

    @Test fun `don't accidentally detect some other text fields as URI`() {
        // see comment in InputLogic.textBeforeCursorMayBeUrlOrSimilar
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE)
        chainInput("Hey,why")
        assertEquals("Hey, why", text)
    }

    @Test fun `URL detection does not trigger on non-words`() {
        // first make sure it works without URL detection
        chainInput("15:50-17")
        assertEquals("15:50-17", text)
        assertEquals("", composingText)
        // then with URL detection
        reset()
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        chainInput("15:50-17")
        assertEquals("15:50-17", text)
        assertEquals("", composingText)
    }

    @Test fun `autospace after selecting a suggestion`() {
        pickSuggestion("this")
        input('b')
        assertEquals("this b", text)
        assertEquals("b", composingText)
    }

    @Test fun `no second space when text input after a suggestion starts with a space`() {
        // a dictation after a picked suggestion already has its leading space (review R-04)
        reset()
        pickSuggestion("hello")
        input(" world")
        assertEquals("hello world", text)
    }

    @Test fun `autospace works in URL field when input isn't URL`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        pickSuggestion("this")
        input('b')
        assertEquals("this b", text)
        assertEquals("b", composingText)
    }

    // https://github.com/HeliBorg/HeliBoard/issues/215
    // https://github.com/HeliBorg/HeliBoard/issues/229
    @Test fun `autospace works in URL field when input isn't URL, also for multiple suggestions`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        pickSuggestion("this")
        pickSuggestion("is")
        assertEquals("this is", text)
        pickSuggestion("not")
        assertEquals("this is not", text)
        input('c')
        assertEquals("this is not c", text)
        assertEquals("c", composingText)
    }

    @Test fun `emoji is added to dictionary`() {
        // check both text and codepoint input
        chainInput("hello ")
        input(0x1F36D)
        assertEquals(StringUtils.newSingleCodePointString(0x1F36D), lastAddedWord)
        reset()
        chainInput("hello ")
        input("🤗")
        assertEquals("\uD83E\uDD17", lastAddedWord)

        reset()
        chainInput("hello ")
        input("why 🤗 ") // not added because it's not only emoji (input can come from pasting)
        assertEquals("hello", lastAddedWord)
    }

    @Test fun `emoji uses phantom space`() {
        // check both text and codepoint input
        pickSuggestion("hi")
        input("🤗")
        assertEquals("\uD83E\uDD17", lastAddedWord)
        assertEquals("hi \uD83E\uDD17", text)
        reset()
        pickSuggestion("hi")
        input(0x1F36D)
        assertEquals(StringUtils.newSingleCodePointString(0x1F36D), lastAddedWord)
        assertEquals("hi ${StringUtils.newSingleCodePointString(0x1F36D)}", text)
    }

    // https://github.com/HeliBorg/HeliBoard/issues/230
    @Test fun `no autospace after opening quotes`() {
        chainInput("\"Hi\" \"h")
        assertEquals("\"Hi\" \"h", text)
        assertEquals("h", composingText)
        reset()
        chainInput("\"Hi\", \"h")
        assertEquals("\"Hi\", \"h", text)
        assertEquals("h", composingText)
    }

    @Test fun `autospace works in URL field when starting with quotes`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        input("\"")
        pickSuggestion("this")
        input("i")
        assertEquals("\"this i", text)
    }

    @Test fun `double space results in period and space, and delete removes the period`() {
        chainInput("hello")
        input(' ')
        input(' ')
        assertEquals("hello. ", text)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hello ", text)
    }

    @Test fun `no weird space inside multi-"`() {
        chainInput("\"\"\"")
        assertEquals("\"\"\"", text)

        reset()
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        chainInput("\"\"\"")
        assertEquals("\"\"\"", text)
    }

    @Test fun `autospace still happens after "`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        chainInput("\"hello\"you")
        assertEquals("\"hello\" you", text)
    }

    @Test fun `autospace still happens after " if next word is in quotes`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        chainInput("\"hello\"\"you\"")
        assertEquals("\"hello\" \"you\"", text)
    }

    @Test fun `autospace propagates over "`() {
        input('"')
        pickSuggestion("hello")
        assertEquals(spaceState, SpaceState.PHANTOM) // picking a suggestion sets phantom space state
        chainInput("\"you")
        assertEquals("\"hello\" you", text)
    }

    @Test fun `autospace still happens after " if nex word is in " and after comma`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        chainInput("\"hello\",\"you\"")
        assertEquals("\"hello\", \"you\"", text)
    }

    @Test fun `autospace in json editor`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION, true) }
        chainInput("{\"label\":\"")
        assertEquals("{\"label\": \"", text)
        input('c')
        assertEquals("{\"label\": \"c", text)
    }

    @Test fun `text input and delete`() {
        input("hello")
        assertEquals("hello", text)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hell", text)

        reset()
        input("hello ")
        assertEquals("hello ", text)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hello", text)
    }

    @Test fun `emoji text input and delete`() {
        input("🕵🏼")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("", text)

        reset()
        input("\uD83D\uDD75\uD83C\uDFFC")
        input(' ')
        assertEquals("🕵🏼 ", text)
        functionalKeyPress(KeyCode.DELETE)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("", text)
    }

    // emoRegex update to unicode 16.0 was required, https://github.com/HeliBorg/HeliBoard/issues/1760
    @Test fun `emojis deleted one by one`() {
        chainInput("\uD83E\uDEC6\uD83E\uDEC6\uD83E\uDEC6")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("\uD83E\uDEC6\uD83E\uDEC6", text)
    }

    @Test fun `revert autocorrect on delete`() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        chainInput("hullo")
        getAutocorrectedWithSpaceAfter("hello", "hullo")
        assertEquals("hello ", text)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hullo", text)

        reset()
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        latinIME.prefs().edit { putBoolean(Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, false) }
        chainInput("hullo")
        getAutocorrectedWithSpaceAfter("hello", "hullo")
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("hello", text)
    }

    @Test fun `remove glide typing word on delete`() {
        glideTypingInput("hello")
        assertEquals("hello", text)
        functionalKeyPress(KeyCode.DELETE)
        assertEquals("", text)

        // todo: now we want some way to disable delete-all on backspace, either per setting or something else
        //  need to avoid getting into the mWordComposer.isBatchMode() part of handleBackspaceEvent
    }

    @Test fun timestamp() {
        chainInput("hello")
        functionalKeyPress(KeyCode.TIMESTAMP)
        assertEquals(Calendar.getInstance().time.time.toDouble(),
            getTimestampFormatter(latinIME).parse(text.substring(5))!!.time.toDouble(), 1000.0)
    }

    @Test fun inlineEmojiSearchStart() {
        assertEquals(true, InputLogic.isStartOfInlineEmojiSearch('t'.code, ':'.code, ' '.code, settingsValues))
        assertEquals(false, InputLogic.isStartOfInlineEmojiSearch(' '.code, ':'.code, ' '.code, settingsValues))
        assertEquals(true, InputLogic.isStartOfInlineEmojiSearch('t'.code, ':'.code, '.'.code, settingsValues))
        assertEquals(true, InputLogic.isStartOfInlineEmojiSearch('t'.code, ':'.code, "🌍".codePoints().asSequence().last(), settingsValues))
        assertEquals(false, InputLogic.isStartOfInlineEmojiSearch('t'.code, ':'.code, 't'.code, settingsValues))
        assertEquals(false, InputLogic.isStartOfInlineEmojiSearch('t'.code, ':'.code, '3'.code, settingsValues))
    }

    @Test fun inlineEmojiSearchString() {
        assertEquals("test", InputLogic.getInlineEmojiSearchString(":test"))
        assertEquals(null, InputLogic.getInlineEmojiSearchString("test"))
        assertEquals("test", InputLogic.getInlineEmojiSearchString(" :test"))
        assertEquals(null, InputLogic.getInlineEmojiSearchString("t:test"))
        assertEquals(null, InputLogic.getInlineEmojiSearchString("6:test"))
        assertEquals("test", InputLogic.getInlineEmojiSearchString("🌍:test"))
        assertEquals("test", InputLogic.getInlineEmojiSearchString(",:test"))
        assertEquals(null, InputLogic.getInlineEmojiSearchString(":test\nt"))
        assertEquals("/48", InputLogic.getInlineEmojiSearchString("2606:127.0.0.1::/48")) // do we want this?
    }

    @Test fun richInputConnectionExtraEndBatchEditDoesNotGoNegative() {
        reset()
        connection.endBatchEdit()
        assertEquals(0, batchEdit)
        connection.beginBatchEdit()
        connection.endBatchEdit()
        connection.endBatchEdit()
        assertEquals(0, batchEdit)
    }

    // ------- helper functions ---------

    // should be called before every test, so the same state is guaranteed
    @BeforeTest
    fun reset() {
        // reset input connection & facilitator
        currentScript = ScriptUtils.SCRIPT_LATIN
        realConnection = null
        text = ""
        batchEdit = 0
        currentInputType = InputType.TYPE_CLASS_TEXT
        lastAddedWord = ""
        learnedWords.clear()
        unlearnedWords.clear()
        dictionaryWords = setOf()
        failingTextReads = 0
        losesComposingText = false
        lateTextReads = 0

        // reset settings
        latinIME.prefs().edit { clear() }

        setText("") // (re)sets selection and composing word
    }

    private fun chainInput(text: String) = text.forEach { input(it.code) }

    private fun input(char: Char) = input(char.code)

    private fun input(codePoint: Int, changesTextBefore: Boolean = false) {
        require(codePoint > 0) { "not a codePoint: $codePoint" }
        val oldBefore = textBeforeCursor
        val oldAfter = textAfterCursor
        val insert = StringUtils.newSingleCodePointString(codePoint)
        val phantomSpaceToInsert = if (spaceState == SpaceState.PHANTOM) " " else ""
        val oldIsAtEnd = !composer.isCursorFrontOrMiddleOfComposingWord

        latinIME.onEvent(Event.createEventForCodePointFromUnknownSource(codePoint))
        handleMessages()

        if (!latinIME.prefs().getString(Settings.PREF_SELECTED_SUBTYPE, "")!!.contains("CombiningRules") // check fails if combiner merges symbols
            && !(codePoint == Constants.CODE_SPACE && oldBefore.lastOrNull() == ' ') // check fails when 2 spaces are converted into a period
            && !latinIME.mInputLogic.mSuggestedWords.mWillAutoCorrect // autocorrect obviously creates inconsistencies
            && !changesTextBefore
            ) {
            if (phantomSpaceToInsert.isEmpty())
                assertEquals(oldBefore + insert, textBeforeCursor)
            else // in some cases autospace might be suppressed
                assert(oldBefore + phantomSpaceToInsert + insert == textBeforeCursor || oldBefore + insert == textBeforeCursor)
        }
        assertEquals(oldAfter, textAfterCursor)
        assertEquals(textBeforeCursor + textAfterCursor, getText())
        if (composer.isComposingWord) // if we're not composing any more cursor is always at the end
            assertEquals(oldIsAtEnd, !composer.isCursorFrontOrMiddleOfComposingWord)
        checkConnectionConsistency()
    }

    private fun functionalKeyPress(keyCode: Int) {
        require(keyCode < 0) { "not a functional key code: $keyCode" }
        latinIME.onEvent(Event.createSoftwareKeypressEvent(Event.NOT_A_CODE_POINT, keyCode, 0, Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE, false))
        handleMessages()
        checkConnectionConsistency()
    }

    // almost the same as codePoint input, but calls different latinIME function
    private fun input(insert: String) {
        val oldBefore = textBeforeCursor
        val oldAfter = textAfterCursor
        val phantomSpaceToInsert = if (spaceState == SpaceState.PHANTOM) " " else ""

        latinIME.onTextInput(insert)
        handleMessages()

        if (phantomSpaceToInsert.isEmpty())
            assertEquals(oldBefore + insert, textBeforeCursor)
        else // in some cases autospace might be suppressed
            assert(oldBefore + phantomSpaceToInsert + insert == textBeforeCursor || oldBefore + insert == textBeforeCursor)
        assert(oldBefore + insert == textBeforeCursor || "$oldBefore $insert" == textBeforeCursor)
        assertEquals(oldAfter, textAfterCursor)
        assertEquals(textBeforeCursor + textAfterCursor, getText())
        checkConnectionConsistency()
    }

    private fun getWordAtCursor() = connection.getWordRangeAtCursor(settingsValues.mSpacingAndPunctuations, currentScript)?.mWord

    private fun setCursorPosition(start: Int, end: Int = start, weirdTextField: Boolean = false) {
        val ei = EditorInfo()
        ei.inputType = currentInputType
        ei.initialSelStart = start
        ei.initialSelEnd = end
        // imeOptions should not matter

        // adjust text in inputConnection first, otherwise fixLyingCursorPosition will move cursor
        // to the end of the text
        val fullText = textBeforeCursor + selectedText + textAfterCursor
        assertEquals(fullText, getText())

        // need to update ic before, otherwise when reloading text cache from ic, ric will load wrong text before cursor
        val oldStart = selectionStart
        val oldEnd = selectionEnd
        selectionStart = start
        selectionEnd = end
        assertEquals(fullText, textBeforeCursor + selectedText + textAfterCursor)

        latinIME.onUpdateSelection(oldStart, oldEnd, start, end, composingStart, composingEnd)
        handleMessages()

        if (weirdTextField) {
            latinIME.mHandler.onStartInput(ei, true) // essentially does nothing
            latinIME.mHandler.onStartInputView(ei, true) // does the thing
            handleMessages()
        }

        assertEquals(fullText, getText())
        assertEquals(start, selectionStart)
        assertEquals(end, selectionEnd)
        checkConnectionConsistency()
    }

    // assumes we have nothing selected
    private fun getCursorPosition(): Int {
        assertEquals(cursor, connection.expectedSelectionStart)
        assertEquals(cursor, connection.expectedSelectionEnd)
        return cursor
    }

    // just sets the text and starts input so connection it set up correctly
    private fun setText(newText: String) {
        text = newText
        selectionStart = newText.length
        selectionEnd = selectionStart
        composingStart = -1
        composingStart = -1

        // we need to start input to notify that something changed
        // restarting is false, so this is seen as a new text field
        val ei = EditorInfo()
        ei.inputType = currentInputType
        latinIME.mHandler.onStartInput(ei, false)
        latinIME.mHandler.onStartInputView(ei, false)
        handleMessages() // this is important so the composing span is set correctly
        checkConnectionConsistency()
    }

    private fun startDictation(state: VoiceInputManager.State = VoiceInputManager.State.RECORDING): VoiceInputManager {
        val voice = LatinIME::class.java.getDeclaredField("mVoiceInputManager").apply { isAccessible = true }.get(latinIME) as VoiceInputManager
        voice.onRecorderStarted()
        if (state != VoiceInputManager.State.RECORDING) {
            fun set(name: String, value: Any?) =
                VoiceInputManager::class.java.getDeclaredField(name).apply { isAccessible = true }.set(voice, value)
            set("transcriptionEditorSessionId", latinIME.editorSessionId)
            set("state", state)
        }
        return voice
    }

    // the calls of InputMethodService.resetStateForNewConfiguration: no finish call, and the view
    // starts with restarting = false
    private fun rotate() {
        val ei = EditorInfo()
        ei.inputType = currentInputType
        ei.initialSelStart = selectionStart
        ei.initialSelEnd = selectionEnd
        latinIME.mHandler.startOrientationChanging()
        latinIME.mHandler.onStartInput(ei, true)
        latinIME.mHandler.onStartInputView(ei, false)
        handleMessages()
    }

    // the app restarts the input of the view that already has the focus
    private fun restartInput() {
        val ei = EditorInfo()
        ei.inputType = currentInputType
        latinIME.mHandler.onStartInput(ei, true)
        latinIME.mHandler.onStartInputView(ei, true)
        handleMessages()
    }

    // like selecting a suggestion from strip
    private fun pickSuggestion(suggestion: String) {
        val info = SuggestedWordInfo(suggestion, "", 0, 0, null, 0, 0)
        latinIME.pickSuggestionManually(info)
        checkConnectionConsistency()
    }

    // only works when autocorrect is on, separator after word is required
    private fun getAutocorrectedWithSpaceAfter(suggestion: String, typedWord: String?) =
        getAutocorrectedWithSeparatorAfter(suggestion, typedWord, ' ')

    private fun getAutocorrectedWithSeparatorAfter(suggestion: String, typedWord: String?, separator: Char) {
        val info = SuggestedWordInfo(suggestion, "", 0, 0, null, 0, 0)
        val typedInfo = SuggestedWordInfo(typedWord, "", 0, 0, null, 0, 0)
        val sw = SuggestedWords(ArrayList(listOf(typedInfo, info)), null, typedInfo, false, true, false, 0, 0)
        latinIME.mInputLogic.setSuggestedWords(sw) // this prepares for autocorrect
        input(separator.code, changesTextBefore = true)
        checkConnectionConsistency()
    }

    private fun glideTypingInput(word: String) {
        val info = SuggestedWordInfo(word, "", 0, 0, null, 0, 0)
        val sw = SuggestedWords(ArrayList(listOf(info)), null, info, true, false, false, 0, 0)
        latinIME.mInputLogic.onUpdateTailBatchInputCompleted(settingsValues, sw, KeyboardSwitcher.getInstance())
    }

    private fun checkConnectionConsistency() {
        // RichInputConnection only has composing text up to cursor, but InputConnection has full composing text
        val expectedConnectionComposingText = if (composingStart == -1 || composingEnd == -1) ""
        else text.substring(composingStart, min(composingEnd, selectionEnd))
        assert(composingText.startsWith(expectedConnectionComposingText))
        // RichInputConnection only returns text up to cursor
        val textBeforeComposingText = if (composingStart == -1) textBeforeCursor else text.substring(0, composingStart)

        println("consistency: $selectionStart, ${connection.expectedSelectionStart}, $selectionEnd, ${connection.expectedSelectionEnd}, $textBeforeComposingText, " +
                "$connectionTextBeforeComposingText, $composingText, $connectionComposingText, $textBeforeCursor, ${connection.getTextBeforeCursor(textBeforeCursor.length, 0)}" +
                ", $textAfterCursor, ${connection.getTextAfterCursor(textAfterCursor.length, 0)}")
        assertEquals(selectionStart, connection.expectedSelectionStart)
        assertEquals(selectionEnd, connection.expectedSelectionEnd)
        assertEquals(textBeforeComposingText, connectionTextBeforeComposingText)
        assertEquals(expectedConnectionComposingText, connectionComposingText)
        assertEquals(textBeforeCursor, connection.getTextBeforeCursor(textBeforeCursor.length, 0).toString())
        assertEquals(textAfterCursor, connection.getTextAfterCursor(textAfterCursor.length, 0).toString())
    }

    private fun getText() =
        connection.getTextBeforeCursor(100, 0).toString() + (connection.getSelectedText(0) ?: "") + connection.getTextAfterCursor(100, 0)

    private fun setInputType(inputType: Int) {
        // set text to actually apply input type
        currentInputType = inputType
        setText(text)
    }

    // always need to handle messages for proper simulation
    private fun handleMessages(withDelayed: Boolean = true) {
        while (messages.isNotEmpty()) {
            latinIME.mHandler.handleMessage(messages.first())
            messages.removeAt(0)
        }
        if (!withDelayed) return
        while (delayedMessages.isNotEmpty()) {
            val msg = delayedMessages.first()
            if (msg.what != 2) // MSG_UPDATE_SUGGESTION_STRIP, we want to ignore it because it's irrelevant and has a 500 ms timeout
                latinIME.mHandler.handleMessage(delayedMessages.first())
            delayedMessages.removeAt(0)
            // delayed messages may post further messages, handle before next delayed message
            while (messages.isNotEmpty()) {
                latinIME.mHandler.handleMessage(messages.first())
                messages.removeAt(0)
            }
        }
        assertEquals(0, messages.size)
        assertEquals(0, delayedMessages.size)
    }

}

private var currentInputType = InputType.TYPE_CLASS_TEXT
private var currentScript = ScriptUtils.SCRIPT_LATIN
private val messages = mutableListOf<Message>() // for latinIME / ShadowInputMethodService
private val delayedMessages = mutableListOf<Message>() // for latinIME / ShadowInputMethodService
// inputconnection stuff
// How many upcoming text reads should fail, i.e. how long the connection stays inert (see ic below)
private var failingTextReads = 0
// a field that takes only committed text
private var losesComposingText = false
// so many reads get the text without its last character
private var lateTextReads = 0
private var batchEdit = 0
// used instead of the simulated field below
private var realConnection: InputConnection? = null
private const val noSuggestionsField = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
private var text = ""
private var selectionStart = 0
private var selectionEnd = 0
private var composingStart = -1
private var composingEnd = -1
// convenience for access
private val textBeforeCursor get() = text.substring(0, selectionStart)
private val textAfterCursor get() = text.substring(selectionEnd)
private val selectedText get() = text.substring(selectionStart, selectionEnd)
private val cursor get() = if (selectionStart == selectionEnd) selectionStart else -1

// composingText should return everything, but RichInputConnection.mComposingText only returns up to cursor
private val composingText get() = if (composingStart == -1 || composingEnd == -1) ""
    else text.substring(composingStart, composingEnd)

// essentially this is the text field we're editing in
private val ic = object : InputConnection {
    // pretty clear (though this may be slow depending on the editor)
    // bad return value here is likely the cause for that weird bug improved/fixed by fixIncorrectLength
    override fun getTextBeforeCursor(p0: Int, p1: Int): CharSequence? {
        // Simulate the inert-connection window: the framework hands back a non-null InputConnection
        // whose text reads return null, which is what makes resetCachesUponCursorMove fail.
        if (failingTextReads > 0) {
            failingTextReads--
            return null
        }
        if (lateTextReads > 0 && p0 == 1) {
            lateTextReads--
            return textBeforeCursor.dropLast(1).takeLast(p0)
        }
        return textBeforeCursor.takeLast(p0)
    }
    // pretty clear (though this may be slow depending on the editor)
    override fun getTextAfterCursor(p0: Int, p1: Int): CharSequence = textAfterCursor.take(p0)
    // pretty clear
    override fun getSelectedText(p0: Int): CharSequence? = if (selectionStart == selectionEnd) null
        else text.substring(selectionStart, selectionEnd)
    // inserts text at cursor (right?), and sets it as composing text
    // this REPLACES currently composing text (even if at a different position)
    // moves the cursor: positive means relative to composing text start, negative means relative to start
    override fun setComposingText(newText: CharSequence, cursor: Int): Boolean {
        if (losesComposingText) return true
        return replaceComposingText(newText, cursor)
    }
    private fun replaceComposingText(newText: CharSequence, cursor: Int): Boolean {
        // first remove the composing text if any
        if (composingStart != -1 && composingEnd != -1)
            text = text.substring(0, composingStart) + text.substring(composingEnd)
        else // no composing span active, we should remove selected text
            if (selectionStart != selectionEnd) {
                text = textBeforeCursor + textAfterCursor
                selectionEnd = selectionStart
            }
        // then set the new text at old composing start
        // if no composing start, set it at cursor position
        val insertStart = if (composingStart == -1) selectionStart else composingStart
        text = text.substring(0, insertStart) + newText + text.substring(insertStart)
        composingStart = insertStart
        composingEnd = insertStart + newText.length
        // the cursor -1 is not clear in documentation, but
        // "So a value of 1 will always advance you to the position after the full text being inserted"
        // means that 1 must be composingEnd
        selectionStart = if (cursor > 0) composingEnd + cursor - 1
            else -cursor
        selectionEnd = selectionStart
        // todo: this should call InputMethodManager#updateSelection(View, int, int, int, int)
        //  but only after batch edit has ended
        //  this is not used in RichInputMethodManager, but probably ends up in LatinIME.onUpdateSelection
        //  -> DO IT (though it will likely only trigger that belatedSelectionUpdate thing, it might be relevant)
        return true
    }
    override fun setComposingRegion(p0: Int, p1: Int): Boolean {
        println("setComposingRegion, $p0, $p1")
        composingStart = p0
        composingEnd = p1
        return true // never checked
    }
    // sets composing text empty, but doesn't change actual text
    override fun finishComposingText(): Boolean {
        composingStart = -1
        composingEnd = -1
        return true // always true
    }
    // as per documentation: "This behaves like calling setComposingText(text, newCursorPosition) then finishComposingText()"
    override fun commitText(p0: CharSequence, p1: Int): Boolean {
        replaceComposingText(p0, p1)
        finishComposingText()
        return true // whether we added the text
    }
    // just tells the text field that we add many updated, and that the editor should not
    // send status updates until batch edit ended (not actually used for this simulation)
    override fun beginBatchEdit(): Boolean {
        ++batchEdit
        return true // always true
    }
    // end a batch edit, but maybe there are multiple batch edits happening
    override fun endBatchEdit(): Boolean {
        if (batchEdit > 0)
            return --batchEdit == 0
        return false // returns true if there is still a batch edit ongoing
    }
    // should notify about cursor info containing composing text, selection, ...
    // todo: maybe that could be interesting, implement it?
    override fun requestCursorUpdates(p0: Int): Boolean {
        // we call this, but don't have onUpdateCursorAnchorInfo overridden in latinIME, so it does nothing
        // also currently we don't care about the return value
        return false
    }
    override fun setSelection(p0: Int, p1: Int): Boolean {
        selectionStart = p0
        selectionEnd = p1
        // todo: call InputMethodService.onUpdateSelection(int, int, int, int, int, int), but only after batch edit is done!
        return true
    }
    // delete beforeLength before cursor position, and afterLength after cursor position
    // chars, not codepoints or glyphs
    // todo: may delete only one half of a surrogate pair, but this should be avoided by RichInputConnection (maybe throw error)
    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        // delete only before or after selection
        text = textBeforeCursor.substring(0, textBeforeCursor.length - beforeLength) +
                text.substring(selectionStart, selectionEnd) +
                textAfterCursor.substring(afterLength)

        // if parts of the composing span are deleted, shorten the span (set end to shorter)
        if (selectionStart <= composingStart) {
            composingStart -= beforeLength // is this correct?
            composingEnd -= beforeLength
        } else if (selectionStart <= composingEnd) {
            composingEnd -= beforeLength // is this correct?
        }
        if (selectionEnd <= composingStart) {
            composingStart -= afterLength
            composingEnd -= afterLength
        } else if (selectionEnd <= composingEnd) {
            composingEnd -= afterLength
        }
        // update selection
        selectionStart -= beforeLength
        selectionEnd -= beforeLength
        return true
    }
    override fun sendKeyEvent(p0: KeyEvent): Boolean {
        if (p0.action != KeyEvent.ACTION_DOWN) return true // only change the text on key down, like RichInputConnection does
        if (p0.keyCode == KeyEvent.KEYCODE_DEL) {
            if (selectionEnd == 0) return true // nothing to delete
            if (selectedText.isEmpty()) {
                text = text.substring(0, selectionStart - 1) + text.substring(selectionEnd)
                selectionStart -= 1
            } else {
                text = text.substring(0, selectionStart) + text.substring(selectionEnd)
            }
            selectionEnd = selectionStart
            return true
        }
        val textToAdd = when (p0.keyCode) {
            KeyEvent.KEYCODE_ENTER -> "\n"
            KeyEvent.KEYCODE_DEL -> null
            KeyEvent.KEYCODE_UNKNOWN -> p0.characters
            else -> StringUtils.newSingleCodePointString(p0.unicodeChar)
        }
        if (textToAdd != null) {
            text = text.substring(0, selectionStart) + textToAdd + text.substring(selectionEnd)
            selectionStart += textToAdd.length
            selectionEnd = selectionStart
            composingStart = -1
            composingEnd = -1
        }
        return true
    }
    // implementation is only to work with getTextBeforeCursorAndDetectLaggyConnection
    override fun getExtractedText(p0: ExtractedTextRequest?, p1: Int): ExtractedText {
        return ExtractedText().also {
            it.startOffset = 0
            it.selectionStart = selectionStart
            it.selectionEnd = selectionEnd
        }
    }
    // only effect is flashing, so whatever...
    override fun commitCorrection(p0: CorrectionInfo?): Boolean = true
    // implement only when necessary
    override fun getCursorCapsMode(p0: Int): Int = TODO("Not yet implemented")
    override fun deleteSurroundingTextInCodePoints(p0: Int, p1: Int): Boolean = TODO("Not yet implemented")
    override fun commitCompletion(p0: CompletionInfo?): Boolean = TODO("Not yet implemented")
    override fun performEditorAction(p0: Int): Boolean = TODO("Not yet implemented")
    override fun performContextMenuAction(p0: Int): Boolean = TODO("Not yet implemented")
    override fun clearMetaKeyStates(p0: Int): Boolean = TODO("Not yet implemented")
    override fun reportFullscreenMode(p0: Boolean): Boolean = TODO("Not yet implemented")
    override fun performPrivateCommand(p0: String?, p1: Bundle?): Boolean = TODO("Not yet implemented")
    override fun getHandler(): Handler = TODO("Not yet implemented")
    override fun closeConnection() = TODO("Not yet implemented")
    override fun commitContent(p0: InputContentInfo, p1: Int, p2: Bundle?): Boolean = TODO("Not yet implemented")
}

// Shadows are handled by Robolectric. @Implementation overrides built-in functionality.
// This is used for avoiding crashes (LocaleManagerCompat, InputMethodManager, KeyboardSwitcher)
// and for simulating system stuff (InputMethodService for controlling the InputConnection, which
// more or less is the contents of the text field), and for setting the current script in
// KeyboardSwitcher without having to care about InputMethodSubtypes

// could also extend LatinIME, it's not final anyway
@Implements(InputMethodService::class)
class ShadowInputMethodService {
    @Implementation
    fun getCurrentInputEditorInfo() = EditorInfo().apply {
        inputType = currentInputType
        // anything else?
    }
    @Implementation
    fun getCurrentInputConnection() = realConnection ?: ic
    @Implementation
    fun isInputViewShown() = true // otherwise selection updates will do nothing
}

@Implements(Handler::class)
class ShadowHandler {
    @Implementation
    fun sendMessage(message: Message) {
        messages.add(message)
    }
    @Implementation
    fun sendMessageDelayed(message: Message, delay: Long) {
        delayedMessages.add(message)
    }
}

@Implements(KeyboardSwitcher::class)
class ShadowKeyboardSwitcher {
    @Implementation
    // basically only needed for null check
    fun getMainKeyboardView(): MainKeyboardView = Mockito.mock(MainKeyboardView::class.java)
    @Implementation
    // only affects view
    fun setKeyboard(keyboardId: Int, toggleState: KeyboardSwitcher.KeyboardSwitchState) = Unit
    @Implementation
    // only affects view
    fun setOneHandedModeEnabled(enabled: Boolean) = Unit
    @Implementation
    fun getCurrentKeyboardScript() = currentScript
}

@Implements(DictionaryFacilitatorImpl::class)
class ShadowFacilitator2 {
    @Implementation
    fun addToUserHistory(suggestion: String, wasAutoCapitalized: Boolean,
                         ngramContext: NgramContext, timeStampInSeconds: Long,
                         blockPotentiallyOffensive: Boolean) {
        lastAddedWord = suggestion
        learnedWords += suggestion
    }
    @Implementation
    fun unlearnFromUserHistory(word: String, ngramContext: NgramContext, timeStampInSeconds: Long, eventType: Int) {
        unlearnedWords += word
        learnedWords -= word
    }
    @Implementation
    fun hasAtLeastOneInitializedMainDictionary() = dictionaryWords != null
    @Implementation
    fun isInMainDictionary(word: String) = word in dictionaryWords!!
    companion object {
        var lastAddedWord = ""
        val unlearnedWords = mutableListOf<String>()
        val learnedWords = mutableListOf<String>() // without the unlearned ones
        var dictionaryWords: Set<String>? = setOf() // null without a main dictionary
    }
}
