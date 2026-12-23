// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.database

import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.App
import helium314.keyboard.latin.checkVersionUpgrade
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit.DAYS
import java.util.concurrent.TimeUnit.MINUTES
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which clips the retention time deletes. The upgrade stores "no limit" as -1, and the cleaning
 * took that as a time one minute ahead, so it deleted each clip that was not pinned.
 */
@RunWith(RobolectricTestRunner::class)
class ClipboardRetentionTest {

    private object PlainText : ClipboardEncryption {
        override val keystoreSupported = false
        override fun isAvailable() = false
        override fun encrypt(plaintext: String): String? = null
        override fun decrypt(encoded: String): String? = null
    }

    private val context get() = ApplicationProvider.getApplicationContext<App>()
    private lateinit var dao: ClipboardDao

    @BeforeTest fun setUp() {
        Database.getInstance(context).writableDatabase.delete("CLIPBOARD", null, null)
        setRetention(Settings.CLIPBOARD_RETENTION_UNLIMITED)
        dao = ClipboardDao.createForTest(context, PlainText)
        val now = System.currentTimeMillis()
        dao.addClip(now - DAYS.toMillis(400), true, "pinned")
        dao.addClip(now - DAYS.toMillis(400), false, "400 days")
        dao.addClip(now - DAYS.toMillis(4), false, "4 days")
        dao.addClip(now - DAYS.toMillis(2), false, "2 days")
        dao.addClip(now - MINUTES.toMillis(5), false, "5 minutes")
    }

    /** The settings are one object for all tests of the process. */
    @AfterTest fun reset() = setRetention(Settings.CLIPBOARD_RETENTION_UNLIMITED)

    private fun setRetention(minutes: Int) {
        context.prefs().edit { putInt(Settings.PREF_CLIPBOARD_HISTORY_RETENTION_TIME, minutes) }
        Settings.getInstance().loadSettings(context)
    }

    /** Cleans, and returns what a new start of the keyboard finds in the database. */
    private fun clipsAfterCleaning(): Set<String> {
        dao.clearOldClips(true)
        dao.invalidateCache()
        return (0 until dao.count()).map { dao.getAt(it).text }.toSet()
    }

    private val all = setOf("pinned", "400 days", "4 days", "2 days", "5 minutes")

    @Test fun noLimitDeletesNothing() {
        for (value in listOf(Settings.CLIPBOARD_RETENTION_UNLIMITED, Settings.CLIPBOARD_RETENTION_NO_LIMIT_MINUTES, 0)) {
            setRetention(value)
            assertEquals(all, clipsAfterCleaning(), "stored value $value")
        }
    }

    @Test fun aValueThatIsNoPresetDeletesNothing() {
        for (value in listOf(-5, 2, 37, 121, 1442, 100_000)) {
            setRetention(value)
            assertEquals(all, clipsAfterCleaning(), "stored value $value")
        }
    }

    @Test fun presetsLongerThanADayDeleteAfterTheirTime() {
        setRetention(43200)
        assertEquals(all - "400 days", clipsAfterCleaning())
        setRetention(4320)
        assertEquals(setOf("pinned", "2 days", "5 minutes"), clipsAfterCleaning())
    }

    @Test fun theDefaultDeletesAfterTenMinutes() {
        setRetention(10)
        assertEquals(setOf("pinned", "5 minutes"), clipsAfterCleaning())
    }

    /** The update from the last release, with what the old slider stored for "no limit". */
    @Test fun theUpgradeFromNoLimitKeepsTheClips() {
        setRetention(Settings.CLIPBOARD_RETENTION_NO_LIMIT_MINUTES)
        repeat(2) { // the step runs again at the next update, then with the value it stored itself
            context.prefs().edit { putInt(Settings.PREF_VERSION_CODE, 6816) }
            checkVersionUpgrade(context)
            Settings.getInstance().loadSettings(context)
            assertEquals(Settings.CLIPBOARD_RETENTION_UNLIMITED,
                context.prefs().getInt(Settings.PREF_CLIPBOARD_HISTORY_RETENTION_TIME, 0))
            assertEquals(all, clipsAfterCleaning())
        }
    }

    /** Each choice has to come out of the upgrade as it went in, also when the step runs again. */
    @Test fun theUpgradeKeepsEachPreset() {
        for (preset in Settings.CLIPBOARD_RETENTION_PRESETS) {
            setRetention(preset)
            context.prefs().edit { putInt(Settings.PREF_VERSION_CODE, 6816) }
            checkVersionUpgrade(context)
            assertEquals(preset, context.prefs().getInt(Settings.PREF_CLIPBOARD_HISTORY_RETENTION_TIME, 0))
        }
    }

    /** The old slider had each minute. A shorter time than the chosen one would delete clips. */
    @Test fun theUpgradeNeverShortensTheTime() {
        val expected = mapOf(1 to 1, 2 to 5, 37 to 60, 60 to 60, 120 to 360, 200 to 360, 1000 to 1440, 1440 to 1440,
            1441 to Settings.CLIPBOARD_RETENTION_UNLIMITED, 100_000 to 43200)
        for ((stored, result) in expected) {
            setRetention(stored)
            context.prefs().edit { putInt(Settings.PREF_VERSION_CODE, 6816) }
            checkVersionUpgrade(context)
            assertEquals(result, context.prefs().getInt(Settings.PREF_CLIPBOARD_HISTORY_RETENTION_TIME, 0), "stored $stored")
        }
    }
}
