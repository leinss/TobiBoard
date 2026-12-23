// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.personalization.PersonalizationHelper
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** R-12: the upgrade changes only learned-words folders that no current dictionary uses. */
@RunWith(RobolectricTestRunner::class)
class OrphanedDictTest {
    private val filesDir get() = ApplicationProvider.getApplicationContext<App>().filesDir

    private fun dict(name: String, words: String, modified: Long = 1_000_000L) {
        val folder = File(filesDir, name).apply { mkdirs() }
        for (part in listOf("body", "header")) File(folder, "$name.$part").writeText("$words $part")
        folder.setLastModified(modified)
    }

    private fun dictFiles() = filesDir.walk().filter { it.isFile && ".dict" in it.name }
        .associate { it.relativeTo(filesDir).path to it.readText() }

    private fun expected(name: String, words: String) =
        listOf("body", "header").associate { "$name/$name.$it" to "$words $it" }

    @BeforeTest @AfterTest fun clean() {
        filesDir.listFiles()?.forEach { if (it.name.endsWith(".dict")) it.deleteRecursively() }
    }

    /** The app does this at each start. */
    @Test
    fun theLearnedWordsOfEachLanguageAreTakenOver() {
        dict("c.de.dict", "deutsch")
        dict("c.en-US.dict", "english")
        dict("userunigram.de.dict", "personal")
        repeat(2) {
            takeOverLearnedWords(filesDir)
            assertEquals(
                expected("UserHistoryDictionary.de.dict", "deutsch") +
                    expected("UserHistoryDictionary.en-US.dict", "english") + expected("userunigram.de.dict", "personal"),
                dictFiles()
            )
        }
    }

    /** Before the first unlock the files dir cannot be read, but the upgrade stores the version. */
    @Test
    fun aStartAfterTheUpgradeStillTakesThemOver() {
        val app = ApplicationProvider.getApplicationContext<App>()
        dict("c.de.dict", "deutsch")
        app.prefs().edit { putInt(Settings.PREF_VERSION_CODE, 6816) }
        checkVersionUpgrade(app)
        assertEquals(expected("c.de.dict", "deutsch"), dictFiles(), "the upgrade must not touch them")
        app.onCreate()
        assertEquals(expected("UserHistoryDictionary.de.dict", "deutsch"), dictFiles())
    }

    @Test
    fun theNewestFolderWinsAndTheOthersStay() {
        dict("a0.de.dict", "old", 1_000_000L)
        dict("c.de.dict", "new", 3_000_000L)
        dict("b.de.dict", "middle", 2_000_000L)
        takeOverLearnedWords(filesDir)
        assertEquals(
            expected("UserHistoryDictionary.de.dict", "new") + expected("a0.de.dict", "old") + expected("b.de.dict", "middle"),
            dictFiles()
        )
    }

    /** The current folder can be an empty one, then the old folder is the only copy. */
    @Test
    fun nextToACurrentFolderTheOldOneStays() {
        dict("UserHistoryDictionary.de.dict", "current")
        dict("c.de.dict", "old")
        takeOverLearnedWords(filesDir)
        assertEquals(expected("UserHistoryDictionary.de.dict", "current") + expected("c.de.dict", "old"), dictFiles())
    }

    @Test
    fun aRenameThatStoppedHalfwayGoesOn() {
        dict("c.de.dict", "deutsch")
        File(filesDir, "c.de.dict/c.de.dict.body").renameTo(File(filesDir, "c.de.dict/UserHistoryDictionary.de.dict.body"))
        takeOverLearnedWords(filesDir)
        assertEquals(expected("UserHistoryDictionary.de.dict", "deutsch"), dictFiles())
    }

    @Test
    fun aFailedRenameKeepsTheOldFolder() {
        dict("c.de.dict", "deutsch")
        assertTrue(filesDir.setWritable(false))
        try { takeOverLearnedWords(filesDir) } finally { filesDir.setWritable(true) }
        assertEquals(setOf("deutsch body", "deutsch header"), dictFiles().values.toSet())
        takeOverLearnedWords(filesDir)
        assertEquals(expected("UserHistoryDictionary.de.dict", "deutsch"), dictFiles())
    }

    @Test
    fun deletingTheLearnedWordsAlsoDeletesTheOldFolders() {
        dict("UserHistoryDictionary.de.dict", "current")
        dict("c.de.dict", "old")
        dict("userunigram.de.dict", "personal")
        PersonalizationHelper.removeAllUserHistoryDictionaries(ApplicationProvider.getApplicationContext<App>())
        assertEquals(expected("userunigram.de.dict", "personal"), dictFiles())
    }

    @Test
    fun currentDictionariesStay() {
        for (name in listOf(
            "UserHistoryDictionary.en-US.dict", "userunigram.it.dict", "contacts.en-US.dict",
            "apps.fa.dict", "spellcheck_contacts.en-US.dict", "spellcheck_userunigram.de.dict",
        )) assertFalse(isOrphanedLearnedWordsDict(name), name)
    }

    @Test
    fun otherFilesStay() {
        for (name in listOf("dicts", "layouts", "custom_background_image", "custom_font", "UserHistoryDictionary.en-US.dict.tmp"))
            assertFalse(isOrphanedLearnedWordsDict(name), name)
    }

    @Test
    fun shortR8NamesAreOrphans() {
        assertTrue(isOrphanedLearnedWordsDict("c.en-US.dict"))
        assertTrue(isOrphanedLearnedWordsDict("a0.it.dict"))
    }
}
