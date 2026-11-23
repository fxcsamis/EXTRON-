package com.jarvis.assistant.thermal

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.util.DeviceControl
import com.jarvis.assistant.util.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The actual cooling steps. Only fixed, built-in actions are used: no command text from the AI model
 * ever reaches the shell (package names come from the installed-app list and are validated).
 *
 * Without root: dim screen, flashlight off, battery saver (if WRITE_SECURE_SETTINGS was granted by adb),
 * clear background processes, lock the screen. With root: also force-stop apps, switch radios off and
 * power the phone off.
 */
object CoolingActions {

    private const val TAG = "CoolingActions"
    private const val PREFS = "thermal_guard"
    private const val K_BRIGHT = "saved_brightness"
    private const val K_BRIGHT_MODE = "saved_brightness_mode"
    private const val K_LOWPOWER_SET = "lowpower_set_by_us"

    private val PKG_OK = Regex("^[A-Za-z0-9._]+$")

    /** Never touched: alarms, calls, messages, launcher, keyboard, system UI. */
    private val PROTECTED_WORDS = listOf(
        "deskclock", "alarm", "clock", "dialer", "telecom", "phone", "mms", "messag",
        "contacts", "emergency", "launcher", "systemui", "inputmethod", "keyboard", "settings"
    )

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun foregroundPackage(): String? =
        try { JarvisAccessibilityService.instance?.getActiveRootNode()?.packageName?.toString() } catch (_: Exception) { null }

    private fun protectedSet(ctx: Context, keep: Set<String>): Set<String> {
        val set = mutableSetOf(ctx.packageName, "android", "com.android.systemui", "com.android.settings", "com.google.android.gms")
        set.addAll(keep)
        try {
            val ime = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ime?.substringBefore('/')?.let { set.add(it) }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
        try {
            val home = ctx.packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY
            )
            home?.activityInfo?.packageName?.let { set.add(it) }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
        return set
    }

    private fun isProtected(pkg: String, prot: Set<String>): Boolean =
        pkg in prot || PROTECTED_WORDS.any { pkg.contains(it, ignoreCase = true) }

    private fun candidates(ctx: Context, keep: Set<String>): List<String> {
        val prot = protectedSet(ctx, keep)
        return AppLauncher.getLaunchableApps(ctx)
            .map { it.packageName }
            .distinct()
            .filter { PKG_OK.matches(it) && !isProtected(it, prot) }
    }

    private fun killBackground(ctx: Context, pkgs: List<String>) {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (p in pkgs) {
            try { am.killBackgroundProcesses(p) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
        }
    }

    /** Root only. Returns how many packages were sent a force-stop. */
    private fun forceStopRoot(pkgs: List<String>): Int {
        if (pkgs.isEmpty() || !RootShell.hasRootAccess()) return 0
        var n = 0
        for (chunk in pkgs.chunked(12)) {
            val cmd = chunk.joinToString("; ") { "am force-stop $it" }
            if (RootShell.run(cmd, 20_000L) != null) n += chunk.size
        }
        return n
    }

    /** Root only: keep only the apps that really have a running process, so idle apps are not touched. */
    private fun runningOnly(pkgs: List<String>): List<String> {
        val ps = RootShell.run("ps -A -o NAME", 6_000L) ?: return pkgs
        val names = ps.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return pkgs.filter { p -> names.any { it == p || it.startsWith("$p:") } }
    }

    private fun runningOnlyShizuku(pkgs: List<String>): List<String> {
        val ps = com.jarvis.assistant.shizuku.ShizukuManager.exec("ps -A -o NAME", 6_000L)
        if (!ps.ok) return pkgs
        val names = ps.out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return pkgs.filter { p -> names.any { it == p || it.startsWith("$p:") } }
    }

    private fun forceStopShizuku(pkgs: List<String>): Int {
        var n = 0
        for (chunk in pkgs.filter { PKG_OK.matches(it) }.chunked(25)) {
            val cmd = chunk.joinToString("; ") { "am force-stop $it" }
            if (com.jarvis.assistant.shizuku.ShizukuManager.exec(cmd, 20_000L).ok) n += chunk.size
        }
        return n
    }

    // ------------------------------------------------------------------ tier 1: cooling mode

    suspend fun lightCooling(context: Context): List<String> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val done = mutableListOf<String>()
        val cr = app.contentResolver
        val p = prefs(app)

        try {
            if (Settings.System.canWrite(app)) {
                if (!p.contains(K_BRIGHT)) {
                    p.edit()
                        .putInt(K_BRIGHT, Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128))
                        .putInt(K_BRIGHT_MODE, Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0))
                        .apply()
                }
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, 25)
                done += "screen brightness lowered"
            }
        } catch (e: Exception) {
            Log.w(TAG, "brightness: ${e.message}")
        }

        try {
            val pcm = JarvisApp.instance.phoneControlManager
            if (pcm.isTorchOn) {
                pcm.setFlashlight(false)
                done += "flashlight switched off"
            }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }

        try {
            if (Settings.Global.getInt(cr, "low_power", 0) == 0) {
                Settings.Global.putInt(cr, "low_power", 1)
                p.edit().putBoolean(K_LOWPOWER_SET, true).apply()
                done += "battery saver switched on"
            }
        } catch (_: Exception) {
            // needs WRITE_SECURE_SETTINGS (adb pm grant); silently skipped otherwise
        }

        val keep = setOfNotNull(foregroundPackage())
        val list = candidates(app, keep)
        killBackground(app, list)
        done += "cleared background processes of ${list.size} apps (the app on screen was kept)"
        done
    }

    /** Puts back the brightness / battery saver that cooling mode changed. */
    fun restore(context: Context) {
        val app = context.applicationContext
        val p = prefs(app)
        val cr = app.contentResolver
        try {
            if (p.contains(K_BRIGHT) && Settings.System.canWrite(app)) {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, p.getInt(K_BRIGHT, 128))
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, p.getInt(K_BRIGHT_MODE, 0))
            }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
        try {
            if (p.getBoolean(K_LOWPOWER_SET, false)) Settings.Global.putInt(cr, "low_power", 0)
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
        p.edit().remove(K_BRIGHT).remove(K_BRIGHT_MODE).remove(K_LOWPOWER_SET).apply()
    }

    // ------------------------------------------------------------------ clean everything except some apps

    suspend fun cleanOthers(context: Context, keepNames: List<String>): List<String> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val keep = mutableSetOf<String>()
        foregroundPackage()?.let { if (keepNames.isEmpty()) keep.add(it) }
        for (n in keepNames) {
            AppLauncher.findMatchingApps(app, n).firstOrNull()?.packageName?.let { keep.add(it) }
        }
        val all = candidates(app, keep)
        killBackground(app, all)
        val done = mutableListOf("cleared background processes of ${all.size} apps")
        if (RootShell.hasRootAccess()) {
            val running = runningOnly(all)
            val n = forceStopRoot(running)
            done += "force-stopped $n running apps (root)"
        } else if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            val running = runningOnlyShizuku(all)
            val n = forceStopShizuku(running)
            done += "force-stopped $n running apps (Shizuku)"
        } else {
            done += "force-stop of other apps needs root or Shizuku, so only background processes were cleared"
        }
        done
    }

    // ------------------------------------------------------------------ tier 2: aggressive

    suspend fun aggressiveCooling(context: Context, heat: List<ThermalMonitor.HeatApp>): List<String> =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val done = mutableListOf<String>()
            val shizukuReady = com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()
            if (RootShell.hasRootAccess()) {
                val prot = protectedSet(app, emptySet())
                val targets = heat.map { it.packageName }.filter { PKG_OK.matches(it) && !isProtected(it, prot) }
                val n = forceStopRoot(targets)
                if (n > 0) {
                    done += "force-stopped the heaviest apps: " + heat.filter { it.packageName in targets }.joinToString { it.label }
                }
                try { DeviceControl.apply(app, "bluetooth", false) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
                try { DeviceControl.apply(app, "location", false) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
                done += "bluetooth and location switched off (root)"
            } else if (shizukuReady) {
                val prot = protectedSet(app, emptySet())
                val targets = heat.map { it.packageName }.filter { PKG_OK.matches(it) && !isProtected(it, prot) }
                val n = forceStopShizuku(targets)
                if (n > 0) {
                    done += "force-stopped the heaviest apps (Shizuku): " + heat.filter { it.packageName in targets }.joinToString { it.label }
                }
                try { DeviceControl.apply(app, "bluetooth", false) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
                try { DeviceControl.apply(app, "location", false) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CoolingActions", e) }
                done += "bluetooth and location switched off (Shizuku)"
            } else {
                done += "force-stop and radio switch-off need root or Shizuku, skipped"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                var locked = JarvisAccessibilityService.instance
                    ?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) == true
                if (!locked && shizukuReady) {
                    locked = com.jarvis.assistant.shizuku.ShizukuManager.exec("input keyevent 223", 4_000L).ok
                }
                if (locked) done += "screen locked so the phone can rest"
            }
            done
        }

    // ------------------------------------------------------------------ shutdown

    fun isCallActive(context: Context): Boolean = try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
    } catch (_: Exception) {
        false
    }

    /** Never switches off during a call. Returns true if a shutdown was started (not verified). */
    suspend fun shutdown(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (isCallActive(context)) return@withContext false
        if (RootShell.hasRootAccess()) {
            RootShell.run("svc power shutdown || reboot -p", 5_000L)
            return@withContext true
        }
        val a11y = JarvisAccessibilityService.instance
        if (a11y != null) {
            a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            delay(1_500L)
            var clicked = false
            repeat(2) {
                if (clickAnyText(a11y, listOf("Power off", "Shut down", "Shutdown", "Switch off", "পাওয়ার অফ", "বন্ধ করুন"))) {
                    clicked = true
                    delay(1_500L)
                } else {
                    delay(800L)
                }
            }
            return@withContext clicked
        }
        if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            val openPower = com.jarvis.assistant.shizuku.ShizukuManager.exec("input keyevent --longpress 26", 4_000L)
            if (!openPower.ok) return@withContext false
            delay(1_500L)
            val labels = listOf("Power off", "Shut down", "Shutdown", "Switch off", "পাওয়ার অফ", "বন্ধ করুন")
            var clicked = false
            for (lbl in labels) {
                if (com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.findAndTap(targetName = lbl).optBoolean("success", false)) {
                    clicked = true
                    delay(1_200L)
                    // Some OEMs require a confirmation tap on Power off
                    com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.findAndTap(targetName = lbl)
                    break
                }
            }
            return@withContext clicked
        }
        false
    }

    private fun clickAnyText(a11y: AccessibilityService, texts: List<String>): Boolean {
        val root = a11y.rootInActiveWindow ?: return false
        for (t in texts) {
            val nodes = root.findAccessibilityNodeInfosByText(t)
            for (node in nodes) {
                var n: AccessibilityNodeInfo? = node
                while (n != null && !n.isClickable) n = n.parent
                if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        return false
    }
}
