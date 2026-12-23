// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.voice.OpenRouterClient.Companion.KEY_ENDPOINT
import helium314.keyboard.latin.voice.OpenRouterClient.Companion.PAYPERQ_AUDIO_MODELS_ENDPOINT
import helium314.keyboard.latin.voice.OpenRouterClient.Companion.ZDR_ENDPOINT
import helium314.keyboard.settings.preferences.parseApiKeys
import helium314.keyboard.settings.screens.probeApiKey
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * No API key may reach a log line or an exception text, for every path that sends a key or prints
 * a response. Debug builds log more than release builds, and unit tests run the debug build, so
 * these are the stricter conditions. ModelDownloaderTest has the same checks for the Hugging Face
 * token.
 */
@RunWith(RobolectricTestRunner::class)
class SecretRedactionTest {

    @get:Rule val tmp = TemporaryFolder()

    private val key = "not-a-real-key-7f3a"
    private val userText = "see you at the clinic"

    /** Passes a length check, but no HTTP stack accepts it in a header. */
    private val badKey = "not-a-real-key-\u00e4-7f3a"

    /** What a provider can send back: our header, the key in more than one place, and the user's text. */
    private val echo: (FakeHttpConnection) -> String = { c ->
        """{"error":{"code":"$key","message":"Bad key $key","metadata":{"flagged_input":"$userText"},"request":{"Authorization":"${c.headers["Authorization"]}","api_key":"$key"}}}"""
    }

    @BeforeTest fun clearLogs() {
        Log.clearForTests()
        ShadowLog.clear()
    }

    private fun assertNoSecretLogged() {
        val lines = Log.getLog().map { it.toString() } +
            Log.getLogForExport() +
            ShadowLog.getLogs().map { "${it.msg}\n${it.throwable?.stackTraceToString()}" }
        lines.forEach { assertNoSecret(it) }
    }

    private fun assertNoSecret(text: String) {
        assertFalse("7f3a" in text, "the key is in: $text")
        assertFalse(userText in text, "the text of the user is in: $text")
    }

    /** Only the lines of the client: a thread that another test left behind can write to the same log. */
    private fun clientLog() = Log.getLog().filter { it.tag == "OpenRouterClient" }.map { it.message }

    private fun audio(): File = tmp.newFile().apply { writeBytes(ByteArray(64)) }

    private fun client(
        provider: AiProvider,
        mode: VoiceTranscriptionMode,
        model: String,
        apiKey: String,
        open: (String) -> HttpURLConnection,
    ) = OpenRouterClient(
        apiKey = apiKey,
        model = model,
        systemPrompt = "prompt",
        runtimeInstruction = null,
        provider = provider,
        transcriptionMode = mode,
        openConnection = open,
    )

    /** Every request the client can send, by the endpoint it must reach. */
    private fun requests(apiKey: String, open: (String) -> HttpURLConnection): Map<String, () -> String> = mapOf(
        "text over OpenRouter" to {
            client(AiProvider.OPENROUTER, VoiceTranscriptionMode.CHAT_AUDIO, "a/b", apiKey, open).fixText("text")
        },
        "text over PayPerQ" to {
            client(AiProvider.PAYPERQ, VoiceTranscriptionMode.CHAT_AUDIO, "a/b", apiKey, open).fixText("text")
        },
        "audio in a chat request" to {
            client(AiProvider.OPENROUTER, VoiceTranscriptionMode.CHAT_AUDIO, "a/b", apiKey, open).transcribe(audio())
        },
        "OpenRouter transcription" to {
            client(AiProvider.OPENROUTER, VoiceTranscriptionMode.OPENROUTER_STT, "a/b", apiKey, open).transcribe(audio())
        },
        "PayPerQ transcription" to {
            client(AiProvider.PAYPERQ, VoiceTranscriptionMode.CHAT_AUDIO, "model", apiKey, open).transcribe(audio())
        },
    )

    @Test
    fun anErrorBodyIsNotLogged() {
        requests(key) { FakeHttpConnection(it, 403, echo) }.forEach { (name, send) ->
            Log.clearForTests()
            val e = assertFailsWith<OpenRouterException>(name) { send() }
            assertEquals("API error: 403", e.message, name)
            // Without this line the test would also pass when nothing is logged at all.
            assertEquals(listOf("API error 403, code none"), clientLog(), name)
            assertNoSecretLogged()
        }
    }

    @Test
    fun theErrorCodeIsLoggedWhenItIsANumberOrAName() {
        mapOf(
            """{"error":{"code":403,"message":"$key"}}""" to "403",
            """{"error":{"code":"invalid_api_key","message":"$key"}}""" to "invalid_api_key",
            """{"error":{"code":"$userText"}}""" to "none",
            "<html>$key</html>" to "none",
        ).forEach { (body, code) ->
            Log.clearForTests()
            val send = requests(key) { FakeHttpConnection(it, 401, { body }) }.values.first()
            assertFailsWith<OpenRouterException> { send() }
            assertEquals(listOf("API error 401, code $code"), clientLog(), body)
        }
    }

    @Test
    fun aNetworkErrorThatQuotesTheRequestIsNotPassedOn() {
        requests(key) { url ->
            FakeHttpConnection(url, onConnect = { throw IOException("failed: $url ${it.headers}") })
        }.forEach { (name, send) ->
            val e = assertFailsWith<OpenRouterException>(name) { send() }
            assertNoSecret(e.stackTraceToString())
            assertNoSecretLogged()
        }
    }

    @Test
    fun aKeyThatNoHeaderAcceptsFailsBeforeTheRequestIsBuilt() {
        requests(badKey) { FakeHttpConnection(it) }.forEach { (name, send) ->
            val e = assertFailsWith<OpenRouterException>(name) { send() }
            assertNoSecret(e.stackTraceToString())
            assertNoSecretLogged()
        }
    }

    /** Fails at [failing] and answers 200 before it, so each probe of the chain is reached once. */
    private fun probe(provider: AiProvider, failing: String, apiKey: String): List<String> {
        val opened = mutableListOf<String>()
        probeApiKey(provider, apiKey, "some/custom-model", useZdr = true) { url ->
            opened += url
            if (url == failing) FakeHttpConnection(url, onConnect = { throw IOException("failed: $url ${it.headers}") })
            else FakeHttpConnection(url, 200)
        }
        return opened
    }

    @Test
    fun noKeyProbeLogsTheKeyWhenTheRequestFails() {
        val modelEndpoint = OpenRouterClient.modelEndpointUrl("some", "custom-model")
        listOf(
            AiProvider.OPENROUTER to KEY_ENDPOINT,
            AiProvider.OPENROUTER to modelEndpoint,
            AiProvider.OPENROUTER to ZDR_ENDPOINT,
            AiProvider.PAYPERQ to PAYPERQ_AUDIO_MODELS_ENDPOINT,
        ).forEach { (provider, failing) ->
            Log.clearForTests()
            assertEquals(failing, probe(provider, failing, key).last())
            assertTrue(Log.getLog().any { "probe failed" in it.message }, "$failing logged nothing")
            assertNoSecretLogged()
        }
    }

    @Test
    fun aKeyThatNoHeaderAcceptsGivesAProbeResultAndNoCrash() {
        listOf(AiProvider.OPENROUTER, AiProvider.PAYPERQ).forEach { provider ->
            Log.clearForTests()
            probeApiKey(provider, badKey, "some/custom-model", useZdr = false) { FakeHttpConnection(it) }
            assertTrue(Log.getLog().any { "probe failed" in it.message }, "$provider logged nothing")
            assertNoSecretLogged()
        }
    }

    @Test
    fun malformedKeysInABackupAreNotQuoted() {
        val e = assertFailsWith<IllegalArgumentException> { parseApiKeys("""{"openrouter_api_key": $key}""") }
        assertNoSecret(e.stackTraceToString())
    }

    @Test
    fun aReleaseBuildLogsOnlyTheClassOfAnException() {
        val e = IllegalArgumentException("Unexpected char in Authorization value: Bearer $key", IOException(key))
        assertEquals("failed: java.lang.IllegalArgumentException", Log.withDetail("failed", e, debug = false))
    }
}
