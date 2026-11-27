package com.jarvis.assistant.gaming.privilege

/**
 * Defensive shell sanitization and validation utilities adapted from FrameX-Android
 * to prevent command injection and IPC corruption.
 */
object ShellSanitizer {
    private val SAFE_PACKAGE_REGEX = Regex("^[a-zA-Z0-9_.]+$")
    private val SAFE_SETTINGS_KEY = Regex("^[a-zA-Z0-9_.]{1,128}$")
    private val SAFE_SETTINGS_VALUE = Regex("^[A-Za-z0-9_.:,@#-]{1,128}$")
    private val SAFE_GOVERNOR = Regex("^[A-Za-z0-9_.-]{1,32}$")

    fun sanitizePackageName(packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        val trimmed = packageName.trim()
        if (trimmed.length > 256) return null
        if (trimmed.startsWith('.') || trimmed.endsWith('.') || trimmed.contains("..")) return null
        if (!SAFE_PACKAGE_REGEX.matches(trimmed)) return null
        return trimmed
    }

    fun sanitizeSettingsKey(key: String?): String? {
        val trimmed = key?.trim() ?: return null
        return trimmed.takeIf { SAFE_SETTINGS_KEY.matches(it) }
    }

    fun sanitizeSettingsValue(value: String?): String? {
        val trimmed = value?.trim() ?: return null
        return trimmed.takeIf { SAFE_SETTINGS_VALUE.matches(it) }
    }

    fun sanitizeGovernor(governor: String?): String? {
        val trimmed = governor?.trim() ?: return null
        return trimmed.takeIf { SAFE_GOVERNOR.matches(it) }
    }
}
