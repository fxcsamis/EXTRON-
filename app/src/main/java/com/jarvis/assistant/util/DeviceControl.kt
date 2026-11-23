package com.jarvis.assistant.util

import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Control-panel style toggles (Wi-Fi, Bluetooth, mobile data, location).
 * On a rooted phone they are switched silently in the background. Without root Android does not
 * allow this, so the result tells the assistant to use the quick-settings tiles instead.
 */
object DeviceControl {

    val SUPPORTED = setOf("wifi", "bluetooth", "mobile_data", "location")

    suspend fun apply(context: Context, setting: String, enabled: Boolean): JSONObject {
        val app = context.applicationContext
        val key = setting.trim().lowercase().replace(" ", "_").replace("-", "_")
            .let {
                when (it) {
                    "wi_fi" -> "wifi"
                    "data", "mobiledata", "internet" -> "mobile_data"
                    "gps" -> "location"
                    else -> it
                }
            }
        val out = JSONObject()
        out.put("setting", key)
        out.put("requested_state", if (enabled) "on" else "off")

        if (key !in SUPPORTED) {
            out.put("success", false)
            out.put("message", "Unsupported setting '$setting'. Supported: wifi, bluetooth, mobile_data, location.")
            return out
        }

        val hasRoot = RootShell.hasRootAccess()
        val hasShizuku = !hasRoot && com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()
        if (!hasRoot && !hasShizuku) {
            out.put("success", false)
            out.put("method", "none")
            out.put(
                "message",
                "Neither Root nor Shizuku is connected right now, so '$key' cannot be switched silently. " +
                    "Use the quick settings panel instead: call press_key('quick_settings'), call inspect_screen, " +
                    "click_ui_element on the tile for this setting, then press_key('back')."
            )
            return out
        }

        val s = if (enabled) "enable" else "disable"
        val cmd = when (key) {
            "wifi" -> "svc wifi $s"
            "mobile_data" -> "svc data $s"
            "bluetooth" -> "svc bluetooth $s || cmd bluetooth_manager $s"
            else -> "cmd location set-location-enabled ${if (enabled) "true" else "false"} || " +
                "settings put secure location_mode ${if (enabled) 3 else 0}"
        }
        val shizukuOk = if (hasRoot) {
            RootShell.run(cmd)
            true
        } else {
            com.jarvis.assistant.shizuku.ShizukuManager.exec(cmd, 10_000L).ok
        }
        delay(1_200L)

        val actual = currentState(app, key)
        out.put("method", if (hasRoot) "root" else "shizuku")
        if (actual == null) {
            out.put("success", shizukuOk)
            out.put("message", if (shizukuOk) "Switched $key ${if (enabled) "on" else "off"} via ${if (hasRoot) "root" else "Shizuku"}." else "Failed to switch $key ${if (enabled) "on" else "off"} via Shizuku.")
        } else {
            out.put("success", actual == enabled)
            out.put("actual_state", if (actual) "on" else "off")
            out.put(
                "message",
                if (actual == enabled) "$key is now ${if (enabled) "on" else "off"}."
                else "Command ran but $key is still ${if (actual) "on" else "off"}."
            )
        }
        return out
    }

    /** null = cannot be read on this phone. */
    private fun currentState(context: Context, key: String): Boolean? = try {
        when (key) {
            "wifi" -> (context.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled
            "location" -> DeviceLocation.isLocationEnabled(context)
            "bluetooth" -> (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled
            else -> null
        }
    } catch (e: Exception) {
        null
    }
}
