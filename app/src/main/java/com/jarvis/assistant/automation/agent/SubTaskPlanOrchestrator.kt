package com.jarvis.assistant.automation.agent

import android.content.Context
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Orchestrates complex multi-goal requests on top of the existing [AgentTaskEngine].
 *
 * Failure policy (`continue_and_report`):
 * - Each sub-task is an independent discrete goal executed sequentially so foreground UI/accessibility
 *   never collides.
 * - On non-fatal failure OR strict-owner-gate rejection of one sub-task, that step is marked failed/blocked
 *   in [AgentTaskEngine] and recorded in [SubTaskOutcome], and execution CONTINUES with the remaining
 *   non-blocked sub-tasks.
 * - Sensitive sub-tasks (`strictOwnerTools` / `requiresSensitiveAuth`) NEVER bypass `strictOwnerCheck`
 *   and are NEVER silently marked complete or skipped as success.
 * - Produces ONE combined [DelegatedPlanOutcome] (and converts cleanly to `RemoteTaskOutcome`).
 */
object SubTaskPlanOrchestrator {

    const val FAILURE_POLICY_CONTINUE_AND_REPORT = "continue_and_report"

    suspend fun execute(
        goal: String,
        explicitSubTasks: JSONArray? = null,
        channel: String = "voice",
        strictOwnerTools: Set<String> = SubTaskPlanParser.DEFAULT_SENSITIVE_TOOLS,
        strictOwnerCheck: (toolName: String) -> Boolean,
        engineScopePrefix: String = "plan-and-execute",
        subTaskExecutor: suspend (PlannedSubTask) -> JSONObject
    ): DelegatedPlanOutcome {
        val parsed = SubTaskPlanParser.parseSubTasks(
            goal = goal,
            explicitSubTasksJson = explicitSubTasks,
            sensitiveToolNames = strictOwnerTools
        )
        if (parsed.isFailure) {
            val err = parsed.exceptionOrNull()?.message ?: "Unable to plan sub-tasks for '$goal'."
            return DelegatedPlanOutcome(
                parentGoal = goal,
                channel = channel,
                failurePolicy = FAILURE_POLICY_CONTINUE_AND_REPORT,
                totalSubTasks = 0,
                succeededCount = 0,
                failedCount = 1,
                blockedCount = 0,
                outcomes = emptyList(),
                finalSummary = err
            )
        }

        val subTasks = parsed.getOrThrow()
        val outcomes = ArrayList<SubTaskOutcome>(subTasks.size)

        for (subTask in subTasks) {
            if (AgentTaskEngine.isCancelled()) {
                outcomes += SubTaskOutcome(
                    stepIndex = subTask.index,
                    subTaskId = subTask.id,
                    goal = subTask.goal,
                    toolName = subTask.toolName,
                    success = false,
                    blockedByOwnerGate = false,
                    summary = "Cancelled before starting",
                    error = "Parent plan cancelled by owner"
                )
                continue
            }

            val startMs = System.currentTimeMillis()
            val effectiveTool = subTask.toolName.ifBlank {
                SubTaskPlanParser.inferToolAndArgsForClause(subTask.goal).first
            }

            // Execute each sub-task on top of the existing AgentTaskEngine
            AgentTaskEngine.begin(subTask.goal, scope = "$engineScopePrefix-subtask-${subTask.index + 1}")
            AgentTaskEngine.updateActivity(
                "Sub-task ${subTask.index + 1}/${subTasks.size}: ${subTask.goal}",
                AgentTaskEngine.State.ACTING
            )

            // Non-bypassable sensitive tool check before any execution
            val requiresSensitiveGate = subTask.requiresSensitiveAuth ||
                (effectiveTool.isNotBlank() && effectiveTool in strictOwnerTools)
            if (requiresSensitiveGate && !strictOwnerCheck(effectiveTool.ifBlank { subTask.toolName })) {
                val reason = "Sensitive sub-task '${effectiveTool.ifBlank { subTask.goal }}' blocked: owner voice verification required."
                AgentTaskEngine.failCurrentStep(reason, blocked = true)
                AgentTaskEngine.finish(AgentTaskEngine.State.BLOCKED, reason)
                outcomes += SubTaskOutcome(
                    stepIndex = subTask.index,
                    subTaskId = subTask.id,
                    goal = subTask.goal,
                    toolName = effectiveTool,
                    success = false,
                    blockedByOwnerGate = true,
                    summary = reason,
                    error = reason,
                    durationMs = System.currentTimeMillis() - startMs
                )
                continue
            }

            val rawResponse = try {
                subTaskExecutor(subTask)
            } catch (c: CancellationException) {
                AgentTaskEngine.requestCancellation()
                throw c
            } catch (t: Throwable) {
                JSONObject()
                    .put("success", false)
                    .put("message", t.message ?: "Sub-task failed with ${t.javaClass.simpleName}")
            }

            val blockedByResponse = rawResponse.optBoolean("blocked_by_owner_gate", false)
            val ok = !blockedByResponse && rawResponse.optBoolean("success", true) && !rawResponse.has("error")
            val msg = rawResponse.optString("message", "").ifBlank {
                rawResponse.optString("error", if (ok) "Completed sub-task." else "Sub-task failed.")
            }

            if (ok) {
                AgentTaskEngine.recordAction(effectiveTool.ifBlank { "sub_task" }, msg, verified = true)
                AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.VERIFIED_GOAL, msg)
                AgentTaskEngine.finish(AgentTaskEngine.State.COMPLETED)
                outcomes += SubTaskOutcome(
                    stepIndex = subTask.index,
                    subTaskId = subTask.id,
                    goal = subTask.goal,
                    toolName = effectiveTool,
                    success = true,
                    blockedByOwnerGate = false,
                    summary = msg,
                    error = null,
                    durationMs = System.currentTimeMillis() - startMs
                )
            } else if (blockedByResponse) {
                AgentTaskEngine.failCurrentStep(msg, blocked = true)
                AgentTaskEngine.finish(AgentTaskEngine.State.BLOCKED, msg)
                outcomes += SubTaskOutcome(
                    stepIndex = subTask.index,
                    subTaskId = subTask.id,
                    goal = subTask.goal,
                    toolName = effectiveTool,
                    success = false,
                    blockedByOwnerGate = true,
                    summary = msg,
                    error = msg,
                    durationMs = System.currentTimeMillis() - startMs
                )
            } else {
                AgentTaskEngine.failCurrentStep(msg, blocked = false)
                AgentTaskEngine.finish(AgentTaskEngine.State.FAILED, msg)
                outcomes += SubTaskOutcome(
                    stepIndex = subTask.index,
                    subTaskId = subTask.id,
                    goal = subTask.goal,
                    toolName = effectiveTool,
                    success = false,
                    blockedByOwnerGate = false,
                    summary = msg,
                    error = msg,
                    durationMs = System.currentTimeMillis() - startMs
                )
            }
        }

        val succeededCount = outcomes.count { it.success }
        val blockedCount = outcomes.count { !it.success && it.blockedByOwnerGate }
        val failedCount = outcomes.count { !it.success && !it.blockedByOwnerGate }
        val finalSummary = SubTaskPlanParser.buildFinalSummary(goal, outcomes)

        return DelegatedPlanOutcome(
            parentGoal = goal,
            channel = channel,
            failurePolicy = FAILURE_POLICY_CONTINUE_AND_REPORT,
            totalSubTasks = outcomes.size,
            succeededCount = succeededCount,
            failedCount = failedCount,
            blockedCount = blockedCount,
            outcomes = outcomes,
            finalSummary = finalSummary
        )
    }

    /**
     * Convenience executor adapter that resolves an unspecified `toolName` sub-task through the
     * existing [AutonomousToolPlanner] before executing each planned step via [singleToolRunner].
     */
    suspend fun executeWithAutonomousFallback(
        ctx: Context,
        subTask: PlannedSubTask,
        strictOwnerTools: Set<String>,
        strictOwnerCheck: (toolName: String) -> Boolean,
        singleToolRunner: suspend (toolName: String, args: JSONObject) -> JSONObject
    ): JSONObject {
        if (subTask.toolName.isNotBlank()) {
            if (subTask.toolName in strictOwnerTools && !strictOwnerCheck(subTask.toolName)) {
                return JSONObject()
                    .put("success", false)
                    .put("blocked_by_owner_gate", true)
                    .put("message", "Strict owner authorization rejected '${subTask.toolName}'.")
            }
            return singleToolRunner(subTask.toolName, subTask.toolArgs)
        }

        val plan = AutonomousToolPlanner.plan(ctx, subTask.goal)
        if (!plan.blockedReason.isNullOrBlank() && plan.steps.isEmpty()) {
            return JSONObject().put("success", false).put("message", plan.blockedReason)
        }
        val runOutcome = AutonomousToolPlanner.executePlan(ctx, plan) { stepTool, stepArgs ->
            if (stepTool in strictOwnerTools && !strictOwnerCheck(stepTool)) {
                JSONObject()
                    .put("success", false)
                    .put("blocked_by_owner_gate", true)
                    .put("message", "Strict owner authorization rejected '$stepTool' during autonomous sub-task.")
            } else {
                singleToolRunner(stepTool, stepArgs)
            }
        }
        val wasBlocked = runOutcome.executedSteps.any { it.response.optBoolean("blocked_by_owner_gate", false) }
        return JSONObject().apply {
            put("success", runOutcome.completed)
            if (wasBlocked) put("blocked_by_owner_gate", true)
            put("message", runOutcome.finalMessage)
            put("steps_executed", runOutcome.executedSteps.size)
        }
    }
}
