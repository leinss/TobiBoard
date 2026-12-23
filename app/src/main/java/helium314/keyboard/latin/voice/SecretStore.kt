// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs

/**
 * Stores sensitive values (currently: AI provider API keys) in an EncryptedSharedPreferences
 * bucket when the device supports it (API 23+).
 *
 * Migrates any plaintext value in the normal prefs file into the encrypted store on first use.
 */
object SecretStore {

    private const val TAG = "SecretStore"
    private const val ENCRYPTED_FILE = "tobiboard_secrets"

    fun isSecureStorageAvailable(context: Context): Boolean = securePrefs(context) != null

    /**
     * True when [key] can go into an HTTP header: printable ASCII, no space. The HTTP stack of
     * Android rejects other characters, and its exception text holds the full header value.
     */
    fun isValidApiKey(key: String): Boolean = key.isNotEmpty() && key.all { it in '!'..'~' }

    /**
     * Force the EncryptedSharedPreferences and AndroidKeyStore master key to be loaded from
     * background code. Called once at app start so the IME's first transcription does not pay
     * the cold-decrypt cost on the input thread. Best-effort: if the keystore is transiently
     * unhappy at boot, the next real read/write will simply retry.
     */
    fun warmUp(context: Context) {
        securePrefs(context)
    }

    /**
     * The stored key, or [default] when there is none or when the stored one fails
     * [isValidApiKey]. Every request header is built from this value, so a bad key saved by an
     * older version ends here instead of in an exception text.
     */
    fun getApiKey(context: Context, prefKey: String, default: String): String =
        readApiKey(securePrefs(context), context.prefs(), prefKey, default)

    fun setApiKey(context: Context, prefKey: String, value: String) =
        writeApiKey(securePrefs(context), context.prefs(), prefKey, value)

    /**
     * The migration and fallback rules, with both preference files passed in so they can be
     * exercised without an AndroidKeyStore: [secure] is null exactly when the encrypted store
     * could not be opened.
     */
    @Suppress("UseKtx") // see writeApiKey: commit()'s result is the point
    internal fun readApiKey(
        secure: SharedPreferences?,
        plain: SharedPreferences,
        prefKey: String,
        default: String,
    ): String {
        // No encrypted store means no key, not a plaintext fallback: handing the caller the legacy
        // value here would keep it readable on disk forever.
        if (secure == null) return default
        val encrypted = secure.getString(prefKey, null)
        if (encrypted != null) return usableKeyOr(encrypted, default)
        // First-run migration: if a plaintext value exists in normal prefs, move it here
        // and scrub the original.
        val legacy = plain.getString(prefKey, null)
        if (!legacy.isNullOrBlank()) {
            // Commit the secure copy to disk and check it landed before scrubbing the plaintext
            // one. commit() returns false on a real write failure (full disk, I/O error), and
            // scrubbing anyway would delete the only remaining copy of the key.
            val stored = secure.edit().putString(prefKey, legacy).commit()
            if (stored) plain.edit { remove(prefKey) }
            else Log.w(TAG, "could not persist the migrated key; keeping the plaintext copy")
            return usableKeyOr(legacy, default)
        }
        return default
    }

    /** An empty stored value is a key the user removed, so it stays empty. */
    private fun usableKeyOr(stored: String, default: String): String {
        val key = stored.trim()
        return if (key.isEmpty() || isValidApiKey(key)) key else default
    }

    // The KTX edit {} helper swallows commit()'s result, and the whole point here is to check it
    // before scrubbing the only other copy of the key.
    @Suppress("UseKtx")
    internal fun writeApiKey(
        secure: SharedPreferences?,
        plain: SharedPreferences,
        prefKey: String,
        value: String,
    ) {
        if (secure == null) throw IllegalStateException("Secure storage unavailable")
        // The dialogs check this before they enable OK. The message must not quote the value.
        require(value.isEmpty() || isValidApiKey(value)) { "Invalid API key" }
        if (!secure.edit().putString(prefKey, value).commit())
            throw IllegalStateException("Could not persist the API key")
        // Ensure no stale plaintext copy remains (only scrub once the secure write is persisted).
        plain.edit { remove(prefKey) }
    }

    private fun securePrefs(context: Context): SharedPreferences? {
        // EncryptedSharedPreferences relies on KeyGenParameterSpec (API 23+). Keep the reference
        // inside this method so the class isn't loaded on older devices.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            EncryptedPrefsFactory.create(context, ENCRYPTED_FILE)
        } catch (e: Exception) {
            // Transient AndroidKeyStore failures (e.g. user has not unlocked the device yet,
            // OS update mid-flight) used to trigger an automatic destructive recovery here that
            // wiped the user's stored API keys. That made one-shot transient hiccups permanent.
            // Now we just surface the failure: callers see "no API key" and can retry, or the
            // user can hit `clearSecureStorage()` from settings if the prefs file really is
            // corrupted. Cause chain is logged for diagnosis.
            Log.w(TAG, "Failed to open encrypted prefs", e)
            null
        }
    }

    /**
     * Explicit user-initiated reset of the encrypted prefs file. **This destroys all stored API
     * keys.** Wire from a settings screen, never from automatic recovery — the encrypted prefs
     * file is sometimes unreadable for transient reasons (locked keystore, OS update mid-flight)
     * that resolve on their own.
     */
    fun clearSecureStorage(context: Context) {
        try {
            context.getSharedPreferences(ENCRYPTED_FILE, Context.MODE_PRIVATE).edit(commit = true) {
                clear()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                context.deleteSharedPreferences(ENCRYPTED_FILE)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear encrypted prefs file", e)
        }
    }
}

private object EncryptedPrefsFactory {
    fun create(context: Context, name: String): SharedPreferences {
        val spec = androidx.security.crypto.MasterKeys.AES256_GCM_SPEC
        val masterKeyAlias = androidx.security.crypto.MasterKeys.getOrCreate(spec)
        return androidx.security.crypto.EncryptedSharedPreferences.create(
            name,
            masterKeyAlias,
            context.applicationContext,
            androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
}
