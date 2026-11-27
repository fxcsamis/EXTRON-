package com.jarvis.assistant.gaming.privilege

import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver
import com.jarvis.assistant.admin.DeviceOwnerManager
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.shizuku.ShizukuManager
import com.jarvis.assistant.util.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Unifies ARKITAK's existing ShizukuManager, RootShell, DeviceOwnerManager, and Standard Non-Root
 * execution backends behind a single clean interface for Gaming Mode, Monitoring, Freeze Manager,
 * Thermal Diagnostics, and Command Execution Center.
 */
class PrivilegeBridge(private val context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _currentMode = MutableStateFlow(resolveInitialMode())
    val currentMode: StateFlow<PrivilegeMode> = _currentMode.asStateFlow()

    private val _isReady = MutableStateFlow(computeReady(_currentMode.value))
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _capabilities = MutableStateFlow(probeSync())
    val capabilities: StateFlow<PrivilegeCapabilities> = _capabilities.asStateFlow()

    private fun resolveInitialMode(): PrivilegeMode {
        val saved = prefs.getString(KEY_MODE, null)
        val parsed = PrivilegeMode.entries.firstOrNull { it.key == saved }
        if (parsed != null) return parsed
        return when {
            RootShell.hasRootAccess() -> PrivilegeMode.ROOT
            ShizukuManager.hasPermission() -> PrivilegeMode.SHIZUKU
            else -> PrivilegeMode.NON_ROOT
        }
    }

    fun refreshState(): PrivilegeCapabilities {
        val selected = _currentMode.value
        val activeMode = when {
            selected == PrivilegeMode.ROOT && RootShell.hasRootAccess() -> PrivilegeMode.ROOT
            selected == PrivilegeMode.SHIZUKU && ShizukuManager.hasPermission() -> PrivilegeMode.SHIZUKU
            selected == PrivilegeMode.NON_ROOT -> {
                if (ShizukuManager.hasPermission() && !prefs.contains(KEY_MODE)) PrivilegeMode.SHIZUKU
                else if (RootShell.hasRootAccess() && !prefs.contains(KEY_MODE)) PrivilegeMode.ROOT
                else PrivilegeMode.NON_ROOT
            }
            else -> selected
        }
        if (activeMode != _currentMode.value) _currentMode.value = activeMode
        _isReady.value = computeReady(activeMode)
        val caps = probeSync()
        _capabilities.value = caps
        return caps
    }

    fun setPreferredMode(mode: PrivilegeMode) {
        prefs.edit().putString(KEY_MODE, mode.key).apply()
        _currentMode.value = mode
        _isReady.value = computeReady(mode)
        _capabilities.value = probeSync()
    }

    fun autoSelectBestMode(): PrivilegeMode {
        val best = when {
            RootShell.hasRootAccess() -> PrivilegeMode.ROOT
            ShizukuManager.hasPermission() -> PrivilegeMode.SHIZUKU
            else -> PrivilegeMode.NON_ROOT
        }
        setPreferredMode(best)
        return best
    }

    private fun computeReady(mode: PrivilegeMode): Boolean = when (mode) {
        PrivilegeMode.ROOT -> RootShell.hasRootAccess()
        PrivilegeMode.SHIZUKU -> ShizukuManager.hasPermission()
        PrivilegeMode.NON_ROOT -> true
    }

    fun hasPrivilegedShell(): Boolean = when (_currentMode.value) {
        PrivilegeMode.ROOT -> RootShell.hasRootAccess()
        PrivilegeMode.SHIZUKU -> ShizukuManager.hasPermission()
        PrivilegeMode.NON_ROOT -> ShizukuManager.hasPermission() || RootShell.hasRootAccess()
    }

    suspend fun exec(command: String, timeoutMs: Long = 5_000L): PrivilegedExecResult =
        withContext(Dispatchers.IO) {
            val mode = _currentMode.value
            when (mode) {
                PrivilegeMode.ROOT -> execRoot(command, timeoutMs)
                PrivilegeMode.SHIZUKU -> execShizukuOrFallback(command, timeoutMs)
                PrivilegeMode.NON_ROOT -> {
                    when {
                        ShizukuManager.hasPermission() -> execShizuku(command, timeoutMs)
                        RootShell.hasRootAccess() -> execRoot(command, timeoutMs)
                        else -> PrivilegedExecResult(
                            exitCode = -1,
                            output = "Shizuku or Root access required for privileged command",
                            backendUsed = PrivilegeMode.NON_ROOT
                        )
                    }
                }
            }
        }

    suspend fun execText(command: String, timeoutMs: Long = 5_000L): String =
        exec(command, timeoutMs).output

    suspend fun execExit(command: String, timeoutMs: Long = 5_000L): Int =
        exec(command, timeoutMs).exitCode

    suspend fun execOnBackend(
        backend: PrivilegeMode,
        command: String,
        timeoutMs: Long = 6_000L
    ): PrivilegedExecResult = withContext(Dispatchers.IO) {
        when (backend) {
            PrivilegeMode.ROOT -> execRoot(command, timeoutMs)
            PrivilegeMode.SHIZUKU -> execShizuku(command, timeoutMs)
            PrivilegeMode.NON_ROOT -> execLocalReadOnly(command, timeoutMs)
        }
    }

    suspend fun readSystemFile(path: String): String = withContext(Dispatchers.IO) {
        val local = try {
            val f = File(path)
            if (f.exists() && f.canRead()) f.readText().trim() else ""
        } catch (_: Exception) {
            ""
        }
        if (local.isNotEmpty()) return@withContext local
        if (!hasPrivilegedShell()) return@withContext ""
        val sanitized = path.replace("'", "")
        val res = exec("cat '$sanitized' 2>/dev/null", 2500L)
        if (res.isSuccess) res.output.trim() else ""
    }

    /**
     * Suspends or unsuspends packages cleanly.
     * - Self-protection: NEVER touches ARKITAK's own package (`appContext.packageName`).
     * - Prefers DeviceOwner `setPackagesSuspended` when ARKITAK is Device Owner.
     * - Otherwise executes FrameX's per-package script via Shizuku or Root.
     */
    suspend fun suspendPackages(
        packages: List<String>,
        suspended: Boolean
    ): SuspendOutcome = withContext(Dispatchers.IO) {
        val valid = PackageCommands.validPackages(packages, selfPackage = appContext.packageName)
        if (valid.isEmpty()) return@withContext SuspendOutcome(emptyList(), 0, emptyList())

        if (DeviceOwnerManager.isDeviceOwnerApp(appContext) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                if (dpm != null) {
                    val failed = dpm.setPackagesSuspended(
                        ArkitakDeviceAdminReceiver.componentName(appContext),
                        valid.toTypedArray(),
                        suspended
                    )?.toList().orEmpty()
                    val okCount = (valid.size - failed.size).coerceAtLeast(0)
                    return@withContext SuspendOutcome(
                        failedPackages = failed,
                        succeededCount = okCount,
                        unsupportedPackages = emptyList()
                    )
                }
            } catch (_: Throwable) {
                // Fall back to Shizuku/Root shell
            }
        }

        if (!hasPrivilegedShell()) {
            return@withContext SuspendOutcome(
                failedPackages = valid,
                succeededCount = 0,
                unsupportedPackages = emptyList()
            )
        }

        PackageCommands.applySuspend(valid, suspended, selfPackage = appContext.packageName) { script ->
            val res = when {
                _currentMode.value == PrivilegeMode.ROOT && RootShell.hasRootAccess() -> execRoot(script, 25_000L)
                ShizukuManager.hasPermission() -> execShizuku(script, 25_000L)
                RootShell.hasRootAccess() -> execRoot(script, 25_000L)
                else -> PrivilegedExecResult(-1, "", PrivilegeMode.NON_ROOT)
            }
            res.exitCode to res.output
        }
    }

    suspend fun forceStopPackages(packages: List<String>): Int = withContext(Dispatchers.IO) {
        val valid = PackageCommands.validPackages(packages, selfPackage = appContext.packageName)
        if (valid.isEmpty() || !hasPrivilegedShell()) return@withContext 0
        var count = 0
        for (chunk in valid.chunked(20)) {
            val cmd = chunk.joinToString("; ") { "am force-stop $it" }
            val r = exec(cmd, 15_000L)
            if (r.isSuccess) count += chunk.size
        }
        count
    }

    suspend fun probeDeepCapabilities(): PrivilegeCapabilities = withContext(Dispatchers.IO) {
        val base = probeSync()
        if (!hasPrivilegedShell()) {
            _capabilities.value = base
            return@withContext base
        }
        val probeScript = buildString {
            append("echo SF:\$(dumpsys SurfaceFlinger --timestats -dump 2>&1 | head -c 120); ")
            append("echo TH:\$(dumpsys thermalservice 2>&1 | grep -cE 'Temperature|HAL'); ")
            append("echo DC:\$(device_config get activity_manager max_phantom_processes 2>&1 | head -c 40); ")
            append("echo ST:\$(settings get system peak_refresh_rate 2>&1 | head -c 40)")
        }
        val out = exec(probeScript, 4_000L).output
        val sfOk = out.contains("SF:") && !out.contains("Permission Denial", ignoreCase = true)
        val thOk = out.contains("TH:") && !out.contains("TH:0")
        val dcOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !out.contains("Permission Denial", ignoreCase = true) &&
            !out.contains("not found", ignoreCase = true)
        val stOk = !out.contains("Permission Denial", ignoreCase = true)
        val enriched = base.copy(
            canReadSurfaceFlinger = sfOk,
            canReadThermalService = thOk || base.hasUsageStats,
            canWriteSettingsKeys = stOk || base.hasWriteSettings,
            canWriteDeviceConfig = dcOk,
            canSuspendApps = base.isDeviceOwner || hasPrivilegedShell()
        )
        _capabilities.value = enriched
        enriched
    }

    private fun probeSync(): PrivilegeCapabilities {
        val shizukuInstalled = ShizukuManager.isInstalled(appContext)
        val shizukuRunning = ShizukuManager.isRunning()
        val shizukuGranted = ShizukuManager.hasPermission()
        val rootAvail = RootShell.hasRootAccess()
        val isDo = DeviceOwnerManager.isDeviceOwnerApp(appContext)
        val canOverlay = Settings.canDrawOverlays(appContext)
        val usageStats = hasUsageStatsPermission()
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val dndAccess = nm?.isNotificationPolicyAccessGranted == true
        val a11y = JarvisAccessibilityService.instance != null
        val writeSettings = Settings.System.canWrite(appContext)
        val writeSecure = appContext.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        val privShell = shizukuGranted || rootAvail
        return PrivilegeCapabilities(
            mode = _currentMode.value,
            shizukuInstalled = shizukuInstalled,
            shizukuRunning = shizukuRunning,
            shizukuGranted = shizukuGranted,
            rootAvailable = rootAvail,
            isDeviceOwner = isDo,
            canDrawOverlays = canOverlay,
            hasUsageStats = usageStats,
            hasNotificationPolicyAccess = dndAccess,
            hasAccessibilityService = a11y,
            hasWriteSettings = writeSettings,
            hasWriteSecureSettings = writeSecure,
            canReadSurfaceFlinger = privShell,
            canReadThermalService = privShell,
            canWriteSettingsKeys = writeSettings || privShell,
            canWriteDeviceConfig = privShell && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
            canSuspendApps = isDo || privShell
        )
    }

    private fun hasUsageStatsPermission(): Boolean = try {
        val ops = appContext.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), appContext.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), appContext.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    private fun execShizukuOrFallback(cmd: String, timeoutMs: Long): PrivilegedExecResult {
        if (ShizukuManager.hasPermission()) return execShizuku(cmd, timeoutMs)
        if (RootShell.hasRootAccess()) return execRoot(cmd, timeoutMs)
        return PrivilegedExecResult(-1, "Shizuku not authorized", PrivilegeMode.SHIZUKU)
    }

    private fun execShizuku(cmd: String, timeoutMs: Long): PrivilegedExecResult {
        val r = ShizukuManager.exec(cmd, timeoutMs)
        return PrivilegedExecResult(r.code, r.out, PrivilegeMode.SHIZUKU)
    }

    private fun execRoot(cmd: String, timeoutMs: Long): PrivilegedExecResult {
        val out = RootShell.run(cmd, timeoutMs)
        return if (out != null) {
            PrivilegedExecResult(0, out, PrivilegeMode.ROOT)
        } else {
            PrivilegedExecResult(-1, "Root execution failed", PrivilegeMode.ROOT)
        }
    }

    private fun execLocalReadOnly(cmd: String, timeoutMs: Long): PrivilegedExecResult {
        return try {
            val process = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return PrivilegedExecResult(-1, "Timed out", PrivilegeMode.NON_ROOT)
            }
            val text = process.inputStream.bufferedReader().readText().trim()
            PrivilegedExecResult(process.exitValue(), text, PrivilegeMode.NON_ROOT)
        } catch (e: Exception) {
            PrivilegedExecResult(-1, e.message.orEmpty(), PrivilegeMode.NON_ROOT)
        }
    }

    companion object {
        private const val PREFS_NAME = "arkitak_privilege_bridge"
        private const val KEY_MODE = "selected_privilege_mode"

        @Volatile
        private var instance: PrivilegeBridge? = null

        fun getInstance(context: Context): PrivilegeBridge =
            instance ?: synchronized(this) {
                instance ?: PrivilegeBridge(context.applicationContext).also { instance = it }
            }
    }
}
