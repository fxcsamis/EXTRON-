package com.jarvis.assistant.util

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService
import com.jarvis.assistant.automation.social.SocialAppScanner
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.KeepAlive
import com.jarvis.assistant.terminal.TermuxBridge
import com.jarvis.assistant.ui.popup.SystemPopupOverlay

/**
 * A real, live check of everything the features depend on -- read from the phone's current state right now,
 * not from the earlier start-up scan. Failures are listed with the exact fix.
 */
object FeatureHealth {

    data class Item(val name: String, val ok: Boolean, val detail: String, val fix: PermissionFix.Kind? = null)

    fun collect(c: Context): List<Item> {
        val app = c.applicationContext
        val items = ArrayList<Item>()
        items += Item("Microphone permission", PermissionHelper.hasRecordAudioPermission(app), "Settings > Apps > ARKITAK > Permissions > Microphone", PermissionFix.Kind.MICROPHONE)
        items += Item("Display over other apps", Settings.canDrawOverlays(app), "needed for popups AND for starting the mic service from the background (Android 14+)", PermissionFix.Kind.OVERLAY)
        val a11y = PermissionHelper.accessibilityState(app)
        val shizukuReady = com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()
        items += Item(
            "Accessibility (hands-free)",
            a11y == PermissionHelper.A11yState.CONNECTED || shizukuReady,
            when {
                a11y == PermissionHelper.A11yState.CONNECTED -> "connected"
                shizukuReady -> "unbound, Shizuku UIAutomator fallback ACTIVE"
                a11y == PermissionHelper.A11yState.ENABLED_NOT_CONNECTED -> "ON in Settings but not connected: switch it OFF then ON"
                else -> "OFF: Settings > Accessibility > ARKITAK"
            }, PermissionFix.Kind.ACCESSIBILITY
        )
        items += Item("Notification access", ArkitakNotificationListenerService.isEnabled(app), "Settings > Special access > Notification access", PermissionFix.Kind.NOTIFICATION_ACCESS)
        items += Item("Battery: unrestricted", KeepAlive.isIgnoringBatteryOptimizations(app), "otherwise Android silently kills the listener", PermissionFix.Kind.BATTERY)
        items += Item("Listening service running", JarvisConversationService.isServiceRunning() || KeepAlive.isSnoozed(app),
            if (KeepAlive.isSnoozed(app)) "snoozed on purpose" else "not running right now")
        items += Item("Mic foreground type", JarvisConversationService.activeMicForegroundOk(), "false = Android refused the microphone service in the background; audio would be silent")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            items += Item("Notifications allowed", PermissionHelper.hasNotificationPermission(app), "needed for the 'tap to start' fallback", PermissionFix.Kind.NOTIFICATIONS)
        }
        val fb = SocialAppScanner.installedPackage(app, SocialAppScanner.FACEBOOK_PKGS)
        items += Item("Facebook app found", fb != null, fb ?: "install Facebook or Facebook Lite")
        val ms = SocialAppScanner.installedPackage(app, SocialAppScanner.MESSENGER_PKGS)
        items += Item("Messenger app found", ms != null, ms ?: "install Messenger or Messenger Lite")
        items += Item("Termux ready", TermuxBridge.isReady(app), "installed + RUN_COMMAND permission; also set allow-external-apps=true in Termux")
        items += Item("Termux round-trip verified", TermuxBridge.verified, "false until one command has really run (not an error by itself)")
        val log = ErrorLog.peek(app, 600)
        items += Item("Recent errors", log.startsWith("(no errors"), log.takeLast(300))
        return items
    }

    fun run(c: Context) {
        val items = collect(c)
        val bad = items.filter { !it.ok }
        val stats = items.map { SystemPopupOverlay.Stat(it.name, if (it.ok) "OK" else "FAIL", if (it.ok) 100 else 8) }
        val lines = if (bad.isEmpty()) listOf("সব চেক পাস করেছে।")
        else bad.map { "✗ ${it.name}: ${it.detail}" }
        // one ENABLE NOW button per fixable problem (max 4) that opens the exact settings screen
        val actions = bad.mapNotNull { it.fix }.distinct().take(4).map { k ->
            SystemPopupOverlay.Action("ENABLE NOW: ${k.label}") { PermissionFix.open(c, k) }
        }
        if (bad.isEmpty()) SystemPopupOverlay.showNotice(c, "SYSTEM CHECK: ALL OK", lines, stats, id = "ARKITAK // HEALTH")
        else SystemPopupOverlay.showWarning(c, "SYSTEM CHECK: ${bad.size} PROBLEM(S)", lines, stats, id = "ARKITAK // HEALTH", actions = actions)
    }

    /** Shows a feature result; when it failed because of a permission, the popup carries an ENABLE NOW button for it. */
    fun showOutcome(c: Context, tag: String, success: Boolean, message: String, rows: List<String> = emptyList(), fix: PermissionFix.Kind? = null) {
        val lines = listOf(message) + rows.take(8)
        val actions = if (fix != null) listOf(SystemPopupOverlay.Action("ENABLE NOW: ${fix.label}") { PermissionFix.open(c, fix) }) else emptyList()
        if (success) SystemPopupOverlay.showNotice(c, tag, lines, actions = actions)
        else SystemPopupOverlay.showWarning(c, tag, lines, actions = actions)
    }

    fun summary(c: Context): String = collect(c).joinToString("\n") { (if (it.ok) "OK   " else "FAIL ") + it.name + (if (it.ok) "" else " -> ${it.detail}") }
}
