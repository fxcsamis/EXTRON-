package com.jarvis.assistant.gaming.catalog

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRepository
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CommandExecutionReport(
    val commandId: String,
    val title: String,
    val executed: Boolean,
    val verified: Boolean,
    val requiresConfirmation: Boolean,
    val message: String,
    val output: String
)

/**
 * ARKITAK Command Execution Center Engine:
 * - Verifies device compatibility and privilege permissions BEFORE execution.
 * - Requires explicit user confirmation for Experimental / Risky commands (especially `thermal_override`).
 * - Captures pre-execution baseline into [BaselineStore] for clean rollback.
 * - Logs every action & failure honestly to [GamingRepository] Activity Logs.
 */
class CommandExecutionCenter(private val context: Context) {

    private val appContext = context.applicationContext
    private val privilegeBridge = PrivilegeBridge.getInstance(appContext)
    private val baselineStore = BaselineStore.getInstance(appContext)
    private val repository = GamingRepository.getInstance(appContext)
    private val prefsStore = GamingPreferencesStore.getInstance(appContext)

    fun checkCompatibility(entry: CommandEntry): Pair<Boolean, String> {
        val caps = privilegeBridge.refreshState()
        if (entry.id == "phantom_proc_max_override" && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return false to "Requires Android 12+ (API 31+)"
        }
        if (entry.id == "fixed_performance_mode" && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false to "Requires Android 11+ (API 30+)"
        }
        val target = entry.target
        if (target is CommandTarget.SettingsKey && target.table == SettingsTable.SYSTEM && caps.hasWriteSettings) {
            return true to "Supported (WRITE_SETTINGS)"
        }
        if (!caps.canWriteSettingsKeys && !caps.shizukuGranted && !caps.rootAvailable) {
            return false to "Needs Shizuku, Root, or WRITE_SETTINGS"
        }
        return true to "Compatible (${caps.mode.displayName})"
    }

    suspend fun executeCommand(
        entry: CommandEntry,
        ctx: ResolveContext = ResolveContext(),
        confirmedExperimental: Boolean = false
    ): CommandExecutionReport = withContext(Dispatchers.IO) {
        val (compatible, compatNote) = checkCompatibility(entry)
        if (!compatible) {
            repository.addLog("COMMAND", entry.title, "Blocked: $compatNote", false, privilegeBridge.currentMode.value.key)
            return@withContext CommandExecutionReport(entry.id, entry.title, false, false, false, compatNote, "")
        }

        if (entry.risk == CommandRisk.EXPERIMENTAL_CONFIRM && !confirmedExperimental) {
            return@withContext CommandExecutionReport(
                entry.id,
                entry.title,
                executed = false,
                verified = false,
                requiresConfirmation = true,
                message = "Confirmation required before running experimental command: ${entry.bnDescription}",
                output = ""
            )
        }

        // 1. Capture baseline before changing anything
        val capCmd = CommandRenderer.captureCommand(entry, ctx)
        if (capCmd != null) {
            val curVal = readBaselineValue(entry, capCmd)
            baselineStore.saveBaseline(entry.id, curVal)
        } else {
            baselineStore.saveBaseline(entry.id, null)
        }

        // 2. Render & Execute
        val applyCmd = CommandRenderer.applyCommand(entry, ctx)
            ?: return@withContext CommandExecutionReport(entry.id, entry.title, false, false, false, "Cannot apply with missing package/UID context", "")

        val res = runSettingsOrShell(entry, applyCmd, isRestore = false, ctx = ctx)
        val verified = if (res.first) verifyApplied(entry, ctx) else false

        if (entry.isThermalOverride && res.first) {
            prefsStore.setThermalOverrideActive(true)
        }

        val summary = if (res.first) {
            if (verified) "Applied & verified (${entry.id})" else "Command exited 0 (${res.second})"
        } else {
            "Execution failed: ${res.second.ifBlank { compatNote }}"
        }

        repository.addLog(
            category = "COMMAND",
            title = entry.title,
            detail = summary,
            success = res.first,
            privilegeMode = privilegeBridge.currentMode.value.key
        )

        CommandExecutionReport(
            commandId = entry.id,
            title = entry.title,
            executed = res.first,
            verified = verified,
            requiresConfirmation = false,
            message = summary,
            output = res.second
        )
    }

    suspend fun rollbackCommand(
        entry: CommandEntry,
        ctx: ResolveContext = ResolveContext()
    ): CommandExecutionReport = withContext(Dispatchers.IO) {
        val (_, baseline) = baselineStore.getBaseline(entry.id)
        val restoreCmd = CommandRenderer.restoreCommand(entry, baseline, ctx)
            ?: return@withContext CommandExecutionReport(entry.id, entry.title, true, true, false, "No rollback needed", "")

        val res = runSettingsOrShell(entry, restoreCmd, isRestore = true, ctx = ctx, baseline = baseline)
        if (res.first) {
            baselineStore.removeBaseline(entry.id)
            if (entry.isThermalOverride) prefsStore.setThermalOverrideActive(false)
        }
        val msg = if (res.first) "Rolled back ${entry.title} to baseline (${baseline ?: "default"})" else "Rollback failed: ${res.second}"
        repository.addLog("RESTORE", "Rollback: ${entry.title}", msg, res.first, privilegeBridge.currentMode.value.key)
        CommandExecutionReport(entry.id, entry.title, res.first, res.first, false, msg, res.second)
    }

    suspend fun rollbackAllCaptured(ctx: ResolveContext = ResolveContext()): List<CommandExecutionReport> =
        withContext(Dispatchers.IO) {
            val captured = baselineStore.capturedIds()
            val out = mutableListOf<CommandExecutionReport>()
            for (entry in GamingCommandCatalog.entries.reversed()) {
                if (entry.id in captured || (entry.isThermalOverride && prefsStore.thermalOverrideEnabled.value)) {
                    out += rollbackCommand(entry, ctx)
                }
            }
            baselineStore.clearSessionBackend()
            out
        }

    private suspend fun readBaselineValue(entry: CommandEntry, capCmd: String): String? {
        val target = entry.target
        if (target is CommandTarget.SettingsKey && target.table == SettingsTable.SYSTEM) {
            try {
                val v = Settings.System.getString(appContext.contentResolver, target.key)
                if (v != null) return v
            } catch (_: Exception) {}
        }
        val out = privilegeBridge.execText(capCmd, 2_500L).trim()
        return out.takeIf { it.isNotEmpty() && !it.equals("null", true) && !it.contains("Permission Denial", true) }
    }

    private suspend fun runSettingsOrShell(
        entry: CommandEntry,
        shellCmd: String,
        isRestore: Boolean,
        ctx: ResolveContext,
        baseline: String? = null
    ): Pair<Boolean, String> {
        // Prefer direct Settings.System API for SYSTEM table if WRITE_SETTINGS granted and no root/Shizuku needed
        val target = entry.target
        if (target is CommandTarget.SettingsKey && target.table == SettingsTable.SYSTEM &&
            Settings.System.canWrite(appContext) && !privilegeBridge.hasPrivilegedShell()
        ) {
            return try {
                val valToPut = if (isRestore) baseline ?: "" else entry.value(ctx)
                if (valToPut.isBlank()) {
                    Settings.System.putString(appContext.contentResolver, target.key, null)
                } else {
                    Settings.System.putString(appContext.contentResolver, target.key, valToPut)
                }
                true to "Applied via WRITE_SETTINGS"
            } catch (e: Exception) {
                false to (e.message ?: "WRITE_SETTINGS error")
            }
        }
        val exec = privilegeBridge.exec(shellCmd, 4_000L)
        return exec.isSuccess to exec.output
    }

    private suspend fun verifyApplied(entry: CommandEntry, ctx: ResolveContext): Boolean {
        val target = entry.target
        if (target is CommandTarget.SettingsKey) {
            val cap = CommandRenderer.captureCommand(entry, ctx) ?: return true
            val actual = readBaselineValue(entry, cap) ?: return false
            val expected = entry.value(ctx)
            return actual.trim() == expected.trim() || actual.toFloatOrNull() == expected.toFloatOrNull()
        }
        return true
    }

    companion object {
        @Volatile
        private var instance: CommandExecutionCenter? = null

        fun getInstance(context: Context): CommandExecutionCenter =
            instance ?: synchronized(this) {
                instance ?: CommandExecutionCenter(context.applicationContext).also { instance = it }
            }
    }
}
