package com.jarvis.assistant.automation.skills

import android.content.Context
import android.util.Log
import com.jarvis.assistant.data.memory.MemorySecretScanner
import org.json.JSONArray
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Durable procedural skill store (`automation_skills.json`).
 *
 * Security & durability guarantees:
 * - Every saved skill goal and action payload is scanned by [MemorySecretScanner] before writing.
 *   Skills containing API keys, passwords, PINs, OTPs, card numbers, or government IDs are refused.
 * - Re-learning a matching goal in the same package updates the existing skill (even if previously stale),
 *   replacing its actions with the newly verified sequence and resetting consecutive failures.
 */
class AutomationSkillStore(private val storageFile: File) {

    sealed class SaveSkillOutcome {
        data class Saved(val skill: AutomationSkill) : SaveSkillOutcome()
        data class Updated(val skill: AutomationSkill) : SaveSkillOutcome()
        data class RejectedSecret(val reasons: List<String>) : SaveSkillOutcome()
        data class IgnoredTrivial(val reason: String) : SaveSkillOutcome()
    }

    private val lock = Any()

    fun listSkills(includeStale: Boolean = true): List<AutomationSkill> = synchronized(lock) {
        val all = readAllUnlocked()
        if (includeStale) all else all.filter { !it.stale }
    }

    fun getById(id: String): AutomationSkill? = synchronized(lock) {
        readAllUnlocked().firstOrNull { it.id == id }
    }

    fun findBestMatch(
        goal: String,
        targetPackage: String?,
        threshold: Float = AutomationSkill.DEFAULT_MATCH_THRESHOLD
    ): SkillMatcher.MatchCandidate? = synchronized(lock) {
        SkillMatcher.findBestMatch(
            queryGoal = goal,
            targetPackage = targetPackage,
            skills = readAllUnlocked(),
            threshold = threshold
        )
    }

    fun saveOrUpdateSkill(
        targetPackage: String,
        goalDescription: String,
        actions: List<SkillAction>,
        nowMs: Long = System.currentTimeMillis(),
        minSteps: Int = AutomationSkill.MIN_NON_TRIVIAL_STEPS
    ): SaveSkillOutcome {
        val cleanGoal = goalDescription.trim()
        val cleanPkg = targetPackage.trim().lowercase(Locale.ROOT)
        if (cleanGoal.isBlank() || actions.size < minSteps) {
            return SaveSkillOutcome.IgnoredTrivial(
                "Skill requires a non-blank goal and at least $minSteps verified actions."
            )
        }

        val secretReasons = inspectSkillForSecrets(cleanGoal, actions)
        if (secretReasons.isNotEmpty()) {
            runCatching { Log.w(TAG, "Refused saving procedural skill containing sensitive data: $secretReasons") }
            return SaveSkillOutcome.RejectedSecret(secretReasons)
        }

        synchronized(lock) {
            val current = readAllUnlocked().toMutableList()
            val normalizedGoal = SkillMatcher.normalizeGoalText(cleanGoal)

            val existingIdx = current.indexOfFirst { existing ->
                SkillMatcher.packagesCompatible(existing.targetPackage, cleanPkg) &&
                    SkillMatcher.computeSimilarity(cleanGoal, existing.goalDescription) >= 0.85f
            }

            return if (existingIdx >= 0) {
                val old = current[existingIdx]
                val newSuccess = old.successCount + 1
                val updated = old.copy(
                    targetPackage = cleanPkg.ifBlank { old.targetPackage },
                    goalDescription = cleanGoal,
                    normalizedGoal = normalizedGoal,
                    actions = actions.toList(),
                    successCount = newSuccess,
                    consecutiveFailures = 0,
                    confidence = AutomationSkill.computeConfidence(newSuccess, old.failureCount),
                    stale = false,
                    updatedAtMs = nowMs,
                    lastUsedAtMs = nowMs
                )
                current[existingIdx] = updated
                writeAllUnlocked(current)
                SaveSkillOutcome.Updated(updated)
            } else {
                val created = AutomationSkill(
                    id = UUID.randomUUID().toString(),
                    targetPackage = cleanPkg,
                    goalDescription = cleanGoal,
                    normalizedGoal = normalizedGoal,
                    actions = actions.toList(),
                    successCount = 1,
                    failureCount = 0,
                    consecutiveFailures = 0,
                    confidence = AutomationSkill.computeConfidence(1, 0),
                    stale = false,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                    lastUsedAtMs = nowMs
                )
                current += created
                writeAllUnlocked(current)
                SaveSkillOutcome.Saved(created)
            }
        }
    }

    fun recordSuccess(skillId: String, nowMs: Long = System.currentTimeMillis()): AutomationSkill? = synchronized(lock) {
        val current = readAllUnlocked().toMutableList()
        val idx = current.indexOfFirst { it.id == skillId }
        if (idx < 0) return@synchronized null
        val old = current[idx]
        val newSuccess = old.successCount + 1
        val updated = old.copy(
            successCount = newSuccess,
            consecutiveFailures = 0,
            confidence = AutomationSkill.computeConfidence(newSuccess, old.failureCount),
            stale = false,
            updatedAtMs = nowMs,
            lastUsedAtMs = nowMs
        )
        current[idx] = updated
        writeAllUnlocked(current)
        updated
    }

    /**
     * Records a replay failure and updates confidence + staleness.
     *
     * Rules:
     * - Increment `failureCount` and `consecutiveFailures`
     * - Recompute `confidence = (successCount + 1) / (successCount + failureCount + 2)`
     * - Mark `stale = true` if `uiChanged == true` (expected UI control missing / screen structure changed),
     *   OR `consecutiveFailures >= 2`, OR `confidence < 0.45f`.
     */
    fun recordFailure(
        skillId: String,
        uiChanged: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): AutomationSkill? = synchronized(lock) {
        val current = readAllUnlocked().toMutableList()
        val idx = current.indexOfFirst { it.id == skillId }
        if (idx < 0) return@synchronized null
        val old = current[idx]
        val newFailures = old.failureCount + 1
        val newConsecutive = old.consecutiveFailures + 1
        val newConfidence = AutomationSkill.computeConfidence(old.successCount, newFailures)
        val shouldMarkStale = old.stale ||
            uiChanged ||
            newConsecutive >= AutomationSkill.CONSECUTIVE_FAILURE_STALE_LIMIT ||
            newConfidence < AutomationSkill.STALE_CONFIDENCE_THRESHOLD

        val updated = old.copy(
            failureCount = newFailures,
            consecutiveFailures = newConsecutive,
            confidence = newConfidence,
            stale = shouldMarkStale,
            updatedAtMs = nowMs,
            lastUsedAtMs = nowMs
        )
        current[idx] = updated
        writeAllUnlocked(current)
        updated
    }

    fun clear() = synchronized(lock) {
        if (storageFile.exists()) {
            storageFile.delete()
        }
    }

    private fun inspectSkillForSecrets(goal: String, actions: List<SkillAction>): List<String> {
        val reasons = LinkedHashSet<String>()
        val goalScan = MemorySecretScanner.inspect(goal)
        if (goalScan.isSecret) reasons.addAll(goalScan.reasons)

        actions.forEach { action ->
            listOf(action.text, action.targetName, action.appName, action.description.orEmpty()).forEach { field ->
                if (field.isNotBlank()) {
                    val scan = MemorySecretScanner.inspect(field)
                    if (scan.isSecret) reasons.addAll(scan.reasons)
                }
            }
        }
        return reasons.toList()
    }

    private fun readAllUnlocked(): List<AutomationSkill> {
        if (!storageFile.exists() || storageFile.length() == 0L) return emptyList()
        return try {
            val arr = JSONArray(storageFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    AutomationSkill.fromJson(obj)?.let { add(it) }
                }
            }
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Failed reading automation skills: ${e.message}") }
            emptyList()
        }
    }

    private fun writeAllUnlocked(skills: List<AutomationSkill>) {
        try {
            storageFile.parentFile?.mkdirs()
            val arr = JSONArray().apply { skills.forEach { put(it.toJson()) } }
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(arr.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Failed saving automation skills: ${e.message}", e) }
        }
    }

    companion object {
        private const val TAG = "AutomationSkillStore"
        const val FILE_NAME = "automation_skills.json"

        fun forContext(context: Context): AutomationSkillStore =
            AutomationSkillStore(File(context.applicationContext.filesDir, FILE_NAME))
    }
}
