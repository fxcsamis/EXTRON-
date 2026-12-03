package com.jarvis.assistant.automation.agent

import android.content.Context
import com.jarvis.assistant.automation.tools.PersistentToolRegistry
import com.jarvis.assistant.automation.tools.ToolRegistryEntry
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Capability-driven Autonomous Planner & Dynamic Recovery Engine.
 *
 * Instead of hardcoded per-app or per-task workflows, this planner queries ARKITAK's
 * PersistentToolRegistry + live device state, infers required capability chains and
 * unsatisfied preconditions (e.g., locked screen -> unlock_phone, missing permission -> grant/request,
 * Accessibility off + Shizuku ready -> shizuku_automation / grant_all), produces a dependency-ordered
 * execution plan before acting, and adapts dynamically on runtime failures.
 */
object AutonomousToolPlanner {

    data class PlannedStep(
        val stepId: String = UUID.randomUUID().toString(),
        val toolId: String,
        val title: String,
        val reason: String,
        val suggestedArgs: JSONObject = JSONObject(),
        val dependsOn: List<String> = emptyList(),
        val isPrerequisite: Boolean = false,
        val requiresUserInput: Boolean = false,
        val fallbackToolId: String? = null,
        val expectedOutcome: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("stepId", stepId)
            put("toolId", toolId)
            put("title", title)
            put("reason", reason)
            put("suggestedArgs", suggestedArgs)
            put("dependsOn", JSONArray(dependsOn))
            put("isPrerequisite", isPrerequisite)
            put("requiresUserInput", requiresUserInput)
            if (!fallbackToolId.isNullOrBlank()) put("fallbackToolId", fallbackToolId)
            put("expectedOutcome", expectedOutcome)
        }
    }

    data class ExecutionPlan(
        val planId: String = UUID.randomUUID().toString(),
        val goal: String,
        val envSnapshot: PersistentToolRegistry.LiveEnvSnapshot,
        val steps: List<PlannedStep>,
        val matchedCapabilities: List<String>,
        val reasoningSummary: String,
        val blockedReason: String? = null
    ) {
        fun stepTitles(): List<String> = steps.map { it.title }

        fun toJson(): JSONObject = JSONObject().apply {
            put("planId", planId)
            put("goal", goal)
            put("stepCount", steps.size)
            put("matchedCapabilities", JSONArray(matchedCapabilities))
            put("reasoningSummary", reasoningSummary)
            if (!blockedReason.isNullOrBlank()) put("blockedReason", blockedReason)
            put("environment", JSONObject().apply {
                put("isDeviceLocked", envSnapshot.isDeviceLocked)
                put("hasSavedVaultPin", envSnapshot.hasSavedVaultPin)
                put("accessibilityReady", envSnapshot.accessibilityReady)
                put("shizukuReady", envSnapshot.shizukuReady)
                put("networkConnected", envSnapshot.networkConnected)
                put("foregroundPackage", envSnapshot.foregroundPackage)
            })
            put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
        }
    }

    data class StepExecutionResult(
        val stepId: String,
        val toolId: String,
        val response: JSONObject,
        val success: Boolean,
        val verified: Boolean
    )

    data class AutonomousRunOutcome(
        val goal: String,
        val completed: Boolean,
        val initialPlan: ExecutionPlan,
        val executedSteps: List<StepExecutionResult>,
        val adaptedCount: Int,
        val finalMessage: String
    )

    /** Lightweight multilingual semantic bridge (Bangla/Banglish/Hindi -> tool registry capability terms). */
    private val MULTILINGUAL_INTENT_EXPANSIONS: List<Pair<Regex, List<String>>> = listOf(
        Regex("(?i)(telegram|whatsapp|instagram|facebook|tiktok|tiktok|chatgpt|spotify|youtube|chrome|settings|play\\s*store|\\bapp\\b|kholo|khulo|open|launch|খোল|খোলো|চালু|ওপেন)") to
            listOf("open_app", "app_name"),
        Regex("(?i)(unlock|আনলক|খুলে দাও|লক খোল|password|pin)") to listOf("unlock_phone"),
        Regex("(?i)(lock\\s*screen|phone\\s*lock|লক কর|লক করো)") to listOf("lock_screen"),
        Regex("(?i)(type|write|likho|লিখ|লিখো|search|খোঁজ|সার্চ)") to listOf("type_text", "click_ui_element"),
        Regex("(?i)(shizuku|adb|uid\\s*2000|binder|system\\s*control|doze|hibernat|thermal|battery\\s*deep|storage|network\\s*policy|logcat|dumpsys)") to
            listOf("shizuku_system_control", "shizuku_hardware_battery", "shizuku_storage_network", "shizuku_app_intelligence", "shizuku_diagnostics_ui_media", "shizuku_permissions_audit", "shizuku_automation", "shizuku"),
        Regex("(?i)(battery|ব্যাটারি|heat|গরম|overheat|cooling|cool)") to
            listOf("shizuku_hardware_battery", "cooling_decision", "device_status"),
        Regex("(?i)(wifi|wi-fi|bluetooth|mobile\\s*data|ওয়াইফাই|ব্লুটুথ|ইন্টারনেট|নেট)") to
            listOf("control_device_setting", "shizuku_storage_network"),
        Regex("(?i)(location|gps|where\\s*am\\s*i|কথায় আছি|লোকেশন)") to
            listOf("get_current_location"),
        Regex("(?i)(torch|flashlight|ফ্ল্যাশ|টর্চ|লাইট)") to listOf("set_flashlight"),
        Regex("(?i)(sms|message\\s*read|unread|মেসেজ|ইনবক্স|কল কর|call\\s+)") to
            listOf("read_unread_messages", "call_contact", "send_whatsapp_message"),
        Regex("(?i)(website|url|google|browse|extract|scrape|ওয়েবসাইট)") to listOf("open_website", "browse_and_extract", "search_in_chrome", "builtin_chrome_search"),
        Regex("(?i)(file|folder|sdcard|sd card|ফাইল|ফোল্ডার|স্টোরেজ)") to listOf("file_manager", "send_file_to_telegram"),
        Regex("(?i)(remember|memory|মনে রাখ|মেমোরি)") to listOf("remember_fact", "memory_recall"),
        Regex("(?i)(screen(?!\\s*time)|স্ক্রিন(?!\\s*টাইম)|দেখ)") to listOf("inspect_screen", "look_at_screen"),
        Regex("(?i)(nmap|vuln|security\\s*audit|permission\\s*risk|privacy|সাইবার|সিকিউরিটি|অডিট)") to
            listOf("shizuku_permissions_audit", "shizuku_storage_network", "terminal_run"),
        Regex("(?i)(dns|ssl|domain|whois|ip\\s*check|reputation|phish|scam|osint|verify\\s*link|যাচাই)") to
            listOf("builtin_chrome_search", "public_api", "shizuku_storage_network"),
        Regex("(?i)(screen\\s*time|usage|habit|distract|অভ্যাস|স্ক্রিন\\s*টাইম)") to
            listOf("guardian_get_daily_screen_time", "guardian_get_app_usage", "guardian_get_dashboard", "life_activity_monitor"),
        Regex("(?i)(sleep|ঘুম|wake\\s*up|morning\\s*greeting|সকাল|daily\\s*report|weekly\\s*report|activity\\s*monitor|রাতের\\s*ব্যবহার)") to
            listOf("life_activity_monitor", "guardian_get_usage_report"),
        Regex("(?i)(routine|schedule|রুটিন|সিডিউল|reschedule|missed\\s*task|পড়াশোনা|study\\s*plan)") to
            listOf("routine_scheduler", "guardian_open_screen"),
        Regex("(?i)(english|ইংরেজি|vocab|word\\s*practice|english\\s*tutor|quiz|revision)") to
            listOf("english_tutor"),
        Regex("(?i)(strike\\s*mode|focus\\s*mode|class\\s*mode|office\\s*mode|block\\s*app|unblock\\s*app|reels|shorts|website\\s*block|shield\\s*score|guardian|অসুস্থ|স্ট্রাইক|ফোকাস|রিলস|ব্লক)") to
            listOf("guardian_get_dashboard", "guardian_block_app", "guardian_unblock_app", "guardian_start_focus", "guardian_end_focus", "guardian_activate_strike_mode", "guardian_get_strike_mode_status", "guardian_add_website_rule", "guardian_get_reels_blocker_status", "guardian_configure_reels_blocker", "panic_mode"),
        Regex("(?i)(cron|schedule\\s+task|scheduled\\s+task|every\\s+\\d+\\s+(?:min|hour)|daily\\s+at|pause\\s+task|resume\\s+task|cancel\\s+task|রুটিন\\s*টাস্ক|সিডিউল\\s*করো)") to
            listOf("schedule_task", "list_scheduled_tasks", "pause_scheduled_task", "resume_scheduled_task", "cancel_scheduled_task"),
        Regex("(?i)(past\\s+conversation|previous\\s+chat|search\\s+chat|search\\s+history|what\\s+did\\s+we\\s+discuss|আগে\\s+কি\\s+বলেছিলাম|পুরনো\\s+কথা)") to
            listOf("search_past_conversations", "memory_recall"),
        Regex("(?i)(analyze\\s+image|last\\s+photo|attached\\s+photo|gallery\\s+photo|ছবি\\s+দেখ|ছবি\\s+বিশ্লেষণ)") to
            listOf("analyze_image", "camera_look"),
        Regex("(?i)(\\bssh\\b|remote\\s+(?:server|host|command)|run_remote_command|vps|homelab)") to
            listOf("run_remote_command"),
        Regex("(?i)(multi[- ]?step|delegate|sub[- ]?task|plan\\s+and\\s+execute|all\\s+my\\s+social)") to
            listOf("plan_and_execute", "execute_tool_batch")
    )

    private val KNOWN_APP_EXTRACTOR = Regex(
        "(?i)(?:open|launch|start|kholo|khulo|খোলো|খোল|ওপেন|চালু\\s*কর(?:ো)?)\\s+([A-Za-z0-9._-]+)"
    )
    private val KNOWN_APP_BEFORE_VERB = Regex(
        "(?i)([A-Za-z0-9._-]{2,24})\\s+(?:open|launch|kholo|khulo|খোলো|খোল|ওপেন)"
    )

    /**
     * Generates a dependency-ordered execution plan from the Saved Tool Registry and live device state.
     * Preconditions (device lock, missing permissions, Accessibility vs Shizuku, offline network) are
     * automatically resolved and chained ahead of dependent steps without any hardcoded app workflow.
     */
    fun plan(
        ctx: Context,
        goal: String,
        envOverride: PersistentToolRegistry.LiveEnvSnapshot? = null
    ): ExecutionPlan {
        val doc = PersistentToolRegistry.getCachedOrSync(ctx)
        val env = envOverride ?: run {
            PersistentToolRegistry.refreshAvailability(ctx)
            PersistentToolRegistry.syncIfNeeded(ctx).env
        }
        val cleanGoal = goal.trim()
        val lower = cleanGoal.lowercase(Locale.ROOT)

        // 1. Score all tools purely from PersistentToolRegistry entries + multilingual intent signal
        val boostedToolIds = LinkedHashSet<String>()
        MULTILINGUAL_INTENT_EXPANSIONS.forEach { (pattern, ids) ->
            if (pattern.containsMatchIn(cleanGoal)) boostedToolIds.addAll(ids)
        }

        val queryTokens = cleanGoal.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}_]+"))
            .filter { it.length >= 2 }

        val ranked = doc.tools.values.map { entry ->
            var score = 0
            val idLower = entry.id.lowercase(Locale.ROOT)
            val capsLower = entry.capabilities.joinToString(" ").lowercase(Locale.ROOT)
            val purposeLower = entry.purpose.lowercase(Locale.ROOT)

            if (idLower in boostedToolIds) score += 25
            for (tok in queryTokens) {
                if (idLower == tok) score += 30
                else if (idLower.contains(tok)) score += 12
                if (capsLower.contains(tok)) score += 7
                if (purposeLower.contains(tok)) score += 2
            }
            // Prefer read/domain tools over meta tools unless explicitly asked
            if (entry.category == "autonomous_core" && !lower.contains("registry") && !lower.contains("plan")) {
                score -= 20
            }
            entry to score
        }.filter { it.second >= 10 }
            .sortedByDescending { it.second }

        val topScore = ranked.firstOrNull()?.second ?: 0
        val minTierScore = minOf(25, maxOf(10, (topScore * 0.55).toInt()))
        val topTierRanked = ranked.filter { it.second >= minTierScore }
            .ifEmpty { ranked.take(1) }

        val primaryTools = selectMinimalToolChain(cleanGoal, topTierRanked.map { it.first })
        val matchedCapabilities = primaryTools.flatMap { it.capabilities }.distinct().take(12)

        // 2. Resolve dependency DAG & preconditions dynamically
        val plannedSteps = mutableListOf<PlannedStep>()
        val emittedPrereqs = HashSet<String>()
        var blockerNote: String? = null

        val extractedApp = extractTargetAppName(cleanGoal)
        val needsInAppFollowup = listOf("type", "search", "write", "likho", "লিখ", "send", "click", "tap", "story", "generate")
            .any { lower.contains(it) }

        fun addStepIfNewPrereq(step: PlannedStep): String {
            plannedSteps += step
            return step.stepId
        }

        val injectedPrereqIds = mutableListOf<String>()

        // Interactive display / unlock precondition check
        val anyNeedsUnlock = primaryTools.any { it.preconditions.requiresUnlockedScreen }
        if (anyNeedsUnlock && env.isDeviceLocked) {
            if ("unlock_phone" !in emittedPrereqs) {
                emittedPrereqs += "unlock_phone"
                val id = addStepIfNewPrereq(
                    PlannedStep(
                        toolId = "unlock_phone",
                        title = "Unlock device lock screen",
                        reason = "Device screen is currently locked and downstream tools require an unlocked UI.",
                        isPrerequisite = true,
                        requiresUserInput = !env.hasSavedVaultPin,
                        expectedOutcome = "Device keyguard cleared and screen interactive"
                    )
                )
                injectedPrereqIds += id
                if (!env.hasSavedVaultPin) {
                    blockerNote = "Device is locked and no Vault PIN is saved; user prompt or Vault setup may be required."
                }
            }
        }

        // Network precondition check
        val anyNeedsNetwork = primaryTools.any { it.preconditions.requiresNetwork }
        if (anyNeedsNetwork && !env.networkConnected && "control_device_setting:wifi" !in emittedPrereqs) {
            emittedPrereqs += "control_device_setting:wifi"
            injectedPrereqIds += addStepIfNewPrereq(
                PlannedStep(
                    toolId = "control_device_setting",
                    title = "Enable Wi-Fi connectivity",
                    reason = "Network is offline and target capability requires internet access.",
                    suggestedArgs = JSONObject().put("setting", "wifi").put("enabled", true),
                    isPrerequisite = true,
                    expectedOutcome = "Device connected to internet"
                )
            )
        }

        // Accessibility / Shizuku / Runtime Permission precondition resolution
        for (entry in primaryTools) {
            if (entry.preconditions.requiresShizuku && !env.shizukuReady && "shizuku:start_server" !in emittedPrereqs) {
                emittedPrereqs += "shizuku:start_server"
                injectedPrereqIds += addStepIfNewPrereq(
                    PlannedStep(
                        toolId = "shizuku",
                        title = "Initialize Shizuku connection",
                        reason = "${entry.name} requires Shizuku UID 2000 access which is currently disconnected.",
                        suggestedArgs = JSONObject().put("action", "start_server"),
                        isPrerequisite = true,
                        expectedOutcome = "Shizuku Binder server connected"
                    )
                )
            }

            if (entry.preconditions.requiresAccessibility && !env.accessibilityReady) {
                val hasFallback = entry.preconditions.fallbackToolId != null && env.shizukuReady
                if (!hasFallback && "grant_a11y" !in emittedPrereqs) {
                    emittedPrereqs += "grant_a11y"
                    val prereqTool = if (env.shizukuReady) "shizuku" else "permission_center"
                    val prereqArgs = if (env.shizukuReady) {
                        JSONObject().put("action", "grant_all")
                    } else {
                        JSONObject().put("action", "request").put("which", "accessibility")
                    }
                    injectedPrereqIds += addStepIfNewPrereq(
                        PlannedStep(
                            toolId = prereqTool,
                            title = if (env.shizukuReady) "Silently enable Accessibility via Shizuku" else "Request Accessibility permission",
                            reason = "${entry.name} needs Accessibility Service to inspect/interact with UI.",
                            suggestedArgs = prereqArgs,
                            isPrerequisite = true,
                            expectedOutcome = "Accessibility service active"
                        )
                    )
                }
            }

            val missingRuntime = entry.permissions.filter { it in env.missingRuntimePermissions }
            if (missingRuntime.isNotEmpty() && "runtime_perms" !in emittedPrereqs) {
                emittedPrereqs += "runtime_perms"
                val prereqTool = if (env.shizukuReady) "shizuku" else "permission_center"
                val prereqArgs = if (env.shizukuReady) {
                    JSONObject().put("action", "grant_all")
                } else {
                    JSONObject().put("action", "request").put("which", missingRuntime.first().lowercase(Locale.ROOT))
                }
                injectedPrereqIds += addStepIfNewPrereq(
                    PlannedStep(
                        toolId = prereqTool,
                        title = "Grant required permissions (${missingRuntime.joinToString()})",
                        reason = "${entry.name} requires ${missingRuntime.joinToString()}.",
                        suggestedArgs = prereqArgs,
                        isPrerequisite = true,
                        expectedOutcome = "Permissions granted"
                    )
                )
            }
        }

        // 3. Chain target execution steps in dependency order
        var lastDeps = injectedPrereqIds.toList()
        for (entry in primaryTools) {
            if (entry.id in emittedPrereqs && entry.id == "unlock_phone") continue
            val chosenToolId = if (entry.preconditions.requiresAccessibility && !env.accessibilityReady &&
                entry.preconditions.fallbackToolId != null && env.shizukuReady &&
                doc.tools.containsKey(entry.preconditions.fallbackToolId)
            ) {
                entry.preconditions.fallbackToolId
            } else {
                entry.id
            }

            val args = buildSuggestedArgs(chosenToolId, cleanGoal, extractedApp)
            val stepTitle = buildHumanStepTitle(chosenToolId, args, entry)
            val step = PlannedStep(
                toolId = chosenToolId,
                title = stepTitle,
                reason = "Selected from Tool Registry (${entry.category}) matching goal intent.",
                suggestedArgs = args,
                dependsOn = lastDeps,
                isPrerequisite = false,
                fallbackToolId = entry.preconditions.fallbackToolId,
                expectedOutcome = "Verified completion of $stepTitle"
            )
            plannedSteps += step
            lastDeps = listOf(step.stepId)
        }

        // If goal opens an app and expects follow-up UI interaction or verification, append inspect/verify step cleanly
        val usesUiOrApp = plannedSteps.any { it.toolId in setOf("open_app", "type_text", "click_ui_element", "open_website", "search_in_chrome") }
        if (usesUiOrApp && plannedSteps.none { it.toolId == "inspect_screen" || it.toolId == "task_completed" }) {
            val inspectStep = PlannedStep(
                toolId = if (!env.accessibilityReady && env.shizukuReady) "shizuku_automation" else "inspect_screen",
                title = if (needsInAppFollowup) "Inspect screen & proceed with follow-up UI action" else "Verify target state on screen",
                reason = "Closed-loop verification ensures the target actually reached the expected foreground state.",
                suggestedArgs = if (!env.accessibilityReady && env.shizukuReady) JSONObject().put("action", "screen_inspect") else JSONObject(),
                dependsOn = lastDeps,
                fallbackToolId = "shizuku_automation",
                expectedOutcome = "Foreground UI state confirmed"
            )
            plannedSteps += inspectStep
        }

        if (plannedSteps.isEmpty()) {
            plannedSteps += PlannedStep(
                toolId = "inspect_screen",
                title = "Inspect current context & determine best tool",
                reason = "No direct single tool keyword matched; inspect screen and environment before choosing next action.",
                expectedOutcome = "Current app and UI elements identified"
            )
        }

        val matchedSkill = runCatching {
            com.jarvis.assistant.automation.skills.AutomationSkillStore.forContext(ctx)
                .findBestMatch(goal = cleanGoal, targetPackage = env.foregroundPackage)
        }.getOrNull()

        val reasoning = buildString {
            append("Evaluated ${doc.tools.size} registered tools against live state (")
            append("locked=${env.isDeviceLocked}, a11y=${env.accessibilityReady}, shizuku=${env.shizukuReady}, net=${env.networkConnected}")
            append("). Planned ${plannedSteps.size} step(s): ")
            append(plannedSteps.joinToString(" -> ") { it.toolId })
            if (matchedSkill != null) {
                append(" | Procedural skill match: '${matchedSkill.skill.goalDescription}' (confidence=${"%.2f".format(matchedSkill.skill.confidence)}, steps=${matchedSkill.skill.actions.size})")
            }
            append(".")
        }

        return ExecutionPlan(
            goal = cleanGoal,
            envSnapshot = env,
            steps = plannedSteps,
            matchedCapabilities = matchedCapabilities,
            reasoningSummary = reasoning,
            blockedReason = blockerNote
        )
    }

    /**
     * Executes a generated [ExecutionPlan] using [executor], reacting dynamically to real tool responses:
     * - If any step fails because the device locked or needs unlock (`locked=true`/`needs_unlock=true`), dynamically inserts `unlock_phone` and retries.
     * - If an accessibility step fails while a Shizuku fallback exists and Shizuku is ready, adapts immediately to `fallbackToolId`.
     */
    suspend fun executePlan(
        ctx: Context,
        plan: ExecutionPlan,
        executor: suspend (toolName: String, args: JSONObject) -> JSONObject
    ): AutonomousRunOutcome {
        val queue = plan.steps.toMutableList()
        val executed = mutableListOf<StepExecutionResult>()
        var adaptedCount = 0
        var idx = 0
        var lastError = ""
        val maxIterations = (queue.size + 6).coerceAtMost(20)
        var guard = 0

        while (idx < queue.size && guard < maxIterations) {
            guard++
            val step = queue[idx]
            val resp = executor(step.toolId, step.suggestedArgs)
            val ok = resp.optBoolean("success", false)
            val verified = resp.optBoolean("verified", ok)
            executed += StepExecutionResult(step.stepId, step.toolId, resp, ok, verified)

            if (ok) {
                idx++
                continue
            }

            // Dynamic runtime adaptation
            val needsUnlock = resp.optBoolean("locked", false) || resp.optBoolean("needs_unlock", false)
            val needsConfirm = resp.optBoolean("requires_confirmation", false)
            if (needsConfirm) {
                return AutonomousRunOutcome(
                    goal = plan.goal,
                    completed = false,
                    initialPlan = plan,
                    executedSteps = executed,
                    adaptedCount = adaptedCount,
                    finalMessage = resp.optString("message", "Confirmation required for ${step.toolId}.")
                )
            }

            if (needsUnlock && step.toolId != "unlock_phone") {
                val unlockResp = executor("unlock_phone", JSONObject())
                val unlockOk = unlockResp.optBoolean("success", false)
                executed += StepExecutionResult("dynamic-unlock-$guard", "unlock_phone", unlockResp, unlockOk, unlockOk)
                adaptedCount++
                if (unlockOk) {
                    // Retry the original step now that phone is unlocked
                    continue
                } else {
                    lastError = unlockResp.optString("message", "Unable to unlock device.")
                    break
                }
            }

            val fallbackId = step.fallbackToolId
            if (!fallbackId.isNullOrBlank() && fallbackId != step.toolId) {
                val fallbackArgs = adaptArgsForFallback(fallbackId, step.toolId, step.suggestedArgs)
                queue[idx] = step.copy(
                    toolId = fallbackId,
                    title = "Fallback via $fallbackId",
                    suggestedArgs = fallbackArgs,
                    fallbackToolId = null
                )
                adaptedCount++
                continue
            }

            lastError = resp.optString("message", "${step.toolId} failed.")
            break
        }

        val allFinished = idx >= queue.size && executed.lastOrNull()?.success == true
        val summary = if (allFinished) {
            executed.lastOrNull()?.response?.optString("message")?.takeIf { it.isNotBlank() }
                ?: "Completed autonomous plan (${executed.size} step(s))."
        } else {
            lastError.ifBlank { "Stopped before completing all steps." }
        }

        return AutonomousRunOutcome(
            goal = plan.goal,
            completed = allFinished,
            initialPlan = plan,
            executedSteps = executed,
            adaptedCount = adaptedCount,
            finalMessage = summary
        )
    }

    fun handleToolCommand(ctx: Context, args: JSONObject): JSONObject {
        val goal = args.optString("goal", "").trim()
        if (goal.isEmpty()) {
            return JSONObject().put("success", false).put("message", "Missing 'goal' for plan_autonomous_task.")
        }
        val applyToEngine = args.optBoolean("apply_to_engine", false)
        val resultPlan = plan(ctx, goal)
        if (applyToEngine) {
            AgentTaskEngine.begin(goal, "autonomous-planner")
            AgentTaskEngine.replacePlan(resultPlan.stepTitles())
        }
        return JSONObject().apply {
            put("success", true)
            put("plan", resultPlan.toJson())
            put("message", resultPlan.reasoningSummary)
        }
    }

    private fun selectMinimalToolChain(goal: String, candidates: List<ToolRegistryEntry>): List<ToolRegistryEntry> {
        if (candidates.isEmpty()) return emptyList()
        val lower = goal.lowercase(Locale.ROOT)

        // Preserve logical order: explicit lock/unlock -> settings -> app/web launch -> in-app UI actions -> domain queries
        val orderPriority = listOf(
            "unlock_phone", "lock_screen", "control_device_setting", "shizuku",
            "open_app", "open_telegram_chat", "open_website", "browse_and_extract", "search_in_chrome",
            "search_and_play_youtube", "search_youtube", "play_music",
            "click_ui_element", "type_text", "scroll_screen",
            "send_whatsapp_message", "call_contact", "whatsapp_call",
            "get_current_location", "set_flashlight", "cooling_decision",
            "read_unread_messages", "file_manager", "send_file_to_telegram",
            "shizuku_system_control", "shizuku_app_intelligence", "shizuku_permissions_audit",
            "shizuku_hardware_battery", "shizuku_storage_network", "shizuku_diagnostics_ui_media", "shizuku_automation",
            "app_usage", "device_status", "life_activity_monitor", "routine_scheduler", "english_tutor",
            "panic_mode", "power_settings",
            "guardian_block_app", "guardian_unblock_app", "guardian_start_focus", "guardian_end_focus", "guardian_activate_strike_mode",
            "terminal_run", "run_remote_command"
        )
        val priorityIndex = orderPriority.withIndex().associate { it.value to it.index }

        val candidateById = candidates.associateBy { it.id }
        val filtered = candidates.filter { match ->
            val id = match.id
            // Avoid selecting open_app when user explicitly asked for a pure website URL or youtube playback
            if (id == "open_app" && (lower.contains(".com") || lower.contains("http") || lower.contains("website")) &&
                "open_website" in candidateById
            ) return@filter false
            // Avoid pairing telegram messaging/remote tools for simple "open Telegram" requests
            if (id in setOf("open_telegram_chat", "telegram_remote", "send_file_to_telegram") &&
                "open_app" in candidateById &&
                !listOf("chat", "message", "contact", "group", "channel", "send", "read", "reply", "dm", "remote", "bot", "pair", "file", "upload", "চ্যাট", "মেসেজ", "ফাইল", "পাঠা")
                    .any { lower.contains(it) }
            ) return@filter false
            // Avoid duplicate type/click unless goal mentions typing/searching
            if (id in setOf("click_ui_element", "type_text") &&
                !listOf("type", "search", "write", "likho", "লিখ", "click", "tap", "generate", "story").any { lower.contains(it) }
            ) return@filter false
            true
        }

        // Take top 4 highest-scoring filtered candidates, then order by dependency execution priority
        val topSelected = (if (filtered.isNotEmpty()) filtered else listOf(candidates.first()))
            .distinctBy { it.id }
            .take(4)
            .sortedBy { priorityIndex[it.id] ?: Int.MAX_VALUE }

        return topSelected
    }

    private fun extractTargetAppName(goal: String): String {
        val m1 = KNOWN_APP_EXTRACTOR.find(goal)
        if (m1 != null) {
            val token = m1.groupValues[1].trim()
            if (token.lowercase(Locale.ROOT) !in setOf("app", "the", "my", "this", "phone", "screen", "website")) {
                return token
            }
        }
        val m2 = KNOWN_APP_BEFORE_VERB.find(goal)
        if (m2 != null) {
            val token = m2.groupValues[1].trim()
            if (token.lowercase(Locale.ROOT) !in setOf("phone", "the", "my", "please", "ফোনে", "আমার")) {
                return token
            }
        }
        val commonApps = listOf(
            "Telegram", "WhatsApp", "Instagram", "Facebook", "Messenger", "TikTok",
            "ChatGPT", "YouTube", "Chrome", "Spotify", "Settings", "Play Store", "Photos"
        )
        return commonApps.firstOrNull { goal.contains(it, ignoreCase = true) } ?: ""
    }

    private fun buildSuggestedArgs(toolId: String, goal: String, extractedApp: String): JSONObject {
        val obj = JSONObject()
        when (toolId) {
            "open_app" -> if (extractedApp.isNotEmpty()) obj.put("app_name", extractedApp)
            "open_website" -> {
                val urlMatch = Regex("(https?://\\S+|[a-z0-9-]+\\.(com|dev|org|io|net|ai)\\S*)", RegexOption.IGNORE_CASE).find(goal)
                if (urlMatch != null) obj.put("urls", JSONArray().put(urlMatch.value))
                else obj.put("query", goal)
            }
            "search_in_chrome", "builtin_chrome_search", "search_and_play_youtube", "search_youtube" ->
                obj.put("query", goal)
            "type_text" -> obj.put("text", goal)
            "shizuku_hardware_battery" -> obj.put("action", if (goal.contains("thermal", true) || goal.contains("heat", true)) "thermal_report" else "battery_deep")
            "shizuku_system_control" -> obj.put("action", "activity_manager").put("operation", "inspect")
            "shizuku_storage_network" -> obj.put("action", if (goal.contains("wifi", true) || goal.contains("net", true)) "network_overview" else "storage_overview")
            "shizuku_automation" -> obj.put("action", "screen_inspect")
        }
        return obj
    }

    private fun buildHumanStepTitle(toolId: String, args: JSONObject, entry: ToolRegistryEntry): String = when (toolId) {
        "open_app" -> {
            val app = args.optString("app_name")
            if (app.isNotBlank()) "Open $app ($toolId)" else "Open target app ($toolId)"
        }
        "unlock_phone" -> "Unlock phone ($toolId)"
        else -> "${entry.name.replace('_', ' ').replaceFirstChar { it.uppercase(Locale.ROOT) }} ($toolId)"
    }

    private fun adaptArgsForFallback(fallbackToolId: String, failedToolId: String, prevArgs: JSONObject): JSONObject {
        return when {
            fallbackToolId == "shizuku_automation" && failedToolId == "inspect_screen" ->
                JSONObject().put("action", "screen_inspect")
            fallbackToolId == "shizuku_automation" && failedToolId == "type_text" ->
                JSONObject().put("action", "screen_type").put("text", prevArgs.optString("text"))
                    .put("target", prevArgs.optString("target_input_name"))
            fallbackToolId == "shizuku_automation" && failedToolId == "click_ui_element" ->
                JSONObject().put("action", "screen_tap_text").put("target", prevArgs.optString("target_name"))
            fallbackToolId == "press_key" -> JSONObject().put("key", "quick_settings")
            else -> prevArgs
        }
    }
}
