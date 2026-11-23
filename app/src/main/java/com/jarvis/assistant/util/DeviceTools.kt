package com.jarvis.assistant.util

import android.Manifest
import android.app.ActivityManager
import android.app.DownloadManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * More of what the phone can do, one tool each. Every answer is read from the phone right now; every action says
 * exactly what Android accepted and never claims more (an alarm is "handed to the Clock app", a download is "started").
 * A tool that needs a permission says which one and how to get it (permission_center).
 */
object DeviceTools {

    val TOOL_NAMES = setOf(
        "device_status", "set_alarm", "set_timer", "ringer_mode", "do_not_disturb", "notifications_list",
        "device_action", "contact_lookup", "download_file", "clipboard_set", "close_app", "set_system_setting",
        "vibrate", "bluetooth_devices"
    )

    private fun ok(m: String) = JSONObject().put("success", true).put("message", m)
    private fun fail(m: String) = JSONObject().put("success", false).put("message", m)
    private fun has(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun needs(group: String, what: String): JSONObject {
        if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            return fail("$what needs '$group'. Shizuku is connected, so call permission_center(action=\"request\", which=\"$group\") to grant it silently (never ask the user to tap Allow).")
        }
        return fail("$what needs the '$group' permission, which is not granted. Call permission_center(action=\"request\", which=\"$group\") and ask the user to tap Allow.")
    }

    private fun startActivity(ctx: Context, i: Intent) {
        try {
            ActivityLauncherHelper.startActivitySafely(ctx, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    // ------------------------------------------------------------------ device status

    private fun deviceStatus(ctx: Context): JSONObject {
        val o = JSONObject()
        val batt = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batt?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batt?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = batt?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val tempTenths = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        o.put("battery_percent", if (level >= 0) level * 100 / scale else JSONObject.NULL)
        o.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
        if (tempTenths != Int.MIN_VALUE) o.put("battery_temp_c", tempTenths / 10.0)

        val st = StatFs(Environment.getDataDirectory().path)
        o.put("storage_free_gb", String.format(Locale.US, "%.1f", st.availableBytes / 1e9))
        o.put("storage_total_gb", String.format(Locale.US, "%.1f", st.totalBytes / 1e9))
        val mi = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        o.put("ram_free_gb", String.format(Locale.US, "%.1f", mi.availMem / 1e9))
        o.put("ram_total_gb", String.format(Locale.US, "%.1f", mi.totalMem / 1e9))

        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        o.put("network", when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        })
        o.put("internet_working", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        try {
            @Suppress("DEPRECATION")
            val wi = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo
            if (wi != null && wi.networkId != -1) {
                o.put("wifi_signal_dbm", wi.rssi); o.put("wifi_speed_mbps", wi.linkSpeed)
            }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("DeviceTools", e) }

        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        o.put("ringer", when (am.ringerMode) { AudioManager.RINGER_MODE_SILENT -> "silent"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "normal" })
        fun pct(stream: Int) = am.getStreamVolume(stream) * 100 / maxOf(1, am.getStreamMaxVolume(stream))
        o.put("media_volume_percent", pct(AudioManager.STREAM_MUSIC)); o.put("ring_volume_percent", pct(AudioManager.STREAM_RING))
        try { o.put("brightness_percent", Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS) * 100 / 255) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("DeviceTools", e) }

        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        o.put("screen_on", pm.isInteractive)
        o.put("locked", (ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        o.put("power_saver", pm.isPowerSaveMode)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        o.put("do_not_disturb", nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
        o.put("uptime_hours", String.format(Locale.US, "%.1f", SystemClock.elapsedRealtime() / 3_600_000.0))
        o.put("now", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date()))
        return ok("Read from the phone just now.").put("status", o)
    }

    // ------------------------------------------------------------------ alarm / timer

    private fun parseTime(s: String): Pair<Int, Int>? {
        val m = Regex("""(\d{1,2})\s*[:.]\s*(\d{2})\s*([ap]\.?m\.?)?""", RegexOption.IGNORE_CASE).find(s.trim()) ?: return null
        var h = m.groupValues[1].toInt(); val min = m.groupValues[2].toInt()
        val ap = m.groupValues[3].lowercase()
        if (ap.startsWith("p") && h < 12) h += 12
        if (ap.startsWith("a") && h == 12) h = 0
        return if (h in 0..23 && min in 0..59) h to min else null
    }

    private fun setAlarm(ctx: Context, args: JSONObject): JSONObject {
        val hm = if (args.has("hour")) args.optInt("hour") to args.optInt("minute", 0) else parseTime(args.optString("time"))
            ?: return fail("Give the time like 07:30 or 7:30 PM.")
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hm.first).putExtra(AlarmClock.EXTRA_MINUTES, hm.second)
            .putExtra(AlarmClock.EXTRA_MESSAGE, args.optString("label", "ARKITAK"))
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        startActivity(ctx, i)
        return ok("Asked the Clock app to set an alarm for %02d:%02d. It was handed to the Clock app; Android does not confirm back.".format(hm.first, hm.second))
    }

    private fun setTimer(ctx: Context, args: JSONObject): JSONObject {
        val secs = args.optInt("seconds", 0).takeIf { it > 0 } ?: (args.optInt("minutes", 0) * 60).takeIf { it > 0 }
            ?: return fail("Give the timer length in seconds or minutes.")
        startActivity(
            ctx,
            Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_MESSAGE, args.optString("label", "ARKITAK")).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        )
        return ok("Asked the Clock app to start a ${secs / 60} min ${secs % 60} s timer. It was handed to the Clock app.")
    }

    // ------------------------------------------------------------------ sound modes

    private fun ringerMode(ctx: Context, args: JSONObject): JSONObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mode = when (args.optString("mode").lowercase()) {
            "silent", "mute" -> AudioManager.RINGER_MODE_SILENT
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "normal", "ring", "loud" -> AudioManager.RINGER_MODE_NORMAL
            else -> return fail("mode must be normal, vibrate or silent.")
        }
        return try {
            am.ringerMode = mode
            ok("Ringer is now ${args.optString("mode").lowercase()}.")
        } catch (e: SecurityException) {
            if (com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "dnd_access")) {
                return try {
                    am.ringerMode = mode
                    ok("Ringer is now ${args.optString("mode").lowercase()}.")
                } catch (_: SecurityException) { needs("dnd_access", "Changing the ringer mode") }
            }
            needs("dnd_access", "Changing the ringer mode")
        }
    }

    private fun doNotDisturb(ctx: Context, args: JSONObject): JSONObject {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "dnd_access") ||
                !nm.isNotificationPolicyAccessGranted
            ) {
                return needs("dnd_access", "Do Not Disturb")
            }
        }
        val f = when (args.optString("state").lowercase()) {
            "on", "all", "total", "none" -> NotificationManager.INTERRUPTION_FILTER_NONE
            "priority", "important" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "off" -> NotificationManager.INTERRUPTION_FILTER_ALL
            else -> return fail("state must be on, off, priority or alarms.")
        }
        nm.setInterruptionFilter(f)
        return ok("Do Not Disturb is now ${args.optString("state").lowercase()}.")
    }

    // ------------------------------------------------------------------ notifications

    private suspend fun notificationsList(ctx: Context, args: JSONObject): JSONObject {
        if (ArkitakNotificationListenerService.instance == null &&
            com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()
        ) {
            com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "notification_access")
            kotlinx.coroutines.delay(900L)
        }
        val svc = ArkitakNotificationListenerService.instance
            ?: return needs("notification_access", "Reading notifications")
        val n = args.optInt("count", 8).coerceIn(1, 25)
        val pm = ctx.packageManager
        val arr = JSONArray()
        val all = try { svc.activeNotifications?.toList().orEmpty() } catch (e: Exception) { emptyList() }
        for (sbn in all.sortedByDescending { it.postTime }) {
            if (arr.length() >= n) break
            if (sbn.packageName == ctx.packageName) continue
            val ex = sbn.notification.extras
            val title = ex.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = ex.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
            if (title.isBlank() && text.isBlank()) continue
            val app = try { pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString() } catch (_: Exception) { sbn.packageName }
            arr.put(JSONObject().put("app", app).put("title", title.take(80)).put("text", text.take(200))
                .put("time", SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(sbn.postTime))))
        }
        if (args.optBoolean("clear", false)) {
            if (!args.optBoolean("confirmed", false)) {
                return fail("Not cleared yet. Ask the user for a clear yes, then call again with clear=true and confirmed=true.").put("requires_confirmation", true)
            }
            svc.cancelAllNotifications()
            return ok("Cleared all notifications.").put("cleared_count", all.size)
        }
        return ok("${arr.length()} notification(s), newest first.").put("notifications", arr)
    }

    // ------------------------------------------------------------------ screen buttons

    private suspend fun deviceAction(ctx: Context, args: JSONObject): JSONObject {
        val actName = args.optString("action").lowercase()
        var svc = JarvisAccessibilityService.instance
        if (svc == null && com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            if (actName == "screenshot") {
                val path = "/sdcard/Pictures/ARKITAK_${System.currentTimeMillis() / 1000}.png"
                val r = com.jarvis.assistant.shizuku.ShizukuManager.exec("screencap -p '$path'", 12_000L)
                if (r.ok) return ok("Took a screenshot via Shizuku and saved to $path.").put("path", path)
            }
            if (actName == "power_menu") {
                val r = com.jarvis.assistant.shizuku.ShizukuManager.exec("input keyevent --longpress 26", 8_000L)
                if (r.ok) return ok("Opened the power menu via Shizuku.")
            }
            com.jarvis.assistant.shizuku.ShizukuGrant.ensureAccessibilityConnected(ctx, 1_800L)
            svc = JarvisAccessibilityService.instance
        }
        val activeSvc = svc ?: return fail(
            if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) "Accessibility could not bind yet and '$actName' has no direct shell equivalent."
            else "Accessibility is off, so I cannot press system buttons. Turn it on or connect Shizuku."
        )
        val (action, text) = when (actName) {
            "power_menu" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_POWER_DIALOG to "Opened the power menu."
            "screenshot" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT to "Took a screenshot (Android saves it to the gallery)."
            "split_screen" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN to "Toggled split screen."
            else -> return fail("action must be power_menu, screenshot or split_screen.")
        }
        return if (activeSvc.performGlobalAction(action)) ok(text) else fail("Android did not accept that button press.")
    }

    // ------------------------------------------------------------------ contacts / apps / misc

    private fun contactLookup(ctx: Context, args: JSONObject): JSONObject {
        if (!has(ctx, Manifest.permission.READ_CONTACTS)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "contacts") &&
                !has(ctx, Manifest.permission.READ_CONTACTS)
            ) {
                return needs("contacts", "Looking up contacts")
            }
        }
        val q = args.optString("name").trim()
        if (q.isEmpty()) return fail("Give a name to look for.")
        val arr = JSONArray()
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.TYPE),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$q%"), "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
        )?.use { c ->
            while (c.moveToNext() && arr.length() < 10) {
                val kind = when (c.getInt(2)) { ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "mobile"; ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "home"; ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "work"; else -> "other" }
                arr.put(JSONObject().put("name", c.getString(0) ?: "").put("number", c.getString(1) ?: "").put("type", kind))
            }
        }
        return ok("${arr.length()} match(es) for '$q'.").put("contacts", arr)
    }

    private fun downloadFile(ctx: Context, args: JSONObject): JSONObject {
        val url = args.optString("url").trim()
        val uri = try { Uri.parse(url) } catch (_: Exception) { null }
        if (uri == null || (uri.scheme != "https" && uri.scheme != "http")) return fail("Only http or https links can be downloaded.")
        var name = args.optString("filename").trim().ifEmpty { uri.lastPathSegment.orEmpty() }.ifEmpty { "download" }
        name = name.replace(Regex("""[\\/:*?"<>|]"""), "_").take(120)
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val id = dm.enqueue(
            DownloadManager.Request(uri).setTitle(name).setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        )
        return ok("Download started (id $id): Downloads/$name. A notification shows when it is done.")
    }

    private suspend fun clipboardSet(ctx: Context, args: JSONObject): JSONObject {
        val text = args.optString("text")
        if (text.isEmpty()) return fail("There is no text to copy.")
        val setClip = {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("ARKITAK", text))
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            setClip()
        } else {
            withContext(Dispatchers.Main) { setClip() }
        }
        return ok("Copied ${text.length} characters to the clipboard.")
    }

    private fun closeApp(ctx: Context, args: JSONObject): JSONObject {
        val q = args.optString("app").trim()
        if (q.isEmpty()) return fail("Which app?")
        val pm = ctx.packageManager
        val hits = pm.getInstalledApplications(0).filter {
            it.packageName != ctx.packageName && it.packageName != "com.android.systemui" &&
                (pm.getApplicationLabel(it).toString().equals(q, true) || pm.getApplicationLabel(it).toString().contains(q, true) || it.packageName.equals(q, true))
        }
        val exact = hits.firstOrNull { pm.getApplicationLabel(it).toString().equals(q, true) || it.packageName.equals(q, true) } ?: hits.singleOrNull()
        ?: return if (hits.isEmpty()) fail("No installed app matches '$q'.") else fail("More than one app matches '$q': ${hits.take(5).joinToString { pm.getApplicationLabel(it).toString() }}. Ask which one.")
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).killBackgroundProcesses(exact.packageName)
        return ok("Asked Android to close the background processes of ${pm.getApplicationLabel(exact)}. An app on the screen right now is not closed by this.")
    }

    private fun setSystemSetting(ctx: Context, args: JSONObject): JSONObject {
        if (!Settings.System.canWrite(ctx)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "write_settings") &&
                !Settings.System.canWrite(ctx)
            ) {
                return needs("write_settings", "Changing system settings")
            }
        }
        val cr = ctx.contentResolver
        val v = args.optString("value").trim().lowercase()
        fun onOff() = v in setOf("on", "true", "1", "yes")
        return try {
            when (args.optString("setting").lowercase()) {
                "screen_timeout" -> {
                    val s = v.toIntOrNull()?.coerceIn(15, 1800) ?: return fail("value must be seconds, e.g. 60.")
                    Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, s * 1000); ok("Screen turns off after $s seconds.")
                }
                "auto_rotate" -> { Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, if (onOff()) 1 else 0); ok("Auto-rotate is ${if (onOff()) "on" else "off"}.") }
                "font_scale" -> {
                    val f = v.toFloatOrNull()?.coerceIn(0.85f, 1.5f) ?: return fail("value must be a number from 0.85 to 1.5.")
                    Settings.System.putFloat(cr, Settings.System.FONT_SCALE, f); ok("Font size set to $f.")
                }
                "haptic_feedback" -> { Settings.System.putInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, if (onOff()) 1 else 0); ok("Touch vibration is ${if (onOff()) "on" else "off"}.") }
                "touch_sounds" -> { Settings.System.putInt(cr, Settings.System.SOUND_EFFECTS_ENABLED, if (onOff()) 1 else 0); ok("Touch sounds are ${if (onOff()) "on" else "off"}.") }
                else -> fail("setting must be one of: screen_timeout, auto_rotate, font_scale, haptic_feedback, touch_sounds.")
            }
        } catch (e: SecurityException) {
            needs("write_settings", "Changing system settings")
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrate(ctx: Context, args: JSONObject): JSONObject {
        val ms = args.optLong("ms", 300).coerceIn(20, 3000)
        val v: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        else ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        if (!v.hasVibrator()) return fail("This phone has no vibration motor.")
        v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        return ok("Vibrated for $ms ms.")
    }

    private fun bluetoothDevices(ctx: Context): JSONObject {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !has(ctx, Manifest.permission.BLUETOOTH_CONNECT)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "nearby") &&
                !has(ctx, Manifest.permission.BLUETOOTH_CONNECT)
            ) {
                return needs("nearby", "Listing Bluetooth devices")
            }
        }
        val ad = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return fail("This phone has no Bluetooth.")
        val arr = JSONArray()
        for (d in ad.bondedDevices.orEmpty().take(30)) arr.put(JSONObject().put("name", d.name ?: "unknown").put("address", d.address))
        return ok("Bluetooth is ${if (ad.isEnabled) "on" else "off"}; ${arr.length()} paired device(s).").put("paired_devices", arr)
    }

    // ------------------------------------------------------------------ entry point

    suspend fun handle(name: String, context: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        try {
            when (name) {
                "device_status" -> deviceStatus(ctx)
                "set_alarm" -> setAlarm(ctx, args)
                "set_timer" -> setTimer(ctx, args)
                "ringer_mode" -> ringerMode(ctx, args)
                "do_not_disturb" -> doNotDisturb(ctx, args)
                "notifications_list" -> notificationsList(ctx, args)
                "device_action" -> deviceAction(ctx, args)
                "contact_lookup" -> contactLookup(ctx, args)
                "download_file" -> downloadFile(ctx, args)
                "clipboard_set" -> clipboardSet(ctx, args)
                "close_app" -> closeApp(ctx, args)
                "set_system_setting" -> setSystemSetting(ctx, args)
                "vibrate" -> vibrate(ctx, args)
                "bluetooth_devices" -> bluetoothDevices(ctx)
                else -> fail("Unknown tool: $name")
            }
        } catch (e: SecurityException) {
            fail("Android refused this (a permission is missing): ${e.message}. Check permission_center(action=\"status\").")
        } catch (e: Exception) {
            fail("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ Gemini tool declarations

    private fun tool(name: String, desc: String, props: List<Triple<String, String, String>> = emptyList(), required: List<String> = emptyList()): JSONObject {
        val p = JSONObject()
        props.forEach { (k, type, d) -> p.put(k, JSONObject().put("type", type).put("description", d)) }
        val params = JSONObject().put("type", "OBJECT").put("properties", p)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", desc).put("parameters", params)
    }

    fun declarations(): List<JSONObject> = listOf(
        tool("device_status", "Reads the phone's real state right now: battery %, charging, battery temperature, free storage and RAM, network (wifi/mobile) and signal, ringer mode, volumes, brightness, screen on/locked, power saver, Do Not Disturb, uptime, time. Use for 'phone er obostha', 'battery koto', 'internet cholche?'."),
        tool("set_alarm", "Sets an alarm in the Clock app.", listOf(
            Triple("time", "STRING", "Time like 07:30 or 7:30 PM"), Triple("label", "STRING", "Optional alarm name")), listOf("time")),
        tool("set_timer", "Starts a countdown timer in the Clock app.", listOf(
            Triple("minutes", "INTEGER", "Length in minutes"), Triple("seconds", "INTEGER", "Length in seconds (use instead of minutes)"), Triple("label", "STRING", "Optional name"))),
        tool("ringer_mode", "Sets the phone to normal ringing, vibrate or silent.", listOf(Triple("mode", "STRING", "normal, vibrate or silent")), listOf("mode")),
        tool("do_not_disturb", "Turns Do Not Disturb on (silence everything), priority only, alarms only, or off.", listOf(Triple("state", "STRING", "on, off, priority or alarms")), listOf("state")),
        tool("notifications_list", "Lists the notifications currently showing on the phone (app, title, text), newest first. With clear=true it dismisses them all, but only after the user clearly said yes (confirmed=true).", listOf(
            Triple("count", "INTEGER", "How many (1-25, default 8)"), Triple("clear", "BOOLEAN", "Dismiss all notifications"), Triple("confirmed", "BOOLEAN", "True only after the user said yes to clearing"))),
        tool("device_action", "Presses a system button: power_menu (shutdown/restart menu), screenshot (saved to the gallery), split_screen.", listOf(Triple("action", "STRING", "power_menu, screenshot or split_screen")), listOf("action")),
        tool("contact_lookup", "Finds contacts by name and returns their phone numbers.", listOf(Triple("name", "STRING", "Part of the contact's name")), listOf("name")),
        tool("download_file", "Downloads a file from a web link into the phone's Downloads folder.", listOf(
            Triple("url", "STRING", "http or https link"), Triple("filename", "STRING", "Optional file name")), listOf("url")),
        tool("clipboard_set", "Copies text to the clipboard so the user can paste it anywhere.", listOf(Triple("text", "STRING", "Text to copy")), listOf("text")),
        tool("close_app", "Closes an app's background processes to free memory (not an app that is on the screen right now).", listOf(Triple("app", "STRING", "App name")), listOf("app")),
        tool("set_system_setting", "Changes a system setting: screen_timeout (seconds), auto_rotate (on/off), font_scale (0.85-1.5), haptic_feedback (on/off), touch_sounds (on/off).", listOf(
            Triple("setting", "STRING", "screen_timeout, auto_rotate, font_scale, haptic_feedback or touch_sounds"), Triple("value", "STRING", "The new value")), listOf("setting", "value")),
        tool("vibrate", "Vibrates the phone briefly.", listOf(Triple("ms", "INTEGER", "Milliseconds (20-3000, default 300)"))),
        tool("bluetooth_devices", "Lists the Bluetooth devices paired with this phone and whether Bluetooth is on.")
    )
}
