// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import helium314.keyboard.latin.R
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The first-use on-device model load used to be indistinguishable from a warm run: one state, one
 * static "Fixing…" label. These pin the two decisions that separate them, plus the "the model gave
 * the text back unchanged" rule that used to reach the user as a Replace offer with an empty diff.
 */
class TextFixStateMachineTest {

    @Test
    fun onDeviceRequestsStartInPreparing() {
        assertEquals(TextFixManager.State.PREPARING, TextFixManager.initialWorkingState(AiProvider.LOCAL))
    }

    @Test
    fun cloudRequestsSkipPreparingBecauseThereIsNothingToLoad() {
        assertEquals(TextFixManager.State.WORKING, TextFixManager.initialWorkingState(AiProvider.OPENROUTER))
        assertEquals(TextFixManager.State.WORKING, TextFixManager.initialWorkingState(AiProvider.PAYPERQ))
    }

    @Test
    fun preparingAndWorkingAreDistinctStatesAndNeitherIsIdle() {
        val states = TextFixManager.State.entries.toSet()
        assertTrue(TextFixManager.State.PREPARING in states)
        assertTrue(TextFixManager.State.WORKING in states)
        assertEquals(3, states.size)
    }

    @Test
    fun anEchoedInputIsNoChange() {
        assertTrue(TextFixManager.isNoChange("the quick brown fox", "the quick brown fox"))
        assertTrue(TextFixManager.isNoChange("  hello  ", "hello"))
    }

    @Test
    fun aRealEditIsNotNoChange() {
        assertFalse(TextFixManager.isNoChange("teh quick brown fox", "the quick brown fox"))
        // Whitespace inside the text is a change: re-spacing is a fix the user asked for.
        assertFalse(TextFixManager.isNoChange("hello  world", "hello world"))
    }

    @Test
    fun aReplyLongerThanTheInputLimitIsOfferedWhole() {
        // The longest accepted input is 10000 characters, and a correction usually adds a few.
        assertNull(TextFixManager.proposalErrorResId("a".repeat(10_000), "a".repeat(10_500)))
    }

    @Test
    fun aReplyOverTheLimitIsAnErrorAndNotACutProposal() {
        assertEquals(
            R.string.ai_error_result_too_long,
            TextFixManager.proposalErrorResId("a".repeat(10_000), "a".repeat(20_001)),
        )
    }

    @Test
    fun aBlankOrUnchangedReplyIsNotOffered() {
        assertEquals(R.string.text_fix_error_empty, TextFixManager.proposalErrorResId("text", " \n"))
        assertEquals(R.string.text_fix_no_change_needed, TextFixManager.proposalErrorResId("text ", "text"))
        assertNull(TextFixManager.proposalErrorResId("teh", "the"))
    }

    @Test
    fun anOutOfMemoryFailureHandsTheOnDeviceModelBack() {
        // The ~1 GB handle survives the failed request, so a retry would allocate against the same
        // held gigabyte. The wrapped form is what a native load failure actually arrives as.
        assertTrue(TextFixManager.shouldReleaseLocalModel(OutOfMemoryError()))
        assertTrue(TextFixManager.shouldReleaseLocalModel(RuntimeException(OutOfMemoryError())))
    }

    @Test
    fun anOrdinaryFailureKeepsTheOnDeviceModelLoaded() {
        assertFalse(TextFixManager.shouldReleaseLocalModel(java.io.IOException("no network")))
    }
}
