package com.jarvis.assistant.shizuku.tools

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.guardedExec
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Categories 4 & 5: Deep Hardware Telemetry & Battery/Power Engineering.
 * Covers CPU core frequencies & governor load, RAM / swap / PSI / ZRAM, GPU / SurfaceFlinger,
 * ThermalService & thermal zones, deep battery health / current / voltage / wattage charging analysis,
 * batterystats drain attribution & wakelock/alarm wakeup analysis, and full hardware inventory.
 */
object ShizukuHardwarePowerEngine {

    fun handle(ctx: Context, args: JSONObject, env: ShellEnv = LiveShellEnv): JSONObject {
        val action = args.optString("action", "battery_deep").lowercase(Locale.ROOT).trim()
        return when (action) {
            "cpu_telemetry" -> guardedExec(
                env,
                "cat /proc/loadavg; grep -E 'processor|Hardware|Features' /proc/cpuinfo | head -n 25; " +
                    "head -n 1 /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq 2>/dev/null | head -n 30; " +
                    "top -n 1 -b -m 10 2>/dev/null || dumpsys cpuinfo | head -n 25",
                "CPU Core, Frequency & Load Telemetry"
            )
            "ram_pressure" -> guardedExec(
                env,
                "head -n 22 /proc/meminfo; cat /proc/pressure/memory 2>/dev/null; swapon -s 2>/dev/null; dumpsys meminfo | head -n 35",
                "RAM, ZRAM & Memory Pressure Analysis"
            )
            "gpu_graphics" -> guardedExec(
                env,
                "dumpsys SurfaceFlinger | head -n 45; dumpsys gpu 2>/dev/null | head -n 35; getprop ro.hardware.egl; getprop debug.hwui.renderer",
                "GPU, SurfaceFlinger & Renderer Telemetry"
            )
            "thermal_report" -> guardedExec(
                env,
                "dumpsys thermalservice 2>/dev/null | head -n 55; " +
                    "head -n 1 /sys/class/thermal/thermal_zone*/type /sys/class/thermal/thermal_zone*/temp 2>/dev/null | head -n 60",
                "Device Thermal Zones & Throttling Analysis"
            )
            "battery_deep", "charging_analysis" -> batteryAndChargingAnalysis(ctx, env)
            "battery_drain_attribution" -> batteryDrainAttribution(env)
            "hardware_inventory" -> guardedExec(
                env,
                "dumpsys sensorservice | grep -iE 'name:|vendor=|version=' | head -n 45; " +
                    "dumpsys media.camera | grep -E 'Camera ID:|Facing:|Number of camera devices' | head -n 25; " +
                    "dumpsys audio | grep -E 'Devices:|Output devices:' | head -n 20; " +
                    "lsusb 2>/dev/null; getprop ro.soc.model; getprop ro.board.platform",
                "Sensors, Camera, Audio & Hardware Inventory"
            )
            else -> ShizukuShellSupport.fail(
                "Unknown hardware_battery action '$action'. Valid: cpu_telemetry, ram_pressure, gpu_graphics, " +
                    "thermal_report, battery_deep, charging_analysis, battery_drain_attribution, hardware_inventory."
            )
        }
    }

    fun batteryAndChargingAnalysis(ctx: Context, env: ShellEnv): JSONObject {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val healthCode = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN) ?: 0

        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val currentUa = runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) }.getOrNull() ?: 0
        val chargeCounterUah = runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) }.getOrNull() ?: -1

        val currentMa = currentUa / 1000.0
        val powerWatts = if (voltageMv > 0 && currentUa != 0) {
            kotlin.math.abs((voltageMv / 1000.0) * (currentUa / 1_000_000.0))
        } else 0.0

        val healthLabel = when (healthCode) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            else -> "unknown"
        }
        val pluggedLabel = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
            else -> "Unplugged"
        }

        val out = ShizukuShellSupport.ok("Battery & charging telemetry collected.")
            .put("level_percent", if (level >= 0) level * 100 / scale else JSONObject.NULL)
            .put("voltage_mv", voltageMv)
            .put("current_ma", String.format(Locale.US, "%.1f", currentMa).toDouble())
            .put("estimated_watts", String.format(Locale.US, "%.2f", powerWatts).toDouble())
            .put("temperature_c", if (tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else JSONObject.NULL)
            .put("health", healthLabel)
            .put("plugged", pluggedLabel)
            .put("charge_counter_mah", if (chargeCounterUah > 0) chargeCounterUah / 1000 else JSONObject.NULL)

        if (env.isReady()) {
            val d = env.exec("dumpsys battery | head -n 30", 8_000L)
            if (d.ok) {
                out.put("dumpsys_battery", d.out)
                Regex("""Charge counter:\s*(\d+)""").find(d.out)?.groupValues?.getOrNull(1)?.let { out.put("sys_charge_counter", it) }
            }
        }
        return out
    }

    private fun batteryDrainAttribution(env: ShellEnv): JSONObject {
        val res = guardedExec(
            env,
            "dumpsys batterystats --charged | grep -E 'Estimated power use|Capacity:|Uid u0|Wake lock|Screen on|Wifi|Mobile' | head -n 55; " +
                "dumpsys power | grep -E 'Wake Locks:|PARTIAL_WAKE_LOCK|FULL_WAKE_LOCK' | head -n 20; " +
                "dumpsys alarm | grep -E 'Top Alarms:|Total wakeup' -A 10 | head -n 30",
            "Battery Drain Attribution, Wakelocks & Alarms"
        )
        if (res.optBoolean("success", false)) {
            val out = res.optString("output")
            val recs = JSONArray()
            if (out.contains("PARTIAL_WAKE_LOCK", true)) recs.put("Active partial wake locks observed; consider restricting background execution for noisy apps.")
            if (out.contains("Alarm", true)) recs.put("Check top wakeup alarms in output for high-frequency background wakeups.")
            if (recs.length() == 0) recs.put("No runaway wakelock signatures seen in sampled header.")
            res.put("recommendations", recs)
        }
        return res
    }
}
