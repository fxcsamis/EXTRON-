package com.jarvis.assistant.automation.tools

import org.json.JSONArray
import org.json.JSONObject

/**
 * Sequential multi-tool-call batch executor.
 *
 * Enforces:
 * - Ordered sequential execution up to [MAX_BATCH_SIZE] (5) calls per turn.
 * - Per-call `strictOwnerCheck` BEFORE each individual call so benign steps earlier in a batch
 *   never bypass sensitive tool authorization for later steps.
 * - Early exit on the first failing or blocked call, returning exact failing index, tool name,
 *   reason, and count of completed calls.
 */
object ToolBatchExecutor {

    const val MAX_BATCH_SIZE = 5
    const val BATCH_TOOL_NAME = "execute_tool_batch"

    data class BatchToolCall(
        val callId: String,
        val name: String,
        val args: JSONObject
    )

    data class BatchStepResult(
        val stepIndex: Int,
        val callId: String,
        val toolName: String,
        val result: JSONObject,
        val success: Boolean,
        val skipped: Boolean = false
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("step_index", stepIndex)
            put("step_number", stepIndex + 1)
            put("call_id", callId)
            put("tool_name", toolName)
            put("success", success)
            put("skipped", skipped)
            put("result", result)
        }
    }

    data class BatchExecutionReport(
        val totalRequested: Int,
        val executedCount: Int,
        val succeededCount: Int,
        val allSucceeded: Boolean,
        val stoppedEarly: Boolean,
        val failedStepIndex: Int? = null,
        val failedToolName: String? = null,
        val failureReason: String? = null,
        val stepResults: List<BatchStepResult>
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("success", allSucceeded)
            put("total_requested", totalRequested)
            put("executed_count", executedCount)
            put("completed_count", succeededCount)
            put("stopped_early", stoppedEarly)
            if (failedStepIndex != null) {
                put("failed_step_index", failedStepIndex)
                put("failed_step_number", failedStepIndex + 1)
            }
            if (!failedToolName.isNullOrBlank()) put("failed_tool", failedToolName)
            if (!failureReason.isNullOrBlank()) put("failure_reason", failureReason)
            put("message", buildSummaryMessage())
            put("results", JSONArray().apply { stepResults.forEach { put(it.toJson()) } })
        }

        private fun buildSummaryMessage(): String = when {
            allSucceeded -> "Executed all $succeededCount/$totalRequested batched tool call(s) successfully."
            failedStepIndex != null && !failedToolName.isNullOrBlank() ->
                "Batch stopped early at step ${failedStepIndex + 1} ($failedToolName): ${failureReason ?: "failed"} ($succeededCount completed)."
            else -> failureReason ?: "Batch execution failed."
        }
    }

    fun parseCallsFromArgs(args: JSONObject): Result<List<BatchToolCall>> {
        val arr = args.optJSONArray("calls")
            ?: return Result.failure(IllegalArgumentException("Missing 'calls' array for execute_tool_batch."))
        if (arr.length() == 0) {
            return Result.failure(IllegalArgumentException("Batch 'calls' array cannot be empty."))
        }
        val parsed = ArrayList<BatchToolCall>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
                ?: return Result.failure(IllegalArgumentException("Batch item at index $i must be a JSON object."))
            val name = obj.optString("name", "").trim()
            if (name.isBlank()) {
                return Result.failure(IllegalArgumentException("Batch item at index $i is missing a tool 'name'."))
            }
            val callArgs = obj.optJSONObject("args") ?: JSONObject()
            val callId = obj.optString("id", "").ifBlank { "batch_${i + 1}_$name" }
            parsed += BatchToolCall(callId = callId, name = name, args = callArgs)
        }
        return Result.success(parsed)
    }

    suspend fun executeBatch(
        calls: List<BatchToolCall>,
        strictOwnerTools: Set<String>,
        strictOwnerCheck: (toolName: String) -> Boolean,
        callExecutor: suspend (BatchToolCall) -> JSONObject
    ): BatchExecutionReport {
        if (calls.isEmpty()) {
            return BatchExecutionReport(
                totalRequested = 0,
                executedCount = 0,
                succeededCount = 0,
                allSucceeded = false,
                stoppedEarly = false,
                failedStepIndex = 0,
                failureReason = "Batch must contain at least 1 tool call.",
                stepResults = emptyList()
            )
        }
        if (calls.size > MAX_BATCH_SIZE) {
            return BatchExecutionReport(
                totalRequested = calls.size,
                executedCount = 0,
                succeededCount = 0,
                allSucceeded = false,
                stoppedEarly = true,
                failedStepIndex = 0,
                failedToolName = calls.first().name,
                failureReason = "Batch size ${calls.size} exceeds maximum limit of $MAX_BATCH_SIZE calls per turn.",
                stepResults = emptyList()
            )
        }

        val results = mutableListOf<BatchStepResult>()
        var executedCount = 0
        var succeededCount = 0

        for ((index, call) in calls.withIndex()) {
            if (call.name.isBlank()) {
                val reason = "Empty tool name at batch step ${index + 1}."
                results += BatchStepResult(
                    stepIndex = index,
                    callId = call.callId,
                    toolName = call.name,
                    result = JSONObject().put("success", false).put("message", reason),
                    success = false
                )
                return BatchExecutionReport(
                    totalRequested = calls.size,
                    executedCount = executedCount,
                    succeededCount = succeededCount,
                    allSucceeded = false,
                    stoppedEarly = true,
                    failedStepIndex = index,
                    failedToolName = call.name,
                    failureReason = reason,
                    stepResults = results
                )
            }

            if (call.name == BATCH_TOOL_NAME) {
                val reason = "Nested $BATCH_TOOL_NAME is not allowed inside a batch."
                results += BatchStepResult(
                    stepIndex = index,
                    callId = call.callId,
                    toolName = call.name,
                    result = JSONObject().put("success", false).put("message", reason),
                    success = false
                )
                return BatchExecutionReport(
                    totalRequested = calls.size,
                    executedCount = executedCount,
                    succeededCount = succeededCount,
                    allSucceeded = false,
                    stoppedEarly = true,
                    failedStepIndex = index,
                    failedToolName = call.name,
                    failureReason = reason,
                    stepResults = results
                )
            }

            if (call.name in strictOwnerTools && !strictOwnerCheck(call.name)) {
                val reason = "Strict owner authorization rejected sensitive tool '${call.name}' at step ${index + 1}."
                val blockedJson = JSONObject()
                    .put("success", false)
                    .put("verified", false)
                    .put("blocked_by_owner_gate", true)
                    .put("message", reason)
                results += BatchStepResult(
                    stepIndex = index,
                    callId = call.callId,
                    toolName = call.name,
                    result = blockedJson,
                    success = false
                )
                return BatchExecutionReport(
                    totalRequested = calls.size,
                    executedCount = executedCount,
                    succeededCount = succeededCount,
                    allSucceeded = false,
                    stoppedEarly = true,
                    failedStepIndex = index,
                    failedToolName = call.name,
                    failureReason = reason,
                    stepResults = results
                )
            }

            executedCount++
            val callResult = try {
                callExecutor(call)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                JSONObject()
                    .put("success", false)
                    .put("message", e.message ?: "Tool execution failed with ${e.javaClass.simpleName}")
            }

            val ok = callResult.optBoolean("success", true) && !callResult.has("error")
            results += BatchStepResult(
                stepIndex = index,
                callId = call.callId,
                toolName = call.name,
                result = callResult,
                success = ok
            )

            if (!ok) {
                val reason = callResult.optString("message", "").ifBlank {
                    callResult.optString("error", "Step ${index + 1} (${call.name}) failed")
                }
                return BatchExecutionReport(
                    totalRequested = calls.size,
                    executedCount = executedCount,
                    succeededCount = succeededCount,
                    allSucceeded = false,
                    stoppedEarly = true,
                    failedStepIndex = index,
                    failedToolName = call.name,
                    failureReason = reason,
                    stepResults = results
                )
            }

            succeededCount++
        }

        return BatchExecutionReport(
            totalRequested = calls.size,
            executedCount = executedCount,
            succeededCount = succeededCount,
            allSucceeded = true,
            stoppedEarly = false,
            stepResults = results
        )
    }
}
