package com.jarvis.assistant.automation.tools

import com.jarvis.assistant.apis.PublicApis
import com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy
import com.jarvis.assistant.automation.accessibility.UnlockEngine
import com.jarvis.assistant.automation.nickname.NicknameFinder
import com.jarvis.assistant.automation.scheduler.CronJobTools
import com.jarvis.assistant.call.CallAssistant
import com.jarvis.assistant.data.memory.SdCardMemory
import com.jarvis.assistant.longmem.ChatProxy
import com.jarvis.assistant.longmem.LongMemoryTools
import com.jarvis.assistant.panic.PanicController
import com.jarvis.assistant.powerguard.PowerGuard
import com.jarvis.assistant.remote.TelegramRemote
import com.jarvis.assistant.selfimprove.SelfImprove
import com.jarvis.assistant.shizuku.ShizukuTool
import com.jarvis.assistant.shizuku.tools.ShizukuSkillTools
import com.jarvis.assistant.ui.camera.CameraLook
import com.jarvis.assistant.ui.camera.VisionAnalyzeTool
import com.jarvis.assistant.util.DeviceTools
import com.jarvis.assistant.util.PhoneAccess
import com.jarvis.assistant.util.PowerSettings
import com.jarvis.assistant.vision.ScreenMonitorTool
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Single Authoritative Tool Catalog for ARKITAK.
 *
 * Supplies exact Gemini Live function declarations AND extracts structured registry metadata
 * (category, capabilities, execution parameters, permissions, preconditions, schema SHA-256 hash)
 * dynamically for every declared tool, including newly added tools in future APK updates.
 */
object ArkitakToolCatalog {

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "when", "user", "asks",
        "tool", "only", "after", "into", "your", "have", "call", "uses", "used",
        "optional", "should", "must", "never", "always", "e.g.", "phone", "screen"
    )

    fun allDeclarations(): List<JSONObject> = buildList {
        addAll(CoreToolDeclarations.leadingDeclarations())
        addAll(PhoneAccess.declarations())
        addAll(UnlockEngine.declarations())
        add(CameraLook.declaration())
        add(CameraLook.windowDeclaration())
        add(VisionAnalyzeTool.declaration())
        add(PowerSettings.declaration())
        addAll(DeviceTools.declarations())
        addAll(LongMemoryTools.declarations())
        add(ChatProxy.declaration())
        add(PublicApis.declaration())
        add(CallAssistant.declaration())
        addAll(SelfImprove.declarations())
        add(TelegramRemote.declaration())
        add(SdCardMemory.declaration())
        add(NicknameFinder.declaration())
        add(ShizukuTool.declaration())
        add(ShizukuTool.grantAccessDeclaration())
        add(ShizukuTool.denyAccessDeclaration())
        addAll(ShizukuSkillTools.declarations())
        add(PowerGuard.declaration())
        add(PanicController.declaration())
        add(ScreenMonitorTool.declaration())
        addAll(com.jarvis.assistant.lifemonitor.LifeMonitorTools.declarations())
        addAll(com.arkitak.guardian.agent.GuardianToolRegistry.declarations())
        addAll(com.jarvis.assistant.gaming.GamingTools.declarations())
        addAll(CronJobTools.declarations())
        addAll(CoreToolDeclarations.trailingDeclarations())
    }.distinctBy { it.optString("name").trim() }

    fun allFunctionDeclarationsArray(): JSONArray = JSONArray().apply {
        allDeclarations().forEach { put(it) }
    }

    fun buildEntryFromDeclaration(
        decl: JSONObject,
        versionTag: String,
        existing: ToolRegistryEntry?,
        availability: ToolAvailability,
        availabilityNote: String,
        nowMs: Long
    ): ToolRegistryEntry {
        val name = decl.optString("name").trim()
        val description = decl.optString("description").trim()
        val schemaHash = computeSchemaHash(decl)

        // Reuse existing immutable scan metadata when schemaHash matches (zero redundant rescan)
        if (existing != null && existing.schemaHash == schemaHash && existing.version == versionTag) {
            return existing.copy(
                availabilityStatus = availability,
                availabilityNote = availabilityNote,
                lastVerifiedAt = nowMs
            )
        }

        val params = extractParameters(decl)
        val requiredParams = params.filter { it.required }.joinToString(", ") { it.name }
        val optionalParams = params.filterNot { it.required }.joinToString(", ") { "${it.name}?" }
        val paramSig = listOf(requiredParams, optionalParams).filter { it.isNotBlank() }.joinToString(", ")
        val invocationFormat = "$name($paramSig)"

        val category = inferCategory(name, description)
        val capabilities = inferCapabilities(name, description, params, category)
        val permissions = inferPermissions(name, description)
        val preconditions = inferPreconditions(name, description)
        val dependencies = inferDependencies(preconditions, permissions)
        val riskLevel = inferRiskLevel(name, description, params)

        val isUpdate = existing != null && existing.schemaHash != schemaHash
        val revision = when {
            existing == null -> 1
            isUpdate -> existing.toolRevision + 1
            else -> existing.toolRevision
        }

        return ToolRegistryEntry(
            id = name,
            name = name,
            category = category,
            purpose = description.ifBlank { "Executes $name tool action." },
            capabilities = capabilities,
            howToExecute = ToolExecutionSpec(
                toolName = name,
                invocationFormat = invocationFormat,
                parameters = params
            ),
            permissions = permissions,
            dependencies = dependencies,
            preconditions = preconditions,
            riskLevel = riskLevel,
            version = versionTag,
            toolRevision = revision,
            schemaHash = schemaHash,
            availabilityStatus = availability,
            availabilityNote = availabilityNote,
            firstRegisteredAt = existing?.firstRegisteredAt ?: nowMs,
            lastUpdatedAt = if (existing == null || isUpdate) nowMs else existing.lastUpdatedAt,
            lastVerifiedAt = nowMs
        )
    }

    fun computeSchemaHash(decl: JSONObject): String {
        val normalized = normalizeJsonForHash(decl)
        return sha256Hex(normalized)
    }

    private fun normalizeJsonForHash(value: Any?): String = when (value) {
        is JSONObject -> {
            val keys = value.keys().asSequence().toList().sorted()
            keys.joinToString(",", "{", "}") { k ->
                "${JSONObject.quote(k)}:${normalizeJsonForHash(value.opt(k))}"
            }
        }
        is JSONArray -> {
            (0 until value.length()).joinToString(",", "[", "]") { idx ->
                normalizeJsonForHash(value.opt(idx))
            }
        }
        is String -> JSONObject.quote(value)
        else -> value?.toString() ?: "null"
    }

    private fun extractParameters(decl: JSONObject): List<ToolParameterSpec> {
        val paramsObj = decl.optJSONObject("parameters") ?: return emptyList()
        val propsObj = paramsObj.optJSONObject("properties") ?: return emptyList()
        val requiredSet = jsonArrayToStrings(paramsObj.optJSONArray("required")).toSet()
        return propsObj.keys().asSequence().toList().map { key ->
            val pObj = propsObj.optJSONObject(key) ?: JSONObject()
            val enumArr = pObj.optJSONArray("enum")
            val enumValues = jsonArrayToStrings(enumArr)
            val baseDesc = pObj.optString("description").trim()
            val fullDesc = if (enumValues.isNotEmpty() && !baseDesc.contains(enumValues.first(), ignoreCase = true)) {
                val enumText = "Allowed: ${enumValues.joinToString(", ")}"
                if (baseDesc.isBlank()) enumText else "$baseDesc ($enumText)"
            } else baseDesc
            ToolParameterSpec(
                name = key,
                type = pObj.optString("type", "STRING"),
                required = key in requiredSet,
                description = fullDesc
            )
        }
    }

    internal fun inferCategory(name: String, description: String): String {
        val n = name.lowercase(Locale.ROOT)
        val d = description.lowercase(Locale.ROOT)
        return when {
            n.startsWith("shizuku") || n.contains("shizuku") -> "shizuku_system"
            n in setOf("click_ui_element", "type_text", "scroll_screen", "press_key", "inspect_screen", "look_at_screen", "screen_monitor", "task_completed") -> "ui_automation"
            n in setOf("open_app", "close_app", "open_telegram_chat", "open_facebook_story", "check_messenger_unread") -> "app_navigation"
            n in setOf("unlock_phone", "unlock_app", "lock_screen", "wake_screen", "vault_list", "open_vault", "panic_mode", "voice_auth_status") -> "security_lock"
            n in setOf("open_website", "search_in_chrome", "builtin_chrome_search", "browse_and_extract", "public_api", "download_file") -> "web_research"
            n.contains("terminal") || n == "ask_claude_code" || n == "open_terminal" || n == "run_remote_command" -> "terminal_dev"
            n in setOf("send_whatsapp_message", "whatsapp_call", "call_contact", "send_sms", "read_sms", "read_call_log", "read_unread_messages", "contact_lookup", "add_contact", "call_control", "call_assistant", "chat_proxy", "telegram_remote") -> "communication"
            n in setOf("search_and_play_youtube", "search_youtube", "youtube_accessibility_action", "media_playback_control", "play_music", "set_music_app", "nickname_finder") -> "media"
            n in setOf("memory_save", "memory_recall", "search_past_conversations", "memory_forget", "memory_update", "project_update", "person_note", "profile_get", "memory_stats", "memory_export", "memory_approve", "open_memory_dashboard", "remember_fact", "forget_fact", "save_learned_task", "forget_learned_task", "start_learning_mode", "stop_learning_mode", "memory_storage", "feedback_note", "self_review", "improvement_lessons", "self_improve_settings") -> "memory_knowledge"
            n in setOf("file_manager", "send_file_to_telegram") -> "storage_files"
            n in com.arkitak.guardian.agent.GuardianToolRegistry.TOOL_NAMES || n.startsWith("guardian_") -> "digital_wellness_guardian"
            n in setOf("life_activity_monitor", "routine_scheduler", "english_tutor") || n in CronJobTools.TOOL_NAMES -> "daily_life_automation"
            n in com.jarvis.assistant.gaming.GamingTools.TOOL_NAMES || n.startsWith("gaming_") -> "gaming_performance"
            n in setOf("tool_registry", "plan_autonomous_task", "plan_and_execute", "execute_tool_batch", "autonomous_intelligence", "run_feature_check", "read_error_log", "companion_preferences", "special_popup") -> "autonomous_core"
            n == "analyze_image" || d.contains("camera") || n.startsWith("camera_") -> "hardware_camera"
            else -> "system_control"
        }
    }

    internal fun inferCapabilities(
        name: String,
        description: String,
        params: List<ToolParameterSpec>,
        category: String
    ): List<String> {
        val out = LinkedHashSet<String>()
        out += category
        name.lowercase(Locale.ROOT).split('_').filter { it.length >= 2 }.forEach { out += it }
        params.forEach { p ->
            if (p.name.equals("action", true) || p.name.equals("setting", true) || p.name.equals("decision", true)) {
                Regex("\\b[a-z][a-z0-9_]{2,24}\\b").findAll(p.description.lowercase(Locale.ROOT)).forEach { m ->
                    val token = m.value
                    if (token !in STOP_WORDS && token != "optional" && token != "allowed") out += token
                }
            }
        }
        Regex("\\b[a-z][a-z0-9_-]{3,20}\\b").findAll(description.lowercase(Locale.ROOT))
            .map { it.value }
            .filter { it !in STOP_WORDS }
            .take(14)
            .forEach { out += it }
        return out.take(24)
    }

    internal fun inferPermissions(name: String, description: String): List<String> {
        val n = name.lowercase(Locale.ROOT)
        val d = description.lowercase(Locale.ROOT)
        val perms = LinkedHashSet<String>()
        if (n in setOf("click_ui_element", "type_text", "scroll_screen", "press_key", "inspect_screen", "browse_and_extract", "open_facebook_story", "check_messenger_unread", "youtube_accessibility_action", "start_learning_mode")) {
            perms += "BIND_ACCESSIBILITY_SERVICE"
        }
        if (n.startsWith("shizuku") || n in setOf("grant_shizuku_access", "deny_shizuku_access")) {
            perms += "SHIZUKU_UID_2000"
        }
        when {
            n == "get_current_location" || n == "power_guard" -> perms += "ACCESS_FINE_LOCATION"
            n == "camera_look" || n == "camera_window" || n == "set_flashlight" -> perms += "CAMERA"
            n == "send_sms" -> perms += "SEND_SMS"
            n == "read_sms" -> perms += "READ_SMS"
            n == "call_contact" || n == "call_control" -> perms += "CALL_PHONE"
            n == "read_call_log" -> perms += "READ_CALL_LOG"
            n in setOf("contact_lookup", "add_contact", "send_whatsapp_message", "whatsapp_call") -> perms += "READ_CONTACTS"
            n in setOf("file_manager", "memory_storage", "send_file_to_telegram") -> perms += "MANAGE_EXTERNAL_STORAGE"
            n == "read_unread_messages" || n == "notifications_list" -> perms += "BIND_NOTIFICATION_LISTENER_SERVICE"
            n == "life_activity_monitor" || n in setOf("guardian_get_dashboard", "guardian_get_daily_screen_time", "guardian_get_app_usage", "guardian_get_usage_report", "guardian_get_strike_mode_status") -> perms += "PACKAGE_USAGE_STATS"
            n in setOf("guardian_block_app", "guardian_configure_app_blocker", "guardian_configure_protection", "guardian_configure_reels_blocker", "guardian_start_focus", "guardian_activate_strike_mode", "guardian_add_website_rule") -> perms += "BIND_ACCESSIBILITY_SERVICE"
            n == "voice_auth_status" -> perms += "RECORD_AUDIO"
            n in setOf("gaming_monitor_control", "gaming_overlay_config", "gaming_gesture_lock") -> perms += "SYSTEM_ALERT_WINDOW"
            d.contains("overlay") || n == "open_chat_window" -> perms += "SYSTEM_ALERT_WINDOW"
        }
        return perms.toList()
    }

    internal fun inferPreconditions(name: String, description: String): ToolPreconditions {
        val n = name.lowercase(Locale.ROOT)
        val d = description.lowercase(Locale.ROOT)
        val needsUnlock = LockStateTaskPolicy.requiresUnlockedPhone(n)
        val needsShizuku = n.startsWith("shizuku_") || n in setOf("shizuku", "grant_shizuku_access", "deny_shizuku_access")
        val needsA11y = n in setOf(
            "click_ui_element", "type_text", "scroll_screen", "press_key", "inspect_screen",
            "browse_and_extract", "open_facebook_story", "check_messenger_unread",
            "youtube_accessibility_action", "unlock_phone", "unlock_app",
            "guardian_block_app", "guardian_configure_app_blocker", "guardian_configure_protection", "guardian_configure_reels_blocker", "guardian_start_focus", "guardian_activate_strike_mode"
        )
        val needsNetwork = n in setOf(
            "open_website", "search_in_chrome", "builtin_chrome_search", "browse_and_extract",
            "search_and_play_youtube", "search_youtube", "public_api", "download_file",
            "telegram_remote", "ask_claude_code", "analyze_image", "run_remote_command"
        ) || (d.contains("online") && d.contains("web"))
        val needsVaultPin = n in setOf("unlock_phone", "unlock_app")
        val fallback = when (n) {
            "click_ui_element", "type_text", "scroll_screen", "press_key", "inspect_screen" -> "shizuku_automation"
            "open_app", "close_app" -> "shizuku"
            "control_device_setting" -> "press_key"
            "look_at_screen" -> "inspect_screen"
            else -> null
        }
        return ToolPreconditions(
            requiresUnlockedScreen = needsUnlock,
            requiresAccessibility = needsA11y,
            requiresShizuku = needsShizuku,
            requiresNetwork = needsNetwork,
            requiresVaultPin = needsVaultPin,
            fallbackToolId = fallback
        )
    }

    internal fun inferDependencies(pre: ToolPreconditions, permissions: List<String>): List<String> = buildList {
        if (pre.requiresUnlockedScreen) add("unlock_phone")
        if (pre.requiresAccessibility) add("accessibility_service")
        if (pre.requiresShizuku) add("shizuku_server")
        if (pre.requiresNetwork) add("network_connectivity")
        if (pre.requiresVaultPin) add("secret_vault_pin")
        permissions.forEach { add("permission:$it") }
    }.distinct()

    internal fun inferRiskLevel(
        name: String,
        description: String,
        params: List<ToolParameterSpec>
    ): ToolRiskLevel {
        val n = name.lowercase(Locale.ROOT)
        val d = description.lowercase(Locale.ROOT)
        val hasConfirmParam = params.any { it.name == "confirmed" || it.name == "confirm" }
        return when {
            hasConfirmParam || n in setOf("panic_mode", "send_sms", "terminal_run", "terminal_task", "run_remote_command", "gaming_app_freeze", "gaming_command_center", "shizuku", "shizuku_system_control", "shizuku_app_intelligence", "shizuku_permissions_audit", "guardian_unblock_app", "guardian_end_focus", "guardian_remove_website_rule") ||
                d.contains("confirmed=true") || d.contains("irreversible") -> ToolRiskLevel.HIGH_CONFIRMATION
            n in setOf("unlock_phone", "unlock_app", "grant_shizuku_access", "deny_shizuku_access", "call_contact", "whatsapp_call", "control_device_setting", "power_settings", "gaming_mode_control", "guardian_block_app", "guardian_start_focus", "guardian_activate_strike_mode", "guardian_add_website_rule") -> ToolRiskLevel.MEDIUM
            else -> ToolRiskLevel.LOW
        }
    }
}
