// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import org.junit.Assert.assertEquals
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class ParseRetryAfterMsTest {
    private val client = OpenRouterClient(
        apiKey = "unused",
        model = "unused/unused",
        systemPrompt = "unused",
        runtimeInstruction = null,
    )

    @Test
    fun nullReturnsMinusOne() {
        assertEquals(-1L, client.parseRetryAfterMs(null))
    }

    @Test
    fun zeroSecondsReturnsZero() {
        assertEquals(0L, client.parseRetryAfterMs("0"))
    }

    @Test
    fun fiveSecondsReturnsFiveThousandMs() {
        assertEquals(5_000L, client.parseRetryAfterMs("5"))
    }

    @Test
    fun thirtySecondsReturnsThirtyThousandMs() {
        assertEquals(30_000L, client.parseRetryAfterMs("30"))
    }

    @Test
    fun sixtySecondsIsClampedToThirtyThousand() {
        assertEquals(30_000L, client.parseRetryAfterMs("60"))
    }

    @Test
    fun hugeSecondsValueIsClampedWithoutOverflow() {
        assertEquals(30_000L, client.parseRetryAfterMs(Long.MAX_VALUE.toString()))
    }

    @Test
    fun httpDateIsTheTimeFromNowUntilThatDate() {
        // The clock is fixed: with the real one, a pause between the test and the client counted
        // as part of the delay.
        val nowMs = 1_700_000_000_000L
        assertEquals(10_000L, client.parseRetryAfterMs(httpDate(nowMs + 10_000L), nowMs))
    }

    @Test
    fun httpDateInThePastReturnsZero() {
        val nowMs = 1_700_000_000_000L
        assertEquals(0L, client.parseRetryAfterMs(httpDate(nowMs - 10_000L), nowMs))
    }

    @Test
    fun garbageStringReturnsMinusOne() {
        assertEquals(-1L, client.parseRetryAfterMs("not-a-date-or-number"))
    }

    @Test
    fun negativeNumberReturnsMinusOne() {
        assertEquals(-1L, client.parseRetryAfterMs("-5"))
    }

    /** RFC 1123 format, which has no milliseconds. */
    private fun httpDate(epochMs: Long): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(epochMs))
}
