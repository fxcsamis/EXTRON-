package com.jarvis.assistant.shizuku.adb

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

data class WirelessDebuggingStatus(
    val supportedOnDevice: Boolean,
    val developerOptionsEnabled: Boolean,
    val adbEnabled: Boolean,
    val wirelessDebuggingEnabled: Boolean
) {
    fun summary(): String = when {
        !supportedOnDevice -> "Android 11+ required for on-device Wireless ADB pairing (USB/root still work)."
        wirelessDebuggingEnabled -> "Wireless Debugging ON ✓"
        developerOptionsEnabled -> "Wireless Debugging OFF (Developer Options enabled)"
        else -> "Wireless Debugging OFF"
    }
}

/**
 * Monitors Android Wireless Debugging state (`adb_wifi_enabled` / `adb_enabled` /
 * `development_settings_enabled`) and provides settings navigation intents.
 */
object WirelessDebuggingMonitor {
    private const val TAG = "WirelessDbgMonitor"
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"

    fun status(context: Context): WirelessDebuggingStatus {
        val cr = context.contentResolver
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val devEnabled = runCatching {
            Settings.Global.getInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        val adbEnabled = runCatching {
            Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)
        val wifiEnabled = runCatching {
            Settings.Global.getInt(cr, ADB_WIFI_ENABLED, 0) == 1
        }.getOrDefault(false)
        return WirelessDebuggingStatus(
            supportedOnDevice = supported,
            developerOptionsEnabled = devEnabled,
            adbEnabled = adbEnabled,
            wirelessDebuggingEnabled = wifiEnabled
        )
    }

    fun isWirelessDebuggingEnabled(context: Context): Boolean =
        status(context).wirelessDebuggingEnabled

    fun openWirelessDebuggingSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        for (intent in candidates) {
            try {
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                    return true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed opening settings intent ${intent.action}: ${t.message}")
            }
        }
        return false
    }

    fun registerObserver(context: Context, onChanged: (WirelessDebuggingStatus) -> Unit): ContentObserver? {
        return try {
            val cr = context.contentResolver
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    onChanged(status(context))
                }
            }
            cr.registerContentObserver(Settings.Global.getUriFor(ADB_WIFI_ENABLED), false, observer)
            cr.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ADB_ENABLED), false, observer)
            cr.registerContentObserver(Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED), false, observer)
            observer
        } catch (t: Throwable) {
            Log.w(TAG, "registerObserver failed: ${t.message}")
            null
        }
    }

    fun unregisterObserver(context: Context, observer: ContentObserver?) {
        observer ?: return
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
    }
}
