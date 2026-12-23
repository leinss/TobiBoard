// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.database

import android.content.ContentValues
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.App
import helium314.keyboard.latin.BuildConfig
import helium314.keyboard.latin.ClipboardHistoryManager
import helium314.keyboard.latin.utils.Log
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression test for the fresh-install DB-creation crash: onCreate used to re-ALTER columns that
 * CREATE_TABLE already defines ("duplicate column name: USE_COUNT"), so ClipboardDao.getInstance
 * caught the SQLiteException and returned null — clipboard history silently never worked on new
 * installs. Also covers what each keystore state does to a write.
 *
 * The cipher is injected: Robolectric has no AndroidKeyStore, so the production one reports a
 * present-but-broken keystore and every clip would be refused, which is one of the three cases
 * under test rather than the only one reachable.
 */
@RunWith(RobolectricTestRunner::class)
class ClipboardDaoTest {

    private val context get() = ApplicationProvider.getApplicationContext<App>()

    /** A key exists and works. Not real crypto: reversible, so the test can assert both ways. */
    private object WorkingCipher : ClipboardEncryption {
        override val keystoreSupported = true
        override fun isAvailable() = true
        override fun encrypt(plaintext: String) = PREFIX + plaintext.reversed()
        override fun decrypt(encoded: String) =
            if (encoded.startsWith(PREFIX)) encoded.removePrefix(PREFIX).reversed() else throw DamagedClipException()

        private const val PREFIX = "enc:"
    }

    /** Below API 23: no AES keys in the platform keystore at all. */
    private object NoKeystoreCipher : ClipboardEncryption {
        override val keystoreSupported = false
        override fun isAvailable() = false
        override fun encrypt(plaintext: String): String? = null
        override fun decrypt(encoded: String): String? = null
    }

    /** API 23+ with a keystore that cannot produce a key: a broken device, not a platform limit. */
    private object BrokenKeystoreCipher : ClipboardEncryption {
        override val keystoreSupported = true
        override fun isAvailable() = false
        override fun encrypt(plaintext: String): String? = null
        override fun decrypt(encoded: String): String? = null
    }

    /**
     * A DAO with an empty table behind it. The table is emptied through SQL rather than
     * [ClipboardDao.clear], which is a no-op when the previous test's rows do not decrypt under
     * this test's cipher and so never reach the cache it counts.
     */
    private fun daoWith(cipher: ClipboardEncryption): ClipboardDao {
        Database.getInstance(context).writableDatabase.delete("CLIPBOARD", null, null)
        return ClipboardDao.createForTest(context, cipher)
    }

    private fun rawTextColumn(): String? =
        Database.getInstance(context).readableDatabase
            .query("CLIPBOARD", arrayOf("TEXT"), null, null, null, null, null)
            .use { if (it.moveToFirst()) it.getString(0) else null }

    @Test
    fun rowsThatNoLongerDecryptAreCountedAndDeletedRatherThanSilentlySkipped() {
        val dao = daoWith(WorkingCipher)
        dao.addClip(2_000L, false, "readable clip")
        // A row flagged encrypted whose ciphertext is nonsense: what a lost or rotated Keystore key
        // leaves behind. It used to be skipped on every load, so the entry vanished from history
        // with no explanation and the dead row stayed in the database for good.
        val cv = ContentValues().apply {
            put("TIMESTAMP", 3_000L)
            put("PINNED", 0)
            put("TEXT", "not-actually-ciphertext")
            put("USE_COUNT", 0)
            put("ENCRYPTED", 1)
        }
        val db = Database.getInstance(context).writableDatabase
        assertTrue(db.insert("CLIPBOARD", null, cv) > 0)

        dao.invalidateCache()
        assertEquals(1, dao.count(), "the readable clip should still be there")
        assertEquals("readable clip", dao.getAt(0).text)
        assertEquals(1, dao.undecryptableCount, "the unreadable row should be reported")

        dao.invalidateCache()
        assertEquals(0, dao.undecryptableCount, "the unreadable row should have been deleted")
    }

    @Test
    fun freshDatabaseIsCreatedRatherThanCrashingOnDuplicateColumns() {
        val dao = ClipboardDao.getInstance(context)
        assertNotNull(dao, "fresh-install DB creation failed (onCreate)")
    }

    @Test
    fun aWorkingKeyStoresCiphertextAndReadsItBack() {
        val dao = daoWith(WorkingCipher)
        dao.addClip(1_000L, false, "hello clipboard")

        assertEquals(1, dao.count())
        assertNotEquals("hello clipboard", rawTextColumn(), "the clip must not be readable on disk")

        dao.invalidateCache()
        assertEquals("hello clipboard", dao.getAt(0).text)
    }

    @Test
    fun withNoKeystoreAtAllTheClipIsStoredInPlaintext() {
        // The documented degradation below API 23: there is no key to fail with, and refusing here
        // would mean the clipboard feature does not exist on those devices at all.
        val dao = daoWith(NoKeystoreCipher)
        dao.addClip(1_000L, false, "hello clipboard")

        assertEquals(1, dao.count())
        assertEquals("hello clipboard", rawTextColumn())
    }

    /** A key exists, but encrypting fails: what each clip did on a device until the IV fix. */
    private object FailingCipher : ClipboardEncryption {
        override val keystoreSupported = true
        override fun isAvailable() = true
        override fun encrypt(plaintext: String): String? = null
        override fun decrypt(encoded: String): String? = null
    }

    @Test
    fun aClipThatCannotBeEncryptedStaysInMemoryAndIsNotStoredReadable() {
        // The platform can hold a key, and it produced none or it does not work. Storing readable
        // text here would contradict what the app claims.
        for (cipher in listOf(BrokenKeystoreCipher, FailingCipher)) {
            val dao = daoWith(cipher)
            dao.addClip(1_000L, false, "first")
            dao.addClip(2_000L, false, "second")

            assertEquals(listOf("second", "first"), (0..<dao.count()).map { dao.getAt(it).text })
            assertNotEquals(dao.getAt(0).id, dao.getAt(1).id)
            dao.togglePinned(dao.getAt(1).id)
            dao.setAnnotation(dao.getAt(0).id, "note")
            dao.deleteById(dao.getAt(0).id)
            assertEquals(1, dao.count())
            assertEquals(null, rawTextColumn(), "nothing should have reached the database")

            dao.invalidateCache()
            assertEquals(0, dao.count(), "gone after a restart, as the message says")
        }
    }

    /** A clip as releases up to 6.8.16 stored it, where encrypting always failed on a device. */
    private fun insertReadableRow(timestamp: Long, pinned: Boolean, text: String, annotation: String?) {
        val cv = ContentValues().apply {
            put("TIMESTAMP", timestamp)
            put("PINNED", pinned)
            put("TEXT", text)
            put("USE_COUNT", 3)
            put("ANNOTATION", annotation)
            put("ENCRYPTED", 0)
        }
        assertTrue(Database.getInstance(context).writableDatabase.insert("CLIPBOARD", null, cv) > 0)
    }

    private fun readableRows() = Database.getInstance(context).readableDatabase
        .rawQuery("SELECT COUNT(*) FROM CLIPBOARD WHERE ENCRYPTED = 0", null).use { it.moveToFirst(); it.getInt(0) }

    @Test
    fun readableRowsOfAnOlderReleaseAreEncryptedAndStayReadableInTheApp() {
        val dao = daoWith(WorkingCipher)
        insertReadableRow(1_000L, true, "old pinned", "note")
        insertReadableRow(2_000L, false, "old clip", null)
        dao.ensureCacheLoaded()

        assertEquals(0, readableRows())
        assertFalse("old" in rawTextColumn()!!)
        repeat(2) { // the first time from the loaded list, then as after a restart
            assertEquals(setOf("old pinned", "old clip"), (0..<dao.count()).map { dao.getAt(it).text }.toSet())
            val pinned = (0..<dao.count()).map { dao.getAt(it) }.single { it.isPinned }
            assertEquals("old pinned", pinned.text)
            assertEquals("note", pinned.annotation)
            assertEquals(3, pinned.useCount)
            dao.invalidateCache()
        }
    }

    private fun textsOf(dao: ClipboardDao) = (0..<dao.count()).map { dao.getAt(it).text }.sorted()

    /** [WorkingCipher] that runs [beforeEncrypt] first. */
    private class HookedCipher(private val beforeEncrypt: (HookedCipher) -> Unit) : ClipboardEncryption {
        override val keystoreSupported = true
        override fun isAvailable() = true
        override fun encrypt(plaintext: String): String? {
            beforeEncrypt(this)
            return WorkingCipher.encrypt(plaintext)
        }
        override fun decrypt(encoded: String): String? = WorkingCipher.decrypt(encoded)
    }

    @Test
    fun aSecondPassInTheMiddleOfTheFirstEncryptsNothingTwice() {
        var nested = false
        val cipher = HookedCipher {
            if (!nested) {
                nested = true
                ClipboardDao.encryptExistingRows(Database.getInstance(context).writableDatabase, it)
            }
        }
        val dao = daoWith(cipher)
        val texts = (1..5).map { "clip $it" }
        texts.forEachIndexed { i, text -> insertReadableRow(i.toLong(), false, text, "note") }
        dao.ensureCacheLoaded()
        assertTrue(nested)
        dao.invalidateCache()
        assertEquals(texts, textsOf(dao))
        assertTrue((0..<dao.count()).all { dao.getAt(it).annotation == "note" })
        assertEquals(0, readableRows())
    }

    @Test
    fun twoPassesAtTheSameTimeEncryptNothingTwice() {
        val texts = (1..40).map { "clip %02d".format(it) }
        val dao = daoWith(HookedCipher { Thread.sleep(1) })
        texts.forEachIndexed { i, text -> insertReadableRow(i.toLong(), false, text, null) }
        val start = CyclicBarrier(2)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val threads = List(2) { thread { runCatching { start.await(); dao.ensureCacheLoaded() }.onFailure(failures::add) } }
        threads.forEach { it.join() }
        assertEquals(emptyList<Throwable>(), failures)
        assertEquals(texts, textsOf(dao))
        dao.invalidateCache()
        assertEquals(texts, textsOf(dao))
        assertEquals(0, readableRows())
    }

    @Test
    fun aRowThatChangesWhileItIsEncryptedKeepsTheChange() {
        val db = Database.getInstance(context).writableDatabase
        for (change in listOf("ANNOTATION = 'new note'", "TEXT = 'new text'")) {
            var changed = false
            val cipher = HookedCipher { if (!changed) { changed = true; db.execSQL("UPDATE CLIPBOARD SET $change") } }
            val dao = daoWith(cipher)
            insertReadableRow(1_000L, false, "old text", null)
            assertEquals(0, ClipboardDao.encryptExistingRows(db, cipher))
            assertEquals(1, readableRows())
            dao.ensureCacheLoaded() // the next start encrypts it with the change
            dao.invalidateCache()
            assertEquals(0, readableRows())
            assertTrue("new" in "${dao.getAt(0).text} ${dao.getAt(0).annotation}", change)
        }
    }

    @Test
    fun anAnnotationIsReadableWhenTheRowWasEncryptedAfterTheListWasLoaded() {
        val dao = daoWith(WorkingCipher)
        insertReadableRow(1_000L, false, "clip", null)
        val id = dao.getAt(0).id // loads the list without encrypting the row
        ClipboardDao.encryptExistingRows(Database.getInstance(context).writableDatabase, WorkingCipher)
        dao.setAnnotation(id, "note")
        dao.invalidateCache()
        assertEquals("note", dao.getAt(0).annotation)
        assertEquals("clip", dao.getAt(0).text)
    }

    @Test
    fun onlyADamagedRowIsDeletedNotOneThatFailsForNow() {
        var keystoreFails = true
        val cipher = object : ClipboardEncryption {
            override val keystoreSupported = true
            override fun isAvailable() = true
            override fun encrypt(plaintext: String) = WorkingCipher.encrypt(plaintext)
            override fun decrypt(encoded: String) =
                if (keystoreFails && encoded.endsWith("ylkeew")) null else WorkingCipher.decrypt(encoded)
        }
        val dao = daoWith(cipher)
        dao.addClip(1_000L, false, "readable")
        dao.addClip(2_000L, false, "weekly") // "enc:ylkeew"
        val damaged = ContentValues().apply {
            put("TIMESTAMP", 3_000L); put("PINNED", 0); put("TEXT", "damaged"); put("USE_COUNT", 0); put("ENCRYPTED", 1)
        }
        Database.getInstance(context).writableDatabase.insert("CLIPBOARD", null, damaged)

        dao.invalidateCache()
        assertEquals(listOf("readable"), textsOf(dao))
        assertEquals(2, dao.undecryptableCount)
        keystoreFails = false
        dao.invalidateCache()
        assertEquals(listOf("readable", "weekly"), textsOf(dao))
        assertEquals(0, dao.undecryptableCount, "the damaged row is gone")
    }

    private val vacuumPrefs get() = context.getSharedPreferences("clipboard_db", Context.MODE_PRIVATE)
    private fun databaseFileHolds(text: String) =
        text in File(Database.getInstance(context).readableDatabase.path).readBytes().toString(Charsets.ISO_8859_1)

    @Test
    fun deletedClipsOfAnOlderReleaseLeaveTheFileAndAFailureIsTriedAgain() {
        val dao = daoWith(WorkingCipher)
        val db = Database.getInstance(context).writableDatabase
        db.rawQuery("PRAGMA secure_delete = OFF", null).use { it.moveToFirst() } // as up to 6.8.16
        val secret = "deleted secret ".repeat(500)
        insertReadableRow(1_000L, false, secret, null)
        db.delete("CLIPBOARD", null, null)
        db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
        assertTrue(databaseFileHolds("deleted secret"))
        vacuumPrefs.edit().clear().commit()

        db.beginTransaction() // a VACUUM fails in a transaction
        try { dao.ensureCacheLoaded() } finally { db.endTransaction() }
        assertEquals(0, vacuumPrefs.getInt("vacuumed_in_version", 0))
        assertTrue(databaseFileHolds("deleted secret"))

        ClipboardDao.createForTest(context, WorkingCipher).ensureCacheLoaded() // the next start
        assertFalse(databaseFileHolds("deleted secret"))
        assertEquals(BuildConfig.VERSION_CODE, vacuumPrefs.getInt("vacuumed_in_version", 0))
    }

    @Test
    fun readableRowsStayWhenTheyCannotBeEncrypted() {
        for (cipher in listOf(FailingCipher, BrokenKeystoreCipher, NoKeystoreCipher)) {
            val dao = daoWith(cipher)
            insertReadableRow(1_000L, true, "old pinned", "note")
            dao.ensureCacheLoaded()
            assertEquals("old pinned", dao.getAt(0).text)
            assertEquals("note", dao.getAt(0).annotation)
            assertEquals(1, readableRows())
        }
    }

    @Test
    fun tooLongTextIsNotStored() {
        // A restore calls addPinnedClip with text that never went through the capture cap.
        val dao = daoWith(WorkingCipher)
        dao.addPinnedClip(1L, "a".repeat(ClipboardHistoryManager.MAX_CLIP_TEXT_LENGTH + 1))
        assertEquals(0, dao.count())
        assertEquals(null, rawTextColumn(), "nothing should have reached the database")
    }

    /** Makes each [operation] on the table fail, as a full disk or an IO error does. */
    private fun withFailing(operation: String, block: () -> Unit) {
        val db = Database.getInstance(context).writableDatabase
        db.execSQL("CREATE TRIGGER fail_write BEFORE $operation ON CLIPBOARD BEGIN SELECT RAISE(ABORT, 'disk full'); END")
        try {
            block()
        } finally {
            db.execSQL("DROP TRIGGER fail_write")
        }
    }

    @Test
    fun aFailedInsertIsNotKeptInMemoryAndDoesNotLogTheClip() {
        val dao = daoWith(NoKeystoreCipher)
        Log.clearForTests()
        ShadowLog.clear()
        withFailing("INSERT") { dao.addClip(1_000L, false, "private clip") }

        assertEquals(0, dao.count(), "a clip that is not in the database must not look stored")
        assertTrue(Log.getLog().any { "clipboard write failed" in it.message })
        val lines = Log.getLog().map { it.message } +
            ShadowLog.getLogs().map { "${it.msg} ${it.throwable?.stackTraceToString()}" }
        lines.forEach { assertFalse("private clip" in it, it) }
    }

    @Test
    fun aFailedUpdateOrDeleteDoesNotThrow() {
        val dao = daoWith(NoKeystoreCipher)
        dao.addClip(1_000L, false, "first")
        dao.addClip(2_000L, false, "second")
        withFailing("UPDATE") {
            dao.addClip(3_000L, false, "first") // moves the existing clip to the top
            dao.togglePinned(dao.getAt(0).id)
            dao.incrementUseCount(dao.getAt(0).id)
            dao.setAnnotation(dao.getAt(0).id, "note")
        }
        withFailing("DELETE") {
            dao.deleteById(dao.getAt(0).id)
            dao.deleteClipAt(0)
            dao.addClip(4_000L, false, "third")
            dao.clearNonPinned()
            dao.addClip(5_000L, false, "fourth")
            dao.clear()
        }
        assertEquals(0, dao.count())
    }
}
