package com.jarvis.assistant.automation.agent

import com.jarvis.assistant.remote.RemoteTaskOutcome
import org.json.JSONArray
import org.json.JSONObject

/**
 * Structured representation of one independently executable sub-task decomposed from a
 * compound user request prior to execution.
 */
data class PlannedSubTask(
    val id: String,
    val index: Int,
    val goal: String,
    val toolName: String = "",
    val toolArgs: JSONObject = JSONObject(),
    val requiresSensitiveAuth: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("index", index)
        put("step_number", index + 1)
        put("goal", goal)
        if (toolName.isNotBlank()) put("tool_name", toolName)
        if (toolArgs.length() > 0) put("args", toolArgs)
        put("requires_sensitive_auth", requiresSensitiveAuth)
    }
}

/** Per-sub-task execution result recorded sequentially on top of [AgentTaskEngine]. */
data class SubTaskOutcome(
    val stepIndex: Int,
    val subTaskId: String,
    val goal: String,
    val toolName: String,
    val success: Boolean,
    val blockedByOwnerGate: Boolean = false,
    val summary: String,
    val error: String? = null,
    val durationMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("step_index", stepIndex)
        put("step_number", stepIndex + 1)
        put("sub_task_id", subTaskId)
        put("goal", goal)
        if (toolName.isNotBlank()) put("tool_name", toolName)
        put("success", success)
        put("blocked_by_owner_gate", blockedByOwnerGate)
        put("summary", summary)
        if (!error.isNullOrBlank()) put("error", error)
        put("duration_ms", durationMs)
    }
}

/**
 * Combined outcome of executing an ordered sub-task plan via `plan_and_execute`.
 * Converts cleanly into [RemoteTaskOutcome] for Telegram/background replies so the owner
 * receives one honest combined summary instead of per-sub-task spam.
 */
data class DelegatedPlanOutcome(
    val parentGoal: String,
    val channel: String,
    val failurePolicy: String,
    val totalSubTasks: Int,
    val succeededCount: Int,
    val failedCount: Int,
    val blockedCount: Int,
    val outcomes: List<SubTaskOutcome>,
    val finalSummary: String
) {
    val allSucceeded: Boolean
        get() = totalSubTasks > 0 && failedCount == 0 && blockedCount == 0 && succeededCount == totalSubTasks

    val partialSuccess: Boolean
        get() = succeededCount > 0 && !allSucceeded

    fun toRemoteTaskOutcome(): RemoteTaskOutcome {
        val completedPart = outcomes
            .filter { it.success }
            .joinToString("; ") { "${it.stepIndex + 1}. ${it.goal}: ${it.summary}" }
            .ifBlank { outcomes.joinToString("; ") { "${it.stepIndex + 1}. ${it.goal}" } }

        val errorPart = outcomes
            .filter { !it.success }
            .joinToString("; ") { o ->
                val tag = if (o.blockedByOwnerGate) "Blocked (owner verification required)" else "Failed"
                val detail = o.error?.takeIf { it.isNotBlank() } ?: o.summary
                "Step ${o.stepIndex + 1} (${o.toolName.ifBlank { o.goal }}) $tag: $detail"
            }

        return RemoteTaskOutcome(
            success = allSucceeded,
            steps = outcomes.size,
            whatChanged = completedPart.take(360),
            errors = errorPart.take(400),
            rawText = finalSummary
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("success", allSucceeded)
        put("partial_success", partialSuccess)
        put("goal", parentGoal)
        put("channel", channel)
        put("failure_policy", failurePolicy)
        put("total_subtasks", totalSubTasks)
        put("succeeded_count", succeededCount)
        put("failed_count", failedCount)
        put("blocked_count", blockedCount)
        put("suppress_intermediate_announcements", true)
        put("final_summary", finalSummary)
        put("summary", finalSummary)
        put("message", finalSummary)
        put("outcomes", JSONArray().apply { outcomes.forEach { put(it.toJson()) } })
    }
}
