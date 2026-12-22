// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.database.ClipboardDao
import helium314.keyboard.latin.database.ClipboardEncryption
import helium314.keyboard.latin.database.Database
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.SettingsValues
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * What the history does with the system clip. A deleted clip came back at the next start of the
 * keyboard (R-11): the text was still the system clip, and the start reads that into the history.
 */
@RunWith(RobolectricTestRunner::class)
class ClipboardSystemClipTest {

    private object NoKeystore : ClipboardEncryption {
        override val keystoreSupported = false
        override fun isAvailable() = false
        override fun encrypt(plaintext: String): String? = null
        override fun decrypt(encoded: String): String? = null
    }

    private val context get() = ApplicationProvider.getApplicationContext<App>()
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val latinIME = mock(LatinIME::class.java)
    private lateinit var dao: ClipboardDao
    private lateinit var manager: ClipboardHistoryManager

    @BeforeTest fun setUp() {
        Database.getInstance(context).writableDatabase.delete("CLIPBOARD", null, null)
        dao = ClipboardDao.createForTest(context, NoKeystore)
        // onCreate() needs a running service and the real keystore, so its two results are set here.
        manager = ClipboardHistoryManager(latinIME)
        set("clipboardManager", clipboard)
        set("clipboardDao", dao)
        dao.addClip(1_000L, false, "older")
        dao.addClip(2_000L, false, "newest")
        clipboard.setPrimaryClip(ClipData.newPlainText(null, "newest"))
    }

    private fun set(field: String, value: Any) =
        ClipboardHistoryManager::class.java.getDeclaredField(field).apply { isAccessible = true }.set(manager, value)

    private val systemClip get() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.ifEmpty { null }

    @Test
    fun deletingTheNewestClipFromItsMenuAlsoClearsTheSystemClip() {
        manager.deleteEntryById(dao.getAt(0).id)
        assertNull(systemClip)
        assertEquals("older", dao.getAt(0).text)
    }

    @Test
    fun swipingTheNewestClipAwayAlsoClearsTheSystemClip() {
        manager.removeEntry(0)
        assertNull(systemClip)
        assertEquals("older", dao.getAt(0).text)
    }

    @Test
    fun deletingAnotherClipKeepsTheSystemClip() {
        manager.deleteEntryById(dao.getAt(1).id)
        assertEquals("newest", systemClip)
    }

    @Test
    fun aPinnedClipIsNotSwipedAwayAndKeepsTheSystemClip() {
        dao.togglePinned(dao.getAt(0).id)
        val pinned = (0 until dao.count()).first { dao.getAt(it).isPinned }
        manager.removeEntry(pinned)
        assertEquals(2, dao.count())
        assertEquals("newest", systemClip)
    }

    @Test
    fun aNewClipIsSuggestedAgainAfterADismissedOneWithHistoryOff() {
        val settings = mock(Settings::class.java)
        `when`(settings.current).thenReturn(mock(SettingsValues::class.java)) // each switch in it is off
        LatinIME::class.java.getDeclaredField("mSettings").apply { isAccessible = true }.set(latinIME, settings)
        val dismissed = ClipboardHistoryManager::class.java.getDeclaredField("dontShowCurrentSuggestion").apply { isAccessible = true }
        dismissed.setBoolean(null, true)

        manager.onPrimaryClipChanged()
        assertFalse(dismissed.getBoolean(null))
        assertEquals(2, dao.count(), "history is off, so the new clip must not be stored")
    }
}
