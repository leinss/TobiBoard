// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.App
import helium314.keyboard.latin.R
import helium314.keyboard.latin.voice.local.LocalModelLoadException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the error-message mapping in [safeUserFacingError]. The on-device engine distinguishes
 * "model not downloaded" (handled by the preflight → Settings navigation) from "files present but
 * the native handle failed to load" ([LocalModelLoadException]); the latter must surface a distinct
 * re-download hint rather than the generic "Text fix failed" fallback.
 */
@RunWith(RobolectricTestRunner::class)
class SafeUserFacingErrorTest {

    private val context get() = ApplicationProvider.getApplicationContext<App>()

    @Test
    fun localModelLoadExceptionMapsToTheReDownloadHintNotTheGenericFallback() {
        val message = safeUserFacingError(
            context,
            LocalModelLoadException(RuntimeException("corrupt .task")),
            R.string.text_fix_error_failed,
        )
        assertEquals(context.getString(R.string.text_fix_error_local_load_failed), message)
    }

    @Test
    fun localModelLoadExceptionMapsToTheReDownloadHintOnTheVoiceSttPathToo() {
        // The on-device STT engine (LocalSherpaEngine) now throws LocalModelLoadException when the
        // native recognizer fails to build; with the voice fallback resId it must still surface the
        // actionable re-download hint, not the generic "Transcription failed".
        val message = safeUserFacingError(
            context,
            LocalModelLoadException(RuntimeException("recognizer init failed")),
            R.string.voice_error_transcription_failed,
        )
        assertEquals(context.getString(R.string.text_fix_error_local_load_failed), message)
    }

    @Test
    fun unrecognisedExceptionFallsBackToTheProvidedResId() {
        // A bare IOException (e.g. the not-downloaded race) must NOT be mapped to the load-failed
        // hint — it falls back to the generic resId so the mapping stays narrow.
        val message = safeUserFacingError(context, IOException("boom"), R.string.text_fix_error_failed)
        assertEquals(context.getString(R.string.text_fix_error_failed), message)
    }

    @Test
    fun anErrorMapsToTheGenericFallbackSoTheCrashGuardHasSomethingToShow() {
        // TextFixManager catches Throwable, not Exception: the on-device engine allocates roughly a
        // gigabyte over JNI and an OutOfMemoryError used to unwind out of the coroutine and kill the
        // IME process. The widened catch is only useful if there is a message for it.
        assertEquals(
            context.getString(R.string.text_fix_error_failed),
            safeUserFacingError(context, OutOfMemoryError("engine"), R.string.text_fix_error_failed),
        )
    }

    private fun messageFor(status: Int, body: String = "") = safeUserFacingError(
        context, OpenRouterException("API error: $status", status, errorBody = body), R.string.text_fix_error_failed)

    @Test
    fun aProviderStatusTellsTheUserWhatToDoInsteadOfTheRawCode() {
        mapOf(
            401 to R.string.ai_error_bad_key,
            402 to R.string.ai_error_out_of_credit,
            403 to R.string.ai_error_key_not_allowed,
            404 to R.string.ai_error_model_not_found,
            429 to R.string.voice_error_rate_limited,
            503 to R.string.ai_error_provider_down,
            OpenRouterClient.STATUS_ANSWER_CUT to R.string.ai_error_answer_cut,
            OpenRouterClient.STATUS_NO_ZDR_ROUTE to R.string.ai_error_no_private_provider,
        ).forEach { (status, resId) -> assertEquals(context.getString(resId), messageFor(status), "$status") }
    }

    @Test
    fun aDataPolicyRefusalIsNotReportedAsAMissingModel() {
        assertEquals(
            context.getString(R.string.ai_error_no_private_provider),
            messageFor(404, "No endpoints found matching your data policy"),
        )
    }

    @Test
    fun onlyAModerationRefusalSaysThatTheContentWasRefused() {
        val refused = context.getString(R.string.ai_error_refused_content)
        val notAllowed = context.getString(R.string.ai_error_key_not_allowed)
        mapOf(
            """{"error":{"code":403,"message":"x","metadata":{"reasons":["violence"],"flagged_input":"some te...","provider_name":"p"}}}""" to refused,
            """{"error":{"code":403,"message":"Key limit exceeded (monthly limit)."}}""" to notAllowed,
            """{"error":{"code":403,"message":"x","metadata":{"provider_name":"p"}}}""" to notAllowed,
            """{"error":"forbidden"}""" to notAllowed,
            "<html>reasons</html>" to notAllowed,
        ).forEach { (body, message) -> assertEquals(message, messageFor(403, body), body) }
    }

    @Test
    fun aStatusWithoutATextKeepsItsMessage() {
        assertEquals("API error: 418", messageFor(418))
    }
}
