package com.jarvis.assistant.automation.accessibility

import android.content.Context
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.PhoneAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * One button that works through every missing permission, one after another, and presses Allow for the person.
 * Each step opens the real Android screen for that permission and waits (up to 25 s) until Android reports it granted.
 * A step that cannot be granted (denied, or Android blocks sideloaded apps from it) is reported honestly, not skipped silently.
 */
object PermissionAutoGrant {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running
    private val _progress = MutableStateFlow("")
    val progress: StateFlow<String> = _progress
    private val _summary = MutableStateFlow("")
    val summary: StateFlow<String> = _summary

    /** Order matters: runtime permissions first, background location after location, special access last. */
    private val ORDER = listOf(
        "microphone", "location", "notifications", "contacts", "sms", "calls", "calendar", "camera", "nearby", "storage", "termux",
        "overlay", "write_settings", "usage_access", "notification_access", "dnd_access", "all_files", "battery", "exact_alarm", "device_admin",
        "location_always"
    )

    private val NAMES = mapOf(
        "microphone" to "Microphone", "location" to "Location", "notifications" to "Notifications", "contacts" to "Contacts",
        "sms" to "SMS", "calls" to "Calls and call log", "calendar" to "Calendar", "camera" to "Camera", "nearby" to "Bluetooth devices",
        "storage" to "Photos, videos and music", "termux" to "Termux commands", "overlay" to "Display over other apps",
        "write_settings" to "Modify system settings", "usage_access" to "Usage access", "notification_access" to "Notification access", "dnd_access" to "Do Not Disturb access",
        "all_files" to "All files access", "battery" to "Background battery access", "exact_alarm" to "Exact alarms",
        "device_admin" to "Screen lock (device admin)", "location_always" to "Location all the time"
    )

    fun start(ctx: Context) {
        if (job?.isActive == true) return
        val app = ctx.applicationContext
        _running.value = true
        _summary.value = ""
        job = scope.launch {
            try {
                _summary.value = runAll(app)
            } catch (e: Exception) {
                _summary.value = "Stopped: ${e.message}"
            } finally {
                _progress.value = ""
                _running.value = false
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    private suspend fun runAll(app: Context): String {
        if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            _progress.value = "Granting all permissions silently via Shizuku..."
            val rep = com.jarvis.assistant.shizuku.ShizukuGrant.grantAll(app)
            return "Granted silently via Shizuku: ${rep.summary()}"
        }
        val svc = JarvisAccessibilityService.instance
        if (svc == null) {
            PermissionHelper.openAccessibilitySettings(app)
            return "Accessibility is off. Turn ARKITAK on in the screen that just opened (or connect Shizuku in Advanced Access), then press the button again."
        }
        val granted = ArrayList<String>()
        val failed = ArrayList<String>()
        val todo = ORDER.filter { PhoneAccess.statusMap(app)[it] == false }
        if (todo.isEmpty()) return "Everything is already allowed ✓"
        for ((i, which) in todo.withIndex()) {
            val name = NAMES[which] ?: which
            _progress.value = "Allowing $name  (${i + 1}/${todo.size})"
            val launched = PhoneAccess.handle("permission_center", app, JSONObject().put("action", "request").put("which", which))
            if (!launched.optBoolean("success", false)) { failed.add("$name: ${launched.optString("message")}"); continue }
            val ok = AutoAllow.run(svc, "ARKITAK", 25_000L) { PhoneAccess.statusMap(app)[which] == true }
            if (ok) granted.add(name) else failed.add(name)
        }
        // bring ARKITAK back to the front
        try {
            val i = app.packageManager.getLaunchIntentForPackage(app.packageName)
            if (i != null) app.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("PermissionAutoGrant", e) }
        val sb = StringBuilder("Allowed ${granted.size} of ${todo.size}.")
        if (failed.isNotEmpty()) {
            sb.append(" Not allowed: ").append(failed.joinToString("; ")).append(". ")
            sb.append("On Android 13+ an app installed from an APK file may have SMS, call log, notification access and accessibility blocked as \"restricted\": open App info → ⋮ → Allow restricted settings, then press the button again.")
        }
        return sb.toString()
    }
}
