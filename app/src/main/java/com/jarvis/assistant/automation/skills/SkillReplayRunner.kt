package com.jarvis.assistant.automation.skills

import android.content.Context
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.vision.TaskActionResult
import com.jarvis.assistant.vision.VisualTaskOrchestrator

/**
 * Abstraction over UI action execution so [SkillReplayRunner] drives real actions through
 * [VisualTaskOrchestrator] in production while remaining deterministically testable in JVM and
 * instrumented tests.
 */
interface SkillActionExecutor {
    suspend fun execute(action: SkillAction, taskGoal: String): TaskActionResult
}

class VisualOrchestratorSkillActionExecutor(
    private val context: Context,
    private val orchestrator: VisualTaskOrchestrator = VisualTaskOrchestrator.getInstance(),
    private val appLauncher: suspend (String, Int?) -> Boolean = { appName, appNumber ->
        AppLauncher.launchApp(context, appName, appNumber)
    }
) : SkillActionExecutor {
    override suspend fun execute(action: SkillAction, taskGoal: String): TaskActionResult {
        return when (action.verb) {
            SkillActionVerb.OPEN_APP -> {
                val launched = AgentTaskEngine.executeUiMutation("skill-open-app:${action.appName}") {
                    appLauncher(action.appName, action.appNumber)
                }
                if (!launched) {
                    TaskActionResult(false, "Could not launch app '${action.appName}'.", verified = false)
                } else {
                    val wait = orchestrator.waitForUiState(
                        expectedPackage = action.expectedPackage.takeIf { it.isNotBlank() },
                        timeoutMs = 8_000L
                    )
                    val summary = orchestrator.inspectScreen(waitForContent = false)
                    TaskActionResult(
                        success = true,
                        message = "Launched '${action.appName}'.",
                        currentStateSummary = summary,
                        verified = wait.ready
                    )
                }
            }
            SkillActionVerb.CLICK -> orchestrator.handleClick(
                targetName = action.targetName,
                elementId = action.elementId,
                description = action.description,
                isToggle = action.isToggle,
                x = action.x,
                y = action.y,
                taskGoal = taskGoal
            )
            SkillActionVerb.TYPE -> orchestrator.handleType(
                text = action.text,
                targetInputName = action.targetName.takeIf { it.isNotBlank() },
                submit = action.submit,
                x = action.x,
                y = action.y
            )
            SkillActionVerb.SCROLL -> orchestrator.handleScroll(
                direction = action.direction,
                distance = action.distance
            )
            SkillActionVerb.KEY -> orchestrator.handleKey(key = action.key)
        }
    }
}

/**
 * Checks saved procedural skills before running full screen exploration, replays matched sequences
 * step-by-step, and marks confidence/staleness cleanly so callers can fall back to exploration.
 */
object SkillReplayRunner {

    sealed class ReplayOutcome {
        data object NoMatchingSkill : ReplayOutcome()
        data class ReplayedSuccessfully(
            val skill: AutomationSkill,
            val similarity: Float,
            val executedSteps: Int,
            val lastResult: TaskActionResult
        ) : ReplayOutcome()

        data class FallbackRequired(
            val skill: AutomationSkill,
            val updatedSkill: AutomationSkill?,
            val failedStepIndex: Int,
            val reason: String,
            val lastSummary: String = ""
        ) : ReplayOutcome()
    }

    suspend fun tryReplayMatchingSkill(
        goal: String,
        targetPackage: String?,
        store: AutomationSkillStore,
        executor: SkillActionExecutor,
        threshold: Float = AutomationSkill.DEFAULT_MATCH_THRESHOLD
    ): ReplayOutcome {
        val candidate = store.findBestMatch(goal = goal, targetPackage = targetPackage, threshold = threshold)
            ?: return ReplayOutcome.NoMatchingSkill

        val skill = candidate.skill
        AgentTaskEngine.updateActivity(
            "Replaying saved skill '${skill.goalDescription}' (${skill.actions.size} steps)",
            AgentTaskEngine.State.ACTING
        )

        var lastResult = TaskActionResult(true, "")
        for ((index, action) in skill.actions.withIndex()) {
            if (AgentTaskEngine.isCancelled()) {
                val updated = store.recordFailure(skill.id, uiChanged = false)
                return ReplayOutcome.FallbackRequired(
                    skill = skill,
                    updatedSkill = updated,
                    failedStepIndex = index,
                    reason = "Skill replay cancelled at step ${index + 1}.",
                    lastSummary = lastResult.currentStateSummary
                )
            }
            val stepResult = try {
                executor.execute(action, goal)
            } catch (t: Throwable) {
                TaskActionResult(false, t.message ?: "Skill step failed with exception", verified = false)
            }
            lastResult = stepResult
            AgentTaskEngine.recordVerifiedStep(
                "skill:${action.verb.name.lowercase()}",
                stepResult.message,
                stepResult.verified ?: stepResult.success
            )
            if (!stepResult.success || stepResult.requiresUserConfirmation) {
                val uiChanged = isUiStructureMismatch(stepResult.message)
                val updated = store.recordFailure(skill.id, uiChanged = uiChanged)
                AgentTaskEngine.updateActivity(
                    "Saved skill step ${index + 1} failed (${stepResult.message}); falling back to normal exploration.",
                    AgentTaskEngine.State.REPLANNING
                )
                return ReplayOutcome.FallbackRequired(
                    skill = skill,
                    updatedSkill = updated,
                    failedStepIndex = index,
                    reason = stepResult.message,
                    lastSummary = stepResult.currentStateSummary
                )
            }
        }

        val updated = store.recordSuccess(skill.id) ?: skill
        return ReplayOutcome.ReplayedSuccessfully(
            skill = updated,
            similarity = candidate.similarity,
            executedSteps = skill.actions.size,
            lastResult = lastResult
        )
    }

    internal fun isUiStructureMismatch(message: String): Boolean {
        val lower = message.lowercase()
        return listOf(
            "could not find",
            "not found",
            "not visible",
            "not exposed",
            "could not locate",
            "could not uniquely identify",
            "ambiguous",
            "does not match",
            "no page input box"
        ).any(lower::contains)
    }
}

/**
 * Tracks verified UI/app steps executed during an autonomous task so non-trivial (>= 2 step)
 * successes automatically persist as reusable [AutomationSkill] entries upon verified completion.
 */
object SkillSessionTracker {

    private val lock = Any()
    private var activeGoal: String = ""
    private var activePackage: String = ""
    private val recordedActions = mutableListOf<SkillAction>()

    fun startSession(goal: String, targetPackage: String = "") = synchronized(lock) {
        activeGoal = goal.trim()
        activePackage = targetPackage.trim().lowercase()
        recordedActions.clear()
    }

    fun updateTargetPackage(pkg: String?) = synchronized(lock) {
        val clean = pkg?.trim()?.lowercase().orEmpty()
        if (clean.isNotBlank() && activePackage.isBlank()) {
            activePackage = clean
        }
    }

    fun recordToolAction(
        toolName: String,
        args: org.json.JSONObject,
        foregroundPackage: String?,
        succeeded: Boolean
    ) = synchronized(lock) {
        if (!succeeded || activeGoal.isBlank()) return@synchronized
        val pkg = foregroundPackage?.trim()?.lowercase().orEmpty()
        if (pkg.isNotBlank() && !pkg.contains("jarvis.assistant")) {
            activePackage = pkg
        }
        val action = SkillAction.fromToolCall(toolName, args, pkg) ?: return@synchronized
        // Avoid duplicating consecutive identical actions (e.g., accidental repeated inspect/click)
        if (recordedActions.lastOrNull() != action) {
            recordedActions += action
        }
    }

    fun recordDirectAction(action: SkillAction, foregroundPackage: String? = null) = synchronized(lock) {
        val pkg = foregroundPackage?.trim()?.lowercase().orEmpty()
        if (pkg.isNotBlank() && activePackage.isBlank()) activePackage = pkg
        if (recordedActions.lastOrNull() != action) {
            recordedActions += action
        }
    }

    fun snapshotActions(): List<SkillAction> = synchronized(lock) { recordedActions.toList() }

    fun saveIfNonTrivial(
        store: AutomationSkillStore,
        goalOverride: String? = null,
        packageOverride: String? = null
    ): AutomationSkillStore.SaveSkillOutcome = synchronized(lock) {
        val goal = goalOverride?.trim()?.takeIf { it.isNotBlank() } ?: activeGoal
        val pkg = packageOverride?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: activePackage.ifBlank { recordedActions.lastOrNull { it.expectedPackage.isNotBlank() }?.expectedPackage.orEmpty() }
        val actionsCopy = recordedActions.toList()
        val outcome = store.saveOrUpdateSkill(pkg, goal, actionsCopy)
        if (outcome is AutomationSkillStore.SaveSkillOutcome.Saved ||
            outcome is AutomationSkillStore.SaveSkillOutcome.Updated
        ) {
            recordedActions.clear()
            activeGoal = ""
            activePackage = ""
        }
        outcome
    }

    fun clear() = synchronized(lock) {
        activeGoal = ""
        activePackage = ""
        recordedActions.clear()
    }
}
