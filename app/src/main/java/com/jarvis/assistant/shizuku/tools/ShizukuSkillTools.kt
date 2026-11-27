package com.jarvis.assistant.shizuku.tools

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified Gemini Live / Telegram / Voice dispatcher and schema declarations for ARKITAK's
 * 7 modular Shizuku Skill Tool domains covering all Basic-to-Advanced system capabilities.
 */
object ShizukuSkillTools {

    const val TOOL_SYSTEM_CONTROL = "shizuku_system_control"
    const val TOOL_APP_INTELLIGENCE = "shizuku_app_intelligence"
    const val TOOL_PERMISSIONS_AUDIT = "shizuku_permissions_audit"
    const val TOOL_HARDWARE_BATTERY = "shizuku_hardware_battery"
    const val TOOL_STORAGE_NETWORK = "shizuku_storage_network"
    const val TOOL_DIAGNOSTICS_UI_MEDIA = "shizuku_diagnostics_ui_media"
    const val TOOL_AUTOMATION = "shizuku_automation"

    val ALL_TOOL_NAMES: Set<String> = setOf(
        TOOL_SYSTEM_CONTROL,
        TOOL_APP_INTELLIGENCE,
        TOOL_PERMISSIONS_AUDIT,
        TOOL_HARDWARE_BATTERY,
        TOOL_STORAGE_NETWORK,
        TOOL_DIAGNOSTICS_UI_MEDIA,
        TOOL_AUTOMATION
    )

    fun isSkillTool(name: String): Boolean = name.lowercase() in ALL_TOOL_NAMES

    suspend fun handle(
        toolName: String,
        ctx: Context,
        args: JSONObject,
        env: ShellEnv = LiveShellEnv
    ): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        try {
            when (toolName.lowercase()) {
                TOOL_SYSTEM_CONTROL -> ShizukuSystemEngine.handle(app, args, env)
                TOOL_APP_INTELLIGENCE -> ShizukuAppIntelligence.handle(app, args, env)
                TOOL_PERMISSIONS_AUDIT -> ShizukuPermissionEngine.handle(app, args, env)
                TOOL_HARDWARE_BATTERY -> ShizukuHardwarePowerEngine.handle(app, args, env)
                TOOL_STORAGE_NETWORK -> ShizukuStorageNetworkEngine.handle(app, args, env)
                TOOL_DIAGNOSTICS_UI_MEDIA -> ShizukuDiagnosticsUiEngine.handle(app, args, env)
                TOOL_AUTOMATION -> ShizukuAutomationEngine.handle(app, args, env)
                else -> ShizukuShellSupport.fail("Unknown Shizuku domain tool '$toolName'.")
            }
        } catch (t: Throwable) {
            ShizukuShellSupport.fail("${toolName} error: ${t.message?.take(140) ?: "unknown error"}")
        }
    }

    private fun decl(
        name: String,
        description: String,
        props: List<Triple<String, String, String>>,
        required: List<String> = listOf("action")
    ): JSONObject {
        val p = JSONObject()
        props.forEach { (k, t, d) -> p.put(k, JSONObject().put("type", t).put("description", d)) }
        val params = JSONObject().put("type", "OBJECT").put("properties", p)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", description).put("parameters", params)
    }

    fun declarations(): List<JSONObject> = listOf(
        decl(
            TOOL_SYSTEM_CONTROL,
            "Advanced Android System Control via Shizuku: AM/PM/WM/Display/Power Managers, DeviceIdle/Doze, Battery Saver, App Standby Buckets, App Hibernation, Background Execution, System Services/Binder/APIs, getprop, Framework Info, Device State, Multi-User & Work Profile.",
            listOf(
                Triple("action", "STRING", "activity_manager, package_manager, window_manager, display_manager, power_manager, device_idle, battery_saver, doze_analysis, app_standby, app_hibernation, background_execution, system_service_inspect, system_properties, framework_info, binder_services, system_apis, system_configuration, device_state, multi_user, work_profile"),
                Triple("operation", "STRING", "inspect, list, top, tasks, processes, force_stop, kill_bg, enable, disable, suspend, unsuspend, hide, unhide, install_split, ping, whitelist_add, whitelist_remove, set, restrict, allow, on, off, threshold"),
                Triple("package", "STRING", "Target app name or package, if applicable"),
                Triple("service", "STRING", "System service name for system_service_inspect or binder_services"),
                Triple("value", "STRING", "Parameter value (bucket name, property filter, hibernation bool, comma-separated split APK paths, etc.)"),
                Triple("confirmed", "BOOLEAN", "true only after explicit user confirmation for mutating/destructive operations")
            )
        ),
        decl(
            TOOL_APP_INTELLIGENCE,
            "Advanced Application Intelligence via Shizuku & PackageManager: manifest/metadata, native deps, Activity/Service/Receiver/Provider components & enable/disable control, APK SHA-256/SHA-1 certificates, compatibility/ABI, crashes/ANRs, launch timing benchmark (`am start -W`), meminfo/CPU/batterystats usage, update tracking, guarded downgrade (`pm install -r -d`), data/network policy usage, lifecycle state, clone detection.",
            listOf(
                Triple("action", "STRING", "overview, manifest_metadata, dependencies, components, component_control, signatures, compatibility, crashes_anr, launch_benchmark, resource_usage, update_tracking, downgrade_install, data_network_usage, lifecycle_state, clones_duplicates"),
                Triple("package", "STRING", "Target app name or package name"),
                Triple("component", "STRING", "Component class name for component_control"),
                Triple("state", "STRING", "enable, disable, or default for component_control"),
                Triple("activity", "STRING", "Optional launch activity for launch_benchmark"),
                Triple("apk_path", "STRING", "APK file path for downgrade_install"),
                Triple("confirmed", "BOOLEAN", "true only after user explicitly confirms downgrade or component disable")
            )
        ),
        decl(
            TOOL_PERMISSIONS_AUDIT,
            "Permission, AppOps & Privacy Governance Engine: inspect app permissions & risk groups, compute 0-100 privacy risk score, audit special access (overlay, usage, notification listener, accessibility, restricted settings), save/diff permission baselines, and perform guarded pm grant/revoke/appops set/reset.",
            listOf(
                Triple("action", "STRING", "audit_app, permission_groups, risk_scoring, special_access_audit, snapshot_save, snapshot_diff, grant_permission, revoke_permission, set_appop, reset_appops"),
                Triple("package", "STRING", "Target app name or package name"),
                Triple("permission", "STRING", "Permission name for grant_permission/revoke_permission"),
                Triple("op", "STRING", "AppOp name for set_appop"),
                Triple("mode", "STRING", "allow, ignore, deny, or default for set_appop"),
                Triple("confirmed", "BOOLEAN", "true only after user confirms mutating another app's permissions/AppOps")
            )
        ),
        decl(
            TOOL_HARDWARE_BATTERY,
            "Deep Hardware Telemetry & Power Engineering: live CPU core frequencies & loadavg, RAM/ZRAM/PSI pressure, GPU/SurfaceFlinger, thermal zones & thermalservice, deep battery voltage/current mA/watts/temperature/health, batterystats drain & wakelock/alarm attribution, and sensors/camera/audio/USB inventory.",
            listOf(
                Triple("action", "STRING", "cpu_telemetry, ram_pressure, gpu_graphics, thermal_report, battery_deep, charging_analysis, battery_drain_attribution, hardware_inventory")
            )
        ),
        decl(
            TOOL_STORAGE_NETWORK,
            "Storage & Network Intelligence via Shizuku: mounts/df/diskstats, large files finder, SHA-256 duplicate finder & file integrity hashes, app storage footprint, base APK backup, safe cache trim, interfaces/Wi-Fi RSSI/routes/DNS/Private DNS/VPN/proxy, open sockets, ping/DNS test, and netpolicy background restrictions.",
            listOf(
                Triple("action", "STRING", "storage_overview, find_large_files, find_duplicates, file_integrity, app_storage_footprint, apk_backup, cleanup_recommendations, network_overview, open_sockets, network_test, network_policy"),
                Triple("path", "STRING", "Directory or file path (default /sdcard)"),
                Triple("min_mb", "INTEGER", "Minimum MB threshold for find_large_files (default 50)"),
                Triple("package", "STRING", "Target app package for apk_backup, app_storage_footprint, network_policy"),
                Triple("dest_dir", "STRING", "Backup destination folder for apk_backup"),
                Triple("host", "STRING", "Host or IP to ping in network_test"),
                Triple("operation", "STRING", "inspect, restrict_bg, allow_bg, or clear_bg for network_policy"),
                Triple("trim_caches", "BOOLEAN", "true to invoke pm trim-caches (requires confirmed=true)"),
                Triple("confirmed", "BOOLEAN", "true only after explicit user confirmation for cache trim or network restriction")
            )
        ),
        decl(
            TOOL_DIAGNOSTICS_UI_MEDIA,
            "Logs, Boot, Security, Display UI, Notifications, Peripherals & Media/Camera via Shizuku: multi-buffer logcat + error clustering, boot receivers/SELinux/verified boot, security posture audit, WM density/size/animations/rotation control, notification channels & listeners, Bluetooth/USB/NFC/HID peripherals, audio routes/media sessions/camera active clients.",
            listOf(
                Triple("action", "STRING", "logs_diagnostics, boot_diagnostics, security_audit, display_ui_control, notifications_audit, bluetooth_peripherals, media_audio_camera"),
                Triple("buffer", "STRING", "Logcat buffer: main, system, crash, events, all"),
                Triple("lines", "INTEGER", "Logcat tail lines 20..400"),
                Triple("filter", "STRING", "Optional case-insensitive grep filter for logcat"),
                Triple("operation", "STRING", "For display_ui_control: inspect, set_density, set_size, set_animations, set_rotation"),
                Triple("value", "STRING", "Value for display_ui_control (DPI, scale, rotation 0..3)"),
                Triple("width", "INTEGER", "Display width for set_size"),
                Triple("height", "INTEGER", "Display height for set_size"),
                Triple("confirmed", "BOOLEAN", "true only after user confirms changing display resolution/DPI/animations/rotation")
            )
        ),
        decl(
            TOOL_AUTOMATION,
            "Section 28 Self-Discovery & Autonomous Orchestration + Shizuku Screen Driver: truthful capability_matrix (UID 2000 vs UID 0 & SDK probes), preflight_check, cross-system full_health_report, optimize_power_lag, export_diagnostics_bundle (JSON+Markdown), and direct Shizuku UIAutomator fallback (screen_inspect, screen_tap_text, screen_tap_xy, screen_type, screen_scroll, screen_key).",
            listOf(
                Triple("action", "STRING", "capability_matrix, preflight_check, full_health_report, optimize_power_lag, export_diagnostics_bundle, screen_inspect, screen_tap_text, screen_tap_xy, screen_type, screen_scroll, screen_key"),
                Triple("feature", "STRING", "Feature label for preflight_check"),
                Triple("requires_root", "BOOLEAN", "Whether preflight_check should verify UID 0"),
                Triple("min_sdk", "INTEGER", "Minimum Android SDK for preflight_check"),
                Triple("target_name", "STRING", "Element text/label for screen_tap_text"),
                Triple("element_id", "INTEGER", "Element node id for screen_tap_text"),
                Triple("x", "INTEGER", "Tap X coordinate"),
                Triple("y", "INTEGER", "Tap Y coordinate"),
                Triple("text", "STRING", "Text to type via screen_type (supports ASCII and Unicode via clipboard paste)"),
                Triple("target_input", "STRING", "Optional input field label before screen_type"),
                Triple("submit", "BOOLEAN", "Press Enter after screen_type"),
                Triple("direction", "STRING", "up, down, left, right for screen_scroll"),
                Triple("distance", "STRING", "small, medium, large for screen_scroll"),
                Triple("key", "STRING", "back, home, recents, enter, quick_settings, notifications, sleep, wakeup for screen_key"),
                Triple("confirmed", "BOOLEAN", "true for optimize_power_lag")
            )
        )
    )
}
