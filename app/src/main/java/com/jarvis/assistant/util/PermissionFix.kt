package com.jarvis.assistant.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log

/**
 * One tap from a warning popup straight to the exact Android screen that fixes a permission.
 * Used by the popup's "ENABLE NOW" buttons.
 */
object PermissionFix {

    enum class Kind(val label: String) {
        ACCESSIBILITY("Accessibility"),
        OVERLAY("Display over other apps"),
        MICROPHONE("Microphone"),
        NOTIFICATION_ACCESS("Notification access"),
        NOTIFICATIONS("Notifications"),
        BATTERY("Battery: Unrestricted"),
        EXACT_ALARM("Alarms & reminders")
    }

    private fun pkgUri(c: Context) = Uri.parse("package:${c.packageName}")

    private fun intentFor(c: Context, kind: Kind): Intent = when (kind) {
        Kind.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        Kind.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri(c))
        Kind.MICROPHONE -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri(c))
        Kind.NOTIFICATION_ACCESS -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        Kind.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
        Kind.BATTERY -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri(c))
        Kind.EXACT_ALARM ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri(c))
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri(c))
    }

    /** Opens the settings screen for [kind]; falls back to the app's own settings page if that screen is missing on this phone. */
    fun open(context: Context, kind: Kind) {
        val c = context.applicationContext
        try {
            c.startActivity(intentFor(c, kind).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w("PermissionFix", "could not open ${kind.name}: ${e.message}")
            try {
                c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri(c)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("PermissionFix", e) }
        }
    }
}
