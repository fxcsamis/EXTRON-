package com.jarvis.assistant.shizuku

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.shizuku.tools.ShellEnv
import com.jarvis.assistant.shizuku.tools.ShizukuAppIntelligence
import com.jarvis.assistant.shizuku.tools.ShizukuAutomationEngine
import com.jarvis.assistant.shizuku.tools.ShizukuDiagnosticsUiEngine
import com.jarvis.assistant.shizuku.tools.ShizukuHardwarePowerEngine
import com.jarvis.assistant.shizuku.tools.ShizukuPermissionEngine
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport
import com.jarvis.assistant.shizuku.tools.ShizukuStorageNetworkEngine
import com.jarvis.assistant.shizuku.tools.ShizukuSystemEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuEnginesTest {

    private lateinit var context: Context

    private class FakeShellEnv(
        var ready: Boolean = true,
        var uidVal: Int = 2000,
        var sdkVal: Int = 34,
        val handler: (String) -> ShizukuManager.Result = { ShizukuManager.Result(true, 0, "ok") }
    ) : ShellEnv {
        val commands = mutableListOf<String>()
        override fun isReady(): Boolean = ready
        override fun uid(): Int = if (ready) uidVal else -1
        override fun sdkInt(): Int = sdkVal
        override fun exec(command: String, timeoutMs: Long): ShizukuManager.Result {
            commands.add(command)
            return handler(command)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val pm = Shadows.shadowOf(context.packageManager)
        val demoPkg = PackageInfo().apply {
            packageName = "com.example.demo"
            versionName = "2.5.0"
            longVersionCode = 250L
            applicationInfo = ApplicationInfo().apply {
                packageName = "com.example.demo"
                name = "Demo App"
                nonLocalizedLabel = "Demo App"
                targetSdkVersion = 34
                uid = 10455
                enabled = true
            }
            requestedPermissions = arrayOf(
                "android.permission.READ_SMS",
                "android.permission.SEND_SMS",
                "android.permission.RECORD_AUDIO",
                "android.permission.ACCESS_BACKGROUND_LOCATION",
                "android.permission.CAMERA",
                "android.permission.READ_CALL_LOG"
            )
            requestedPermissionsFlags = IntArray(6) { PackageInfo.REQUESTED_PERMISSION_GRANTED }
        }
        pm.installPackage(demoPkg)
    }

    @Test
    fun disconnectedAndUidAndSdkPreflightTruthfulness() = runBlocking {
        val offEnv = FakeShellEnv(ready = false, uidVal = -1, sdkVal = 34)
        val resOff = ShizukuSystemEngine.handle(context, JSONObject().put("action", "window_manager"), offEnv)
        assertFalse(resOff.optBoolean("success", true))
        assertEquals("SHIZUKU_DISCONNECTED", resOff.optString("error_code"))
        assertTrue(offEnv.commands.isEmpty())

        val matOff = ShizukuAutomationEngine.capabilityMatrixJson(offEnv)
        assertFalse(matOff.optBoolean("connected", true))
        assertEquals(0, matOff.optInt("available_count"))

        val adbEnv = FakeShellEnv(ready = true, uidVal = 2000, sdkVal = 34)
        val matAdb = ShizukuAutomationEngine.capabilityMatrixJson(adbEnv)
        assertTrue(matAdb.optBoolean("connected", false))
        assertEquals(2000, matAdb.optInt("uid"))
        assertEquals(1, matAdb.optInt("root_required_count"))
        assertEquals(10, matAdb.optInt("available_count"))

        val rootPreAdb = ShizukuAutomationEngine.preflightCheck("Kernel Mount", requiresRoot = true, minSdk = 21, env = adbEnv)
        assertFalse(rootPreAdb.optBoolean("success", true))
        assertEquals("ROOT_REQUIRED", rootPreAdb.optString("error_code"))

        val rootEnv = FakeShellEnv(ready = true, uidVal = 0, sdkVal = 34)
        val rootPreOk = ShizukuAutomationEngine.preflightCheck("Kernel Mount", requiresRoot = true, minSdk = 21, env = rootEnv)
        assertTrue(rootPreOk.optBoolean("success", false))
        val matRoot = ShizukuAutomationEngine.capabilityMatrixJson(rootEnv)
        assertEquals(0, matRoot.optInt("root_required_count"))
        assertEquals(11, matRoot.optInt("available_count"))

        val oldSdkEnv = FakeShellEnv(ready = true, uidVal = 2000, sdkVal = 29)
        val hibUnsupported = ShizukuSystemEngine.handle(context, JSONObject().put("action", "app_hibernation"), oldSdkEnv)
        assertFalse(hibUnsupported.optBoolean("success", true))
        assertEquals("SDK_UNSUPPORTED", hibUnsupported.optString("error_code"))
        assertTrue(oldSdkEnv.commands.isEmpty())
    }

    @Test
    fun mutatingAndDestructiveActionsRequireConfirmationBeforeRunningShell() = runBlocking {
        val env = FakeShellEnv(ready = true, uidVal = 2000, sdkVal = 34)

        val cases = listOf(
            ShizukuSystemEngine.handle(context, JSONObject().put("action", "activity_manager").put("operation", "force_stop").put("package", "com.example.demo"), env),
            ShizukuSystemEngine.handle(context, JSONObject().put("action", "package_manager").put("operation", "disable").put("package", "com.example.demo"), env),
            ShizukuSystemEngine.handle(context, JSONObject().put("action", "battery_saver").put("operation", "on"), env),
            ShizukuSystemEngine.handle(context, JSONObject().put("action", "app_standby").put("operation", "set").put("package", "com.example.demo").put("value", "rare"), env),
            ShizukuAppIntelligence.handle(context, JSONObject().put("action", "downgrade_install").put("apk_path", "/sdcard/demo.apk"), env),
            ShizukuAppIntelligence.handle(context, JSONObject().put("action", "component_control").put("package", "com.example.demo").put("component", ".MainActivity").put("state", "disable"), env),
            ShizukuPermissionEngine.handle(context, JSONObject().put("action", "grant_permission").put("package", "com.example.demo").put("permission", "CAMERA"), env),
            ShizukuPermissionEngine.handle(context, JSONObject().put("action", "revoke_permission").put("package", "com.example.demo").put("permission", "CAMERA"), env),
            ShizukuPermissionEngine.handle(context, JSONObject().put("action", "set_appop").put("package", "com.example.demo").put("op", "CAMERA").put("mode", "ignore"), env),
            ShizukuStorageNetworkEngine.handle(context, JSONObject().put("action", "cleanup_recommendations").put("trim_caches", true), env),
            ShizukuStorageNetworkEngine.handle(context, JSONObject().put("action", "network_policy").put("operation", "restrict_bg").put("package", "com.example.demo"), env),
            ShizukuDiagnosticsUiEngine.handle(context, JSONObject().put("action", "display_ui_control").put("operation", "set_density").put("value", "420"), env),
            ShizukuAutomationEngine.handle(context, JSONObject().put("action", "optimize_power_lag"), env)
        )

        for (res in cases) {
            assertFalse("Expected failure pending confirmation: $res", res.optBoolean("success", true))
            assertTrue("Expected requires_confirmation=true: $res", res.optBoolean("requires_confirmation", false))
        }
        assertTrue("Expected ZERO shell commands before confirmation, ran: ${env.commands}", env.commands.isEmpty())

        // With confirmed=true, downgrade_install works without requiring a separate 'package' field.
        val confirmedDowngrade = ShizukuAppIntelligence.handle(
            context,
            JSONObject().put("action", "downgrade_install").put("apk_path", "/sdcard/demo.apk").put("confirmed", true),
            env
        )
        assertTrue(confirmedDowngrade.optBoolean("success", false))
        assertTrue(env.commands.single().contains("pm install -r -d '/sdcard/demo.apk'"))
    }

    @Test
    fun appIntelligenceAndPermissionRiskScoringAndSnapshotsWork() {
        val env = FakeShellEnv { cmd ->
            when {
                cmd.startsWith("am start -S -W") -> ShizukuManager.Result(
                    true, 0,
                    "Stopping: com.example.demo\nStarting: Intent { cmp=com.example.demo/.Main }\nLaunchState: COLD\nTotalTime: 412\nWaitTime: 425\nComplete"
                )
                cmd.startsWith("cmd appops get") -> ShizukuManager.Result(
                    true, 0,
                    "SYSTEM_ALERT_WINDOW: allow\nRUN_ANY_IN_BACKGROUND: allow"
                )
                else -> ShizukuManager.Result(true, 0, "ok")
            }
        }

        val manifest = ShizukuAppIntelligence.handle(context, JSONObject().put("action", "manifest_metadata").put("package", "com.example.demo"), env)
        assertTrue(manifest.optBoolean("success", false))
        assertEquals("2.5.0", manifest.optString("version_name"))

        val bench = ShizukuAppIntelligence.handle(
            context,
            JSONObject().put("action", "launch_benchmark").put("package", "com.example.demo").put("activity", ".Main"),
            env
        )
        assertTrue(bench.optBoolean("success", false))
        assertEquals(412, bench.optInt("total_time_ms"))
        assertEquals(425, bench.optInt("wait_time_ms"))
        assertEquals("COLD", bench.optString("launch_state"))

        val risk = ShizukuPermissionEngine.handle(context, JSONObject().put("action", "risk_scoring").put("package", "com.example.demo"), env)
        assertTrue(risk.optBoolean("success", false))
        assertEquals("HIGH", risk.optString("risk_level"))
        assertTrue(risk.optInt("risk_score") >= 65)

        val save = ShizukuPermissionEngine.handle(context, JSONObject().put("action", "snapshot_save").put("package", "com.example.demo"), env)
        assertTrue(save.optBoolean("success", false))
        assertEquals(6, save.optInt("baseline_count"))

        val diff = ShizukuPermissionEngine.handle(context, JSONObject().put("action", "snapshot_diff").put("package", "com.example.demo"), env)
        assertTrue(diff.optBoolean("success", false))
        assertEquals(0, diff.optJSONArray("added")?.length())
        assertEquals(0, diff.optJSONArray("removed")?.length())
    }

    @Test
    fun hardwareStorageLogcatHealthAndBundleExportProduceStructuredInsights() = runBlocking {
        // Seed sticky battery intent for battery_deep
        context.sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 72)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_VOLTAGE, 4150)
            putExtra(BatteryManager.EXTRA_TEMPERATURE, 445) // 44.5°C triggers thermal warning
            putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)
            putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
        })

        val dupHashA = "a".repeat(64)
        val env = FakeShellEnv { cmd ->
            when {
                cmd.contains("sha256sum") && cmd.contains("uniq -w64") -> ShizukuManager.Result(
                    true, 0,
                    "$dupHashA  /sdcard/Download/photo1.jpg\n$dupHashA  /sdcard/DCIM/photo1_copy.jpg"
                )
                cmd.startsWith("logcat -d") -> ShizukuManager.Result(
                    true, 0,
                    "11-22 10:00:01.000 100 100 E/SensorHal: Timeout waiting for event\n" +
                        "11-22 10:00:02.000 100 100 E/SensorHal: Timeout waiting for event\n" +
                        "11-22 10:00:03.000 200 200 I/ActivityManager: Displayed"
                )
                cmd.contains("dumpsys batterystats") -> ShizukuManager.Result(
                    true, 0,
                    "Estimated power use: 1200 mAh\nPARTIAL_WAKE_LOCK *walarm* held 22m"
                )
                cmd.contains("/proc/meminfo") -> ShizukuManager.Result(
                    true, 0,
                    "MemTotal:        8000000 kB\nMemFree:          100000 kB\nMemAvailable:     500000 kB\n0.50 0.40 0.30 1/200\n2"
                )
                else -> ShizukuManager.Result(true, 0, "ok")
            }
        }

        val dup = ShizukuStorageNetworkEngine.handle(context, JSONObject().put("action", "find_duplicates").put("path", "/sdcard"), env)
        assertEquals(1, dup.optInt("duplicate_group_count"))
        assertEquals(2, dup.optJSONArray("duplicate_groups")?.getJSONObject(0)?.getJSONArray("files")?.length())

        val logs = ShizukuDiagnosticsUiEngine.handle(context, JSONObject().put("action", "logs_diagnostics").put("buffer", "main"), env)
        val clusters = logs.optJSONArray("error_clusters")!!
        assertEquals(1, clusters.length())
        assertEquals(2, clusters.getJSONObject(0).optInt("count"))

        val drain = ShizukuHardwarePowerEngine.handle(context, JSONObject().put("action", "battery_drain_attribution"), env)
        assertTrue(drain.optJSONArray("recommendations").toString().contains("partial wake locks", ignoreCase = true))

        val health = ShizukuAutomationEngine.handle(context, JSONObject().put("action", "full_health_report"), env)
        val anomalies = health.optJSONArray("anomalies").toString()
        assertTrue("Expected thermal anomaly: $anomalies", anomalies.contains("44.5"))
        assertTrue("Expected RAM anomaly: $anomalies", anomalies.contains("RAM pressure"))
        assertTrue("Expected crash count anomaly: $anomalies", anomalies.contains("2 fatal"))

        val bundle = ShizukuAutomationEngine.handle(context, JSONObject().put("action", "export_diagnostics_bundle"), env)
        assertTrue(bundle.optBoolean("success", false))
        val jsonFile = File(bundle.optString("json_path"))
        val mdFile = File(bundle.optString("markdown_path"))
        assertTrue(jsonFile.exists() && jsonFile.length() > 100)
        assertTrue(mdFile.exists() && mdFile.readText().contains("Capability Matrix"))
    }

    @Test
    fun fullShizukuRestoredCapabilitiesAndSafetyGuardrails() = runBlocking {
        val ran = mutableListOf<String>()
        val sys = SystemAccessService(
            isBinderReady = { true },
            serverUidProvider = { 2000 },
            shellRunner = { cmd, _ ->
                ran += cmd
                when {
                    cmd.startsWith("pm install-create") -> ShizukuManager.Result(true, 0, "Success: created install session [9012]")
                    cmd.startsWith("pm install-write") -> ShizukuManager.Result(true, 0, "Success: streamed bytes")
                    cmd.startsWith("pm install-commit") -> ShizukuManager.Result(true, 0, "Success")
                    else -> ShizukuManager.Result(true, 0, "ok")
                }
            }
        )

        // Audit covers all 19 capability categories honestly
        val caps = sys.auditCapabilities(context)
        assertEquals(19, caps.size)
        assertTrue(caps.any { it.id == "suspend_hide" && it.availability == CapabilityAvailability.AVAILABLE })
        assertTrue(caps.any { it.id == "roles_overlays" && it.availability == CapabilityAvailability.AVAILABLE })
        assertTrue(caps.any { it.id == "content_statusbar" && it.availability == CapabilityAvailability.AVAILABLE })
        assertTrue(caps.any { it.id == "root_fs" && it.availability == CapabilityAvailability.ROOT_ONLY })

        // Self-immunity: suspend/hide/reset on ARKITAK itself must be blocked/confirmed safely
        val selfSuspend = sys.suspendPackage(context.packageName, true, context.packageName, confirmed = true)
        assertFalse(selfSuspend.success)
        val selfHide = sys.hidePackage(context.packageName, true, context.packageName, confirmed = true)
        assertFalse(selfHide.success)

        // Mutating actions require explicit confirmation before executing
        val unconfirmedSuspend = sys.suspendPackage("com.example.demo", true, context.packageName, confirmed = false)
        assertFalse(unconfirmedSuspend.success)
        assertTrue(unconfirmedSuspend.requiresConfirmation)
        assertTrue(ran.isEmpty())

        val okSuspend = sys.suspendPackage("com.example.demo", true, context.packageName, confirmed = true)
        assertTrue(okSuspend.success)
        assertTrue(ran.last().contains("pm suspend --user 0 'com.example.demo'"))

        val okHide = sys.hidePackage("com.example.demo", false, context.packageName, confirmed = true)
        assertTrue(okHide.success)
        assertTrue(ran.last().contains("pm unhide --user 0 'com.example.demo'"))

        val okRole = sys.manageRole("add", "android.app.role.ASSISTANT", "com.example.demo", confirmed = true)
        assertTrue(okRole.success)
        assertTrue(ran.last().contains("cmd role add-role-holder-as-user --user 0 'android.app.role.ASSISTANT' 'com.example.demo'"))

        val okOverlay = sys.manageOverlays("enable", "com.android.overlay.demo", confirmed = true)
        assertTrue(okOverlay.success)
        assertTrue(ran.last().contains("cmd overlay enable --user 0 'com.android.overlay.demo'"))

        val okResetOps = sys.resetAppOps("com.example.demo", context.packageName, confirmed = true)
        assertTrue(okResetOps.success)
        assertTrue(ran.last().contains("cmd appops reset 'com.example.demo'"))

        // Split APK session install creates temporary APKs, streams writes, and commits session 9012
        val baseApk = File(context.cacheDir, "split_base.apk").apply { writeBytes(ByteArray(32) { 1 }) }
        val abiApk = File(context.cacheDir, "split_arm64.apk").apply { writeBytes(ByteArray(16) { 2 }) }
        try {
            val splitRes = sys.installSplitApks(listOf(baseApk.absolutePath, abiApk.absolutePath))
            assertTrue(splitRes.success)
            assertTrue(ran.any { it.startsWith("pm install-create -r -d -S 48") })
            assertTrue(ran.any { it.contains("pm install-write -S 32 9012") })
            assertTrue(ran.any { it.contains("pm install-write -S 16 9012") })
            assertTrue(ran.any { it == "pm install-commit 9012" })
        } finally {
            baseApk.delete()
            abiApk.delete()
        }

        // Verify ShizukuTool declaration includes restored actions
        val actionDesc = ShizukuTool.declaration()
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("action")
            .getString("description")
        assertTrue(actionDesc.contains("install_split_apks"))
        assertTrue(actionDesc.contains("suspend_app"))
        assertTrue(actionDesc.contains("roles"))
        assertTrue(actionDesc.contains("reset_appops"))
    }
}
