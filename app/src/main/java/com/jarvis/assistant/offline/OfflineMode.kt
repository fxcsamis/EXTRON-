package com.jarvis.assistant.offline

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.KeepAlive
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Offline (text-only) mode + SMS-command settings.
 * Offline mode = ARKITAK's voice/LLM session is off for a set time (re-uses the existing snooze so nothing
 * restarts it), but the text chat window and the SMS command receiver keep working without any LLM.
 */
object OfflineMode {

    enum class PinResult { OK, WRONG, LOCKED }

    private const val TAG = "OfflineMode"
    private const val PREFS = "arkitak_offline"
    private const val K_UNTIL = "offline_until"
    private const val K_PIN = "sms_pin_hash"
    private const val K_SALT = "sms_salt"
    private const val K_SMS_ON = "sms_enabled"
    private const val K_FAILS = "sms_fails"
    private const val K_LOCK_UNTIL = "sms_lock_until"
    private const val CHANNEL = "arkitak_offline"
    private const val NOTIF_ID = 7342

    private val _isOfflineFlow = kotlinx.coroutines.flow.MutableStateFlow(false)
    val isOfflineFlow: kotlinx.coroutines.flow.StateFlow<Boolean> = _isOfflineFlow

    private fun p(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun until(c: Context): Long = p(c).getLong(K_UNTIL, 0L)

    fun isOffline(c: Context): Boolean {
        val on = until(c) > System.currentTimeMillis()
        if (_isOfflineFlow.value != on) _isOfflineFlow.value = on
        return on
    }

    fun refreshFlow(c: Context): Boolean = isOffline(c)

    fun untilText(c: Context): String =
        SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(until(c)))

    /** Starts offline mode for [durationMs]. Returns the end time (epoch ms). Voice is stopped by [stopVoice]. */
    fun start(c: Context, durationMs: Long): Long {
        SleepMode.endSilent(c)
        val until = KeepAlive.startSnooze(c, durationMs)
        p(c).edit().putLong(K_UNTIL, until).apply()
        _isOfflineFlow.value = true
        showNotification(c, until)
        return until
    }

    /** Clears offline mode silently without waking voice (used when switching to Sleep Mode). */
    fun endSilent(c: Context) {
        p(c).edit().remove(K_UNTIL).apply()
        _isOfflineFlow.value = false
        try {
            NotificationManagerCompat.from(c.applicationContext).cancel(NOTIF_ID)
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("OfflineMode", e) }
        KeepAlive.endSnooze(c)
    }

    fun end(c: Context) {
        endSilent(c)
        KeepAlive.activateAfterSnooze(c, "offline-ended")
        KeepAlive.scheduleWatchdog(c)
    }

    /** Stops the running voice service (if any) without marking it "user stopped". */
    fun stopVoice(c: Context) {
        try {
            c.applicationContext.stopService(Intent(c.applicationContext, JarvisConversationService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "stopVoice: ${e.message}")
        }
    }

    private fun showNotification(c: Context, until: Long) {
        try {
            val app = c.applicationContext
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "ARKITAK offline mode", NotificationManager.IMPORTANCE_LOW)
            )

            val open = PendingIntent.getActivity(
                app, 0,
                Intent(app, ChatWindowActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val left = (until - System.currentTimeMillis()).coerceAtLeast(1_000L)
            val n = NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle("ARKITAK offline mode")
                .setContentText("ভয়েস বন্ধ। চ্যাট করতে ট্যাপ করুন।")
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(left)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            NotificationManagerCompat.from(app).notify(NOTIF_ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "Could not show offline notification: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- SMS settings

    fun hasPin(c: Context): Boolean = !p(c).getString(K_PIN, "").isNullOrEmpty()

    fun smsEnabled(c: Context): Boolean =
        p(c).getBoolean(K_SMS_ON, false) && (hasPin(c) || ownerNumber(c).isNotBlank())

    fun setSmsEnabled(c: Context, on: Boolean) {
        p(c).edit().putBoolean(K_SMS_ON, on).apply()
    }

    // ---------------------------------------------------------------- SMS password
    // The SMS "PIN" is now a PASSWORD: letters and digits, at least 6 characters (for example akt705645).
    // It is compared case-insensitively on purpose: phone keyboards capitalise the first letter of an SMS.

    private const val GUARD = "arkitak_sms_guard"
    private const val K_OWNER = "sms_owner_number"
    private const val K_THREAD_PREFIX = "sms_thread:"
    private const val MAX_THREAD_TURNS = 12
    private const val MAX_SENDER_FAILS = 5
    private const val SENDER_LOCK_MS = 10 * 60_000L
    private const val GLOBAL_WINDOW_MS = 60 * 60_000L
    private const val GLOBAL_MAX_FAILS = 20
    private const val GLOBAL_LOCK_MS = 30 * 60_000L

    private fun guard(c: Context) = c.applicationContext.getSharedPreferences(GUARD, Context.MODE_PRIVATE)

    /** 6-32 letters or digits. (Symbols and spaces are not allowed: they break SMS parsing.) */
    fun isValidPassword(pw: String): Boolean = Regex("^[A-Za-z0-9]{6,32}$").matches(pw)

    /** lower-case, Bangla digits turned into ASCII digits, so "Akt705645" and "akt705645" are the same password. */
    internal fun canon(pw: String): String {
        val sb = StringBuilder()
        for (ch in pw.trim().lowercase(Locale.ROOT)) sb.append(if (ch in '\u09E6'..'\u09EF') ('0' + (ch - '\u09E6')) else ch)
        return sb.toString()
    }

    private fun saltOf(c: Context): String {
        var salt = p(c).getString(K_SALT, null)
        if (salt == null) {
            val b = ByteArray(16)
            SecureRandom().nextBytes(b)
            salt = b.joinToString("") { "%02x".format(it) }
            p(c).edit().putString(K_SALT, salt).apply()
        }
        return salt
    }

    private fun legacyHash(c: Context, pin: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest((saltOf(c) + pin).toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    /** New passwords are stored with PBKDF2 (slow on purpose, so guessing a leaked hash is hard). */
    private fun hash(c: Context, pw: String): String {
        val spec = PBEKeySpec(canon(pw).toCharArray(), saltOf(c).toByteArray(Charsets.UTF_8), 60_000, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return "p2:" + key.joinToString("") { "%02x".format(it) }
    }

    private fun matches(c: Context, stored: String, pw: String): Boolean {
        val expected = if (stored.startsWith("p2:")) hash(c, pw) else legacyHash(c, pw.trim()) // old digit PINs keep working
        return MessageDigest.isEqual(stored.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    fun setPin(c: Context, pin: String) {
        p(c).edit().putString(K_PIN, hash(c, pin)).putInt(K_FAILS, 0).remove(K_LOCK_UNTIL).apply()
        guard(c).edit().clear().apply()
    }

    // ---- who may send SMS commands (optional allow-list: the owner's own number)

    private fun digitsOf(n: String): String = n.filter { it.isDigit() }.takeLast(10)

    fun ownerNumber(c: Context): String = p(c).getString(K_OWNER, "").orEmpty()

    fun setOwnerNumber(c: Context, number: String?) {
        p(c).edit().apply { if (number.isNullOrBlank()) remove(K_OWNER) else putString(K_OWNER, number.trim()) }.apply()
    }

    /** True when no owner number is set (everyone may try the password), or when [sender] is that number. */
    fun senderAllowed(c: Context, sender: String): Boolean {
        val owner = ownerNumber(c)
        if (owner.isBlank()) return true
        val a = digitsOf(owner)
        return a.isNotEmpty() && a == digitsOf(sender)
    }

    /** True when an explicit owner number is configured and [sender] matches it (allows direct SMS without `ARK <pw>`). */
    fun isAuthorizedDirectOwnerSms(c: Context, sender: String): Boolean {
        val ownerDigits = digitsOf(ownerNumber(c))
        val senderDigits = digitsOf(sender)
        return ownerDigits.length >= 7 && senderDigits.length >= 7 && ownerDigits == senderDigits
    }

    private fun senderKey(sender: String): String {
        val d = digitsOf(sender)
        return if (d.length >= 6) d else sender.trim().lowercase(Locale.ROOT).take(24)
    }

    fun appendSmsTurn(c: Context, sender: String, role: String, text: String) {
        val clean = text.trim().take(900)
        if (clean.isEmpty()) return
        val key = "$K_THREAD_PREFIX${senderKey(sender)}"
        val arr = try {
            org.json.JSONArray(p(c).getString(key, "[]"))
        } catch (_: Exception) {
            org.json.JSONArray()
        }
        arr.put(
            org.json.JSONObject()
                .put("r", if (role == "model") "model" else "user")
                .put("t", clean)
        )
        val trimmed = org.json.JSONArray()
        val start = (arr.length() - MAX_THREAD_TURNS).coerceAtLeast(0)
        for (i in start until arr.length()) {
            arr.optJSONObject(i)?.let { trimmed.put(it) }
        }
        p(c).edit().putString(key, trimmed.toString()).apply()
    }

    fun recentSmsTurns(c: Context, sender: String): List<Pair<String, String>> {
        val key = "$K_THREAD_PREFIX${senderKey(sender)}"
        val arr = try {
            org.json.JSONArray(p(c).getString(key, "[]"))
        } catch (_: Exception) {
            return emptyList()
        }
        val out = ArrayList<Pair<String, String>>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val role = obj.optString("r", "user")
            val msg = obj.optString("t", "").trim()
            if (msg.isNotEmpty()) out += role to msg
        }
        return out
    }

    fun clearSmsThread(c: Context, sender: String) {
        p(c).edit().remove("$K_THREAD_PREFIX${senderKey(sender)}").apply()
    }

    /**
     * Checks the password of an SMS command.
     * - 5 wrong tries lock ONLY that sender for 10 minutes (a stranger can no longer lock the owner out).
     * - 20 wrong tries from anyone within an hour lock everybody for 30 minutes (stops guessing with many fake senders).
     */
    fun tryPin(c: Context, pin: String, sender: String = ""): PinResult {
        val now = System.currentTimeMillis()
        val g = guard(c)
        if (g.getLong("gl", 0L) > now) return PinResult.LOCKED
        val sk = senderKey(sender)
        if (g.getLong("l:$sk", 0L) > now) return PinResult.LOCKED

        val stored = p(c).getString(K_PIN, "").orEmpty()
        if (stored.isNotEmpty() && matches(c, stored, pin)) {
            g.edit().remove("f:$sk").remove("l:$sk").apply()
            return PinResult.OK
        }

        val e = g.edit()
        if (g.all.size > 400) e.clear() // many fake senders: do not let the list grow forever
        val fails = g.getInt("f:$sk", 0) + 1
        if (fails >= MAX_SENDER_FAILS) e.putInt("f:$sk", 0).putLong("l:$sk", now + SENDER_LOCK_MS) else e.putInt("f:$sk", fails)
        var windowStart = g.getLong("gw", 0L)
        var globalFails = g.getInt("gf", 0)
        if (now - windowStart > GLOBAL_WINDOW_MS) { windowStart = now; globalFails = 0 }
        globalFails++
        if (globalFails >= GLOBAL_MAX_FAILS) {
            e.putLong("gl", now + GLOBAL_LOCK_MS).putInt("gf", 0).putLong("gw", now)
        } else {
            e.putInt("gf", globalFails).putLong("gw", windowStart)
        }
        e.apply()
        return PinResult.WRONG
    }
}
