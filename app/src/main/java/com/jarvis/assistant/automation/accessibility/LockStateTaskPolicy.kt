package com.jarvis.assistant.automation.accessibility

import android.app.KeyguardManager
import android.content.Context
import java.util.Locale

/**
 * Classifies ARKITAK tools by whether they can run while the device lock screen is active
 * (e.g., Screen Lock, background file transfer, Panic Mode, SMS, device status, alarms)
 * versus requiring the phone to be unlocked first (e.g., placing calls, opening apps, UI taps).
 */
object LockStateTaskPolicy {

    data class DeviceLockSnapshot(
        val isLocked: Boolean,
        val hasSavedPhonePin: Boolean,
        val accessibilityReady: Boolean
    )

    val LOCK_SAFE_TOOLS: Set<String> = setOf(
        "lock_screen",
        "wake_screen",
        "panic_mode",
        "device_status",
        "notifications_list",
        "app_usage",
        "list_installed_apps",
        "set_alarm",
        "set_timer",
        "ringer_mode",
        "do_not_disturb",
        "vibrate",
        "set_system_setting",
        "send_file_to_telegram",
        "file_manager",
        "download_file",
        "read_sms",
        "read_call_log",
        "contact_lookup",
        "calendar_event",
        "send_sms",
        "bluetooth_devices",
        "clipboard_set",
        "close_app",
        "memory_save",
        "memory_recall",
        "memory_forget",
        "memory_update",
        "project_update",
        "person_note",
        "profile_get",
        "memory_stats",
        "memory_export",
        "memory_approve",
        "telegram_remote",
        "call_assistant",
        "chat_proxy",
        "voice_auth_status",
        "cooling_decision",
        "snooze_arkitak",
        "sleep_mode",
        "go_offline_mode",
        "vault_list",
        "unlock_phone",
        "toggle_torch",
        "toggle_wifi",
        "toggle_bluetooth",
        "tool_registry",
        "companion_preferences",
        "special_popup",
        "plan_autonomous_task",
        "execute_tool_batch",
        "plan_and_execute",
        "life_activity_monitor",
        "routine_scheduler",
        "english_tutor",
        "guardian_get_dashboard",
        "guardian_get_daily_screen_time",
        "guardian_get_app_usage",
        "guardian_get_blocked_apps",
        "guardian_block_app",
        "guardian_unblock_app",
        "guardian_get_focus_status",
        "guardian_start_focus",
        "guardian_end_focus",
        "guardian_activate_strike_mode",
        "guardian_get_strike_mode_status",
        "guardian_get_website_rules",
        "guardian_add_website_rule",
        "guardian_remove_website_rule",
        "guardian_get_reels_blocker_status",
        "guardian_configure_reels_blocker",
        "guardian_get_usage_report",
        "guardian_get_security_status",
        "schedule_task",
        "list_scheduled_tasks",
        "pause_scheduled_task",
        "resume_scheduled_task",
        "cancel_scheduled_task",
        "search_past_conversations",
        "analyze_image",
        "run_remote_command",
        "gaming_monitor_control",
        "gaming_smart_cooling",
        "gaming_app_freeze",
        "gaming_command_center",
        "gaming_gesture_lock",
        "autonomous_intelligence"
    )

    val UNLOCK_REQUIRED_TOOLS: Set<String> = setOf(
        "call_contact",
        "whatsapp_call",
        "send_whatsapp_message",
        "send_instagram_message",
        "send_messenger_message",
        "open_app",
        "open_website",
        "browse_and_extract",
        "search_in_chrome",
        "search_and_play_youtube",
        "play_music",
        "click_ui_element",
        "type_text",
        "scroll_screen",
        "press_key",
        "inspect_screen",
        "check_messenger_unread",
        "check_instagram_unread",
        "check_whatsapp_unread",
        "unlock_app",
        "open_vault",
        "camera_look",
        "permission_center",
        "shizuku",
        "open_telegram_chat",
        "open_memory_dashboard",
        "run_feature_check",
        "device_action",
        "agent_screenshot",
        "gaming_mode_control",
        "gaming_overlay_config",
        "guardian_open_screen"
    )

    @Volatile
    internal var lockedChecker: (Context) -> Boolean = { ctx ->
        try {
            val km = ctx.applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isKeyguardLocked == true
        } catch (_: Exception) {
            false
        }
    }

    @Volatile
    internal var unlockExecutor: suspend (Context) -> UnlockEngine.Result = { ctx ->
        UnlockEngine.unlockPhone(ctx)
    }

    internal fun resetForTest() {
        lockedChecker = { ctx ->
            try {
                val km = ctx.applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                km?.isKeyguardLocked == true
            } catch (_: Exception) {
                false
            }
        }
        unlockExecutor = { ctx -> UnlockEngine.unlockPhone(ctx) }
    }

    fun requiresUnlockedPhone(toolName: String): Boolean {
        val norm = toolName.trim().lowercase(Locale.ROOT)
        if (norm in LOCK_SAFE_TOOLS) return false
        return norm in UNLOCK_REQUIRED_TOOLS
    }

    fun canRunWhileLocked(toolName: String): Boolean = !requiresUnlockedPhone(toolName)

    fun isDeviceLocked(ctx: Context): Boolean = lockedChecker(ctx)

    fun inspect(ctx: Context): DeviceLockSnapshot {
        val app = ctx.applicationContext
        val locked = isDeviceLocked(app)
        val hasPin = try {
            com.jarvis.assistant.security.SecretVault.hasPhone(app)
        } catch (_: Exception) {
            false
        }
        val a11yReady = JarvisAccessibilityService.instance != null
        return DeviceLockSnapshot(
            isLocked = locked,
            hasSavedPhonePin = hasPin,
            accessibilityReady = a11yReady
        )
    }

    /**
     * If [toolName] requires an unlocked phone and the device is currently locked, attempts to unlock
     * the phone automatically using [UnlockEngine.unlockPhone]. Returns null when no unlock was needed.
     */
    suspend fun ensureUnlockedForToolIfNeeded(ctx: Context, toolName: String): UnlockEngine.Result? {
        if (!requiresUnlockedPhone(toolName)) return null
        val app = ctx.applicationContext
        if (!isDeviceLocked(app)) return null
        return unlockExecutor(app)
    }
}
