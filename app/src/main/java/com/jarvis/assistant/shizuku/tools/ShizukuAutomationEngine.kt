package com.jarvis.assistant.shizuku.tools

import android.content.Context
import android.os.Build
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.guardedExec
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.q
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Section 28 Truthful Self-Discovery, Pre-flight Validation, Cross-System Health & Predictive Anomaly Pipeline,
 * Power & Lag Optimizer, and Diagnostics Bundle Exporter (JSON + Markdown).
 */
object ShizukuAutomationEngine {

    data class CapabilityProbe(
        val id: String,
        val category: String,
        val name: String,
        val minSdk: Int,
        val requiresRoot: Boolean,
        val status: String, // AVAILABLE, ROOT_REQUIRED, SDK_UNSUPPORTED, DISCONNECTED
        val detail: String
    )

    suspend fun handle(ctx: Context, args: JSONObject, env: ShellEnv = LiveShellEnv): JSONObject {
        val action = args.optString("action", "capability_matrix").lowercase(Locale.ROOT).trim()
        val confirmed = args.optBoolean("confirmed", false)

        return when (action) {
            "capability_matrix" -> capabilityMatrixJson(env)
            "preflight_check" -> preflightCheck(
                feature = args.optString("feature", "general"),
                requiresRoot = args.optBoolean("requires_root", false),
                minSdk = args.optInt("min_sdk", 21),
                env = env
            )
            "full_health_report" -> fullHealthReport(ctx, env)
            "optimize_power_lag" -> optimizePowerAndLag(confirmed, env)
            "export_diagnostics_bundle" -> exportDiagnosticsBundle(ctx, env)
            "screen_inspect" -> ShizukuScreenDriver.inspectScreen(env)
            "screen_tap_text" -> ShizukuScreenDriver.findAndTap(env, args.optString("target_name", ""), args.optInt("element_id", -1).takeIf { it > 0 })
            "screen_tap_xy" -> ShizukuScreenDriver.tap(env, args.optInt("x"), args.optInt("y"))
            "screen_type" -> ShizukuScreenDriver.typeText(ctx, env, args.optString("text", ""), args.optString("target_input", "").takeIf { it.isNotBlank() }, args.optBoolean("submit", false))
            "screen_scroll" -> ShizukuScreenDriver.scroll(env, args.optString("direction", "down"), args.optString("distance", "medium"))
            "screen_key" -> ShizukuScreenDriver.pressKey(env, args.optString("key", "back"))
            else -> ShizukuShellSupport.fail(
                "Unknown shizuku_automation action '$action'. Valid: capability_matrix, preflight_check, full_health_report, " +
                    "optimize_power_lag, export_diagnostics_bundle, screen_inspect, screen_tap_text, screen_tap_xy, " +
                    "screen_type, screen_scroll, screen_key."
            )
        }
    }

    /**
     * Truthful Section 28 capability probe matrix: inspects live Shizuku connection, UID (0 vs 2000), and SDK_INT.
     */
    fun buildCapabilityMatrix(env: ShellEnv = LiveShellEnv): List<CapabilityProbe> {
        val ready = env.isReady()
        val uid = env.uid()
        val sdk = env.sdkInt()

        fun probe(id: String, cat: String, name: String, minSdk: Int = 21, needRoot: Boolean = false, okNote: String): CapabilityProbe {
            val (status, detail) = when {
                !ready -> "DISCONNECTED" to "Shizuku server is not connected."
                sdk < minSdk -> "SDK_UNSUPPORTED" to "Requires Android SDK $minSdk+ (current SDK $sdk)."
                needRoot && uid != 0 -> "ROOT_REQUIRED" to "Requires UID 0 (Root); current Shizuku server is ADB shell UID $uid."
                else -> "AVAILABLE" to okNote
            }
            return CapabilityProbe(id, cat, name, minSdk, needRoot, status, detail)
        }

        return listOf(
            probe("system_managers", "System Control", "AM / PM / WM / Display / Power Managers", 21, false, "dumpsys, service, am, pm, wm available"),
            probe("doze_standby", "System Control", "Doze / DeviceIdle / Battery Saver / Standby Buckets", 28, false, "cmd deviceidle, am standby-bucket, low_power"),
            probe("app_hibernation", "System Control", "App Hibernation Management", 31, false, "cmd app_hibernation available on SDK $sdk"),
            probe("app_intelligence", "App Intelligence", "Manifest, Signatures, Benchmarks, Crashes & ANRs", 21, false, "PackageManager + dumpsys + am start -W + logcat crash"),
            probe("permission_appops", "Permissions & Privacy", "Permission Audit, Risk Scoring & AppOps Control", 26, false, "pm grant/revoke + cmd appops + ACCESS_RESTRICTED_SETTINGS"),
            probe("hardware_battery", "Hardware & Power", "CPU/RAM/Thermal/Battery Charging & Drain Attribution", 21, false, "BatteryManager + thermalservice + batterystats + dumpsys"),
            probe("storage_network", "Storage & Network", "Large/Duplicate Files, SHA-256, Sockets & NetPolicy", 21, false, "find/sha256sum/ss/ip/cmd netpolicy"),
            probe("logs_boot_security", "Diagnostics & Security", "Logcat Clustering, Boot/SELinux & Posture Audit", 21, false, "logcat -d + getenforce + verifiedboot props"),
            probe("display_media_bt", "UI, Media & Peripherals", "WM Config, Notifications, Bluetooth, Audio & Camera State", 21, false, "wm/dumpsys notification/bluetooth_manager/audio/camera"),
            probe("ui_fallback_driver", "UI Automation Fallback", "UIAutomator XML Hierarchy, Input Injection & Screencap", 21, false, "uiautomator dump + input tap/swipe/keyevent + screencap"),
            probe("kernel_root_nodes", "Root-Only Nodes", "Direct /data/data Private Sandboxes & /system RW Mount", 21, true, "Direct UID 0 filesystem & kernel access")
        )
    }

    fun capabilityMatrixJson(env: ShellEnv = LiveShellEnv): JSONObject {
        val list = buildCapabilityMatrix(env)
        val arr = JSONArray()
        for (c in list) {
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("category", c.category)
                    .put("name", c.name)
                    .put("min_sdk", c.minSdk)
                    .put("requires_root", c.requiresRoot)
                    .put("status", c.status)
                    .put("detail", c.detail)
            )
        }
        val avail = list.count { it.status == "AVAILABLE" }
        val rootBlocked = list.count { it.status == "ROOT_REQUIRED" }
        return JSONObject()
            .put("success", env.isReady())
            .put("connected", env.isReady())
            .put("uid", env.uid())
            .put("sdk_int", env.sdkInt())
            .put("available_count", avail)
            .put("root_required_count", rootBlocked)
            .put("total_count", list.size)
            .put("capabilities", arr)
            .put(
                "message",
                if (env.isReady()) "UID ${env.uid()}, SDK ${env.sdkInt()}: $avail/${list.size} domains available ($rootBlocked root-only)."
                else "Shizuku is disconnected (0/${list.size} shell domains active)."
            )
    }

    fun preflightCheck(feature: String, requiresRoot: Boolean, minSdk: Int, env: ShellEnv = LiveShellEnv): JSONObject {
        if (!env.isReady()) return ShizukuShellSupport.disconnected(feature)
        val sdk = env.sdkInt()
        if (sdk < minSdk) return ShizukuShellSupport.sdkUnsupported(feature, minSdk, sdk)
        val uid = env.uid()
        if (requiresRoot && uid != 0) return ShizukuShellSupport.rootRequired(feature, uid)
        return ShizukuShellSupport.ok("Pre-flight passed for '$feature' (UID=$uid, SDK=$sdk).")
            .put("uid", uid)
            .put("sdk_int", sdk)
    }

    private fun fullHealthReport(ctx: Context, env: ShellEnv): JSONObject {
        val batt = ShizukuHardwarePowerEngine.batteryAndChargingAnalysis(ctx, env)
        val warnings = ArrayList<String>()
        val tempC = batt.optDouble("temperature_c", Double.NaN)
        if (!tempC.isNaN() && tempC >= 43.0) warnings.add("High battery temperature (${tempC}°C): thermal throttling risk.")
        if (!env.isReady()) {
            return ShizukuShellSupport.ok("Partial health check (Shizuku disconnected; showing local battery telemetry only).")
                .put("battery", batt)
                .put("anomalies", JSONArray(warnings))
        }
        val shellSnap = guardedExec(
            env,
            "head -n 6 /proc/meminfo; cat /proc/loadavg; df -h /data /sdcard 2>/dev/null; logcat -d -b crash -t 25 | grep -c 'FATAL EXCEPTION' 2>/dev/null",
            "Cross-System Health & Anomaly Probe"
        )
        val out = shellSnap.optString("output")
        val memAvailKb = Regex("""MemAvailable:\s*(\d+)\s*kB""").find(out)?.groupValues?.getOrNull(1)?.toLongOrNull()
        val memTotalKb = Regex("""MemTotal:\s*(\d+)\s*kB""").find(out)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (memAvailKb != null && memTotalKb != null && memTotalKb > 0 && (memAvailKb * 100 / memTotalKb) < 12) {
            warnings.add("Severe RAM pressure: <12% MemAvailable (${memAvailKb / 1024} MB free).")
        }
        val crashCount = out.lines().lastOrNull()?.trim()?.toIntOrNull() ?: 0
        if (crashCount > 0) warnings.add("$crashCount fatal app crash(es) detected in recent crash buffer.")

        return ShizukuShellSupport.ok(
            if (warnings.isEmpty()) "System health nominal (no critical anomalies detected)."
            else "System health scan flagged ${warnings.size} warning(s)."
        )
            .put("uid", env.uid())
            .put("sdk_int", env.sdkInt())
            .put("battery", batt)
            .put("shell_probe", out)
            .put("anomalies", JSONArray(warnings))
    }

    private fun optimizePowerAndLag(confirmed: Boolean, env: ShellEnv): JSONObject {
        val cmd = "pm trim-caches 500M && dumpsys gfxinfo --reset >/dev/null 2>&1 || true"
        return guardedExec(
            env,
            cmd,
            "Safe Cache Trim & Graphics Jank Reset",
            mutating = true,
            confirmed = confirmed,
            timeoutMs = 20_000L
        )
    }

    private fun exportDiagnosticsBundle(ctx: Context, env: ShellEnv): JSONObject {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val jsonReport = JSONObject()
            .put("generated_at", ts)
            .put("package", ctx.packageName)
            .put("sdk_int", env.sdkInt())
            .put("capability_matrix", capabilityMatrixJson(env))
            .put("health_report", fullHealthReport(ctx, env))

        val outDir = File(ctx.filesDir, "diagnostics").apply { mkdirs() }
        val jsonFile = File(outDir, "arkitak_diag_$ts.json")
        val mdFile = File(outDir, "arkitak_diag_$ts.md")
        jsonFile.writeText(jsonReport.toString(2))
        val matrix = buildCapabilityMatrix(env)
        val md = buildString {
            append("# ARKITAK Shizuku Diagnostics Bundle ($ts)\n")
            append("- Shizuku Connected: ${env.isReady()} (UID=${env.uid()}, SDK=${env.sdkInt()})\n\n")
            append("## Capability Matrix\n")
            for (c in matrix) {
                append("- **${c.name}** [${c.category}]: `${c.status}` — ${c.detail}\n")
            }
        }
        mdFile.writeText(md)
        return ShizukuShellSupport.ok("Exported diagnostics bundle (JSON + Markdown).")
            .put("json_path", jsonFile.absolutePath)
            .put("markdown_path", mdFile.absolutePath)
            .put("bundle", jsonReport)
    }
}
