// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Exercises the response-parsing layer of the transcription pipeline — the step between
 * "transcribe" and "insert". Runs under Robolectric so the real org.json is available.
 */
@RunWith(RobolectricTestRunner::class)
class OpenRouterParsingTest {

    private val client = OpenRouterClient(
        apiKey = "unused",
        model = "unused/unused",
        systemPrompt = "unused",
        runtimeInstruction = null,
    )

    @Test
    fun parsesTotalTokens() {
        assertEquals(1234, client.parseTotalTokens(JSONObject("""{"usage":{"total_tokens":1234}}""")))
    }

    @Test
    fun fallsBackToPromptPlusCompletionTokens() {
        assertEquals(15, client.parseTotalTokens(JSONObject("""{"usage":{"prompt_tokens":10,"completion_tokens":5}}""")))
    }

    @Test
    fun missingUsageIsZeroTokens() {
        assertEquals(0, client.parseTotalTokens(JSONObject("{}")))
    }

    @Test
    fun parseContentReturnsMessageAndRecordsTokens() {
        val body = """{"usage":{"total_tokens":42},"choices":[{"message":{"content":"Hello there"}}]}"""
        assertEquals("Hello there", client.parseContent(body))
        assertEquals(42, client.lastResponseTokens)
    }

    private fun answer(finishReason: String) =
        """{"choices":[{"finish_reason":"$finishReason","message":{"content":"Hello th"}}]}"""

    @Test
    fun anAnswerThatStoppedEarlyDoesNotReplaceTheText() {
        val cut = assertThrows(OpenRouterException::class.java) { client.parseContent(answer("length"), replacesText = true) }
        assertEquals(OpenRouterClient.STATUS_ANSWER_CUT, cut.statusCode)
        val filtered = assertThrows(OpenRouterException::class.java) { client.parseContent(answer("content_filter"), replacesText = true) }
        assertEquals(OpenRouterClient.STATUS_CONTENT_FILTER, filtered.statusCode)
    }

    @Test
    fun aProviderErrorAfterAPartOfTheAnswerDoesNotReplaceTheText() {
        val error = """{"code":503,"message":"x"}"""
        val partial = """"message":{"content":"Hello th"}"""
        mapOf(
            """{"choices":[{"finish_reason":"error","error":$error,$partial}]}""" to 503,
            """{"choices":[{"finish_reason":"stop","error":$error,$partial}]}""" to 503,
            """{"error":$error,"choices":[{"finish_reason":"stop",$partial}]}""" to 503,
            answer("error") to 502, // no error object, so no code
        ).forEach { (body, status) ->
            val e = assertThrows(body, OpenRouterException::class.java) { client.parseContent(body, replacesText = true) }
            assertEquals(body, status, e.statusCode)
        }
    }

    @Test
    fun anErrorWithoutAnAnswerKeepsItsCode() {
        val e = assertThrows(OpenRouterException::class.java) {
            client.parseContent("""{"error":{"code":402,"message":"x"}}""")
        }
        assertEquals(402, e.statusCode)
    }

    @Test
    fun anErrorThatIsNullIsNoError() {
        val body = """{"error":null,"choices":[{"error":null,"finish_reason":"stop","message":{"content":"Hello"}}]}"""
        assertEquals("Hello", client.parseContent(body, replacesText = true))
    }

    @Test
    fun aNullContentIsNotTheWordNull() {
        assertEquals("", client.extractMessageText(JSONObject("""{"content":null}""")))
    }

    @Test
    fun aCompleteAnswerReplacesTheText() {
        assertEquals("Hello th", client.parseContent(answer("stop"), replacesText = true))
    }

    @Test
    fun aDictationThatStoppedEarlyIsKept() {
        // It is inserted and replaces nothing, so a part of the transcript is better than none.
        assertEquals("Hello th", client.parseContent(answer("length")))
        assertEquals("Hello th", client.parseContent(answer("error")))
    }

    @Test
    fun extractMessageTextJoinsArrayContentParts() {
        val message = JSONObject("""{"content":[{"type":"text","text":"a"},{"type":"text","text":"b"}]}""")
        assertEquals("a\nb", client.extractMessageText(message))
    }

    @Test
    fun extractMessageTextPrefersAudioTranscript() {
        val message = JSONObject("""{"audio":{"transcript":"spoken words"}}""")
        assertEquals("spoken words", client.extractMessageText(message))
    }

    @Test(expected = OpenRouterException::class)
    fun malformedResponseThrows() {
        client.parseContent("not valid json")
    }

    @Test(expected = OpenRouterException::class)
    fun responseWithoutChoicesThrows() {
        client.parseContent("""{"usage":{"total_tokens":1}}""")
    }
}
