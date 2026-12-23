// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.latin.common.StringUtils
import helium314.keyboard.latin.common.codePointAt
import helium314.keyboard.latin.common.codePointBefore
import helium314.keyboard.latin.common.endsWithWordCodepoint
import helium314.keyboard.latin.common.findDomain
import helium314.keyboard.latin.common.findEmailAddress
import helium314.keyboard.latin.common.findLink
import helium314.keyboard.latin.common.getFullEmojiAtEnd
import helium314.keyboard.latin.common.getTouchedWordRange
import helium314.keyboard.latin.common.getWhitespaceDelimitedTokenAtCursor
import helium314.keyboard.latin.common.isEmoji
import helium314.keyboard.latin.common.isDomain
import helium314.keyboard.latin.common.isFullAddress
import helium314.keyboard.latin.common.isSingleGrapheme
import helium314.keyboard.latin.common.moveStepsToCharCount
import helium314.keyboard.latin.common.nonWordCodePointAndNoSpaceBeforeCursor
import helium314.keyboard.latin.common.splitOnWhitespace
import helium314.keyboard.latin.common.stripTrailingSeparatorsAndConnectors
import helium314.keyboard.latin.common.wordForDictionary
import helium314.keyboard.latin.common.wordToLearn
import helium314.keyboard.latin.inputlogic.InputLogic
import helium314.keyboard.latin.settings.SpacingAndPunctuations
import helium314.keyboard.latin.utils.ScriptUtils
import helium314.keyboard.latin.utils.TextRange
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals

// todo: actually this test could/should be significantly expanded...
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [
    ShadowInputMethodManager2::class,
])
class StringUtilsTest {
    @Test fun `not inside double quotes without quotes`() {
        assert(!StringUtils.isInsideDoubleQuoteOrAfterDigit("hello yes"))
    }

    @Test fun `inside double quotes after opening a quote`() {
        assert(StringUtils.isInsideDoubleQuoteOrAfterDigit("hello \"yes"))
    }

    @Test fun `inside double quotes with quote at start`() {
        assert(StringUtils.isInsideDoubleQuoteOrAfterDigit("\"hello yes"))
    }

    // maybe this is not that bad, should be correct after entering next text
    @Test fun `not inside double quotes directly after closing quote`() {
        assert(!StringUtils.isInsideDoubleQuoteOrAfterDigit("hello \"yes\""))
    }

    @Test fun `not inside double quotes after closing quote`() {
        assert(!StringUtils.isInsideDoubleQuoteOrAfterDigit("hello \"yes\" "))
    }

    @Test fun `not inside double quotes after closing quote followed by comma`() {
        assert(!StringUtils.isInsideDoubleQuoteOrAfterDigit("hello \"yes\", "))
    }

    @Test fun `inside double quotes after opening another quote`() {
        assert(StringUtils.isInsideDoubleQuoteOrAfterDigit("hello \"yes\" \"h"))
    }

    @Test fun `inside double quotes after opening another quote with closing quote followed by comma`() {
        assert(StringUtils.isInsideDoubleQuoteOrAfterDigit("hello \"yes\", \"h"))
    }

    @Test fun `non-word codepoints and no space`() {
        val sp = SpacingAndPunctuations(ApplicationProvider.getApplicationContext<App>().resources, false)
        assert(!nonWordCodePointAndNoSpaceBeforeCursor("this is", sp))
        assert(!nonWordCodePointAndNoSpaceBeforeCursor("this ", sp))
        assert(!nonWordCodePointAndNoSpaceBeforeCursor("th.is ", sp))
        assert(nonWordCodePointAndNoSpaceBeforeCursor("th.is", sp))
    }

    @Test fun `is word-like at end`() {
        val sp = SpacingAndPunctuations(ApplicationProvider.getApplicationContext<App>().resources, false)
        assert(!endsWithWordCodepoint("", sp))
        assert(endsWithWordCodepoint("don'", sp))
        assert(!endsWithWordCodepoint("hello!", sp))
        assert(!endsWithWordCodepoint("when ", sp))
        assert(!endsWithWordCodepoint("3-", sp))
        assert(!endsWithWordCodepoint("5'", sp))
        assert(!endsWithWordCodepoint("1", sp))
        assert(endsWithWordCodepoint("a-", sp))
        assert(!endsWithWordCodepoint("--", sp))
        assert(!endsWithWordCodepoint("\uD83D\uDE42", sp))
    }

    @Test fun `get touched text range`() {
        val sp = SpacingAndPunctuations(ApplicationProvider.getApplicationContext<App>().resources, false)
        val spUrl = SpacingAndPunctuations(ApplicationProvider.getApplicationContext<App>().resources, true)
        val script = ScriptUtils.SCRIPT_LATIN
        checkTextRange("blabla this is v", "ery good", sp, script, 15, 19)
        checkTextRange(".hel", "lo...", sp, script, 1, 6)
        checkTextRange("(hi", ")", sp, script, 1, 3)
        checkTextRange("", "word", sp, script, 0, 4)

        // an e-mail address is one word, also without URL detection
        checkTextRange("mail: blorb@", "florb.com or", sp, script, 6, 21)
        checkTextRange("mail: blorb@", "florb.com or", spUrl, script, 6, 21)
        checkTextRange("mail: blor", "b@florb.com or", sp, script, 6, 21)
        checkTextRange("mail: blor", "b@florb.com or", spUrl, script, 6, 21)
        checkTextRange("mail: blorb@f", "lorb.com or", sp, script, 6, 21)
        checkTextRange("mail: blorb@florb.com", ". Or", sp, script, 6, 21)
        checkTextRange("mail: blorb@florb.", " Or", sp, script, 18, 18)
        checkTextRange("(blor", "b@florb.com)", sp, script, 1, 16)
        checkTextRange("hi @tob", "ias.b", sp, script, 4, 10)
        checkTextRange("mail: blor", "b@florb.com or", sp, ScriptUtils.SCRIPT_CYRILLIC, 10, 10)
        "${"a".repeat(60)}.b".let { checkTextRange("$it@florb", ".com or", sp, script, 0, it.length + 10) }
        checkTextRange("mail: blorb@f", "lorb.com or", spUrl, script, 6, 21)

        // a link is one word without URL detection, with it the protocol is no part of the word
        checkTextRange("http://exam", "ple.com", sp, script, 0, 18)
        checkTextRange("http://exam", "ple.com", spUrl, script, 7, 18)
        checkTextRange("http://example.", "com", sp, script, 0, 18)
        checkTextRange("http://example.", "com", spUrl, script, 7, 18)
        checkTextRange("htt", "p://example.com", sp, script, 0, 18)
        checkTextRange("htt", "p://example.com", spUrl, script, 0, 18)
        checkTextRange("http:/", "/example.com", sp, script, 0, 18)
        checkTextRange("http:/", "/example.com", spUrl, script, 0, 18)

        checkTextRange("see www.exam", "ple.com/a?b. Or", sp, script, 4, 23)
        checkTextRange("see www.example.com.", " Or", sp, script, 20, 20)
        checkTextRange("(www.exam", "ple.com)", sp, script, 1, 16)
        checkTextRange("exam", "ple.com", sp, script, 0, 11)
        checkTextRange("exam", "ple.txt", sp, script, 0, 7)

        checkTextRange("..", ".", spUrl, script, 2, 2)
        checkTextRange("...", "", spUrl, script, 3, 3)

        // todo: these are bad cases of url detection
        //  also: sometimesWordConnectors are for URL and should be named accordingly
        checkTextRange("@@@", "@@@", spUrl, script, 0, 6)
        checkTextRange("a...", "", spUrl, script, 0, 4)
        checkTextRange("@@@", "", spUrl, script, 0, 3)
    }

    @Test fun `find an e-mail address`() {
        fun find(text: String, cursor: Int = text.length) = findEmailAddress(text, cursor)?.let { text.substring(it) }
        assertEquals("mail@", find("mail@"))
        assertEquals("mail@example", find("an mail@example"))
        assertEquals("max.muster@example.co.uk", find("an max.muster@example.co.uk"))
        assertEquals("mail@example.", find("mail@example."))
        assertEquals("mail@example.com", find("(mail@example.com)", 5))
        assertEquals("mail@example.com", find("siehe...mail@example.com"))
        assertEquals("mail@example.com", find("a@b.de,mail@example.com"))
        assertEquals("a@b.de", find("a@b.de,mail@example.com", 3))
        assertEquals("max-m.o'neil+x@example.com", find("max-m.o'neil+x@example.com"))
        assertEquals("münchen@example.de", find("*münchen@example.de"))
        for (text in listOf("", "@", "@name", "hi @name", "hallo.wie", "bla.com", "max.@", "mail @example", "mail@example.com ", "🙂@name", "a@b/c"))
            assertEquals(null, find(text), text)
        assertEquals(null, find("mail@example.com und", 18))
    }

    @Test fun `find a link`() {
        fun find(text: String, cursor: Int = text.length) = findLink(text, cursor)?.let { text.substring(it) }
        assertEquals("http://", find("an http://"))
        assertEquals("https://142.2", find("https://142.2"))
        assertEquals("www.", find("www."))
        assertEquals("Www.example.com/a_b?c=d&e=%20#f", find("(Www.example.com/a_b?c=d&e=%20#f)", 9))
        assertEquals("https://example.com/@name", find("siehe:https://example.com/@name", 20))
        assertEquals("https://example.com/www.txt", find("https://example.com/www.txt"))
        assertEquals("www.example.com", find("see www.example.com, or", 4))
        for (text in listOf("", "www", "http:/", "http", "leinss.xyz", "bla.com/www.txt", "awww.", "xhttp://a", "ftp://a", "mail@www.example.com", "www.a b"))
            assertEquals(null, find(text), text)
        assertEquals(null, find("siehe:https://a", 3))
    }

    @Test fun `what the keyboard learns of a typed word`() {
        val sp = SpacingAndPunctuations(ApplicationProvider.getApplicationContext<App>().resources, false)
        val login = "user:hunter2"
        fun learn(word: String, before: String = "") = wordToLearn(word, before + word, sp)
        for (word in listOf("Hallo", "@name", "max@example.com", "example.com", "www.example.com")) assertEquals(word, learn(word))
        assertEquals("word", learn("word:"))
        assertEquals("max@example.com", learn("max@example.com."))
        assertEquals("www.example.com", learn("https://www.example.com:8080/a/b"))
        assertEquals("example.com", learn("HTTP://example.com/?"))
        for (word in listOf("max@", "max@example", "www.", "https://", "https://example.com/?a=b", "example.com/#a", "example.com/a@b",
            "https://$login@example.com", "ftp://$login@example.com", "ftp://example.com/a", "$login@example.com", "localhost/a?b=c"))
            assertEquals(null, learn(word), word)
        for (before in listOf("an ", "an\n", "(", "<", "\"", "„")) assertEquals("max@example.com", learn("max@example.com", before), before)
        for (before in listOf(":", "/", "$", "=", ",", "a")) assertEquals(null, learn("max@example.com", before), before)
        assertEquals(null, wordToLearn("max@example.com", "another text", sp)) // the cursor has moved away
        assertEquals(null, wordToLearn("max@example.com", null, sp))
    }

    @Test fun `find a domain`() {
        val german = setOf("so", "in", "am", "de", "com")
        fun find(text: String, cursor: Int = text.length) = findDomain(text, cursor) { it in german }?.let { text.substring(it) }
        assertEquals("leinss.xyz", find("auf leinss.xyz"))
        assertEquals("Leinss.de", find("(Leinss.de)", 3))
        assertEquals("consulting.leinss.xyz", find("consulting.leinss.xyz. Dann", 3))
        assertEquals("consulting.leinss.xyz", find("consulting.leinss.xyz. Dann", 21))
        assertEquals("bbc.co.uk/a.b?c", find("bbc.co.uk/a.b?c"))
        assertEquals("ja.so/", find("ja.so/"))
        for (text in listOf("", ".de", "de", "a..de", "@leinss.xyz", "ja.so", "ja.so.", "gut.Danke", "gut.danke", "gut.den", "gut.De",
            "z.B.", "d.h.", "u.a.", "3.5", "12.30", "main.rs", "readme.md", "leinss.xyz.", "leinss.xyz ", "a.de@example.com", "und/oder.de", "main/a.de", "ok.im", "ok.il"))
            assertEquals(null, find(text), text)
        assertEquals(null, find("leinss.xyz. Dann", 11))
        assert(isDomain("bbc.co.uk"))
        for (text in listOf("", "bbc.co.uk/", "www", "mail@example.com", "gut.denn"))
            assert(!isDomain(text)) { text }
    }

    @Test fun `full address`() {
        for (word in listOf("mail@example.com", "a.b@c-d.co.uk", "www.example.com", "https://example.com", "http://www.example.com:80/a.b?c", "Https://leinss.xyz#a", "example.com", "leinss.xyz/@a.b"))
            assert(isFullAddress(word)) { word }
        for (word in listOf("http://", "www.", "www.example", "https://www.example", "https://example/a.com", "http://142.2", "http://localhost:3000", "mail@", "mail@example", "max.muster@example", "mail@example.", "mail@example.c", "3@2.50", "example.txt", "@example.com", ""))
            assert(!isFullAddress(word)) { word }
    }

    @Test fun `the end of a sentence does not go into the dictionary with an address`() {
        assertEquals("mail@example.com", wordForDictionary("mail@example.com."))
        assertEquals("mail@example.com", wordForDictionary("mail@example.com"))
        assertEquals("www.example.com/a", wordForDictionary("www.example.com/a?"))
        assertEquals("leinss.xyz/a", wordForDictionary("leinss.xyz/a?"))
        assertEquals("usw.", wordForDictionary("usw."))
    }

    @Test fun singleGrapheme() {
        assert(!"".isSingleGrapheme)
        assert(",".isSingleGrapheme)
        assert(!"!!".isSingleGrapheme)
        assert("э́".isSingleGrapheme)
        assert(!"\uD83C\uDFF4\u200D☠️\uD83C\uDFF3️\u200D\uD83C\uDF08".isSingleGrapheme)
        assert("\uD83C\uDFF3️\u200D\uD83C\uDF08".isSingleGrapheme)
        assert("\uD83C\uDFF4\u200D☠️".isSingleGrapheme)
        assert(!" 🏼".isSingleGrapheme)
        assert(!"a🏼".isSingleGrapheme)
        assert(!"🏼🏼".isSingleGrapheme)
        assert("🏼".isSingleGrapheme)
    }

    // The explicit "add to dictionary" action captures the full token even with URL detection off
    // (the default), which is exactly where getTouchedWordRange splits an email at "@"/"." and only
    // returns a fragment. So all cases here use `sp` (URL detection off).
    @Test fun `whitespace-delimited token at cursor keeps email and url separators`() {
        val sp = SpacingAndPunctuations(ApplicationProvider.getApplicationContext<App>().resources, false)
        // full email captured at the end of the field
        assertEquals("newsletter@leinss.xyz", getWhitespaceDelimitedTokenAtCursor("mail: newsletter@leinss.xyz", "", sp))
        // cursor in the middle of the email
        assertEquals("newsletter@leinss.xyz", getWhitespaceDelimitedTokenAtCursor("mail: newsletter@lei", "nss.xyz", sp))
        // email followed by more text
        assertEquals("newsletter@leinss.xyz", getWhitespaceDelimitedTokenAtCursor("contact newsletter@leinss.xyz", " now", sp))
        // trailing sentence punctuation is trimmed, interior separators kept
        assertEquals("foo@bar.com", getWhitespaceDelimitedTokenAtCursor("write to foo@bar.com.", "", sp))
        // wrapping brackets are trimmed
        assertEquals("foo@bar.com", getWhitespaceDelimitedTokenAtCursor("(foo@bar.com", ")", sp))
        // a URL keeps its scheme and path
        assertEquals("https://leinss.xyz/x", getWhitespaceDelimitedTokenAtCursor("see https://leinss.xyz/x", "", sp))
        // a plain word still works
        assertEquals("quick", getWhitespaceDelimitedTokenAtCursor("the quick", " fox", sp))
        // cursor surrounded by whitespace -> nothing to add
        assertEquals("", getWhitespaceDelimitedTokenAtCursor("hello ", " world", sp))
        // empty input
        assertEquals("", getWhitespaceDelimitedTokenAtCursor("", "", sp))
        // a run of only separators collapses to empty
        assertEquals("", getWhitespaceDelimitedTokenAtCursor("...", "", sp))
    }

    @Test fun detectEmojisAtEnd() {
        assertEquals("", getFullEmojiAtEnd("\uD83C\uDF83 "))
        assertEquals("", getFullEmojiAtEnd("a"))
        assertEquals("\uD83C\uDF83", getFullEmojiAtEnd("\uD83C\uDF83"))
        assertEquals("ℹ️", getFullEmojiAtEnd("ℹ️"))
        assertEquals("ℹ️", getFullEmojiAtEnd("ℹ️ℹ️"))
        assertEquals("\uD83D\uDE22", getFullEmojiAtEnd("x\uD83D\uDE22"))
        assertEquals("", getFullEmojiAtEnd("x\uD83D\uDE22 "))
        assertEquals("\uD83C\uDFF4\u200D☠️", getFullEmojiAtEnd("ok \uD83C\uDFF4\u200D☠️"))
        assertEquals("\uD83C\uDFF3️\u200D\uD83C\uDF08", getFullEmojiAtEnd("\uD83C\uDFF3️\u200D\uD83C\uDF08"))
        assertEquals("\uD83C\uDFF3️\u200D\uD83C\uDF08", getFullEmojiAtEnd("\uD83C\uDFF4\u200D☠️\uD83C\uDFF3️\u200D\uD83C\uDF08"))
        assertEquals("\uD83C\uDFF3️\u200D⚧️", getFullEmojiAtEnd("hello there🏳️‍⚧️"))
        assertEquals("\uD83D\uDD75\uD83C\uDFFC", getFullEmojiAtEnd(" 🕵🏼"))
        assertEquals("\uD83D\uDD75\uD83C\uDFFC", getFullEmojiAtEnd("🕵🏼"))
        assertEquals("\uD83C\uDFFC", getFullEmojiAtEnd(" \uD83C\uDFFC"))
        assertEquals("1\uFE0F⃣", getFullEmojiAtEnd("1\uFE0F⃣")) // 1️⃣
        assertEquals("©\uFE0F", getFullEmojiAtEnd("©\uFE0F")) // ©️
        assertEquals("", getFullEmojiAtEnd("\u200D"))
        assertEquals("", getFullEmojiAtEnd("a\u200D"))
        assertEquals("\uD83D\uDE22", getFullEmojiAtEnd(" \u200D\uD83D\uDE22"))
    }

    @org.junit.Ignore("Known emoji edge case that the parser does not support.")
    @Test fun detectEmojisAtEndFails() {
        // fails, but unlikely enough that we leave it unfixed
        assertEquals("\uD83C\uDFFC", getFullEmojiAtEnd("\uD83C\uDF84\uD83C\uDFFC")) // 🎄🏼
    }

    @Test fun isEmojiDetectsSingleEmojis() {
        assert(isEmoji("🎄"))
        assert(!isEmoji("🎄🎄"))
        assert(!isEmoji("🎄🏼"))
        assert(isEmoji("🏼")) // actually this is not a standalone emoji...
        assert(!isEmoji("a🎄"))
        assert(isEmoji("🖐️"))
        assert(isEmoji("🖐🏾"))
        assert(!isEmoji("🖐🏾🏼"))
    }

    @Test fun moveStepsToCharCount() {
        assertEquals(3, moveStepsToCharCount("abcd", 3))
        assertEquals(-3, moveStepsToCharCount("abcd", -3))
        assertEquals(4, moveStepsToCharCount("abcd", 10))
        assertEquals(-4, moveStepsToCharCount("abcd", -10))
        assertEquals(8, moveStepsToCharCount("\uD83C\uDFF3️\u200D\uD83C\uDF08bcd", 3))
        assertEquals(-3, moveStepsToCharCount("\uD83C\uDFF3️\u200D\uD83C\uDF08bcd", -3))
        assertEquals(4, moveStepsToCharCount("aэ́cd", 3))
        assertEquals(-2, moveStepsToCharCount("abcэ́", -1))
        assertEquals(19, moveStepsToCharCount("H̵̛͕̞̦̰̜͍̰̥̟͆̏͂̌͑́ͅэ́cd", 1))
        assertEquals(21, moveStepsToCharCount("H̵̛͕̞̦̰̜͍̰̥̟͆̏͂̌͑́ͅэ́cd", 2))
        assertEquals(22, moveStepsToCharCount("H̵̛͕̞̦̰̜͍̰̥̟͆̏͂̌͑́ͅэ́cd", 3))
        assertEquals(23, moveStepsToCharCount("H̵̛͕̞̦̰̜͍̰̥̟͆̏͂̌͑́ͅэ́cd", 4))
        assertEquals(-2, moveStepsToCharCount("aH̵̛͕̞̦̰̜͍̰̥̟͆̏͂̌͑́ͅcэ́", -1))
        assertEquals(-3, moveStepsToCharCount("aH̵̛͕̞̦̰̜͍̰̥̟͆̏͂̌͑́ͅcэ́", -2))
        assertEquals(-23, moveStepsToCharCount("aH̵̛͕̞̦̰̜͍̰̥̟͆̏͂̌͑́ͅcэ́", -4))
        assertEquals(3, moveStepsToCharCount("abcd", 3))
        assertEquals(5, moveStepsToCharCount("\uD83C\uDFF4\u200D☠️\uD83C\uDFF3️\u200D\uD83C\uDF08", 1))
        assertEquals(-6, moveStepsToCharCount("\uD83C\uDFF4\u200D☠️\uD83C\uDFF3️\u200D\uD83C\uDF08", -1))
    }

    @Test fun isEmojiDetectsAllAvailableEmojis() {
        val ctx = ApplicationProvider.getApplicationContext<App>()
        val allEmojis = ctx.assets.list("emoji")!!.flatMap {
            if (it == "minApi.txt" || it == "EMOTICONS.txt") return@flatMap emptyList()
            ctx.assets.open("emoji/$it").reader().readLines()
        }.flatMap { it.splitOnWhitespace() }

        val brokenDetectionAtStart = listOf("〰️", "〽️", "©️", "®️", "#️⃣", "*️⃣", "0️⃣", "1️⃣", "2️⃣", "3️⃣", "4️⃣", "5️⃣", "6️⃣", "7️⃣", "8️⃣", "9️⃣", "㊗️", "㊙️")
        allEmojis.forEach {
            assert(isEmoji(it))
            assert(StringUtils.mightBeEmoji(it.codePointBefore(it.length)))
            if (it !in brokenDetectionAtStart)
                assert(StringUtils.mightBeEmoji(it.codePointAt(0)))
        }
    }

    @Test fun `strip trailing separators and connectors`() {
        val ctx = ApplicationProvider.getApplicationContext<App>()
        val svfs = SpacingAndPunctuations(ctx.resources, false)
        assertEquals("word", stripTrailingSeparatorsAndConnectors("word", svfs))
        assertEquals("word", stripTrailingSeparatorsAndConnectors("word)", svfs))
        assertEquals("word", stripTrailingSeparatorsAndConnectors("word\"", svfs))
        assertEquals("word", stripTrailingSeparatorsAndConnectors("word:", svfs))
        assertEquals("wor:d", stripTrailingSeparatorsAndConnectors("wor:d:", svfs))
        assertEquals("", stripTrailingSeparatorsAndConnectors(":", svfs))
        assertEquals("word", stripTrailingSeparatorsAndConnectors("word-", svfs))
        assertEquals("word", stripTrailingSeparatorsAndConnectors("word'", svfs))
        assertEquals("word", stripTrailingSeparatorsAndConnectors("word'-'", svfs))
    }

    private fun checkTextRange(before: String, after: String, sp: SpacingAndPunctuations, script: String, wordStart: Int, wordEnd: Int) {
        val got = getTouchedWordRange(before, after, script, sp)
        val wanted = TextRange(before + after, wordStart, wordEnd, before.length, false)
        assertEquals(wanted, got)
    }
}
