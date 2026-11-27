package com.jarvis.assistant.automation.agent

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure parser, deterministic clause splitter, validation gate, and combined summary formatter
 * for `plan_and_execute`.
 */
object SubTaskPlanParser {

    const val PLAN_AND_EXECUTE_TOOL = "plan_and_execute"
    const val MAX_SUBTASKS = 8

    val DEFAULT_SENSITIVE_TOOLS: Set<String> = setOf(
        "send_sms", "read_sms", "read_call_log", "add_contact", "call_control",
        "file_manager", "send_file_to_telegram", "permission_center", "unlock_phone", "unlock_app",
        "vault_list", "open_vault", "shizuku", "grant_shizuku_access", "deny_shizuku_access",
        "shizuku_system_control", "shizuku_app_intelligence", "shizuku_permissions_audit",
        "shizuku_hardware_battery", "shizuku_storage_network", "shizuku_diagnostics_ui_media",
        "shizuku_automation", "run_remote_command",
        "gaming_app_freeze", "gaming_command_center"
    )

    private val ACTION_VERB_LEAD = Regex(
        "^(?:check|read|open|launch|close|send|text|message|call|dial|set|adjust|turn|toggle|switch|" +
            "enable|disable|mute|unmute|lock|unlock|remember|save|search|find|list|inspect|play|pause|" +
            "update|clear|delete|show|tell|summarize|verify|run|take|start|stop|increase|decrease|raise|lower|" +
            "খোলো|খুলে|চালু|বন্ধ|পাঠাও|দেখো|দেখাও|চেক|সেট|কমাও|বাড়াও|লক|আনলক)\\b",
        RegexOption.IGNORE_CASE
    )

    private val SOCIAL_APPS = mapOf(
        "whatsapp" to "whatsapp",
        "messenger" to "messenger",
        "instagram" to "instagram",
        "telegram" to "telegram",
        "facebook" to "facebook",
        "twitter" to "twitter",
        "x" to "twitter"
    )

    /**
     * Parses an ordered sub-task plan from explicit `subtasks` JSONArray (when provided by the LLM)
     * or by deterministically splitting a compound `goal` string into discrete sub-tasks.
     */
    fun parseSubTasks(
        goal: String,
        explicitSubTasksJson: JSONArray? = null,
        sensitiveToolNames: Set<String> = DEFAULT_SENSITIVE_TOOLS
    ): Result<List<PlannedSubTask>> {
        val cleanGoal = goal.trim()
        val sensitiveNormalized = sensitiveToolNames.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

        if (explicitSubTasksJson != null) {
            if (explicitSubTasksJson.length() == 0) {
                if (cleanGoal.isBlank()) {
                    return Result.failure(IllegalArgumentException("plan_and_execute requires a non-empty 'goal' or 'subtasks' list."))
                }
            } else {
                if (explicitSubTasksJson.length() > MAX_SUBTASKS) {
                    return Result.failure(
                        IllegalArgumentException("Too many sub-tasks (${explicitSubTasksJson.length()}). Maximum allowed is $MAX_SUBTASKS.")
                    )
                }
                val parsed = ArrayList<PlannedSubTask>(explicitSubTasksJson.length())
                for (i in 0 until explicitSubTasksJson.length()) {
                    val item = explicitSubTasksJson.optJSONObject(i)
                        ?: return Result.failure(IllegalArgumentException("Sub-task at index $i must be a JSON object."))
                    val subGoal = item.optString("goal", "").trim()
                    if (subGoal.isBlank()) {
                        return Result.failure(IllegalArgumentException("Sub-task at index $i is missing a non-empty 'goal'."))
                    }
                    val rawTool = item.optString("tool_name", "").ifBlank { item.optString("tool", "") }.trim()
                    val rawArgs = item.optJSONObject("args") ?: JSONObject()
                    val (resolvedTool, resolvedArgs) = if (rawTool.isNotBlank()) {
                        rawTool to rawArgs
                    } else {
                        inferToolAndArgsForClause(subGoal)
                    }
                    if (resolvedTool.equals(PLAN_AND_EXECUTE_TOOL, ignoreCase = true)) {
                        return Result.failure(IllegalArgumentException("Recursive '$PLAN_AND_EXECUTE_TOOL' inside sub-tasks is not allowed."))
                    }
                    val sensitive = resolvedTool.lowercase(Locale.ROOT) in sensitiveNormalized
                    parsed += PlannedSubTask(
                        id = item.optString("id", "").ifBlank { "subtask_${i + 1}" },
                        index = i,
                        goal = subGoal,
                        toolName = resolvedTool,
                        toolArgs = resolvedArgs,
                        requiresSensitiveAuth = sensitive
                    )
                }
                return Result.success(parsed)
            }
        }

        if (cleanGoal.isBlank()) {
            return Result.failure(IllegalArgumentException("Missing 'goal' for plan_and_execute."))
        }

        val clauses = splitGoalIntoClauses(cleanGoal)
        if (clauses.isEmpty()) {
            return Result.failure(IllegalArgumentException("Could not extract any executable sub-tasks from goal."))
        }
        if (clauses.size > MAX_SUBTASKS) {
            return Result.failure(
                IllegalArgumentException("Decomposed ${clauses.size} sub-tasks, which exceeds maximum limit of $MAX_SUBTASKS.")
            )
        }

        val tasks = clauses.mapIndexed { index, clause ->
            val (inferredTool, inferredArgs) = inferToolAndArgsForClause(clause)
            val sensitive = inferredTool.lowercase(Locale.ROOT) in sensitiveNormalized
            PlannedSubTask(
                id = "subtask_${index + 1}",
                index = index,
                goal = clause,
                toolName = inferredTool,
                toolArgs = inferredArgs,
                requiresSensitiveAuth = sensitive
            )
        }
        return Result.success(tasks)
    }

    /**
     * Deterministically splits a compound user request into ordered discrete sub-task clauses.
     * Avoids splitting noun conjunctions like "Tom and Jerry".
     */
    fun splitGoalIntoClauses(goal: String): List<String> {
        val cleaned = goal.trim()
            .replace(Regex("(?i)^(?:please|kindly|arkitak[,:]?)\\s+"), "")
            .trim()
        if (cleaned.isBlank()) return emptyList()

        // First split on explicit sequential separators
        val primaryParts = cleaned.split(Regex("\\s*(?:;|\\r?\\n|,\\s*then\\s+|\\band\\s+then\\b|\\bthen\\b|\\bতারপর\\b|\\bএবং\\b)\\s*", RegexOption.IGNORE_CASE))
            .map { stripLeadingOrdinal(it) }
            .filter { it.isNotBlank() }

        val finalClauses = mutableListOf<String>()
        for (part in primaryParts) {
            // Handle comma-separated lists of imperative actions (e.g. "mute volume, set brightness 50, lock phone")
            val commaSplit = if (part.contains(",") && part.split(",").count { ACTION_VERB_LEAD.containsMatchIn(it.trim()) } >= 2) {
                part.split(",").map { stripLeadingOrdinal(it) }.filter { it.isNotBlank() }
            } else {
                listOf(part)
            }

            for (segment in commaSplit) {
                val andSplits = splitImperativeAnd(segment)
                finalClauses.addAll(andSplits)
            }
        }

        // Expand multi-app social unread summary (e.g. "check unread messages on WhatsApp, Messenger and Instagram")
        if (finalClauses.size == 1 && isMultiSocialUnreadClause(finalClauses.first())) {
            val apps = SOCIAL_APPS.entries
                .filter { (key, _) -> Regex("\\b${Regex.escape(key)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(finalClauses.first()) }
                .map { it.value }
                .distinct()
            if (apps.size >= 2) {
                return apps.map { app -> "Check unread messages on ${app.replaceFirstChar { it.uppercase(Locale.ROOT) }}" }
            }
        }

        return finalClauses.distinct()
    }

    private fun isMultiSocialUnreadClause(clause: String): Boolean {
        val l = clause.lowercase(Locale.ROOT)
        return l.contains("unread") || l.contains("messages") || l.contains("message") || l.contains("notun sms")
    }

    private fun splitImperativeAnd(segment: String): List<String> {
        val match = Regex("\\s+(?:and|&)\\s+", RegexOption.IGNORE_CASE).find(segment) ?: return listOf(segment)
        val left = segment.substring(0, match.range.first).trim()
        val right = segment.substring(match.range.last + 1).trim()
        if (left.isBlank() || right.isBlank()) return listOf(segment)
        return if (ACTION_VERB_LEAD.containsMatchIn(right)) {
            listOf(left) + splitImperativeAnd(right)
        } else {
            listOf(segment)
        }
    }

    private fun stripLeadingOrdinal(raw: String): String =
        raw.trim().replace(Regex("^\\s*(?:\\d+[.)]|[-*•])\\s*"), "").trim()

    /**
     * Maps common single sub-task clauses to an existing ARKITAK tool + args so deterministic
     * unit/instrumented tests and direct natural-language decomposition can run cleanly without a hardcoded workflow engine.
     */
    fun inferToolAndArgsForClause(clause: String): Pair<String, JSONObject> {
        val lower = clause.lowercase(Locale.ROOT).trim()

        if (lower.contains("unread") && SOCIAL_APPS.keys.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(lower) }) {
            val matchedApp = SOCIAL_APPS.entries.firstOrNull { Regex("\\b${Regex.escape(it.key)}\\b").containsMatchIn(lower) }?.value
            val args = JSONObject().apply { if (matchedApp != null) put("app", matchedApp) }
            return "read_unread_messages" to args
        }
        if (lower.contains("unread")) {
            return "read_unread_messages" to JSONObject()
        }
        if (lower.contains("send sms") || lower.contains("send text") || Regex("\\bsms\\b").containsMatchIn(lower) && lower.contains("send")) {
            return "send_sms" to JSONObject().put("message", clause)
        }
        if (lower.contains("unlock phone") || lower.contains("unlock the phone") || lower.contains("unlock screen")) {
            return "unlock_phone" to JSONObject()
        }
        if (lower.contains("lock screen") || lower.contains("lock the phone") || lower.contains("lock phone")) {
            return "lock_screen" to JSONObject()
        }
        if (lower.contains("do not disturb") || Regex("\\bdnd\\b").containsMatchIn(lower)) {
            val state = if (lower.contains("off") || lower.contains("disable")) "off" else "on"
            return "do_not_disturb" to JSONObject().put("state", state)
        }
        if (lower.contains("vibrate") || lower.contains("silent") || lower.contains("ringer")) {
            val mode = when {
                lower.contains("vibrate") -> "vibrate"
                lower.contains("silent") || lower.contains("mute") -> "silent"
                else -> "normal"
            }
            return "ringer_mode" to JSONObject().put("mode", mode)
        }
        if (lower.contains("brightness")) {
            val pct = Regex("\\b(\\d{1,3})\\s*%?").find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 100)
            val action = when {
                pct != null -> "set"
                lower.contains("increase") || lower.contains("up") || lower.contains("raise") -> "increase"
                lower.contains("decrease") || lower.contains("down") || lower.contains("lower") -> "decrease"
                else -> "set"
            }
            val args = JSONObject().put("action", action)
            if (pct != null) args.put("percentage", pct)
            return "set_brightness" to args
        }
        if (lower.contains("volume")) {
            val pct = Regex("\\b(\\d{1,3})\\s*%?").find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 100)
            val action = when {
                pct != null -> "set"
                lower.contains("increase") || lower.contains("up") || lower.contains("raise") -> "increase"
                lower.contains("decrease") || lower.contains("down") || lower.contains("lower") || lower.contains("mute") -> "decrease"
                else -> "set"
            }
            val args = JSONObject().put("action", action)
            if (pct != null) args.put("percentage", pct)
            return "set_volume" to args
        }
        if (lower.contains("device status") || lower.contains("battery") || lower.contains("phone status")) {
            return "device_status" to JSONObject()
        }
        if (lower.contains("notifications")) {
            return "notifications_list" to JSONObject()
        }
        if (lower.contains("remember ") || lower.startsWith("save note") || lower.startsWith("note ")) {
            val fact = clause.replace(Regex("^(?i)(?:remember(?:\\s+that)?|save\\s+note|note)\\s+"), "").trim()
            return "remember_fact" to JSONObject().put("fact", fact.ifBlank { clause })
        }
        val openAppMatch = Regex("^(?i)(?:open|launch)\\s+([A-Za-z0-9 ._+-]{2,40})$").find(clause.trim())
        if (openAppMatch != null) {
            return "open_app" to JSONObject().put("app_name", openAppMatch.groupValues[1].trim())
        }
        if (lower.contains("inspect screen") || lower.contains("read screen")) {
            return "inspect_screen" to JSONObject()
        }
        return "" to JSONObject()
    }

    /**
     * Pure summary composer producing ONE combined report covering completed, failed, and
     * owner-gate-blocked sub-tasks without intermediate notification spam.
     */
    fun buildFinalSummary(parentGoal: String, outcomes: List<SubTaskOutcome>): String {
        if (outcomes.isEmpty()) {
            return "No sub-tasks ran for \"$parentGoal\"."
        }
        val total = outcomes.size
        val succeeded = outcomes.count { it.success }
        val blocked = outcomes.count { !it.success && it.blockedByOwnerGate }
        val failed = outcomes.count { !it.success && !it.blockedByOwnerGate }

        val header = when {
            succeeded == total -> "Completed all $total sub-tasks for \"$parentGoal\"."
            blocked > 0 && failed == 0 ->
                "Completed $succeeded of $total sub-tasks ($blocked blocked by owner authorization) for \"$parentGoal\"."
            else ->
                "Completed $succeeded of $total sub-tasks ($failed failed${if (blocked > 0) ", $blocked blocked" else ""}) for \"$parentGoal\"."
        }

        val lines = outcomes.joinToString("\n") { o ->
            val label = o.goal.ifBlank { o.toolName }
            val statusText = when {
                o.success -> "OK - ${o.summary.take(160)}"
                o.blockedByOwnerGate -> "BLOCKED - ${o.error?.take(160) ?: "Requires strict owner voice verification"}"
                else -> "FAILED - ${o.error?.take(160) ?: o.summary.take(160)}"
            }
            "${o.stepIndex + 1}. $label: $statusText"
        }
        return "$header\n$lines"
    }
}
