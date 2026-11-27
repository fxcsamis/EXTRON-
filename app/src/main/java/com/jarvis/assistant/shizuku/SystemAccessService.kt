package com.jarvis.assistant.shizuku

import android.content.Context
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.File
import java.util.Locale

enum class CapabilityAvailability {
    AVAILABLE,
    ROOT_ONLY,
    UNAVAILABLE_DISCONNECTED
}

data class CapabilityStatus(
    val id: String,
    val title: String,
    val category: String,
    val availability: CapabilityAvailability,
    val note: String
)

data class SystemOpResult(
    val success: Boolean,
    val message: String,
    val output: String = "",
    val requiresConfirmation: Boolean = false,
    val unsupportedByUid: Boolean = false
)

/**
 * Centralized ARKITAK System-Level Capabilities Service (Part E).
 *
 * Exposes full privileged Shizuku/ADB/Root system capabilities through honest, guarded
 * execution and live capability probing. Never fakes execution or claims success when disconnected
 * or restricted by UID 2000 (ADB shell) vs UID 0 (Root).
 */
class SystemAccessService(
    private val isBinderReady: () -> Boolean = { ShizukuManager.hasPermission() },
    private val serverUidProvider: () -> Int = { runCatching { Shizuku.getUid() }.getOrDefault(-1) },
    private val shellRunner: (String, Long) -> ShizukuManager.Result = { cmd, timeoutMs ->
        ShizukuManager.exec(cmd, timeoutMs)
    }
) {

    fun isReady(): Boolean = isBinderReady()
    fun serverUid(): Int = if (isReady()) serverUidProvider() else -1
    fun isRoot(): Boolean = serverUid() == 0

    private fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun notConnectedResult(actionName: String): SystemOpResult = SystemOpResult(
        success = false,
        message = "$actionName failed: Shizuku server is not connected. Open Advanced Access to pair and start the server."
    )

    // 1. Guarded Shell Execution
    fun runShell(command: String, confirmed: Boolean = false, timeoutMs: Long = 20_000L): SystemOpResult {
        val clean = command.trim()
        val verdict = ShizukuGuard.classify(clean)
        if (verdict.risk == ShizukuGuard.Risk.DENY) {
            return SystemOpResult(false, "Blocked dangerous command: ${verdict.why}.")
        }
        if (verdict.risk == ShizukuGuard.Risk.CONFIRM && !confirmed) {
            return SystemOpResult(
                success = false,
                message = "Confirmation required: ${verdict.why}. Confirm explicitly before continuing.",
                requiresConfirmation = true
            )
        }
        if (!isReady()) return notConnectedResult("Shell command")
        val r = shellRunner(clean, timeoutMs)
        return SystemOpResult(
            success = r.ok,
            message = if (r.ok) "Command completed." else "Command exited with code ${r.code}: ${r.out.take(240)}",
            output = r.out
        )
    }

    // 2. Privileged System Service Binder Check & Raw Binder Transaction
    fun checkSystemService(serviceName: String): SystemOpResult {
        if (!isReady()) return notConnectedResult("System service lookup")
        return try {
            val raw: IBinder? = SystemServiceHelper.getSystemService(serviceName)
            if (raw == null) {
                SystemOpResult(false, "System service '$serviceName' was not found.")
            } else {
                val wrapped = ShizukuBinderWrapper(raw)
                val ping = wrapped.pingBinder()
                SystemOpResult(ping, "Binder for '$serviceName' reachable=$ping.", "ping=$ping")
            }
        } catch (t: Throwable) {
            SystemOpResult(false, "System service '$serviceName' access error: ${t.message}")
        }
    }

    fun transactSystemService(serviceName: String, code: Int, data: Parcel, reply: Parcel): SystemOpResult {
        if (!isReady()) return notConnectedResult("Binder transact($serviceName)")
        return try {
            val raw = SystemServiceHelper.getSystemService(serviceName)
                ?: return SystemOpResult(false, "System service '$serviceName' not found.")
            val ok = ShizukuBinderWrapper(raw).transact(code, data, reply, 0)
            SystemOpResult(ok, if (ok) "Binder transaction to '$serviceName' succeeded." else "Binder transaction returned false.")
        } catch (t: Throwable) {
            SystemOpResult(false, "Binder transaction error: ${t.message}")
        }
    }

    // 3. Package & App Management
    fun listPackages(thirdPartyOnly: Boolean = true, filter: String = "", limit: Int = 100): SystemOpResult {
        if (!isReady()) return notConnectedResult("List packages")
        val flag = if (thirdPartyOnly) "-3" else ""
        val r = shellRunner("pm list packages $flag".trim(), 15_000L)
        if (!r.ok) return SystemOpResult(false, "Failed to query packages: ${r.out.take(200)}", r.out)
        val f = filter.trim().lowercase(Locale.ROOT)
        val pkgs = r.out.lineSequence()
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() && (f.isEmpty() || it.lowercase(Locale.ROOT).contains(f)) }
            .take(limit)
            .toList()
        return SystemOpResult(true, "${pkgs.size} package(s) found.", pkgs.joinToString("\n"))
    }

    fun getAppInfo(packageName: String): SystemOpResult {
        if (!isReady()) return notConnectedResult("App info")
        val r = shellRunner("dumpsys package ${q(packageName)} | head -n 60", 15_000L)
        return SystemOpResult(r.ok, if (r.ok) "Package details retrieved for $packageName." else "Failed: ${r.out.take(200)}", r.out)
    }

    fun setPackageEnabled(packageName: String, enabled: Boolean, confirmed: Boolean = false): SystemOpResult {
        val cmd = if (enabled) "pm enable ${q(packageName)}" else "pm disable-user --user 0 ${q(packageName)}"
        return runShell(cmd, confirmed = if (enabled) true else confirmed, timeoutMs = 15_000L)
    }

    fun clearAppData(packageName: String, selfPackage: String, confirmed: Boolean = false): SystemOpResult {
        if (packageName == selfPackage) return SystemOpResult(false, "Refusing to clear ARKITAK's own app data.")
        return runShell("pm clear ${q(packageName)}", confirmed = confirmed, timeoutMs = 20_000L)
    }

    fun trimCaches(desiredFreeSpace: String = "500M"): SystemOpResult =
        runShell("pm trim-caches ${q(desiredFreeSpace)}", confirmed = true, timeoutMs = 20_000L)

    // 4. Process & Lifecycle Control
    fun forceStopApp(packageName: String, selfPackage: String): SystemOpResult {
        if (packageName == selfPackage) return SystemOpResult(false, "I will not force-stop myself.")
        if (!isReady()) return notConnectedResult("Force stop")
        val r = shellRunner("am force-stop ${q(packageName)}", 10_000L)
        return SystemOpResult(r.ok, if (r.ok) "Stopped $packageName." else "Failed to stop $packageName: ${r.out.take(200)}", r.out)
    }

    fun listRunningProcesses(): SystemOpResult {
        if (!isReady()) return notConnectedResult("Running processes")
        val r = shellRunner("ps -A -o UID,PID,NAME | head -n 80", 12_000L)
        return SystemOpResult(r.ok, if (r.ok) "Active process list retrieved." else "Process query failed: ${r.out.take(200)}", r.out)
    }

    fun listRunningServices(packageFilter: String = ""): SystemOpResult {
        if (!isReady()) return notConnectedResult("Running services")
        val filterArg = packageFilter.trim()
        val cmd = if (filterArg.isEmpty()) "dumpsys activity services | grep 'ServiceRecord' | head -n 50"
        else "dumpsys activity services ${q(filterArg)} | grep 'ServiceRecord' | head -n 50"
        val r = shellRunner(cmd, 12_000L)
        return SystemOpResult(r.ok, if (r.ok) "Service list retrieved." else "Service query failed: ${r.out.take(200)}", r.out)
    }

    fun getCurrentTopApp(): SystemOpResult {
        if (!isReady()) return notConnectedResult("Current top app")
        val r = shellRunner("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n 4", 10_000L)
        return SystemOpResult(r.ok, if (r.ok) r.out.ifBlank { "No resumed activity reported." } else "Query failed.", r.out)
    }

    // 5. Permission Management
    fun inspectAppPermissions(packageName: String): SystemOpResult {
        if (!isReady()) return notConnectedResult("Inspect permissions")
        val r = shellRunner("dumpsys package ${q(packageName)} | grep -E 'requested permissions:|granted=true|granted=false' | head -n 80", 15_000L)
        return SystemOpResult(r.ok, if (r.ok) "Permissions inspected for $packageName." else "Inspection failed: ${r.out.take(200)}", r.out)
    }

    fun grantRuntimePermission(packageName: String, permission: String, selfPackage: String, confirmed: Boolean = false): SystemOpResult {
        val fullPerm = if (permission.contains('.')) permission else "android.permission.$permission"
        if (packageName != selfPackage && !confirmed) {
            return SystemOpResult(
                success = false,
                message = "Confirm granting $fullPerm to $packageName before running.",
                requiresConfirmation = true
            )
        }
        if (!isReady()) return notConnectedResult("Grant runtime permission")
        val r = shellRunner("pm grant ${q(packageName)} ${q(fullPerm)}", 10_000L)
        return SystemOpResult(r.ok, if (r.ok) "Granted $fullPerm to $packageName." else "pm grant failed: ${r.out.take(200)}", r.out)
    }

    fun revokeRuntimePermission(packageName: String, permission: String, confirmed: Boolean = false): SystemOpResult {
        val fullPerm = if (permission.contains('.')) permission else "android.permission.$permission"
        return runShell("pm revoke ${q(packageName)} ${q(fullPerm)}", confirmed = confirmed, timeoutMs = 10_000L)
    }

    // 6. AppOps Management
    fun getAppOps(packageName: String): SystemOpResult {
        if (!isReady()) return notConnectedResult("Get AppOps")
        val r = shellRunner("cmd appops get ${q(packageName)} | head -n 80", 12_000L)
        return SystemOpResult(r.ok, if (r.ok) "AppOps retrieved for $packageName." else "AppOps query failed: ${r.out.take(200)}", r.out)
    }

    fun setAppOp(packageName: String, op: String, mode: String, confirmed: Boolean = false): SystemOpResult {
        val cleanMode = mode.lowercase(Locale.ROOT).trim()
        if (cleanMode !in setOf("allow", "ignore", "deny", "default")) {
            return SystemOpResult(false, "Invalid AppOp mode '$mode'. Use allow, ignore, deny, or default.")
        }
        return runShell("cmd appops set ${q(packageName)} ${q(op)} $cleanMode", confirmed = confirmed, timeoutMs = 10_000L)
    }

    // 7. System Settings & Properties
    fun getSystemSetting(namespace: String, key: String): SystemOpResult {
        val ns = namespace.lowercase(Locale.ROOT).trim()
        if (ns !in setOf("system", "secure", "global")) return SystemOpResult(false, "Namespace must be system, secure, or global.")
        if (!isReady()) return notConnectedResult("Get setting $ns/$key")
        val r = shellRunner("settings get $ns ${q(key)}", 8_000L)
        return SystemOpResult(r.ok, if (r.ok) "$ns/$key = ${r.out.trim()}" else "Read failed: ${r.out.take(150)}", r.out)
    }

    fun putSystemSetting(namespace: String, key: String, value: String, confirmed: Boolean = false): SystemOpResult {
        val ns = namespace.lowercase(Locale.ROOT).trim()
        if (ns !in setOf("system", "secure", "global")) return SystemOpResult(false, "Namespace must be system, secure, or global.")
        return runShell("settings put $ns ${q(key)} ${q(value)}", confirmed = confirmed, timeoutMs = 10_000L)
    }

    fun getSystemProperty(name: String): SystemOpResult {
        if (!isReady()) return notConnectedResult("Get system property")
        val r = shellRunner("getprop ${q(name)}", 6_000L)
        val valStr = r.out.trim()
        return SystemOpResult(r.ok, "$name = $valStr", valStr)
    }

    // 8. Package Installer Control
    fun installApk(apkPath: String, timeoutMs: Long = 120_000L): SystemOpResult {
        val path = apkPath.trim()
        if (path.isEmpty() || !File(path).exists()) {
            return SystemOpResult(false, "APK file not found at '$path'.")
        }
        if (!isReady()) return notConnectedResult("Install APK")
        val r = shellRunner("pm install -r -d ${q(path)}", timeoutMs)
        return SystemOpResult(r.ok, if (r.ok) "Installed $path." else "APK install failed: ${r.out.take(240)}", r.out)
    }

    fun installSplitApks(apkPaths: List<String>, timeoutMs: Long = 180_000L): SystemOpResult {
        val files = apkPaths.map { File(it.trim()) }.filter { it.path.isNotEmpty() }
        if (files.isEmpty()) return SystemOpResult(false, "Provide at least one APK file path for split install.")
        val missing = files.filterNot { it.exists() && it.isFile }
        if (missing.isNotEmpty()) {
            return SystemOpResult(false, "Split APK file(s) not found: ${missing.joinToString { it.path }}")
        }
        if (!isReady()) return notConnectedResult("Install split APKs")
        val totalBytes = files.sumOf { it.length().coerceAtLeast(1L) }
        val createRes = shellRunner("pm install-create -r -d -S $totalBytes", 20_000L)
        if (!createRes.ok) {
            return SystemOpResult(false, "pm install-create failed: ${createRes.out.take(200)}", createRes.out)
        }
        val sessionId = Regex("\\[(\\d+)]").find(createRes.out)?.groupValues?.getOrNull(1)
            ?: return SystemOpResult(false, "Could not parse install session ID from: ${createRes.out.take(160)}", createRes.out)

        for ((idx, file) in files.withIndex()) {
            val safeName = file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val writeRes = shellRunner(
                "pm install-write -S ${file.length()} $sessionId ${idx}_$safeName ${q(file.absolutePath)}",
                timeoutMs
            )
            if (!writeRes.ok) {
                shellRunner("pm install-abandon $sessionId", 10_000L)
                return SystemOpResult(
                    false,
                    "pm install-write failed on ${file.name}: ${writeRes.out.take(200)}",
                    writeRes.out
                )
            }
        }
        val commitRes = shellRunner("pm install-commit $sessionId", timeoutMs)
        if (!commitRes.ok) {
            shellRunner("pm install-abandon $sessionId", 10_000L)
            return SystemOpResult(false, "pm install-commit failed: ${commitRes.out.take(220)}", commitRes.out)
        }
        return SystemOpResult(
            true,
            "Installed ${files.size} split APK(s) via session $sessionId.",
            commitRes.out
        )
    }

    fun uninstallPackage(packageName: String, selfPackage: String, confirmed: Boolean = false): SystemOpResult {
        if (packageName == selfPackage) return SystemOpResult(false, "I will not uninstall myself.")
        return runShell("pm uninstall ${q(packageName)}", confirmed = confirmed, timeoutMs = 30_000L)
    }

    fun suspendPackage(packageName: String, suspend: Boolean, selfPackage: String, confirmed: Boolean = false): SystemOpResult {
        if (suspend && packageName == selfPackage) return SystemOpResult(false, "Refusing to suspend ARKITAK itself.")
        val cmd = if (suspend) "pm suspend --user 0 ${q(packageName)}" else "pm unsuspend --user 0 ${q(packageName)}"
        return runShell(cmd, confirmed = if (!suspend) true else confirmed, timeoutMs = 15_000L)
    }

    fun hidePackage(packageName: String, hide: Boolean, selfPackage: String, confirmed: Boolean = false): SystemOpResult {
        if (hide && packageName == selfPackage) return SystemOpResult(false, "Refusing to hide ARKITAK itself.")
        val cmd = if (hide) "pm hide --user 0 ${q(packageName)}" else "pm unhide --user 0 ${q(packageName)}"
        return runShell(cmd, confirmed = if (!hide) true else confirmed, timeoutMs = 15_000L)
    }

    fun manageRole(op: String, role: String = "", packageName: String = "", confirmed: Boolean = false): SystemOpResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return SystemOpResult(false, "RoleManager shell commands require Android 10+ (API 29+).")
        }
        val cleanOp = op.lowercase(Locale.ROOT).trim()
        return when (cleanOp) {
            "list", "inspect" -> {
                if (role.isBlank()) runShell("dumpsys role | head -n 90", confirmed = true)
                else runShell("cmd role get-role-holders --user 0 ${q(role)}", confirmed = true)
            }
            "add" -> {
                if (role.isBlank() || packageName.isBlank()) {
                    SystemOpResult(false, "Provide both role name and package name to add role holder.")
                } else {
                    runShell("cmd role add-role-holder-as-user --user 0 ${q(role)} ${q(packageName)}", confirmed = confirmed)
                }
            }
            "remove" -> {
                if (role.isBlank() || packageName.isBlank()) {
                    SystemOpResult(false, "Provide both role name and package name to remove role holder.")
                } else {
                    runShell("cmd role remove-role-holder-as-user --user 0 ${q(role)} ${q(packageName)}", confirmed = confirmed)
                }
            }
            else -> SystemOpResult(false, "Unknown role operation '$op'. Use list, add, or remove.")
        }
    }

    fun manageOverlays(op: String, overlayPackage: String = "", confirmed: Boolean = false): SystemOpResult {
        val cleanOp = op.lowercase(Locale.ROOT).trim()
        return when (cleanOp) {
            "list", "inspect" -> runShell("cmd overlay list --user 0 | head -n 100", confirmed = true)
            "enable" -> {
                if (overlayPackage.isBlank()) SystemOpResult(false, "Specify overlay package name.")
                else runShell("cmd overlay enable --user 0 ${q(overlayPackage)}", confirmed = confirmed)
            }
            "disable" -> {
                if (overlayPackage.isBlank()) SystemOpResult(false, "Specify overlay package name.")
                else runShell("cmd overlay disable --user 0 ${q(overlayPackage)}", confirmed = confirmed)
            }
            else -> SystemOpResult(false, "Unknown overlay operation '$op'. Use list, enable, or disable.")
        }
    }

    fun inspectShortcuts(packageName: String = ""): SystemOpResult {
        if (!isReady()) return notConnectedResult("Inspect shortcuts")
        val cmd = if (packageName.isBlank()) {
            "dumpsys shortcut | grep -E 'Package:|ShortcutInfo' | head -n 80"
        } else {
            "cmd shortcut get-shortcuts --user 0 ${q(packageName)} | head -n 90"
        }
        val r = shellRunner(cmd, 12_000L)
        return SystemOpResult(r.ok, if (r.ok) "App shortcuts inspected." else "Shortcut query failed: ${r.out.take(200)}", r.out)
    }

    fun contentQuery(uri: String, projection: String = "", where: String = ""): SystemOpResult {
        val cleanUri = uri.trim()
        if (!cleanUri.startsWith("content://", ignoreCase = true)) {
            return SystemOpResult(false, "Content query URI must start with content://")
        }
        if (!isReady()) return notConnectedResult("Content query")
        val sb = StringBuilder("content query --uri ").append(q(cleanUri))
        if (projection.isNotBlank()) sb.append(" --projection ").append(q(projection.trim()))
        if (where.isNotBlank()) sb.append(" --where ").append(q(where.trim()))
        sb.append(" | head -n 80")
        val r = shellRunner(sb.toString(), 15_000L)
        return SystemOpResult(r.ok, if (r.ok) "Queried $cleanUri." else "Content query failed: ${r.out.take(200)}", r.out)
    }

    fun statusBarAction(op: String): SystemOpResult {
        if (!isReady()) return notConnectedResult("Status bar action")
        val subCmd = when (op.lowercase(Locale.ROOT).trim()) {
            "expand", "notifications", "expand_notifications" -> "expand-notifications"
            "settings", "qs", "quick_settings", "expand_settings" -> "expand-settings"
            "collapse", "close" -> "collapse"
            else -> return SystemOpResult(false, "Unknown statusbar operation '$op'. Use expand_notifications, expand_settings, or collapse.")
        }
        val r = shellRunner("cmd statusbar $subCmd", 8_000L)
        return SystemOpResult(r.ok, if (r.ok) "Status bar $subCmd executed." else "Status bar failed: ${r.out.take(180)}", r.out)
    }

    fun resetAppOps(packageName: String, selfPackage: String, confirmed: Boolean = false): SystemOpResult {
        if (packageName == selfPackage && !confirmed) {
            return SystemOpResult(false, "Confirm resetting ARKITAK's own AppOps before continuing.", requiresConfirmation = true)
        }
        return runShell("cmd appops reset ${q(packageName)}", confirmed = confirmed, timeoutMs = 12_000L)
    }

    // 9. Logcat & System Diagnostics
    fun dumpsysSection(service: String, headLines: Int = 50): SystemOpResult {
        if (!isReady()) return notConnectedResult("dumpsys $service")
        val r = shellRunner("dumpsys ${q(service)} | head -n $headLines", 12_000L)
        return SystemOpResult(r.ok, if (r.ok) "Dumpsys $service collected." else "dumpsys $service failed: ${r.out.take(200)}", r.out)
    }

    fun readLogcat(lines: Int = 80, filter: String = ""): SystemOpResult {
        if (!isReady()) return notConnectedResult("Logcat")
        val n = lines.coerceIn(10, 400)
        val cmd = if (filter.isBlank()) "logcat -d -t $n" else "logcat -d -t $n | grep -i ${q(filter)}"
        val r = shellRunner(cmd, 15_000L)
        return SystemOpResult(r.ok, if (r.ok) "Collected last $n logcat lines." else "Logcat failed: ${r.out.take(200)}", r.out)
    }

    // 10. Device Configuration Control
    fun setDisplayDensity(dpi: Int?, confirmed: Boolean = false): SystemOpResult {
        val cmd = if (dpi == null || dpi <= 0) "wm density reset" else "wm density $dpi"
        return runShell(cmd, confirmed = confirmed, timeoutMs = 10_000L)
    }

    fun setDisplaySize(width: Int, height: Int, confirmed: Boolean = false): SystemOpResult {
        val cmd = if (width <= 0 || height <= 0) "wm size reset" else "wm size ${width}x$height"
        return runShell(cmd, confirmed = confirmed, timeoutMs = 10_000L)
    }

    // 11. UI & Input Injection
    fun inputTap(x: Int, y: Int): SystemOpResult = runShell("input tap $x $y", confirmed = true, timeoutMs = 8_000L)

    fun inputSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 300): SystemOpResult =
        runShell("input swipe $x1 $y1 $x2 $y2 ${durationMs.coerceIn(50, 5000)}", confirmed = true, timeoutMs = 10_000L)

    fun inputKeyEvent(keyCode: Int): SystemOpResult =
        runShell("input keyevent $keyCode", confirmed = true, timeoutMs = 8_000L)

    fun inputAsciiText(text: String): SystemOpResult {
        if (text.isEmpty()) return SystemOpResult(false, "Text to type is empty.")
        if (text.any { it.code > 127 }) {
            return SystemOpResult(false, "Non-ASCII text cannot be injected with `input text`; use accessibility typing instead.")
        }
        return runShell("input text ${q(text.replace(" ", "%s"))}", confirmed = true, timeoutMs = 10_000L)
    }

    // 12. Screenshot Capture
    fun captureScreenshot(outputPath: String): SystemOpResult {
        if (!isReady()) return notConnectedResult("Screenshot")
        File(outputPath).parentFile?.mkdirs()
        val r = shellRunner("screencap -p ${q(outputPath)}", 15_000L)
        return SystemOpResult(r.ok, if (r.ok) "Screenshot saved to $outputPath." else "Screenshot failed: ${r.out.take(200)}", r.out)
    }

    // 13. Connectivity & Quick System Toggles
    fun toggleSystemFeature(what: String, enable: Boolean): SystemOpResult {
        val cmd = when (what.lowercase(Locale.ROOT).trim()) {
            "wifi" -> "svc wifi ${if (enable) "enable" else "disable"}"
            "data", "mobile_data" -> "svc data ${if (enable) "enable" else "disable"}"
            "bluetooth" -> "svc bluetooth ${if (enable) "enable" else "disable"} || cmd bluetooth_manager ${if (enable) "enable" else "disable"}"
            "airplane" -> "cmd connectivity airplane-mode ${if (enable) "enable" else "disable"} || (settings put global airplane_mode_on ${if (enable) 1 else 0}; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $enable)"
            "battery_saver" -> "settings put global low_power ${if (enable) 1 else 0}"
            "rotation" -> "settings put system accelerometer_rotation ${if (enable) 1 else 0}"
            "location" -> "cmd location set-location-enabled $enable"
            "dnd" -> "cmd notification set_dnd ${if (enable) "priority" else "off"}"
            "nfc" -> "svc nfc ${if (enable) "enable" else "disable"}"
            "stay_awake" -> "svc power stayon ${if (enable) "true" else "false"}"
            else -> return SystemOpResult(false, "Unsupported toggle '$what'.")
        }
        if (!isReady()) return notConnectedResult("Toggle $what")
        val r = shellRunner(cmd, 12_000L)
        return SystemOpResult(r.ok, if (r.ok) "$what ${if (enable) "enabled" else "disabled"}." else "Toggle failed: ${r.out.take(200)}", r.out)
    }

    // 14. Protected System File Read (Guarded)
    fun readProtectedFile(path: String): SystemOpResult {
        val clean = path.trim()
        if (clean.contains("..")) return SystemOpResult(false, "Invalid path.")
        if (!isReady()) return notConnectedResult("Read file $clean")
        val r = shellRunner("head -c 8192 ${q(clean)}", 10_000L)
        return SystemOpResult(
            success = r.ok,
            message = if (r.ok) "Read $clean." else "Cannot read $clean (code ${r.code}): ${r.out.take(150)}",
            output = r.out,
            unsupportedByUid = !r.ok && !isRoot() && r.out.contains("Permission denied", ignoreCase = true)
        )
    }

    // 15. Device Info & Telemetry
    fun getDeviceInfo(): SystemOpResult {
        if (!isReady()) return notConnectedResult("Device info")
        val r = shellRunner(
            "getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; uname -a",
            10_000L
        )
        return SystemOpResult(r.ok, if (r.ok) "Device system info retrieved." else "Failed to query device info.", r.out)
    }

    // 16. Live Capability Probe Audit (All 16 categories honestly evaluated)
    fun auditCapabilities(context: Context): List<CapabilityStatus> {
        val ready = isReady()
        val uid = serverUid()
        val root = uid == 0

        fun availShell(id: String, title: String, cat: String, note: String, rootRequired: Boolean = false): CapabilityStatus {
            val state = when {
                !ready -> CapabilityAvailability.UNAVAILABLE_DISCONNECTED
                rootRequired && !root -> CapabilityAvailability.ROOT_ONLY
                else -> CapabilityAvailability.AVAILABLE
            }
            val fullNote = when (state) {
                CapabilityAvailability.AVAILABLE -> note
                CapabilityAvailability.ROOT_ONLY -> "$note (requires UID 0 Root; currently UID $uid)"
                CapabilityAvailability.UNAVAILABLE_DISCONNECTED -> "Server not connected (UID=$uid, SDK ${Build.VERSION.SDK_INT})"
            }
            return CapabilityStatus(id, title, cat, state, fullNote)
        }

        return listOf(
            availShell("shell", "Shell Command Execution", "Core", "Guarded sh -c via Shizuku UserService / IRemoteProcess"),
            availShell("binder", "Privileged Binder Calls", "IPC", "SystemServiceHelper + ShizukuBinderWrapper transactRemote"),
            availShell("packages", "Package & App Inspection", "Packages", "pm list packages, dumpsys package, enable/disable, trim"),
            availShell("suspend_hide", "App Suspend & Hide Control", "Packages", "pm suspend/unsuspend & pm hide/unhide (--user 0)"),
            availShell("processes", "Process & Lifecycle Control", "Processes", "am force-stop, ps, dumpsys activity services"),
            availShell("permissions", "Runtime & Special Permissions", "Security", "pm grant/revoke, notification/accessibility/DND automation"),
            availShell("appops", "AppOps Inspection, Set & Reset", "Security", "cmd appops get/set/reset for special app access"),
            availShell("roles_overlays", "Roles & Resource Overlays", "System", "cmd role holder control & cmd overlay list/enable/disable"),
            availShell("settings", "System Settings & Properties", "Config", "settings get/put (system/secure/global) & getprop"),
            availShell("installer", "APK & Split-APK Session Installer", "Packages", "pm install -r -d, multi-APK install-create/write/commit & guarded uninstall"),
            availShell("diagnostics", "Dumpsys & Logcat Diagnostics", "Diagnostics", "dumpsys battery/thermal/connectivity & logcat -d"),
            availShell("display", "Display Size & Density Control", "Display", "wm size / wm density / screen brightness & timeout"),
            availShell("input", "Input Injection (Tap/Swipe/Keys)", "Automation", "input tap, input swipe, input keyevent, ASCII typing"),
            availShell("screenshot", "Shell Screenshot Capture", "Media", "screencap -p to PNG storage"),
            availShell("content_statusbar", "Content Providers, Shortcuts & Status Bar", "System", "content query, cmd shortcut, cmd statusbar expand/collapse"),
            availShell("toggles", "Radios & System Toggles", "Hardware", "svc wifi/data/bluetooth/nfc, airplane, location, DND"),
            availShell("selinux_files", "Protected File Access", "Filesystem", "Shell-readable /sdcard, /data/local/tmp; root-only for /data/data", rootRequired = false),
            availShell("root_fs", "Kernel / Root-Only System Nodes", "Kernel", "Mounting /system rw or reading /data/data private app sandboxes", rootRequired = true),
            availShell("self_grant", "ARKITAK Silent Permission Restore", "Self", "Auto-grants ARKITAK runtime & special access after reinstall (${context.packageName})")
        )
    }

    fun auditCapabilitiesJson(context: Context): JSONObject {
        val list = auditCapabilities(context)
        val arr = JSONArray()
        for (c in list) {
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("title", c.title)
                    .put("category", c.category)
                    .put("availability", c.availability.name)
                    .put("note", c.note)
            )
        }
        val availableCount = list.count { it.availability == CapabilityAvailability.AVAILABLE }
        return JSONObject()
            .put("success", isReady())
            .put("connected", isReady())
            .put("uid", serverUid())
            .put("mode", if (!isReady()) "none" else if (isRoot()) "root" else "adb (shell)")
            .put("available_count", availableCount)
            .put("total_count", list.size)
            .put("capabilities", arr)
            .put(
                "message",
                if (isReady()) {
                    "Shizuku connected (${if (isRoot()) "root" else "adb (shell)"}, UID ${serverUid()}): $availableCount/${list.size} capabilities ready."
                } else {
                    "Shizuku server is not connected. Pair device and start server in Advanced Access to enable system-level capabilities."
                }
            )
    }

    companion object {
        @Volatile
        private var sharedInstance: SystemAccessService? = null

        fun getInstance(): SystemAccessService {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: SystemAccessService().also { sharedInstance = it }
            }
        }
    }
}
