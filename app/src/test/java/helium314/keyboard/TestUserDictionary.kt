// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.UserDictionary
import org.robolectric.Robolectric

/** The personal dictionary of Android, which Robolectric does not have. */
class TestUserDictionary : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?) =
        MatrixCursor(arrayOf(UserDictionary.Words.WORD, UserDictionary.Words.FREQUENCY)).apply { words.forEach { addRow(arrayOf(it, 250)) } }

    @Synchronized
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        words = words + values!!.getAsString(UserDictionary.Words.WORD)
        return uri
    }

    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0

    companion object {
        @Volatile
        var words = emptyList<String>()

        fun install(words: List<String>) {
            this.words = words
            Robolectric.buildContentProvider(TestUserDictionary::class.java).create(UserDictionary.AUTHORITY)
        }
    }
}
