package com.jarvis.assistant.gaming.privilege

enum class PrivilegeMode(val key: String, val displayName: String) {
    NON_ROOT("non_root", "Standard (Non-Root)"),
    SHIZUKU("shizuku", "Shizuku (ADB Shell / Root)"),
    ROOT("root", "Root (su)")
}

data class PrivilegedExecResult(
    val exitCode: Int,
    val output: String,
    val backendUsed: PrivilegeMode
) {
    val isSuccess: Boolean get() = exitCode == 0
}

data class SuspendOutcome(
    val failedPackages: List<String>,
    val succeededCount: Int,
    val unsupportedPackages: List<String> = emptyList()
)

data class PrivilegeCapabilities(
    val mode: PrivilegeMode,
    val shizukuInstalled: Boolean,
    val shizukuRunning: Boolean,
    val shizukuGranted: Boolean,
    val rootAvailable: Boolean,
    val isDeviceOwner: Boolean,
    val canDrawOverlays: Boolean,
    val hasUsageStats: Boolean,
    val hasNotificationPolicyAccess: Boolean,
    val hasAccessibilityService: Boolean,
    val hasWriteSettings: Boolean,
    val hasWriteSecureSettings: Boolean,
    val canReadSurfaceFlinger: Boolean,
    val canReadThermalService: Boolean,
    val canWriteSettingsKeys: Boolean,
    val canWriteDeviceConfig: Boolean,
    val canSuspendApps: Boolean
)
