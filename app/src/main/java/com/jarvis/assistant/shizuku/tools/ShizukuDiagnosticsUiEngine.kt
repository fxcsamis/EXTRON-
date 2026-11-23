package com.jarvis.assistant.shizuku.tools

import android.content.Context
import android.os.Build
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.guardedExec
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.q
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Categories 8–14:
 *  8. Logcat & Kernel Logs + Error Clustering
 *  9. Boot Diagnostics, Boot Receivers, SELinux & Verified Boot
 * 10. Device Security Posture Audit
 * 11. Display, Window, Rotation, Refresh Rate, Animation Scale, Font Scale & PiP Control
 * 12. Notification Listeners, Channels, Snoozed & DND Audit
 * 13. Bluetooth, Paired Battery, BLE/NFC/USB/HID Peripherals
 * 14. Audio Routing, Volume, Media Sessions & Camera-in-Use Status
 */
object ShizukuDiagnosticsUiEngine {

    fun handle(ctx: Context, args: JSONObject, env: ShellEnv = LiveShellEnv): JSONObject {
        val action = args.optString("action", "logs_diagnostics").lowercase(Locale.ROOT).trim()
        val op = args.optString("operation", "inspect").lowercase(Locale.ROOT).trim()
        val value = args.optString("value", "").trim()
        val confirmed = args.optBoolean("confirmed", false)

        return when (action) {
            "logs_diagnostics" -> logsDiagnostics(args, env)
            "boot_diagnostics" -> guardedExec(
                env,
                "getprop sys.boot_completed; getprop ro.boot.verifiedbootstate; getprop ro.boot.flash.locked; " +
                    "getenforce 2>/dev/null; dumpsys package query-receivers -a android.intent.action.BOOT_COMPLETED 2>/dev/null | grep -E 'Activity|Receiver|packageName' | head -n 45",
                "Boot Integrity, SELinux & Boot Receivers"
            )
            "security_audit" -> securityAudit(env)
            "display_ui_control" -> displayUiControl(op, value, args, confirmed, env)
            "notifications_audit" -> guardedExec(
                env,
                "cmd notification list_listeners 2>/dev/null; settings get global zen_mode; " +
                    "dumpsys notification --noredact 2>/dev/null | grep -E 'NotificationRecord|Importance|mSnoozed' | head -n 45",
                "Notification Channels, Listeners & DND Audit"
            )
            "bluetooth_peripherals" -> guardedExec(
                env,
                "dumpsys bluetooth_manager | grep -E 'enabled:|name:|address:|Bonded|Battery|ConnectionState|Adapter' | head -n 55; " +
                    "dumpsys nfc | head -n 20; dumpsys usb | grep -E 'current_functions|UsbDevice|connected' | head -n 20; " +
                    "dumpsys input | grep -E 'Input Device|Name:' | head -n 25",
                "Bluetooth, NFC, USB & Input Peripherals"
            )
            "media_audio_camera" -> guardedExec(
                env,
                "dumpsys audio | grep -E 'STREAM_MUSIC|STREAM_RING|STREAM_CALL|Devices:|Mode:' -A 3 | head -n 45; " +
                    "dumpsys media_session | grep -E 'Sessions Stack|package=|state=PlaybackState' | head -n 30; " +
                    "dumpsys media.camera | grep -E 'Active Camera Clients|Client package|Camera ID:' | head -n 25",
                "Audio Routing, Media Sessions & Camera Status"
            )
            else -> ShizukuShellSupport.fail(
                "Unknown diagnostics_ui_media action '$action'. Valid: logs_diagnostics, boot_diagnostics, security_audit, " +
                    "display_ui_control, notifications_audit, bluetooth_peripherals, media_audio_camera."
            )
        }
    }

    private fun logsDiagnostics(args: JSONObject, env: ShellEnv): JSONObject {
        val buffer = args.optString("buffer", "main").lowercase(Locale.ROOT).trim()
            .takeIf { it in setOf("main", "system", "crash", "events", "all") } ?: "main"
        val lines = args.optInt("lines", 120).coerceIn(20, 400)
        val filter = args.optString("filter", "").trim()
        val bufFlag = if (buffer == "all") "-b main -b system -b crash -b events" else "-b $buffer"
        val cmd = if (filter.isEmpty()) "logcat -d $bufFlag -t $lines" else "logcat -d $bufFlag -t $lines | grep -i ${q(filter)}"
        val res = guardedExec(env, cmd, "Logcat Buffer ($buffer)")
        if (res.optBoolean("success", false)) {
            val sigCounts = LinkedHashMap<String, Int>()
            res.optString("output").lineSequence().forEach { ln ->
                if (ln.contains(" E/") || ln.contains(" E ") || ln.contains("FATAL EXCEPTION")) {
                    val afterParen = if (ln.contains("): ")) ln.substringAfter("): ") else ln.substringAfter(": ", ln)
                    val key = afterParen.take(80).trim()
                    sigCounts[key] = (sigCounts[key] ?: 0) + 1
                }
            }
            val clusters = JSONArray()
            sigCounts.entries.sortedByDescending { it.value }.take(10).forEach { (sig, cnt) ->
                clusters.put(JSONObject().put("count", cnt).put("signature", sig))
            }
            res.put("error_clusters", clusters)
        }
        return res
    }

    private fun securityAudit(env: ShellEnv): JSONObject {
        val res = guardedExec(
            env,
            "getenforce 2>/dev/null; getprop ro.boot.verifiedbootstate; getprop ro.boot.flash.locked; " +
                "getprop ro.debuggable; getprop ro.secure; settings get global adb_enabled; " +
                "settings get global adb_wifi_enabled; settings get global install_non_market_apps; " +
                "settings get global package_verifier_enable; getprop ro.build.version.security_patch",
            "Device Security Posture Audit"
        )
        if (res.optBoolean("success", false)) {
            val out = res.optString("output")
            val warnings = JSONArray()
            if (out.contains("Permissive", ignoreCase = true)) warnings.put("SELinux is Permissive instead of Enforcing.")
            if (out.contains("orange", ignoreCase = true)) warnings.put("Verified boot state is orange (unlocked bootloader).")
            res.put("security_warnings", warnings)
        }
        return res
    }

    private fun displayUiControl(op: String, value: String, args: JSONObject, confirmed: Boolean, env: ShellEnv): JSONObject {
        return when (op) {
            "set_density" -> {
                val dpi = value.toIntOrNull()
                val cmd = if (dpi == null || dpi <= 0) "wm density reset" else "wm density ${dpi.coerceIn(120, 720)}"
                guardedExec(env, cmd, "Set Display Density (${dpi ?: "reset"})", mutating = true, confirmed = confirmed)
            }
            "set_size" -> {
                val w = args.optInt("width", 0)
                val h = args.optInt("height", 0)
                val cmd = if (w <= 0 || h <= 0) "wm size reset" else "wm size ${w.coerceIn(320, 4096)}x${h.coerceIn(320, 4096)}"
                guardedExec(env, cmd, "Set Display Resolution", mutating = true, confirmed = confirmed)
            }
            "set_animations" -> {
                val scale = value.toFloatOrNull()?.coerceIn(0f, 2f)
                    ?: return ShizukuShellSupport.fail("Provide animation scale 0.0..2.0 in 'value'.")
                guardedExec(
                    env,
                    "settings put global window_animation_scale $scale && settings put global transition_animation_scale $scale && settings put global animator_duration_scale $scale",
                    "Set UI Animation Scale ($scale)",
                    mutating = true,
                    confirmed = confirmed
                )
            }
            "set_rotation" -> {
                val rot = value.toIntOrNull()?.coerceIn(0, 3)
                    ?: return ShizukuShellSupport.fail("Provide rotation 0, 1, 2, or 3 in 'value'.")
                guardedExec(
                    env,
                    "settings put system accelerometer_rotation 0 && settings put system user_rotation $rot",
                    "Lock Screen Rotation ($rot)",
                    mutating = true,
                    confirmed = confirmed
                )
            }
            else -> guardedExec(
                env,
                "wm size; wm density; settings get system font_scale; settings get system user_rotation; " +
                    "settings get global window_animation_scale; settings get system peak_refresh_rate; " +
                    "dumpsys activity activities | grep -iE 'pinned|pip' | head -n 10",
                "Display, Animation Scale, Refresh Rate & PiP Inspection"
            )
        }
    }
}
