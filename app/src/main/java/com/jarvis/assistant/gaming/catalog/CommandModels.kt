package com.jarvis.assistant.gaming.catalog

/**
 * Command Execution Center & Automated Gaming Tuning models adapted from FrameX-Android (`CommandEntry.kt`, MIT).
 */
enum class CommandSection(val title: String, val bnTitle: String) {
    COMMON("Common Optimizations", "সাধারণ অপ্টিমাইজেশন"),
    GENERIC("System & Network Controls", "সিস্টেম ও নেটওয়ার্ক কন্ট্রোল"),
    EXPERIMENTAL("Experimental & Advanced", "এক্সপেরিমেন্টাল সেটিংস")
}

enum class SettingsTable(val argument: String) {
    SYSTEM("system"),
    SECURE("secure"),
    GLOBAL("global")
}

enum class CommandRisk {
    SAFE,
    MEDIUM,
    EXPERIMENTAL_CONFIRM // Requires explicit user confirmation
}

enum class CommandToggle(val key: String, val defaultEnabled: Boolean) {
    ALWAYS("always", true),
    ANIMATION_SCALE("animation_scale", true),
    REFRESH_RATE_LOCK("refresh_rate_lock", true),
    TOUCH_BOOST("touch_boost", true),
    CPU_PRIORITY_LOCK("cpu_priority_lock", true),
    NETWORK_FIREWALL("network_firewall", false),
    RAM_TRIM("ram_trim", true),
    FIXED_PERFORMANCE_MODE("fixed_performance_mode", false),
    PHANTOM_PROC_KILLER("phantom_proc_killer", false),
    THERMAL_OVERRIDE("thermal_override", false) // Always OFF by default for thermal safety!
}

enum class Need {
    NONE,
    PACKAGE,
    PACKAGE_AND_UID
}

data class ResolveContext(
    val packageName: String? = null,
    val uid: Int = -1,
    val refreshRateHz: Int = 90
) {
    val packageOrDefault: String
        get() = packageName?.takeIf { it.isNotBlank() } ?: "com.arkitak.assistant"
}

sealed interface CommandTarget {
    data class SettingsKey(
        val table: SettingsTable,
        val key: String
    ) : CommandTarget

    data class ServiceCommand(
        val stableId: String,
        val activate: (ResolveContext) -> String?,
        val fixedRevert: ((ResolveContext) -> String?)? = null,
        val capture: ((ResolveContext) -> String)? = null,
        val restoreFromCapture: ((ResolveContext, String?) -> String?)? = null
    ) : CommandTarget
}

enum class RestorePolicy {
    RESTORE_BASELINE,
    DELETE_IF_ABSENT,
    NONE
}

data class CommandEntry(
    val target: CommandTarget,
    val section: CommandSection,
    val title: String,
    val bnDescription: String,
    val requiredPermissionLabel: String,
    val risk: CommandRisk = CommandRisk.SAFE,
    val toggle: CommandToggle = CommandToggle.ALWAYS,
    val need: Need = Need.NONE,
    val restore: RestorePolicy = RestorePolicy.RESTORE_BASELINE,
    val appliesOnActivation: Boolean = true,
    val value: (ResolveContext) -> String = { "1" }
) {
    val id: String
        get() = when (target) {
            is CommandTarget.SettingsKey -> "${target.table.argument}.${target.key}"
            is CommandTarget.ServiceCommand -> target.stableId
        }

    val isThermalOverride: Boolean
        get() = (target as? CommandTarget.ServiceCommand)?.stableId == THERMAL_OVERRIDE_STABLE_ID

    companion object {
        const val THERMAL_OVERRIDE_STABLE_ID = "thermal_override"
    }
}
