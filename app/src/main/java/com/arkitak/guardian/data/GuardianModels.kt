package com.arkitak.guardian.data

import org.json.JSONArray
import org.json.JSONObject

enum class GuardianAppCategory(val displayName: String) {
    ESSENTIAL("Essential & Emergency"),
    PRODUCTIVITY("Productivity & Learning"),
    COMMUNICATION("Communication & Messaging"),
    SOCIAL_MEDIA("Social Media"),
    ENTERTAINMENT("Entertainment & Short Video"),
    GAMING("Gaming"),
    CUSTOM_RESTRICTED("Custom Restricted");

    companion object {
        fun fromString(raw: String?): GuardianAppCategory =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: SOCIAL_MEDIA
    }
}

enum class BlockerDomainType(val key: String) {
    APP("app_blocker"),
    WEBSITE("website_blocker"),
    KEYWORD("keyword_blocker"),
    REELS("reel_blocker"),
    FOCUS_MODE("focus_mode"),
    STRIKE_MODE("strike_mode")
}

enum class ScheduleRuleType { BLOCK, CHEAT }
enum class ScheduleRecurrence { DAILY, WEEKLY, ALWAYS, HOURLY }

enum class ToolRiskTier {
    READ_ONLY,
    REVERSIBLE,
    RESTRICTIVE,
    SECURITY_SENSITIVE
}

data class ScreenTimeDay(
    val dateKey: String,
    val dayOfWeek: String,
    val minutes: Int
)

data class AppUsageStat(
    val packageName: String,
    val appLabel: String,
    val category: GuardianAppCategory,
    val foregroundMinutes: Int,
    val launchCount: Int,
    val lastUsedMs: Long,
    val isBlockedNow: Boolean = false,
    val dailyQuotaMinutes: Int = 0,
    val dailyLaunchLimit: Int = 0
)

data class FocusSessionState(
    val isActive: Boolean = false,
    val profileName: String = "",
    val startedAtMs: Long = 0L,
    val endAtMs: Long = 0L,
    val breakMinutes: Int = 5,
    val isStrict: Boolean = false,
    val allowedPackages: Set<String> = emptySet(),
    val blockAllExceptAllowed: Boolean = true
) {
    fun remainingMinutes(nowMs: Long = System.currentTimeMillis()): Int {
        if (!isActive || endAtMs <= nowMs) return 0
        return ((endAtMs - nowMs + 59_999L) / 60_000L).toInt().coerceAtLeast(0)
    }

    fun toJson(nowMs: Long = System.currentTimeMillis()): JSONObject = JSONObject()
        .put("isActive", isActive)
        .put("profileName", profileName)
        .put("startedAtMs", startedAtMs)
        .put("endAtMs", endAtMs)
        .put("remainingMinutes", remainingMinutes(nowMs))
        .put("breakMinutes", breakMinutes)
        .put("isStrict", isStrict)
        .put("allowedPackages", JSONArray(allowedPackages.toList()))
}

enum class StrikeStage(val level: Int, val label: String) {
    NORMAL(0, "Healthy"),
    WARNING_80(1, "80% Advisory Warning"),
    WARNING_90(2, "90% High Alert"),
    STRIKE_ENFORCED_100(3, "100% Strike Mode Enforced")
}

data class StrikeModeStatus(
    val enabled: Boolean,
    val todayScreenTimeMinutes: Int,
    val dailyLimitMinutes: Int,
    val usagePercent: Int,
    val stage: StrikeStage,
    val enforcedNow: Boolean,
    val emergencyExceptionActive: Boolean,
    val exceptionReason: String,
    val exceptionUntilMs: Long,
    val restrictedCategories: Set<GuardianAppCategory>,
    val shieldScore: Int,
    val activeAddictionLocksCount: Int = 0,
    val addictedAppsDetected: List<String> = emptyList(),
    val addictionMonitoringEnabled: Boolean = true,
    val perAppAddictionMinutes: Int = com.arkitak.guardian.core.GuardianConstants.DEFAULT_STRIKE_PER_APP_ADDICTION_MINUTES,
    val perAppLockHours: Int = com.arkitak.guardian.core.GuardianConstants.DEFAULT_STRIKE_ADDICTION_LOCK_HOURS
) {
    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("todayScreenTimeMinutes", todayScreenTimeMinutes)
        .put("dailyLimitMinutes", dailyLimitMinutes)
        .put("remainingMinutes", (dailyLimitMinutes - todayScreenTimeMinutes).coerceAtLeast(0))
        .put("usagePercent", usagePercent)
        .put("stage", stage.name)
        .put("stageLabel", stage.label)
        .put("enforcedNow", enforcedNow)
        .put("emergencyExceptionActive", emergencyExceptionActive)
        .put("exceptionReason", exceptionReason)
        .put("exceptionUntilMs", exceptionUntilMs)
        .put("restrictedCategories", JSONArray(restrictedCategories.map { it.name }))
        .put("shieldScore", shieldScore)
        .put("activeAddictionLocksCount", activeAddictionLocksCount)
        .put("addictedAppsDetected", JSONArray(addictedAppsDetected))
        .put("addictionMonitoringEnabled", addictionMonitoringEnabled)
        .put("perAppAddictionMinutes", perAppAddictionMinutes)
        .put("perAppLockHours", perAppLockHours)
}

data class GuardianSecurityStatus(
    val accessibilityEnabled: Boolean,
    val usageAccessGranted: Boolean,
    val overlayGranted: Boolean,
    val notificationsGranted: Boolean,
    val vpnConsentGranted: Boolean,
    val dnsVpnRunning: Boolean,
    val deviceAdminEnabled: Boolean,
    val batteryOptimizationIgnored: Boolean,
    val strictModeEnabled: Boolean,
    val antiUninstallEnabled: Boolean,
    val pinConfigured: Boolean,
    val unlockDelaySeconds: Int
) {
    fun toJson(): JSONObject = JSONObject()
        .put("accessibilityEnabled", accessibilityEnabled)
        .put("usageAccessGranted", usageAccessGranted)
        .put("overlayGranted", overlayGranted)
        .put("notificationsGranted", notificationsGranted)
        .put("vpnConsentGranted", vpnConsentGranted)
        .put("dnsVpnRunning", dnsVpnRunning)
        .put("deviceAdminEnabled", deviceAdminEnabled)
        .put("batteryOptimizationIgnored", batteryOptimizationIgnored)
        .put("strictModeEnabled", strictModeEnabled)
        .put("antiUninstallEnabled", antiUninstallEnabled)
        .put("pinConfigured", pinConfigured)
        .put("unlockDelaySeconds", unlockDelaySeconds)
}

data class ReelsBlockerConfig(
    val enabled: Boolean,
    val responseMode: Int,
    val instagramEnabled: Boolean,
    val youtubeShortsEnabled: Boolean,
    val tiktokEnabled: Boolean,
    val facebookReelsEnabled: Boolean,
    val snapchatSpotlightEnabled: Boolean,
    val browserShortsEnabled: Boolean,
    val allowInstagramInbox: Boolean,
    val dailyLimit: Int,
    val interceptedToday: Int
) {
    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("responseMode", responseMode)
        .put("instagramEnabled", instagramEnabled)
        .put("youtubeShortsEnabled", youtubeShortsEnabled)
        .put("tiktokEnabled", tiktokEnabled)
        .put("facebookReelsEnabled", facebookReelsEnabled)
        .put("snapchatSpotlightEnabled", snapchatSpotlightEnabled)
        .put("browserShortsEnabled", browserShortsEnabled)
        .put("allowInstagramInbox", allowInstagramInbox)
        .put("dailyLimit", dailyLimit)
        .put("interceptedToday", interceptedToday)
}

data class GuardianDashboardSummary(
    val dateKey: String,
    val todayScreenTimeMinutes: Int,
    val dailyLimitMinutes: Int,
    val remainingMinutes: Int,
    val shieldScore: Int,
    val focusStreakDays: Int,
    val blockedTodayCount: Int,
    val reelsBlockedToday: Int,
    val blockedAppsCount: Int,
    val websiteRulesCount: Int,
    val keywordRulesCount: Int,
    val focusStatus: FocusSessionState,
    val strikeStatus: StrikeModeStatus,
    val reelsConfig: ReelsBlockerConfig,
    val securityStatus: GuardianSecurityStatus,
    val topApps: List<AppUsageStat>,
    val weeklyTrend: List<ScreenTimeDay>
) {
    fun toJson(): JSONObject = JSONObject()
        .put("dateKey", dateKey)
        .put("todayScreenTimeMinutes", todayScreenTimeMinutes)
        .put("dailyLimitMinutes", dailyLimitMinutes)
        .put("remainingMinutes", remainingMinutes)
        .put("shieldScore", shieldScore)
        .put("focusStreakDays", focusStreakDays)
        .put("blockedTodayCount", blockedTodayCount)
        .put("reelsBlockedToday", reelsBlockedToday)
        .put("blockedAppsCount", blockedAppsCount)
        .put("websiteRulesCount", websiteRulesCount)
        .put("keywordRulesCount", keywordRulesCount)
        .put("focusStatus", focusStatus.toJson())
        .put("strikeStatus", strikeStatus.toJson())
        .put("reelsConfig", reelsConfig.toJson())
        .put("securityStatus", securityStatus.toJson())
}
