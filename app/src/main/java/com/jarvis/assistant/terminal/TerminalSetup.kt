package com.jarvis.assistant.terminal

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.ActivityCompat

/** First-run checks and the one-time steps that only the user can do (Android does not allow ARKITAK to do them). */
object TerminalSetup {

    /** Run once inside Termux: lets other apps (ARKITAK) send commands to it. */
    const val ALLOW_EXTERNAL_CMD =
        "mkdir -p ~/.termux && (grep -q '^allow-external-apps' ~/.termux/termux.properties 2>/dev/null || " +
            "echo 'allow-external-apps = true' >> ~/.termux/termux.properties) && termux-reload-settings"

    const val TOOLCHAIN_CMD =
        "export DEBIAN_FRONTEND=noninteractive; " +
            "pkg update -y -o Dpkg::Options::=--force-confold && " +
            "pkg install -y -o Dpkg::Options::=--force-confold git nodejs python curl wget openssh ripgrep unzip zip nmap"

    const val CLAUDE_CMD = "npm install -g @anthropic-ai/claude-code"

    private const val PREFS = "terminal"
    private const val K_OFFERED = "setup_offered"
    private const val REQ_PERM = 4401

    fun guide(ctx: Context): List<String> {
        val lines = ArrayList<String>()
        val installed = TermuxBridge.isInstalled(ctx)
        lines += "Termux: " + if (installed) "installed" else "NOT installed (get the F-Droid or GitHub build, not the Play Store one)"
        lines += "ARKITAK may run commands in Termux: " + if (TermuxBridge.hasPermission(ctx)) "yes" else "NO (use the setup menu: step 1)"
        if (installed) {
            val unrestricted = try {
                (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(TermuxBridge.PKG)
            } catch (_: Exception) {
                false
            }
            lines += "Termux battery: " + if (unrestricted) "unrestricted" else "optimized (set to Unrestricted so Android does not stop it)"
        }
        lines += "One-time step inside Termux (then restart Termux):"
        lines += "  $ALLOW_EXTERNAL_CMD"
        lines += "Then here:  setup tools     (git, nodejs, python, curl, ssh, ripgrep)"
        lines += "            setup claude    (Claude Code; needs an Anthropic account or API key; may not work on every phone)"
        return lines
    }

    fun copyCommand(ctx: Context) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("termux command", ALLOW_EXTERNAL_CMD))
    }

    /** Copies the one-time command and opens Termux, so the user only has to paste and press Enter. */
    fun copyAndOpenTermux(ctx: Context): Boolean {
        copyCommand(ctx)
        return TermuxBridge.launchTermux(ctx)
    }

    fun requestRunCommandPermission(activity: Activity) {
        ActivityCompat.requestPermissions(activity, arrayOf(TermuxBridge.PERM), REQ_PERM)
    }

    fun openTermuxOverlaySettings(ctx: Context) {
        ctx.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${TermuxBridge.PKG}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun openBatterySettings(ctx: Context) {
        ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** True exactly once (the first time it is asked): the terminal setup screen is offered after the first scan. */
    fun deviceAdminStatus(ctx: Context): String =
        if (com.jarvis.assistant.util.ScreenPowerController.isDeviceAdminActive(ctx)) "on" else "off"

    fun notificationAccessStatus(ctx: Context): String =
        if (com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService.isEnabled(ctx)) "on" else "off"

    fun openNotificationAccessSettings(ctx: Context) =
        com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService.openSettings(ctx)

    fun requestDeviceAdmin(activity: Activity) {
        activity.startActivity(
            com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver.requestIntent(
                activity, "Lets ARKITAK lock the screen when you ask it to. It cannot see or change your PIN, pattern or password."
            )
        )
    }

    fun shouldOfferSetup(ctx: Context): Boolean {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean(K_OFFERED, false)) return false
        p.edit().putBoolean(K_OFFERED, true).apply()
        return true
    }
}
