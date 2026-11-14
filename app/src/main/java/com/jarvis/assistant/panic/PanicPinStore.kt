package com.jarvis.assistant.panic

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores the salted SHA-256 hash of the owner's Panic PIN inside Keystore-backed [EncryptedSharedPreferences]
 * (and persists armed status safely in device-protected storage for service recovery across process restarts).
 * Raw PINs are never persisted or logged.
 */
object PanicPinStore {

    private const val TAG = "PanicPinStore"
    private const val PIN_FILE = "arkitak_panic_vault"
    private const val STATE_FILE = "arkitak_panic_state"
    private const val K_PIN_HASH = "pin_hash"
    private const val K_PIN_SALT = "pin_salt"
    private const val K_ARMED = "panic_armed"
    private const val K_ARMED_AT = "panic_armed_at"

    @Volatile
    private var cachedPinPrefs: SharedPreferences? = null

    private fun pinPrefs(ctx: Context): SharedPreferences = cachedPinPrefs ?: synchronized(this) {
        cachedPinPrefs ?: buildPinPrefs(ctx).also { cachedPinPrefs = it }
    }

    private fun buildPinPrefs(ctx: Context): SharedPreferences {
        val app = ctx.applicationContext
        return try {
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                app,
                PIN_FILE,
                key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Log.w(TAG, "EncryptedSharedPreferences unavailable, falling back to private prefs: ${e.javaClass.simpleName}")
            app.getSharedPreferences(PIN_FILE + "_fallback", Context.MODE_PRIVATE)
        }
    }

    private fun statePrefs(ctx: Context): SharedPreferences {
        val app = ctx.applicationContext
        val storageCtx = if (Build.VERSION.SDK_INT >= 24) {
            try { app.createDeviceProtectedStorageContext() } catch (_: Throwable) { app }
        } else {
            app
        }
        return storageCtx.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
    }

    fun hasPin(ctx: Context): Boolean {
        val p = pinPrefs(ctx)
        return !p.getString(K_PIN_HASH, null).isNullOrEmpty() && !p.getString(K_PIN_SALT, null).isNullOrEmpty()
    }

    fun savePin(ctx: Context, rawPin: String): Boolean {
        val clean = rawPin.trim()
        if (!PanicPolicy.isValidPinFormat(clean)) return false
        val salt = PanicPolicy.generateSalt()
        val hash = PanicPolicy.hashPin(clean, salt)
        return pinPrefs(ctx).edit()
            .putString(K_PIN_HASH, hash)
            .putString(K_PIN_SALT, salt)
            .commit()
    }

    fun clearPin(ctx: Context) {
        pinPrefs(ctx).edit().remove(K_PIN_HASH).remove(K_PIN_SALT).commit()
    }

    fun verifyPin(ctx: Context, rawInput: String): Boolean {
        val p = pinPrefs(ctx)
        val hash = p.getString(K_PIN_HASH, null).orEmpty()
        val salt = p.getString(K_PIN_SALT, null).orEmpty()
        return PanicPolicy.verifyPin(rawInput.trim(), hash, salt)
    }

    fun isArmedPersisted(ctx: Context): Boolean =
        statePrefs(ctx).getBoolean(K_ARMED, false)

    fun setArmedPersisted(ctx: Context, armed: Boolean, atMs: Long = System.currentTimeMillis()) {
        statePrefs(ctx).edit()
            .putBoolean(K_ARMED, armed)
            .putLong(K_ARMED_AT, if (armed) atMs else 0L)
            .apply()
    }
}
