package com.jarvis.assistant.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.Locale

/**
 * The encrypted box for the phone's unlock password and app-locker passwords.
 *
 * - Names AND values are encrypted (AES-256, key kept in the Android Keystore), so the file on disk is unreadable
 *   without this phone's hardware-backed key. Backups are off for the app.
 * - The AI model (Gemini) NEVER receives a password. It can only call unlock_phone / unlock_app, and ARKITAK itself
 *   reads the password here, types it on the screen, and forgets it. Passwords are typed in by the user on the Vault
 *   screen (which blocks screenshots), never spoken.
 * - Nothing here is ever logged.
 */
object SecretVault {
    private const val TAG = "SecretVault"
    private const val FILE = "arkitak_vault"
    private const val PHONE = "phone"
    private const val APP_PREFIX = "app:"
    private const val LABEL_PREFIX = "label:"

    @Volatile private var cached: SharedPreferences? = null

    private fun prefs(ctx: Context): SharedPreferences? {
        cached?.let { return it }
        return try {
            val app = ctx.applicationContext
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                app, FILE, key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            ).also { cached = it }
        } catch (e: Exception) {
            Log.e(TAG, "encrypted storage could not be opened: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun norm(label: String) = label.trim().lowercase(Locale.ROOT)

    /** False when the phone's Keystore could not be opened (nothing can be saved or read then). */
    fun isAvailable(ctx: Context): Boolean = prefs(ctx) != null

    fun hasPhone(ctx: Context): Boolean = prefs(ctx)?.contains(PHONE) == true

    fun savePhone(ctx: Context, secret: String): Boolean =
        prefs(ctx)?.edit()?.putString(PHONE, secret)?.commit() == true

    fun removePhone(ctx: Context) {
        prefs(ctx)?.edit()?.remove(PHONE)?.commit()
    }

    fun saveApp(ctx: Context, label: String, secret: String): Boolean {
        val n = norm(label)
        if (n.isEmpty() || secret.isEmpty()) return false
        return prefs(ctx)?.edit()?.putString(APP_PREFIX + n, secret)?.putString(LABEL_PREFIX + n, label.trim())?.commit() == true
    }

    fun removeApp(ctx: Context, label: String) {
        val n = norm(label)
        prefs(ctx)?.edit()?.remove(APP_PREFIX + n)?.remove(LABEL_PREFIX + n)?.commit()
    }

    /** The display names only (never the passwords). */
    fun appLabels(ctx: Context): List<String> =
        prefs(ctx)?.all?.filterKeys { it.startsWith(LABEL_PREFIX) }?.values?.mapNotNull { it as? String }?.sorted().orEmpty()

    /** Matches a spoken app name ("whatsapp", "gallery lock") to a saved label; null if none or ambiguous. */
    fun findAppLabel(ctx: Context, spoken: String): String? {
        val q = norm(spoken)
        if (q.isEmpty()) return null
        val labels = appLabels(ctx)
        labels.firstOrNull { norm(it) == q }?.let { return it }
        val hits = labels.filter { norm(it).contains(q) || q.contains(norm(it)) }
        return hits.singleOrNull()
    }

    /**
     * The saved phone password as a char array. The CALLER must wipe it (fill with '\u0000') right after typing.
     * Returns null if nothing is saved.
     */
    fun phoneChars(ctx: Context): CharArray? = prefs(ctx)?.getString(PHONE, null)?.toCharArray()

    fun appChars(ctx: Context, label: String): CharArray? = prefs(ctx)?.getString(APP_PREFIX + norm(label), null)?.toCharArray()
}
