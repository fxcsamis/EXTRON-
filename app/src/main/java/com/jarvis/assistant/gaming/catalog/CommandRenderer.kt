package com.jarvis.assistant.gaming.catalog

import com.jarvis.assistant.gaming.privilege.ShellSanitizer

/**
 * Turns [CommandEntry] into validated shell statements cleanly.
 * Adapted from FrameX-Android (`CommandRenderer.kt`, MIT).
 */
object CommandRenderer {

    fun captureCommand(entry: CommandEntry, ctx: ResolveContext = ResolveContext()): String? =
        when (val t = entry.target) {
            is CommandTarget.SettingsKey -> {
                val k = ShellSanitizer.sanitizeSettingsKey(t.key) ?: return null
                "settings get ${t.table.argument} $k 2>/dev/null"
            }
            is CommandTarget.ServiceCommand -> t.capture?.invoke(ctx)
        }

    fun applyCommand(entry: CommandEntry, ctx: ResolveContext = ResolveContext()): String? =
        when (val t = entry.target) {
            is CommandTarget.SettingsKey -> {
                val k = ShellSanitizer.sanitizeSettingsKey(t.key) ?: return null
                val v = ShellSanitizer.sanitizeSettingsValue(entry.value(ctx)) ?: return null
                "settings put ${t.table.argument} $k $v"
            }
            is CommandTarget.ServiceCommand -> t.activate(ctx)
        }

    fun restoreCommand(
        entry: CommandEntry,
        baseline: String?,
        ctx: ResolveContext = ResolveContext()
    ): String? {
        if (entry.restore == RestorePolicy.NONE) return null
        return when (val t = entry.target) {
            is CommandTarget.SettingsKey -> {
                val k = ShellSanitizer.sanitizeSettingsKey(t.key) ?: return null
                if (entry.restore == RestorePolicy.DELETE_IF_ABSENT || baseline.isNullOrBlank() || baseline == "null") {
                    "settings delete ${t.table.argument} $k"
                } else {
                    val safeVal = ShellSanitizer.sanitizeSettingsValue(baseline) ?: return null
                    "settings put ${t.table.argument} $k $safeVal"
                }
            }
            is CommandTarget.ServiceCommand -> {
                t.restoreFromCapture?.invoke(ctx, baseline) ?: t.fixedRevert?.invoke(ctx)
            }
        }
    }
}

object CommandPlanner {
    fun buildSessionPlan(
        includeThermalOverride: Boolean = false,
        includeExperimentalFixedPerf: Boolean = false
    ): List<CommandEntry> = GamingCommandCatalog.entries.filter { entry ->
        when {
            entry.isThermalOverride -> includeThermalOverride
            entry.toggle == CommandToggle.FIXED_PERFORMANCE_MODE -> includeExperimentalFixedPerf
            entry.risk == CommandRisk.EXPERIMENTAL_CONFIRM -> false
            else -> entry.toggle.defaultEnabled && entry.appliesOnActivation
        }
    }
}
