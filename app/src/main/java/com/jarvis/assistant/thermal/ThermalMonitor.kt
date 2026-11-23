package com.jarvis.assistant.thermal

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.util.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Reads how hot the phone is (battery sensor + Android thermal status), whether it is charging, and
 * which apps are the likely heat sources. Everything here is read-only.
 */
object ThermalMonitor {

    private const val TAG = "ThermalMonitor"

    // Battery temperature thresholds in degrees C. Change these to tune the cooling system.
    const val HOT_C = 43f
    const val SEVERE_C = 46f
    const val CRITICAL_C = 49f
    const val EMERGENCY_C = 52f
    const val RECOVERED_C = 40f

    enum class Level { NORMAL, HOT, SEVERE, CRITICAL, EMERGENCY }

    data class Snapshot(
        val tempC: Float,
        val thermalStatus: Int,
        val batteryPercent: Int,
        val charging: Boolean,
        val plugType: String,
        val overheatFlag: Boolean,
        val currentMa: Int?
    )

    data class HeatApp(val packageName: String, val label: String, val detail: String)

    fun snapshot(context: Context): Snapshot {
        val app = context.applicationContext
        val i = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val rawTemp = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val tempC = if (rawTemp > 0) rawTemp / 10f else -1f
        val levelRaw = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (levelRaw >= 0 && scale > 0) levelRaw * 100 / scale else -1
        val plugged = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val plugName = when {
            (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> "AC"
            (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> "USB"
            (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> "wireless"
            else -> "none"
        }
        val overheat = (i?.getIntExtra(BatteryManager.EXTRA_HEALTH, 0) ?: 0) == BatteryManager.BATTERY_HEALTH_OVERHEAT

        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                (app.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            } catch (_: Exception) {
                -1
            }
        } else {
            -1
        }

        val ma = try {
            val bm = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val raw = abs(bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))
            if (raw <= 0) null else if (raw > 20_000) raw / 1000 else raw
        } catch (_: Exception) {
            null
        }

        return Snapshot(tempC, thermal, pct, plugged != 0, plugName, overheat, ma)
    }

    fun levelOf(s: Snapshot): Level = when {
        s.tempC >= EMERGENCY_C || s.thermalStatus >= 5 -> Level.EMERGENCY
        s.tempC >= CRITICAL_C || s.thermalStatus == 4 || s.overheatFlag -> Level.CRITICAL
        s.tempC >= SEVERE_C || s.thermalStatus == 3 -> Level.SEVERE
        s.tempC >= HOT_C -> Level.HOT
        else -> Level.NORMAL
    }

    fun levelBn(l: Level): String = when (l) {
        Level.NORMAL -> "স্বাভাবিক"
        Level.HOT -> "গরম"
        Level.SEVERE -> "অনেক গরম"
        Level.CRITICAL -> "বিপজ্জনক"
        Level.EMERGENCY -> "জরুরি অবস্থা"
    }

    /** Text for the popup (Bengali). */
    fun summaryBn(s: Snapshot, level: Level, heat: List<HeatApp>): String {
        val sb = StringBuilder()
        sb.append("তাপমাত্রা: ")
            .append(if (s.tempC > 0) String.format(Locale.US, "%.1f°C", s.tempC) else "অজানা")
            .append(" (").append(levelBn(level)).append(")\n")
        sb.append("ব্যাটারি: ").append(if (s.batteryPercent >= 0) "${s.batteryPercent}%" else "?")
        if (s.charging) sb.append(" — চার্জ হচ্ছে (${s.plugType})") else sb.append(" — চার্জ খরচ হচ্ছে")
        s.currentMa?.let { sb.append(", ~$it mA") }
        sb.append('\n')
        if (heat.isNotEmpty()) {
            sb.append("সম্ভাব্য কারণ: ").append(heat.joinToString(", ") { "${it.label} (${it.detail})" })
        } else {
            sb.append("কোন অ্যাপ বেশি গরম করছে তা এই ফোনে জানা যায়নি")
        }
        return sb.toString()
    }

    /** Facts for the AI model (English). */
    fun factsEn(s: Snapshot, level: Level, heat: List<HeatApp>): String {
        val sb = StringBuilder()
        sb.append("battery temperature ")
            .append(if (s.tempC > 0) String.format(Locale.US, "%.1f C", s.tempC) else "unknown")
            .append(" (level ").append(level.name).append("), Android thermal status ").append(s.thermalStatus)
            .append("; battery ").append(if (s.batteryPercent >= 0) "${s.batteryPercent}%" else "unknown")
            .append(if (s.charging) ", charging via ${s.plugType}" else ", running on battery (discharging)")
        s.currentMa?.let { sb.append(", about $it mA") }
        sb.append("; likely heat sources: ")
        sb.append(if (heat.isEmpty()) "unknown on this phone" else heat.joinToString(", ") { "${it.label} (${it.detail})" })
        return sb.toString()
    }

    // ------------------------------------------------------------------ likely heat sources

    suspend fun heatApps(context: Context, max: Int = 3): List<HeatApp> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        var list = try { cpuTopApps(app) } catch (e: Exception) { Log.w(TAG, "cpu scan: ${e.message}"); emptyList<HeatApp>() }
        if (list.isEmpty()) list = try { recentlyUsedApps(app) } catch (_: Exception) { emptyList<HeatApp>() }
        if (list.isEmpty()) list = try { foregroundApp(app) } catch (_: Exception) { emptyList<HeatApp>() }
        list.take(max)
    }

    private val CPU_LINE = Regex("""^\s*([\d.]+)%\s+\d+/(\S+?):\s+[\d.]+%""")

    private fun readCpuInfo(): String? {
        // Works when the DUMP permission was granted (adb: pm grant <package> android.permission.DUMP) or on root.
        val direct = try {
            val p = ProcessBuilder("dumpsys", "cpuinfo").redirectErrorStream(true).start()
            if (!p.waitFor(4, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                null
            } else {
                p.inputStream.bufferedReader().readText()
            }
        } catch (_: Exception) {
            null
        }
        if (direct != null && direct.contains("%") && !direct.contains("Permission Denial", ignoreCase = true)) return direct
        return if (RootShell.hasRootAccess()) RootShell.run("dumpsys cpuinfo", 6_000L) else null
    }

    private fun cpuTopApps(app: Context): List<HeatApp> {
        val text = readCpuInfo() ?: return emptyList()
        val pm = app.packageManager
        val totals = LinkedHashMap<String, Float>()
        for (line in text.lineSequence()) {
            val m = CPU_LINE.find(line) ?: continue
            val pct = m.groupValues[1].toFloatOrNull() ?: continue
            val pkg = m.groupValues[2].substringBefore(':')
            if (pkg == app.packageName) continue
            if (pm.getLaunchIntentForPackage(pkg) == null) continue // skip system services / native processes
            totals[pkg] = (totals[pkg] ?: 0f) + pct
        }
        return totals.entries
            .filter { it.value >= 3f }
            .sortedByDescending { it.value }
            .mapNotNull { e ->
                val label = labelOf(pm, e.key) ?: return@mapNotNull null
                HeatApp(e.key, label, String.format(Locale.US, "%.0f%% CPU", e.value))
            }
    }

    private fun hasUsageAccess(ctx: Context): Boolean = try {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    private fun recentlyUsedApps(app: Context): List<HeatApp> {
        if (!hasUsageAccess(app)) return emptyList()
        val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val stats = usm.queryAndAggregateUsageStats(now - 15 * 60_000L, now)
        val pm = app.packageManager
        return stats.values
            .filter { it.totalTimeInForeground > 30_000L && it.packageName != app.packageName }
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .sortedByDescending { it.totalTimeInForeground }
            .mapNotNull { u ->
                val label = labelOf(pm, u.packageName) ?: return@mapNotNull null
                HeatApp(u.packageName, label, "${u.totalTimeInForeground / 60_000L} min on screen in the last 15 min")
            }
    }

    private fun foregroundApp(app: Context): List<HeatApp> {
        var pkg = JarvisAccessibilityService.instance?.getActiveRootNode()?.packageName?.toString()
        if (pkg.isNullOrBlank() && com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            val res = com.jarvis.assistant.shizuku.ShizukuManager.exec(
                "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n 1",
                4_000L
            )
            if (res.ok) {
                pkg = Regex("""([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)/""").find(res.out)?.groupValues?.getOrNull(1)
            }
        }
        if (pkg.isNullOrBlank() || pkg == app.packageName) return emptyList()
        val label = labelOf(app.packageManager, pkg) ?: pkg
        return listOf(HeatApp(pkg, label, "on screen now"))
    }

    private fun labelOf(pm: PackageManager, pkg: String): String? = try {
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) {
        null
    }
}
