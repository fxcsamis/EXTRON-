package com.arkotak.guardian.navigation

import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
sealed interface GuardianDestination {
    @Serializable data object GuardianHome : GuardianDestination
    @Serializable data object ScreenTimeDashboard : GuardianDestination
    @Serializable data object AppBlockerScreen : GuardianDestination
    @Serializable data object ReelsBlockerScreen : GuardianDestination
    @Serializable data object WebsiteProtectionScreen : GuardianDestination
    @Serializable data object KeywordFilterScreen : GuardianDestination
    @Serializable data object FocusModeScreen : GuardianDestination
    @Serializable data object StrikeModeScreen : GuardianDestination
    @Serializable data object ScheduleManagerScreen : GuardianDestination
    @Serializable data object UsageAnalyticsScreen : GuardianDestination
    @Serializable data object GuardianSecurityScreen : GuardianDestination
    @Serializable data object GuardianSettingsScreen : GuardianDestination

    companion object {
        fun fromKey(raw: String?): GuardianDestination {
            val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
                .replace('-', '_')
                .replace(' ', '_')
            return when (clean) {
                "", "home", "dashboard", "guardian", "guardian_home" -> GuardianHome
                "screen_time", "screentime", "screen_time_dashboard" -> ScreenTimeDashboard
                "apps", "app_blocker", "app_blocking", "block_apps" -> AppBlockerScreen
                "reels", "shorts", "reels_blocker", "shorts_blocker" -> ReelsBlockerScreen
                "website", "websites", "website_protection", "dns", "vpn" -> WebsiteProtectionScreen
                "keyword", "keywords", "keyword_filter", "keyword_blocker" -> KeywordFilterScreen
                "focus", "focus_mode", "pomodoro" -> FocusModeScreen
                "strike", "strike_mode" -> StrikeModeScreen
                "schedule", "schedules", "schedule_manager" -> ScheduleManagerScreen
                "analytics", "reports", "usage_analytics", "usage_report" -> UsageAnalyticsScreen
                "security", "permissions", "strict_mode", "guardian_security" -> GuardianSecurityScreen
                "settings", "license", "about", "guardian_settings" -> GuardianSettingsScreen
                else -> GuardianHome
            }
        }

        fun keyOf(dest: GuardianDestination): String = when (dest) {
            GuardianHome -> "guardian_home"
            ScreenTimeDashboard -> "screen_time_dashboard"
            AppBlockerScreen -> "app_blocker"
            ReelsBlockerScreen -> "reels_blocker"
            WebsiteProtectionScreen -> "website_protection"
            KeywordFilterScreen -> "keyword_filter"
            FocusModeScreen -> "focus_mode"
            StrikeModeScreen -> "strike_mode"
            ScheduleManagerScreen -> "schedule_manager"
            UsageAnalyticsScreen -> "usage_analytics"
            GuardianSecurityScreen -> "guardian_security"
            GuardianSettingsScreen -> "guardian_settings"
        }

        fun titleOf(dest: GuardianDestination): String = when (dest) {
            GuardianHome -> "Arkotak Guardian"
            ScreenTimeDashboard -> "Screen Time"
            AppBlockerScreen -> "App Blocker"
            ReelsBlockerScreen -> "Reels & Shorts Blocker"
            WebsiteProtectionScreen -> "Website & DNS Shield"
            KeywordFilterScreen -> "Keyword Filter"
            FocusModeScreen -> "Focus Mode"
            StrikeModeScreen -> "Adaptive Strike Mode"
            ScheduleManagerScreen -> "Schedules & Limits"
            UsageAnalyticsScreen -> "Usage Analytics"
            GuardianSecurityScreen -> "Security & Anti-Tamper"
            GuardianSettingsScreen -> "Guardian Settings"
        }
    }
}
