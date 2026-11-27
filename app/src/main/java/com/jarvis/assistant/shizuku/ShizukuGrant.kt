package com.jarvis.assistant.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService
import com.jarvis.assistant.util.PhoneAccess

/**
 * With Shizuku, ARKITAK gives ITSELF every permission and special access that normally needs pop-ups or Settings screens:
 * runtime permissions, all-files access, overlay, usage access, write settings, notification access, accessibility,
 * battery whitelist, exact alarms, Do-not-disturb access, device admin, secure settings. Works again after a reinstall.
 */
object ShizukuGrant {
    private const val TAG = "ShizukuGrant"

    class Line(val what: String, val ok: Boolean, val note: String = "")
    class Report(val lines: List<Line>, val missing: List<String>) {
        val okCount get() = lines.count { it.ok }
        fun summary(): String {
            val done = lines.filter { it.ok }.joinToString(", ") { it.what }
            val bad = lines.filter { !it.ok && !it.note.startsWith("n/a") }.joinToString("; ") { "${it.what} (${it.note})" }
            return buildString {
                append("$okCount granted")
                if (done.isNotEmpty()) append(": ").append(done.take(400))
                if (bad.isNotEmpty()) append(". Not possible: ").append(bad.take(300))
                append(if (missing.isEmpty()) ". Nothing important is missing now." else ". Still missing: ${missing.joinToString()}.")
            }
        }
    }

    // appops that stand for a "special access" screen
    private val APPOPS = listOf(
        "MANAGE_EXTERNAL_STORAGE" to "all files", "GET_USAGE_STATS" to "usage access", "SYSTEM_ALERT_WINDOW" to "overlay",
        "WRITE_SETTINGS" to "write settings", "REQUEST_INSTALL_PACKAGES" to "install apps", "SCHEDULE_EXACT_ALARM" to "exact alarms",
        "RUN_IN_BACKGROUND" to "run in background", "RUN_ANY_IN_BACKGROUND" to "run any in background", "PROJECT_MEDIA" to "screen capture",
        "ACCESS_RESTRICTED_SETTINGS" to "restricted settings", "POST_NOTIFICATION" to "notifications",
        "USE_FULL_SCREEN_INTENT" to "full-screen alerts", "READ_CLIPBOARD" to "read clipboard",
        "START_ACTIVITIES_FROM_BACKGROUND" to "background activity start",
        "SYSTEM_EXEMPT_FROM_SUSPENSION" to "exempt from suspension"
    )

    /** Keys of PhoneAccess.statusMap that matter for "everything works". */
    private val IMPORTANT_OFF_LIMIT = setOf("shizuku", "termux", "device_admin")

    private fun run(cmd: String, timeoutMs: Long = 15_000L) = ShizukuManager.exec(cmd, timeoutMs)

    private fun dangerousRequested(ctx: Context): List<String> {
        val pm = ctx.packageManager
        val req = try {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions?.toList().orEmpty()
        } catch (_: Exception) { emptyList() }
        val out = ArrayList<String>()
        for (p in req) {
            val dangerous = try {
                val pi = pm.getPermissionInfo(p, 0)
                @Suppress("DEPRECATION")
                val base = if (Build.VERSION.SDK_INT >= 28) pi.protection else (pi.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE)
                base == PermissionInfo.PROTECTION_DANGEROUS
            } catch (_: Exception) { false }
            if (dangerous) out.add(p)
        }
        // background location only works after the normal location permission
        return out.sortedBy { if (it.endsWith("ACCESS_BACKGROUND_LOCATION")) 1 else 0 }
    }

    private fun has(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /**
     * Android 13+ (API 33+) marks sideloaded APKs as restricted until ACCESS_RESTRICTED_SETTINGS is allowed.
     * Granting this FIRST allows SMS, Call Log, Notification Listener, and Accessibility to activate silently.
     */
    fun ensureRestrictedSettings(ctx: Context): Line {
        val pkg = ctx.packageName
        var r = run("cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow", 6_000L)
        if (!r.ok) r = run("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow", 6_000L)
        val unknown = r.out.contains("Unknown operation", true) || r.out.contains("unknown op", true) || r.out.contains("No operations", true)
        return if (r.ok || unknown) Line("restricted settings", true) else Line("restricted settings", false, r.out.take(60))
    }

    fun grantRuntime(ctx: Context): List<Line> {
        val pkg = ctx.packageName
        val lines = ArrayList<Line>()
        val todo = dangerousRequested(ctx).filter { !has(ctx, it) } +
            listOf("android.permission.WRITE_SECURE_SETTINGS", "android.permission.DUMP", "android.permission.READ_LOGS")
                .filter { !has(ctx, it) }
        for (p in todo) {
            val r = run("pm grant $pkg $p", 8_000L)
            val short = p.substringAfterLast('.')
            when {
                r.ok -> lines.add(Line(short, true))
                r.out.contains("has not requested", true) || r.out.contains("Unknown permission", true) -> { }
                else -> lines.add(Line(short, false, r.out.lineSequence().firstOrNull().orEmpty().take(60)))
            }
        }
        return lines
    }

    fun grantAppOps(ctx: Context, only: Set<String>? = null): List<Line> {
        val pkg = ctx.packageName
        val lines = ArrayList<Line>()
        for ((op, label) in APPOPS) {
            if (only != null && op !in only) continue
            var r = run("cmd appops set $pkg $op allow", 6_000L)
            if (!r.ok) r = run("appops set $pkg $op allow", 6_000L)
            val unknown = r.out.contains("Unknown operation", true) || r.out.contains("unknown op", true) || r.out.contains("No operations", true)
            lines.add(if (r.ok && !unknown) Line(label, true) else Line(label, false, if (unknown) "n/a on this Android" else r.out.take(50)))
        }
        if (only == null) run("cmd appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore", 6_000L)
        return lines
    }

    fun enableNotificationListener(ctx: Context): Line {
        if (NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)) return Line("notification access", true)
        ensureRestrictedSettings(ctx)
        val flat = ComponentName(ctx, ArkitakNotificationListenerService::class.java).flattenToString()
        val r = run("cmd notification allow_listener $flat", 8_000L)
        val on = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
        return Line("notification access", on || r.ok, if (on || r.ok) "" else r.out.take(50))
    }

    fun enableAccessibility(ctx: Context, forceRebindIfUnbound: Boolean = true, waitBindMs: Long = 1_500L): Line {
        if (JarvisAccessibilityService.isRunning()) return Line("accessibility", true)
        ensureRestrictedSettings(ctx)
        val me = ComponentName(ctx, JarvisAccessibilityService::class.java)
        val flat = me.flattenToString()
        val cur = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val existingEntries = cur.split(':').map { it.trim() }.filter { it.isNotEmpty() }
        val withoutMe = existingEntries.filter { ComponentName.unflattenFromString(it) != me }
        val alreadyListed = withoutMe.size != existingEntries.size
        val targetList = (withoutMe + flat).joinToString(":")

        // On Android 13-15, if already listed while unbound, toggle off then back on so AccessibilityManagerService rebinds.
        if (alreadyListed && forceRebindIfUnbound && !JarvisAccessibilityService.isRunning()) {
            val cleaned = withoutMe.joinToString(":")
            run("settings put secure enabled_accessibility_services '$cleaned'", 6_000L)
            try { Thread.sleep(150L) } catch (_: InterruptedException) { }
        }
        val r1 = run("settings put secure enabled_accessibility_services '$targetList'", 8_000L)
        val r2 = run("settings put secure accessibility_enabled 1", 8_000L)
        if (waitBindMs > 0L) {
            val deadline = System.currentTimeMillis() + waitBindMs
            while (!JarvisAccessibilityService.isRunning() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
            }
        }
        val bound = JarvisAccessibilityService.isRunning()
        val ok = bound || (r1.ok && r2.ok)
        val note = when {
            bound -> ""
            ok -> "enabled in settings (binding pending)"
            else -> (r1.out + " " + r2.out).trim().take(60)
        }
        return Line("accessibility", ok, note)
    }

    /**
     * Ensures ARKITAK's Accessibility service is connected when Shizuku is available.
     * Returns true if JarvisAccessibilityService is live & bound.
     */
    suspend fun ensureAccessibilityConnected(ctx: Context, timeoutMs: Long = 2_200L): Boolean {
        if (JarvisAccessibilityService.isRunning()) return true
        val app = ctx.applicationContext
        if (!ShizukuManager.hasPermission()) return false
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            enableAccessibility(app, forceRebindIfUnbound = true, waitBindMs = timeoutMs)
            JarvisAccessibilityService.isRunning()
        }
    }

    /** Silently grants a named permission group/special access via Shizuku if connected. */
    fun ensurePermissionIfShizuku(ctx: Context, which: String): Boolean {
        val app = ctx.applicationContext
        if (verified(app, which)) return true
        if (!ShizukuManager.hasPermission()) return false
        grantNamed(app, which)
        return verified(app, which)
    }

    fun enableBatteryWhitelist(ctx: Context): Line {
        val pkg = ctx.packageName
        var r = run("cmd deviceidle whitelist +$pkg", 8_000L)
        if (!r.ok) r = run("dumpsys deviceidle whitelist +$pkg", 8_000L)
        run("am set-standby-bucket $pkg active", 6_000L)
        return Line("battery whitelist", r.ok, if (r.ok) "" else r.out.take(50))
    }

    fun enableDnd(ctx: Context): Line {
        val r = run("cmd notification allow_dnd ${ctx.packageName}", 8_000L)
        return Line("do-not-disturb access", r.ok, if (r.ok) "" else r.out.take(50))
    }

    fun enableDeviceAdmin(ctx: Context): Line {
        val flat = ComponentName(ctx, ArkitakDeviceAdminReceiver::class.java).flattenToString()
        val r = run("dpm set-active-admin --user 0 $flat", 8_000L)
        return Line("device admin", r.ok, if (r.ok) "" else r.out.take(50))
    }

    private fun missingNow(ctx: Context): List<String> = try {
        PhoneAccess.statusMap(ctx).filter { (k, v) -> !v && k !in IMPORTANT_OFF_LIMIT }.keys.toList()
    } catch (_: Throwable) { emptyList() }

    /** Everything, in the right order. Takes a few seconds. */
    fun grantAll(ctx: Context): Report {
        val app = ctx.applicationContext
        val lines = ArrayList<Line>()
        if (!ShizukuManager.hasPermission()) return Report(emptyList(), missingNow(app))
        try {
            // Order matters on Android 13+: unlock restricted settings BEFORE runtime/special/accessibility grants.
            lines.add(ensureRestrictedSettings(app))
            lines.addAll(grantAppOps(app))
            lines.addAll(grantRuntime(app))
            lines.add(enableBatteryWhitelist(app))
            lines.add(enableDnd(app))
            lines.add(enableNotificationListener(app))
            lines.add(enableAccessibility(app))
            lines.add(enableDeviceAdmin(app))
        } catch (t: Throwable) {
            Log.w(TAG, "grantAll stopped: ${t.message}")
            lines.add(Line("grant", false, t.message.orEmpty().take(60)))
        }
        return Report(lines, missingNow(app))
    }

    /** One named permission (the names PhoneAccess uses). Returns the report; check [verified] to know if it is really granted now. */
    fun grantNamed(ctx: Context, which: String): Report {
        val app = ctx.applicationContext
        if (!ShizukuManager.hasPermission()) return Report(emptyList(), missingNow(app))
        val lines = ArrayList<Line>()
        when (which) {
            "all" -> return grantAll(app)
            "all_files" -> {
                lines.add(ensureRestrictedSettings(app))
                lines.addAll(grantAppOps(app, setOf("MANAGE_EXTERNAL_STORAGE")))
                lines.addAll(grantRuntime(app))
            }
            "write_settings" -> {
                lines.add(ensureRestrictedSettings(app))
                lines.addAll(grantAppOps(app, setOf("WRITE_SETTINGS")))
            }
            "overlay" -> {
                lines.add(ensureRestrictedSettings(app))
                lines.addAll(grantAppOps(app, setOf("SYSTEM_ALERT_WINDOW")))
            }
            "usage_access" -> {
                lines.add(ensureRestrictedSettings(app))
                lines.addAll(grantAppOps(app, setOf("GET_USAGE_STATS")))
            }
            "exact_alarm" -> lines.addAll(grantAppOps(app, setOf("SCHEDULE_EXACT_ALARM")))
            "notifications" -> {
                lines.add(ensureRestrictedSettings(app))
                lines.addAll(grantRuntime(app))
                lines.addAll(grantAppOps(app, setOf("POST_NOTIFICATION")))
            }
            "notification_access" -> lines.add(enableNotificationListener(app))
            "accessibility" -> {
                lines.add(ensureRestrictedSettings(app))
                lines.addAll(grantRuntime(app))
                lines.add(enableAccessibility(app))
            }
            "battery" -> lines.add(enableBatteryWhitelist(app))
            "dnd_access" -> lines.add(enableDnd(app))
            "device_admin" -> lines.add(enableDeviceAdmin(app))
            else -> {
                lines.add(ensureRestrictedSettings(app))
                lines.addAll(grantRuntime(app)) // microphone, camera, contacts, sms, calls, calendar, location, storage, secure_settings, dump ...
            }
        }
        return Report(lines, missingNow(app))
    }

    /** Is [which] really granted now? ("all" = nothing important missing). */
    fun verified(ctx: Context, which: String): Boolean = try {
        if (which == "all") missingNow(ctx).isEmpty() else PhoneAccess.statusMap(ctx)[which] == true
    } catch (_: Throwable) { false }

    @Volatile private var lastAuto = 0L

    fun resetAutoCooldown() {
        lastAuto = 0L
    }

    /** Runs by itself when Shizuku becomes ready (also after a reinstall): fixes only what is missing, at most every 10 minutes. */
    fun autoOnReady(ctx: Context) {
        if (!ShizukuManager.hasPermission()) return
        val now = System.currentTimeMillis()
        if (now - lastAuto < 600_000L) return
        val app = ctx.applicationContext
        if (missingNow(app).isEmpty()) return
        lastAuto = now
        val rep = grantAll(app)
        Log.i(TAG, "auto grant: ${rep.summary()}")
    }
}
