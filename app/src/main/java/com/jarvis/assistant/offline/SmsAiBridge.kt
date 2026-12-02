package com.jarvis.assistant.offline

import android.content.Context
import com.jarvis.assistant.automation.agent.AutonomousIntelligenceEngine
import com.jarvis.assistant.automation.agent.AutonomousToolPlanner
import com.jarvis.assistant.automation.agent.SubTaskPlanOrchestrator
import com.jarvis.assistant.chat.ChatLlm
import com.arkotak.guardian.agent.GuardianToolRegistry
import com.jarvis.assistant.gaming.GamingTools
import com.jarvis.assistant.lifemonitor.LifeMonitorTools
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.shizuku.ShizukuTool
import com.jarvis.assistant.shizuku.tools.ShizukuSkillTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

/**
 * Complete Two-Way SMS Pipeline Bridge.
 *
 * Works 100% independently of `JarvisConversationService`'s Gemini Live WebSocket:
 * 1. Handles direct offline commands immediately (`OfflineCommands.handle`).
 * 2. Handles deterministic local telemetry queries (behavioral trends, thermal/FPS gaming,
 *    Shizuku capability status, autonomous intelligence cycle/status) offline even without internet.
 * 3. For natural conversation & multi-intent requests, routes through [ChatLlm.chatForTelegram]
 *    with persistent per-sender SMS history and safe in-process local tool dispatch.
 * 4. Gates destructive mutations behind explicit `ARK <password>` verification when an unpinned
 *    direct owner SMS asks for destructive actions.
 */
object SmsAiBridge {

    private const val MAX_SMS_REPLY_CHARS = 1000

    private val DESTRUCTIVE_INTENT_REGEX = Regex(
        "(?i)\\b(uninstall|clear\\s+data|wipe|reboot|factory|rm\\s+-rf|shell|format|delete\\s+all|force[-\\s]?stop|grant\\s+shizuku|suspend_app|hide_app|downgrade|reset_appops|panic)\\b"
    )

    internal var chatDelegateOverride: (suspend (Context, String, List<Pair<String, String>>) -> ChatLlm.TelegramChatOutcome)? = null
    internal var chatFollowUpOverride: (suspend (Context, String, List<Pair<String, String>>) -> ChatLlm.Reply)? = null

    internal fun resetForTest() {
        chatDelegateOverride = null
        chatFollowUpOverride = null
    }

    suspend fun processIncomingSms(
        ctx: Context,
        sender: String,
        text: String,
        pinVerified: Boolean
    ): String = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val clean = text.trim()
        if (clean.isEmpty()) {
            return@withContext "ARKITAK: Empty SMS received. Send 'help' for offline commands or ask anything."
        }

        if (clean.equals("clear", ignoreCase = true) ||
            clean.equals("reset chat", ignoreCase = true) ||
            clean.equals("new chat", ignoreCase = true)
        ) {
            OfflineMode.clearSmsThread(app, sender)
            return@withContext "SMS conversation context cleared."
        }

        OfflineMode.appendSmsTurn(app, sender, "user", clean)

        // 1. Local deterministic telemetry & autonomous commands (checked before generic OfflineCommands
        // so "autonomous status", "shizuku status", "thermal status" are not swallowed by "status")
        handleLocalTelemetrySms(app, clean, pinVerified)?.let { localMsg ->
            return@withContext finalizeReply(app, sender, localMsg)
        }

        // 2. Offline direct commands (works without internet or LLM)
        val offlineHit = OfflineCommands.handle(app, clean, null, viaSms = true)
        if (offlineHit != null) {
            return@withContext finalizeReply(app, sender, offlineHit)
        }

        // 3. Natural conversational AI + delegation via ChatLlm (independent of Live WebSocket)
        val aiReply = if (!ChatLlm.isConfigured(app) && chatDelegateOverride == null) {
            "Chat LLM (LLM #2) is not configured yet.\n" +
                "Offline SMS works anytime: try 'status', 'battery', 'behavior trends', 'shizuku status', or 'help'.\n" +
                "Open Settings -> Chat LLM to enable AI replies over SMS."
        } else {
            runChatLlmSms(app, sender, clean, pinVerified)
        }

        finalizeReply(app, sender, aiReply)
    }

    internal suspend fun handleLocalTelemetrySms(
        app: Context,
        clean: String,
        pinVerified: Boolean
    ): String? {
        val lower = clean.lowercase(Locale.ROOT)
        return when {
            lower == "autonomous status" || lower == "auto status" || lower == "intelligence status" -> {
                AutonomousIntelligenceEngine.handleToolCommand(app, JSONObject().put("action", "status"))
                    .optString("message")
            }
            lower == "autonomous cycle" || lower == "run autonomous cycle" || lower == "run behavior analysis" -> {
                AutonomousIntelligenceEngine.handleToolCommand(app, JSONObject().put("action", "run_cycle"))
                    .optString("message")
            }
            lower == "behavior trends" || lower == "behavioral trends" || lower == "active interventions" -> {
                val res = LifeMonitorTools.handle(
                    "life_activity_monitor",
                    app,
                    JSONObject().put("action", if ("intervention" in lower) "active_interventions" else "behavior_trends")
                )
                res.optString("message")
            }
            lower == "shizuku status" || lower == "shizuku capabilities" -> {
                val action = if ("capabilit" in lower) "capabilities" else "status"
                ShizukuTool.handle(app, JSONObject().put("action", action)).optString("message")
            }
            lower == "gaming status" || lower == "thermal status" || lower == "fps status" -> {
                GamingTools.handle(
                    GamingTools.TOOL_SMART_COOLING,
                    app,
                    JSONObject().put("action", "status")
                ).optString("message")
            }
            lower.startsWith("remember ") || lower.startsWith("search memory ") -> {
                val query = clean.substringAfter(' ').trim()
                val hits = LongMemory.searchAllHistory(app, query = query, limit = 3).getOrDefault(emptyList())
                if (hits.isEmpty()) "No past conversation matched '$query'."
                else hits.joinToString("\n") { h ->
                    "[${h.record.dayKey}] ${h.record.userText.take(60)} -> ${h.record.assistantText.take(80)}"
                }
            }
            looksDestructive(clean) && !pinVerified && OfflineMode.hasPin(app) -> {
                "Confirmation needed for sensitive/destructive command. Reply with: ARK <password> $clean"
            }
            else -> null
        }
    }

    private suspend fun runChatLlmSms(
        app: Context,
        sender: String,
        clean: String,
        pinVerified: Boolean
    ): String {
        val turns = OfflineMode.recentSmsTurns(app, sender).takeLast(6).ifEmpty { listOf("user" to clean) }
        val systemPrompt = buildString {
            append("You are ARKITAK responding to the phone's owner via SMS.\n")
            append("Keep responses concise, plain text (no Markdown bold/code blocks), accurate, and under 700 characters.\n")
            append("This SMS pipeline works even when voice Live WebSocket is offline/reconnecting.\n")
            append("Call delegate_to_arkitak whenever the owner asks for phone actions, app/device status, behavioral/sleep reports, gaming/cooling, Shizuku checks, or memory recall.\n")
        }

        val delegateCaller = chatDelegateOverride ?: { c, s, t -> ChatLlm.chatForTelegram(c, s, t) }
        val outcome = delegateCaller(app, systemPrompt, turns)

        if (!outcome.error.isNullOrBlank() && outcome.delegatedTask.isNullOrBlank() && outcome.text.isNullOrBlank()) {
            return outcome.error
        }

        val delegated = outcome.delegatedTask?.trim().orEmpty()
        if (delegated.isEmpty()) {
            return outcome.text?.trim().orEmpty().ifBlank { "No response generated." }
        }

        // Gate destructive tasks when sent without explicit `ARK <password>` prefix
        if (!pinVerified && OfflineMode.hasPin(app) && looksDestructive(delegated)) {
            return "Destructive action blocked on direct SMS without password. Resend with: ARK <password> $clean"
        }

        val toolResult = executeSafeSmsTask(app, delegated, pinVerified)
        val resultMsg = toolResult.optString("message", "").trim().ifBlank { toolResult.toString().take(600) }
        val looksCleanPlainText = resultMsg.length <= 450 &&
            !resultMsg.startsWith("{") &&
            !resultMsg.startsWith("[")
        if (looksCleanPlainText && chatFollowUpOverride == null) {
            return resultMsg
        }

        val followTurns = turns + listOf(
            "model" to "[Tool result for '$delegated']: $resultMsg",
            "user" to "Summarize this factual tool result for the owner in plain SMS text under 600 chars."
        )
        val followCaller = chatFollowUpOverride ?: { c, s, t -> ChatLlm.chat(c, s, t, json = false) }
        val summaryReply = runCatching { followCaller(app, systemPrompt, followTurns) }.getOrNull()
        return summaryReply?.text?.trim().takeIf { !it.isNullOrBlank() } ?: resultMsg
    }

    internal suspend fun executeSafeSmsTask(
        app: Context,
        taskGoal: String,
        pinVerified: Boolean
    ): JSONObject {
        val lower = taskGoal.lowercase(Locale.ROOT)
        if (!pinVerified && OfflineMode.hasPin(app) && looksDestructive(taskGoal)) {
            return JSONObject()
                .put("success", false)
                .put("requires_pin", true)
                .put("message", "Blocked destructive SMS request; resend using ARK <password> <command>.")
        }

        OfflineCommands.handle(app, taskGoal, null, viaSms = true)?.let {
            return JSONObject().put("success", true).put("message", it)
        }

        val plan = AutonomousToolPlanner.plan(app, taskGoal)
        val planOutcome = SubTaskPlanOrchestrator.executeWithAutonomousFallback(
            ctx = app,
            subTask = com.jarvis.assistant.automation.agent.PlannedSubTask(
                index = 0,
                id = "sms_task",
                goal = taskGoal,
                toolName = plan.steps.firstOrNull()?.toolId.orEmpty(),
                toolArgs = plan.steps.firstOrNull()?.suggestedArgs ?: JSONObject(),
                requiresSensitiveAuth = looksDestructive(taskGoal)
            ),
            strictOwnerTools = if (pinVerified) emptySet() else setOf("shizuku", "shizuku_system_control", "panic_mode"),
            strictOwnerCheck = { pinVerified },
            singleToolRunner = { toolName, args -> dispatchSingleToolForSms(app, toolName, args, pinVerified) }
        )

        if ("autonomous" in lower && planOutcome.optString("message").contains("not supported", ignoreCase = true)) {
            return AutonomousIntelligenceEngine.handleToolCommand(app, JSONObject().put("action", "status"))
        }
        return planOutcome
    }

    internal suspend fun dispatchSingleToolForSms(
        app: Context,
        toolName: String,
        args: JSONObject,
        pinVerified: Boolean
    ): JSONObject {
        val norm = toolName.trim().lowercase(Locale.ROOT)
        if (!pinVerified && norm in setOf("panic_mode", "run_remote_command", "terminal_run")) {
            return JSONObject()
                .put("success", false)
                .put("blocked_by_owner_gate", true)
                .put("message", "Use ARK <password> over SMS for '$norm'.")
        }
        return when {
            norm == "autonomous_intelligence" -> AutonomousIntelligenceEngine.handleToolCommand(app, args)
            norm in LifeMonitorTools.TOOL_NAMES -> LifeMonitorTools.handle(norm, app, args)
            norm in GuardianToolRegistry.TOOL_NAMES -> GuardianToolRegistry.handle(norm, app, args)
            norm in GamingTools.TOOL_NAMES -> GamingTools.handle(norm, app, args)
            norm == "shizuku" -> ShizukuTool.handle(app, args)
            ShizukuSkillTools.isSkillTool(norm) -> ShizukuSkillTools.handle(norm, app, args)
            norm == "search_past_conversations" -> {
                val q = args.optString("query", "")
                val hits = LongMemory.searchAllHistory(app, query = q, limit = 4).getOrDefault(emptyList())
                JSONObject().put("success", true).put(
                    "message",
                    if (hits.isEmpty()) "No matching conversation found."
                    else hits.joinToString("\n") { h ->
                        "${h.record.dayKey}: ${h.record.userText.take(60)} -> ${h.record.assistantText.take(80)}"
                    }
                )
            }
            norm == "open_app" -> {
                val query = args.optString("app_name", "").ifBlank { args.optString("package", "") }
                val res = OfflineCommands.handle(app, "open $query", null, viaSms = true)
                    ?: "Could not open '$query'."
                JSONObject().put("success", !res.endsWith("পাইনি।")).put("message", res)
            }
            norm == "device_status" || norm == "app_usage" -> {
                val res = OfflineCommands.handle(app, "status", null, viaSms = true)
                    ?: "Status unavailable."
                JSONObject().put("success", true).put("message", res)
            }
            else -> {
                // Safe non-UI fallback via OfflineCommands or explicit report
                val safeMsg = OfflineCommands.handle(app, args.optString("goal", norm), null, viaSms = true)
                if (safeMsg != null) {
                    JSONObject().put("success", true).put("message", safeMsg)
                } else {
                    JSONObject().put("success", false).put(
                        "message",
                        "Tool '$norm' requires interactive foreground session; open ARKITAK or phrase as status/life/gaming/shizuku command."
                    )
                }
            }
        }
    }

    internal fun looksDestructive(text: String): Boolean = DESTRUCTIVE_INTENT_REGEX.containsMatchIn(text)

    private fun finalizeReply(app: Context, sender: String, raw: String): String {
        val cleaned = raw
            .replace("```", "")
            .replace("**", "")
            .trim()
            .let { if (it.length <= MAX_SMS_REPLY_CHARS) it else it.take(MAX_SMS_REPLY_CHARS - 3) + "..." }
        OfflineMode.appendSmsTurn(app, sender, "model", cleaned)
        return cleaned
    }
}
