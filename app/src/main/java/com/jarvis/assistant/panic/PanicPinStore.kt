package com.jarvis.assistant.panic

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

enum class SecretSaveResult {
    SAVED,
    INVALID_FORMAT,
    COLLIDES_WITH_OTHER_SECRET
}

/**
 * Stores the salted SHA-256 hashes of the owner's Panic Disarm PIN and Offline SMS Panic Password
 * inside Keystore-backed [EncryptedSharedPreferences] (never equal to one another).
 * Persists armed status, timed-panic deadline, temp-PIN flag, prior DND filter, and SMS trigger
 * rate-limit timestamp in device-protected storage for service recovery across reboots.
 * Raw PINs and passwords are never persisted or logged.
 */
object PanicPinStore {

    private const val TAG = "PanicPinStore"
    private const val PIN_FILE = "arkitak_panic_vault"
    private const val STATE_FILE = "arkitak_panic_state"
    private const val K_PIN_HASH = "pin_hash"
    private const val K_PIN_SALT = "pin_salt"
    private const val K_SMS_PW_HASH = "sms_panic_pw_hash"
    private const val K_SMS_PW_SALT = "sms_panic_pw_salt"
    private const val K_ARMED = "panic_armed"
    private const val K_ARMED_AT = "panic_armed_at"
    private const val K_ARMED_UNTIL = "panic_armed_until"
    private const val K_ARMED_DURATION_MS = "panic_armed_duration_ms"
    private const val K_TEMP_PIN_SESSION = "panic_temp_pin_session"
    private const val K_PREV_DND_FILTER = "panic_prev_dnd_filter"
    private const val K_PREV_DND_SUPPRESSED = "panic_prev_dnd_suppressed"
    private const val K_SMS_LAST_TRIGGER_AT = "panic_sms_last_trigger_at"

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

    fun savePin(ctx: Context, rawPin: String): Boolean =
        savePinCheckingCollision(ctx, rawPin) == SecretSaveResult.SAVED

    fun savePinCheckingCollision(ctx: Context, rawPin: String): SecretSaveResult {
        val clean = rawPin.trim()
        if (!PanicPolicy.isValidPinFormat(clean)) return SecretSaveResult.INVALID_FORMAT
        if (verifySmsPassword(ctx, clean)) return SecretSaveResult.COLLIDES_WITH_OTHER_SECRET
        val salt = PanicPolicy.generateSalt()
        val hash = PanicPolicy.hashPin(clean, salt)
        val ok = pinPrefs(ctx).edit()
            .putString(K_PIN_HASH, hash)
            .putString(K_PIN_SALT, salt)
            .commit()
        return if (ok) SecretSaveResult.SAVED else SecretSaveResult.INVALID_FORMAT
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

    // ---- PART D: Offline SMS Panic Password (salted SHA-256 in same EncryptedSharedPreferences vault)

    fun hasSmsPassword(ctx: Context): Boolean {
        val p = pinPrefs(ctx)
        return !p.getString(K_SMS_PW_HASH, null).isNullOrEmpty() && !p.getString(K_SMS_PW_SALT, null).isNullOrEmpty()
    }

    fun saveSmsPassword(ctx: Context, rawPassword: String): SecretSaveResult {
        val clean = rawPassword.trim()
        if (!PanicPolicy.isValidSmsPanicPasswordFormat(clean)) return SecretSaveResult.INVALID_FORMAT
        // Hard invariant: offline SMS panic trigger can NEVER equal the on-device Disarm PIN.
        if (verifyPin(ctx, clean)) return SecretSaveResult.COLLIDES_WITH_OTHER_SECRET
        val salt = PanicPolicy.generateSalt()
        val hash = PanicPolicy.hashSmsPassword(clean, salt)
        val ok = pinPrefs(ctx).edit()
            .putString(K_SMS_PW_HASH, hash)
            .putString(K_SMS_PW_SALT, salt)
            .commit()
        return if (ok) SecretSaveResult.SAVED else SecretSaveResult.INVALID_FORMAT
    }

    fun clearSmsPassword(ctx: Context) {
        pinPrefs(ctx).edit().remove(K_SMS_PW_HASH).remove(K_SMS_PW_SALT).commit()
    }

    fun verifySmsPassword(ctx: Context, rawIncomingBody: String): Boolean {
        val p = pinPrefs(ctx)
        val hash = p.getString(K_SMS_PW_HASH, null).orEmpty()
        val salt = p.getString(K_SMS_PW_SALT, null).orEmpty()
        return PanicPolicy.verifySmsPassword(rawIncomingBody, hash, salt)
    }

    // ---- Device-protected persisted Panic state

    fun isArmedPersisted(ctx: Context): Boolean =
        statePrefs(ctx).getBoolean(K_ARMED, false)

    fun armedAtMs(ctx: Context): Long =
        statePrefs(ctx).getLong(K_ARMED_AT, 0L)

    fun armedUntilMs(ctx: Context): Long =
        statePrefs(ctx).getLong(K_ARMED_UNTIL, 0L)

    fun armedDurationMs(ctx: Context): Long =
        statePrefs(ctx).getLong(K_ARMED_DURATION_MS, 0L)

    fun isTempPinSession(ctx: Context): Boolean =
        statePrefs(ctx).getBoolean(K_TEMP_PIN_SESSION, false)

    fun setArmedPersisted(
        ctx: Context,
        armed: Boolean,
        atMs: Long = System.currentTimeMillis(),
        untilMs: Long = 0L,
        durationMs: Long = 0L,
        tempPinSession: Boolean = false
    ) {
        statePrefs(ctx).edit()
            .putBoolean(K_ARMED, armed)
            .putLong(K_ARMED_AT, if (armed) atMs else 0L)
            .putLong(K_ARMED_UNTIL, if (armed && untilMs > 0L) untilMs else 0L)
            .putLong(K_ARMED_DURATION_MS, if (armed && durationMs > 0L) durationMs else 0L)
            .putBoolean(K_TEMP_PIN_SESSION, armed && tempPinSession)
            .commit()
    }

    fun previousDndFilter(ctx: Context): Int =
        statePrefs(ctx).getInt(K_PREV_DND_FILTER, -1)

    fun setPreviousDndFilter(ctx: Context, filter: Int) {
        statePrefs(ctx).edit().putInt(K_PREV_DND_FILTER, filter).apply()
    }

    fun previousDndSuppressedEffects(ctx: Context): Int =
        statePrefs(ctx).getInt(K_PREV_DND_SUPPRESSED, -1)

    fun setPreviousDndSuppressedEffects(ctx: Context, effects: Int) {
        statePrefs(ctx).edit().putInt(K_PREV_DND_SUPPRESSED, effects).apply()
    }

    fun lastSmsTriggerAtMs(ctx: Context): Long =
        statePrefs(ctx).getLong(K_SMS_LAST_TRIGGER_AT, 0L)

    fun setLastSmsTriggerAtMs(ctx: Context, atMs: Long) {
        statePrefs(ctx).edit().putLong(K_SMS_LAST_TRIGGER_AT, atMs).commit()
    }
}
