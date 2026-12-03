package com.jarvis.assistant.powerguard

import android.accessibilityservice.AccessibilityService
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.jarvis.assistant.util.DeviceLocation
import com.jarvis.assistant.util.LocationFix
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Anti-theft / phone-watch for the owner, reporting to his own Telegram bot:
 *  - the moment the power menu opens (someone holds the power button to switch off or restart): phone status + a LIVE location;
 *  - the moment the phone really shuts down or restarts: a last message with status and last known place;
 *  - when the phone is switched on again (even before the screen is unlocked): "phone is ON again", why it was off,
 *    status and the location, then live location again;
 *  - very low battery: location before the phone dies.
 *
 * Everything it needs (bot token, chat id, last battery/location) is kept in DEVICE-PROTECTED storage so it also works
 * right after boot, before the PIN is typed. Nothing here blocks or changes the phone: it only reports.
 */
object PowerGuard {
    private const val TAG = "PowerGuard"
    private const val PREFS = "arkitak_powerguard"
    private const val API = "https://api.telegram.org"
    const val ACTION_RETRY = "com.jarvis.assistant.POWERGUARD_RETRY"
    private const val LIVE_SECONDS = 10_800 // a live-location message stays live for 3 hours

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var started = false
    @Volatile private var lastPowerMenuAt = 0L
    @Volatile private var liveJob: Job? = null
    @Volatile private var liveMessageId = 0L

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()
    }

    // ------------------------------------------------------------------ storage (works before the first unlock)

    fun store(ctx: Context): SharedPreferences {
        val app = ctx.applicationContext
        val c = if (Build.VERSION.SDK_INT >= 24) app.createDeviceProtectedStorageContext() else app
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun isUnlocked(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked ?: true
    } catch (_: Throwable) { true }

    fun enabled(ctx: Context): Boolean = store(ctx).getBoolean("enabled", true)
    fun setEnabled(ctx: Context, on: Boolean) { store(ctx).edit().putBoolean("enabled", on).apply() }
    fun linked(ctx: Context): Boolean = store(ctx).getString("token", "").orEmpty().isNotBlank() && store(ctx).getString("chat", "").orEmpty().isNotBlank()

    /** Copies the Telegram bot link into device-protected storage (only possible after the phone was unlocked once). */
    fun syncCredentials(ctx: Context) {
        if (!isUnlocked(ctx)) return
        try {
            val app = ctx.applicationContext
            val t = com.jarvis.assistant.remote.TelegramRemote.token(app)
            val c = com.jarvis.assistant.remote.TelegramRemote.chatId(app)
            if (t.isNotBlank() && c.isNotBlank()) store(app).edit().putString("token", t).putString("chat", c).apply()
        } catch (e: Throwable) { Log.w(TAG, "credentials not synced: ${e.message}") }
    }

    // ------------------------------------------------------------------ start (called once the phone is unlocked)

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        syncCredentials(app)
        try {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent?) {
                    if (i?.action == Intent.ACTION_SHUTDOWN) {
                        val pr = goAsync()
                        Thread { try { onShutdown(c) } finally { pr.finish() } }.start()
                    }
                }
            }
            ContextCompat.registerReceiver(
                app,
                r,
                IntentFilter(Intent.ACTION_SHUTDOWN),
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Throwable) { Log.w(TAG, "shutdown receiver not registered: ${e.message}") }
        scope.launch { heartbeatLoop(app) }
    }

    private suspend fun heartbeatLoop(app: Context) {
        while (scope.isActive) {
            try {
                syncCredentials(app)
                beat(app)
            } catch (e: Throwable) { Log.w(TAG, "heartbeat: ${e.message}") }
            delay(60_000L)
        }
    }

    private suspend fun beat(app: Context) {
        val b = battery(app)
        val ed = store(app).edit().putInt("last_level", b.level).putBoolean("last_charging", b.charging).putLong("last_beat", System.currentTimeMillis())
        val fix = try { DeviceLocation.getFix(app, preferGps = false, budgetMs = 0L, allowStale = true) } catch (_: Throwable) { null }
        if (fix != null) ed.putString("lat", fix.latitude.toString()).putString("lon", fix.longitude.toString())
            .putFloat("acc", fix.accuracyMeters ?: 0f).putLong("loc_time", System.currentTimeMillis() - fix.ageSeconds * 1000L)
        ed.apply()
        if (!enabled(app) || !linked(app)) return
        // battery about to die: say where the phone is while it still can
        val st = store(app)
        if (b.charging || b.level > 15) { st.edit().putBoolean("low_sent", false).putBoolean("critical_sent", false).apply(); return }
        if (b.level <= 5 && !st.getBoolean("critical_sent", false)) {
            st.edit().putBoolean("critical_sent", true).putBoolean("low_sent", true).apply()
            alert(app, "🪫 ARKITAK: battery is almost empty (${b.level}%), the phone may switch off soon.", live = true)
        } else if (b.level <= 15 && !st.getBoolean("low_sent", false)) {
            st.edit().putBoolean("low_sent", true).apply()
            alert(app, "🔋 ARKITAK: battery is low (${b.level}%).", live = false)
        }
    }

    // ------------------------------------------------------------------ status text

    class Batt(val level: Int, val charging: Boolean, val tempC: Float)

    fun battery(ctx: Context): Batt = try {
        val i = ctx.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        Batt(if (lvl >= 0 && scale > 0) lvl * 100 / scale else -1,
            status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL || plugged != 0, temp)
    } catch (_: Throwable) { Batt(-1, false, 0f) }

    private fun network(ctx: Context): String = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> "no internet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            else -> "connected"
        }
    } catch (_: Throwable) { "unknown" }

    private fun now(): String = SimpleDateFormat("EEE d MMM yyyy, HH:mm:ss", Locale.ENGLISH).format(Date())

    private fun mapLink(lat: Double, lon: Double) = "https://maps.google.com/?q=$lat,$lon"

    fun statusLines(ctx: Context): String {
        val b = battery(ctx)
        val locked = try { (ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked } catch (_: Throwable) { false }
        val sb = StringBuilder()
        sb.append("📱 ${Build.MANUFACTURER} ${Build.MODEL}\n")
        sb.append("🕒 ${now()}\n")
        sb.append("🔋 ${if (b.level >= 0) "${b.level}%" else "?"}${if (b.charging) " (charging)" else ""}, ${"%.1f".format(Locale.ENGLISH, b.tempC)}°C\n")
        sb.append("📶 ${network(ctx)}\n")
        sb.append("🔒 screen ${if (locked) "LOCKED" else "unlocked"}")
        return sb.toString()
    }

    private fun cachedLocationLine(ctx: Context): String {
        val st = store(ctx)
        val lat = st.getString("lat", null)?.toDoubleOrNull() ?: return "📍 no location known yet"
        val lon = st.getString("lon", null)?.toDoubleOrNull() ?: return "📍 no location known yet"
        val ageMin = ((System.currentTimeMillis() - st.getLong("loc_time", 0L)) / 60_000L).coerceAtLeast(0)
        return "📍 last known place (${ageMin} min ago, ±${st.getFloat("acc", 0f).toInt()} m): ${mapLink(lat, lon)}"
    }

    // ------------------------------------------------------------------ Telegram (own small client: also works at boot)

    private fun call(ctx: Context, method: String, build: (FormBody.Builder) -> Unit): JSONObject? {
        val st = store(ctx)
        val token = st.getString("token", "").orEmpty()
        val chat = st.getString("chat", "").orEmpty()
        if (token.isBlank() || chat.isBlank()) return null
        return try {
            val fb = FormBody.Builder().add("chat_id", chat)
            build(fb)
            http.newCall(Request.Builder().url("$API/bot$token/$method").post(fb.build()).build()).execute().use { r ->
                val j = try { JSONObject(r.body?.string().orEmpty()) } catch (_: Exception) { JSONObject() }
                if (r.isSuccessful && j.optBoolean("ok")) j else null
            }
        } catch (e: Exception) { Log.w(TAG, "$method failed: ${e.message}"); null }
    }

    fun sendText(ctx: Context, text: String): Boolean = call(ctx, "sendMessage") { it.add("text", text.take(3900)).add("disable_web_page_preview", "true") } != null

    private fun sendLive(ctx: Context, lat: Double, lon: Double, acc: Float): Long =
        call(ctx, "sendLocation") {
            it.add("latitude", lat.toString()).add("longitude", lon.toString()).add("live_period", LIVE_SECONDS.toString())
            if (acc > 0f) it.add("horizontal_accuracy", acc.coerceAtMost(1500f).toString())
        }?.optJSONObject("result")?.optLong("message_id", 0L) ?: 0L

    private fun editLive(ctx: Context, mid: Long, lat: Double, lon: Double, acc: Float): Boolean =
        call(ctx, "editMessageLiveLocation") {
            it.add("message_id", mid.toString()).add("latitude", lat.toString()).add("longitude", lon.toString())
            if (acc > 0f) it.add("horizontal_accuracy", acc.coerceAtMost(1500f).toString())
        } != null

    private fun stopLive(ctx: Context, mid: Long) { if (mid > 0) call(ctx, "stopMessageLiveLocation") { it.add("message_id", mid.toString()) } }

    // ------------------------------------------------------------------ location

    private suspend fun freshFix(ctx: Context, budgetMs: Long): LocationFix? =
        try { DeviceLocation.getFix(ctx, preferGps = true, budgetMs = budgetMs, allowStale = true) } catch (_: Throwable) { null }

    /** Why no location fix could be obtained, in words the owner can act on. Null when location looks fine. */
    fun locationProblem(ctx: Context): String? {
        val app = ctx.applicationContext
        return when {
            !PermissionHelper.hasLocationPermission(app) -> "location permission is not granted"
            !DeviceLocation.isLocationEnabled(app) -> "the phone's Location toggle is OFF"
            else -> null
        }
    }

    /** Live location in Telegram: first a pin, then it moves by itself (every 20 s for 30 min, then every minute).
     * If no fix can be found at all, says so once instead of staying silent forever. */
    fun startLive(ctx: Context) {
        val app = ctx.applicationContext
        liveJob?.cancel()
        liveJob = scope.launch {
            val deadline = System.currentTimeMillis() + LIVE_SECONDS * 1000L - 60_000L
            var mid = 0L
            var attempts = 0
            var warned = false
            val began = System.currentTimeMillis()
            try {
                while (isActive && System.currentTimeMillis() < deadline) {
                    val fix = freshFix(app, 8_000L)
                    if (fix != null) {
                        if (mid == 0L) { mid = sendLive(app, fix.latitude, fix.longitude, fix.accuracyMeters ?: 0f); liveMessageId = mid }
                        else if (!editLive(app, mid, fix.latitude, fix.longitude, fix.accuracyMeters ?: 0f)) mid = 0L
                    } else {
                        attempts++
                        if (mid == 0L && attempts == 4 && !warned) {
                            warned = true
                            val why = locationProblem(app) ?: "the phone cannot get a GPS/network fix right now (weak signal or indoors)"
                            sendText(app, "⚠️ ARKITAK: I could not get a live location - $why. I will keep trying.")
                        }
                    }
                    delay(if (System.currentTimeMillis() - began < 30 * 60_000L) 20_000L else 60_000L)
                }
            } finally {
                if (mid > 0L) stopLive(app, mid)
            }
        }
    }

    fun stopLiveNow(ctx: Context) { liveJob?.cancel(); liveJob = null }

    // ------------------------------------------------------------------ events

    /** Phone status first (instant, no GPS wait), then the live location. */
    private suspend fun alert(ctx: Context, headline: String, live: Boolean) {
        val text = headline + "\n\n" + statusLines(ctx) + "\n" + cachedLocationLine(ctx)
        var sent = false
        for (i in 1..3) { if (sendText(ctx, text)) { sent = true; break }; delay(2_000L) }
        if (!sent) Log.w(TAG, "alert not delivered")
        if (live) startLive(ctx)
    }

    fun onPowerMenu(ctx: Context) {
        val app = ctx.applicationContext
        if (!enabled(app) || !linked(app)) return
        val t = System.currentTimeMillis()
        if (t - lastPowerMenuAt < 90_000L) return
        lastPowerMenuAt = t
        scope.launch { alert(app, "🚨 ARKITAK ALERT: the POWER MENU was opened. Someone may be switching the phone off or restarting it.", live = true) }
    }

    /** Called from the accessibility service for every window change of the system UI. Cheap when it is not the power menu. */
    fun onAccessibilityEvent(svc: AccessibilityService, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (!PowerMenuDetector.isSystemUiPackage(event.packageName?.toString().orEmpty())) return
        if (!enabled(svc) || !linked(svc)) return
        val texts = ArrayList<String>()
        val ids = ArrayList<String>()
        event.text?.forEach { texts.add(it.toString()) }
        event.contentDescription?.let { texts.add(it.toString()) }
        val src: AccessibilityNodeInfo? = try { event.source } catch (_: Throwable) { null }
        if (src != null) {
            val budget = intArrayOf(80)
            collect(src, texts, ids, 0, budget)
        }
        if (PowerMenuDetector.looksLikePowerMenu(texts, ids)) onPowerMenu(svc)
    }

    @Suppress("DEPRECATION")
    private fun collect(n: AccessibilityNodeInfo, texts: MutableList<String>, ids: MutableList<String>, depth: Int, budget: IntArray) {
        if (budget[0] <= 0 || depth > 8) return
        budget[0]--
        n.text?.let { texts.add(it.toString()) }
        n.contentDescription?.let { texts.add(it.toString()) }
        n.viewIdResourceName?.let { ids.add(it) }
        for (i in 0 until n.childCount) {
            val c = try { n.getChild(i) } catch (_: Throwable) { null } ?: continue
            collect(c, texts, ids, depth + 1, budget)
            if (Build.VERSION.SDK_INT < 33) try { c.recycle() } catch (_: Throwable) { /* node recycle cleanup */ }
        }
    }

    /** The phone is switching off or restarting right now (about 5 seconds are left). Runs on a worker thread. */
    fun onShutdown(ctx: Context) {
        val app = ctx.applicationContext
        val st = store(app)
        val t = System.currentTimeMillis()
        if (t - st.getLong("shutdown_at", 0L) < 30_000L) return
        st.edit().putLong("shutdown_at", t).commit()
        if (!enabled(app) || !linked(app)) return
        val text = "🔴 ARKITAK: the phone is SWITCHING OFF / RESTARTING now.\n\n" + statusLines(app) + "\n" + cachedLocationLine(app)
        sendText(app, text)
    }

    /** Why the phone was off, in words. [shutdownAgeMs] is null when no shutdown signal was seen. */
    internal fun reasonText(shutdownAgeMs: Long?, lastLevel: Int, wasCharging: Boolean): String = when {
        shutdownAgeMs != null && shutdownAgeMs < 24 * 3_600_000L -> "normal shutdown or restart (power menu)"
        lastLevel in 0..4 && !wasCharging -> "the battery ran out"
        else -> "unexpected power loss: forced restart (power button held), crash, or the battery was removed"
    }

    /** Same value for the whole time the phone stays on; changes with every boot. */
    private fun bootId(ctx: Context): Int {
        val c = try { Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1) } catch (_: Throwable) { -1 }
        if (c != -1) return c
        return ((System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()) / 20_000L).toInt()
    }

    /** True only for the first caller per boot (the locked and unlocked boot signals can arrive together). */
    @Synchronized
    private fun claim(st: SharedPreferences, key: String, id: Int): Boolean {
        if (st.getInt(key, -2) == id) return false
        st.edit().putInt(key, id).commit()
        return true
    }

    /** Phone switched on again. [locked] = true right after boot, before the PIN; false once it is unlocked. */
    fun onBoot(ctx: Context, locked: Boolean, done: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        scope.launch {
            try {
                withTimeoutOrNull(45_000L) { bootReport(app, locked) }
            } catch (e: Throwable) {
                Log.w(TAG, "boot report: ${e.message}")
            } finally {
                done?.invoke()
            }
        }
    }

    private suspend fun bootReport(app: Context, locked: Boolean) {
        if (!enabled(app) || !linked(app)) return
        val st = store(app)
        val id = bootId(app)
        val headline: String
        if (locked) {
            if (!claim(st, "boot_locked_sent", id)) return
            val sd = st.getLong("shutdown_at", 0L)
            val age = if (sd > 0L) System.currentTimeMillis() - sd else null
            val why = reasonText(age, st.getInt("last_level", -1), st.getBoolean("last_charging", false))
            val lastBeat = st.getLong("last_beat", 0L)
            val offMin = if (lastBeat > 0L) ((System.currentTimeMillis() - lastBeat) / 60_000L) else -1L
            st.edit().putString("boot_reason", why).putLong("shutdown_at", 0L).commit()
            headline = "✅ ARKITAK: the phone is ON again (screen still LOCKED).\nWhy it was off: $why." +
                (if (offMin >= 0) "\nLast seen about $offMin min ago." else "")
        } else {
            val lockedAlready = st.getInt("boot_locked_sent", -2) == id
            if (!claim(st, "boot_unlocked_sent", id)) return
            headline = if (lockedAlready) {
                "🔓 ARKITAK: the phone was UNLOCKED after restarting."
            } else {
                val why = st.getString("boot_reason", null) ?: reasonText(null, st.getInt("last_level", -1), st.getBoolean("last_charging", false))
                "✅ ARKITAK: the phone is ON again and unlocked.\nWhy it was off: $why."
            }
        }
        val fix = freshFix(app, 10_000L)
        val loc = if (fix != null) "📍 now: ${mapLink(fix.latitude, fix.longitude)} (±${(fix.accuracyMeters ?: 0f).toInt()} m)"
        else cachedLocationLine(app) + "\n(no fresh GPS yet, I will try again)"
        var sent = false
        for (i in 1..4) {
            if (sendText(app, headline + "\n\n" + statusLines(app) + "\n" + loc)) { sent = true; break }
            delay(5_000L)
        }
        if (!sent) Log.w(TAG, "boot message not delivered")
        if (fix != null) startLive(app) else scheduleRetry(app, 30_000L, reset = true)
    }

    // A few quiet retries when the first position after boot is missing (GPS needs sky, mobile data may start late).
    private fun scheduleRetry(app: Context, delayMs: Long, reset: Boolean) {
        try {
            if (reset) store(app).edit().putInt("retry_n", 0).apply()
            val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(
                app, 4711, Intent(app, PowerGuardReceiver::class.java).setAction(ACTION_RETRY),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi)
        } catch (e: Throwable) { Log.w(TAG, "retry not scheduled: ${e.message}") }
    }

    fun onRetry(ctx: Context, done: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        scope.launch {
            try {
                withTimeoutOrNull(40_000L) {
                    val st = store(app)
                    val n = st.getInt("retry_n", 0) + 1
                    st.edit().putInt("retry_n", n).apply()
                    val fix = freshFix(app, 15_000L)
                    if (fix != null && fix.isFresh) {
                        sendText(app, "📍 ARKITAK: position after the restart: ${mapLink(fix.latitude, fix.longitude)} (±${(fix.accuracyMeters ?: 0f).toInt()} m)")
                        startLive(app)
                    } else if (n < 6) {
                        scheduleRetry(app, 45_000L, reset = false)
                    }
                    Unit
                }
            } catch (e: Throwable) { Log.w(TAG, "retry: ${e.message}") }
            finally { done?.invoke() }
        }
    }

    // ------------------------------------------------------------------ voice tool

    private fun ok(m: String) = JSONObject().put("success", true).put("message", m)
    private fun fail(m: String) = JSONObject().put("success", false).put("message", m)

    suspend fun handleTool(ctx: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        when (args.optString("action", "status").lowercase(Locale.ROOT)) {
            "on" -> { setEnabled(app, true); syncCredentials(app); ok("Power guard is ON. " + statusText(app)) }
            "off" -> { setEnabled(app, false); stopLiveNow(app); ok("Power guard is OFF: no power-off or restart alerts will be sent.") }
            "test" -> {
                syncCredentials(app)
                if (!linked(app)) fail("Telegram is not linked yet (use telegram_remote open_settings so the user can enter the bot token and chat id).")
                else {
                    val t = "🧪 ARKITAK test: this is how the power-off alert looks.\n\n" + statusLines(app) + "\n" + cachedLocationLine(app)
                    if (sendText(app, t)) ok("Test message sent to Telegram.") else fail("Telegram did not accept the message (check internet, bot token and that the user pressed Start in the bot).")
                }
            }
            "live_start" -> {
                if (!linked(app)) fail("Telegram is not linked yet.")
                else {
                    val why = locationProblem(app)
                    startLive(app)
                    if (why != null) fail("Started trying, but it will likely fail: $why. Fix that first (ask the user), then try again.")
                    else ok("Live location is being sent to Telegram (3 hours).")
                }
            }
            "live_stop" -> { stopLiveNow(app); ok("Live location stopped.") }
            else -> ok(statusText(app))
        }
    }

    fun statusText(ctx: Context): String {
        val app = ctx.applicationContext
        val parts = ArrayList<String>()
        parts.add("Power guard is ${if (enabled(app)) "ON" else "OFF"}")
        parts.add(if (linked(app)) "Telegram linked" else "Telegram NOT linked (alerts cannot be sent)")
        locationProblem(app)?.let { parts.add("location problem: $it") }
        val a11y = try { com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance != null } catch (_: Throwable) { true }
        if (!a11y) parts.add("accessibility is OFF, so the power menu cannot be noticed")
        val beat = store(app).getLong("last_beat", 0L)
        if (beat > 0L) parts.add("last check ${(System.currentTimeMillis() - beat) / 60_000L} min ago")
        return parts.joinToString(". ") + "."
    }

    fun declaration(): JSONObject = JSONObject().put("name", "power_guard").put(
        "description",
        "Phone watch for the owner (anti-theft), reporting to his Telegram: when someone opens the power menu to switch off/restart, ARKITAK sends phone status and a LIVE location; it also reports when the phone shuts down, when it is switched on again (with why it was off, status and location) and when the battery is almost empty. " +
            "action=status (default), on, off, test (sends a sample alert now), live_start / live_stop (live location to Telegram on demand). Needs Telegram linked (telegram_remote) and the accessibility service. Truly powered-off phones cannot send anything: this reports just before and right after."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject().put("action", JSONObject().put("type", "STRING").put("description", "status, on, off, test, live_start or live_stop"))
        )
    )
}
