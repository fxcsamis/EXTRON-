package com.arkitak.guardian.agent

import android.content.Context
import android.content.Intent
import com.arkitak.guardian.analytics.GuardianStatsEngine
import com.arkitak.guardian.analytics.ScreenTimeCalculator
import com.arkitak.guardian.core.AppCategoryClassifier
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.core.TimeTools
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.PreloadedPacks
import com.arkitak.guardian.data.ToolRiskTier
import com.arkitak.guardian.focus.FocusEngine
import com.arkitak.guardian.security.AntiUninstallDetector
import com.arkitak.guardian.security.PermissionHelper
import com.arkitak.guardian.security.StrictModeController
import com.arkitak.guardian.security.SystemExclusionManager
import com.arkitak.guardian.strike.StrikeModeEngine
import com.arkitak.guardian.website.GuardianDnsVpnService
import com.arkitak.guardian.website.WebsiteBlockerDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Typed Agent Tool Registry for ARKITAK GUARDIAN (21 tools).
 *
 * Enforces input validation, risk-tier categorization, explicit confirmation + Strict Mode PIN
 * gates for restrictive/destructive mutations, structured JSON responses, and audit logging.
 */
object GuardianToolRegistry {

    const val TOOL_GET_DASHBOARD = "guardian_get_dashboard"
    const val TOOL_GET_DAILY_SCREEN_TIME = "guardian_get_daily_screen_time"
    const val TOOL_GET_APP_USAGE = "guardian_get_app_usage"
    const val TOOL_GET_BLOCKED_APPS = "guardian_get_blocked_apps"
    const val TOOL_BLOCK_APP = "guardian_block_app"
    const val TOOL_UNBLOCK_APP = "guardian_unblock_app"
    const val TOOL_CONFIGURE_APP_BLOCKER = "guardian_configure_app_blocker"
    const val TOOL_CONFIGURE_PROTECTION = "guardian_configure_protection"
    const val TOOL_GET_FOCUS_STATUS = "guardian_get_focus_status"
    const val TOOL_START_FOCUS = "guardian_start_focus"
    const val TOOL_END_FOCUS = "guardian_end_focus"
    const val TOOL_ACTIVATE_STRIKE_MODE = "guardian_activate_strike_mode"
    const val TOOL_GET_STRIKE_MODE_STATUS = "guardian_get_strike_mode_status"
    const val TOOL_GET_WEBSITE_RULES = "guardian_get_website_rules"
    const val TOOL_ADD_WEBSITE_RULE = "guardian_add_website_rule"
    const val TOOL_REMOVE_WEBSITE_RULE = "guardian_remove_website_rule"
    const val TOOL_GET_REELS_BLOCKER_STATUS = "guardian_get_reels_blocker_status"
    const val TOOL_CONFIGURE_REELS_BLOCKER = "guardian_configure_reels_blocker"
    const val TOOL_GET_USAGE_REPORT = "guardian_get_usage_report"
    const val TOOL_GET_SECURITY_STATUS = "guardian_get_security_status"
    const val TOOL_OPEN_SCREEN = "guardian_open_screen"

    val TOOL_NAMES: Set<String> = setOf(
        TOOL_GET_DASHBOARD,
        TOOL_GET_DAILY_SCREEN_TIME,
        TOOL_GET_APP_USAGE,
        TOOL_GET_BLOCKED_APPS,
        TOOL_BLOCK_APP,
        TOOL_UNBLOCK_APP,
        TOOL_CONFIGURE_APP_BLOCKER,
        TOOL_CONFIGURE_PROTECTION,
        TOOL_GET_FOCUS_STATUS,
        TOOL_START_FOCUS,
        TOOL_END_FOCUS,
        TOOL_ACTIVATE_STRIKE_MODE,
        TOOL_GET_STRIKE_MODE_STATUS,
        TOOL_GET_WEBSITE_RULES,
        TOOL_ADD_WEBSITE_RULE,
        TOOL_REMOVE_WEBSITE_RULE,
        TOOL_GET_REELS_BLOCKER_STATUS,
        TOOL_CONFIGURE_REELS_BLOCKER,
        TOOL_GET_USAGE_REPORT,
        TOOL_GET_SECURITY_STATUS,
        TOOL_OPEN_SCREEN
    )

    val RISK_TIERS: Map<String, ToolRiskTier> = mapOf(
        TOOL_GET_DASHBOARD to ToolRiskTier.READ_ONLY,
        TOOL_GET_DAILY_SCREEN_TIME to ToolRiskTier.READ_ONLY,
        TOOL_GET_APP_USAGE to ToolRiskTier.READ_ONLY,
        TOOL_GET_BLOCKED_APPS to ToolRiskTier.READ_ONLY,
        TOOL_BLOCK_APP to ToolRiskTier.RESTRICTIVE,
        TOOL_UNBLOCK_APP to ToolRiskTier.SECURITY_SENSITIVE,
        TOOL_CONFIGURE_APP_BLOCKER to ToolRiskTier.RESTRICTIVE,
        TOOL_CONFIGURE_PROTECTION to ToolRiskTier.RESTRICTIVE,
        TOOL_GET_FOCUS_STATUS to ToolRiskTier.READ_ONLY,
        TOOL_START_FOCUS to ToolRiskTier.RESTRICTIVE,
        TOOL_END_FOCUS to ToolRiskTier.SECURITY_SENSITIVE,
        TOOL_ACTIVATE_STRIKE_MODE to ToolRiskTier.RESTRICTIVE,
        TOOL_GET_STRIKE_MODE_STATUS to ToolRiskTier.READ_ONLY,
        TOOL_GET_WEBSITE_RULES to ToolRiskTier.READ_ONLY,
        TOOL_ADD_WEBSITE_RULE to ToolRiskTier.RESTRICTIVE,
        TOOL_REMOVE_WEBSITE_RULE to ToolRiskTier.SECURITY_SENSITIVE,
        TOOL_GET_REELS_BLOCKER_STATUS to ToolRiskTier.READ_ONLY,
        TOOL_CONFIGURE_REELS_BLOCKER to ToolRiskTier.RESTRICTIVE,
        TOOL_GET_USAGE_REPORT to ToolRiskTier.READ_ONLY,
        TOOL_GET_SECURITY_STATUS to ToolRiskTier.READ_ONLY,
        TOOL_OPEN_SCREEN to ToolRiskTier.REVERSIBLE
    )

    private val KNOWN_DESTINATIONS = listOf(
        "guardian_home",
        "screen_time_dashboard",
        "app_blocker",
        "reels_blocker",
        "website_protection",
        "keyword_filter",
        "focus_mode",
        "strike_mode",
        "schedule_manager",
        "usage_analytics",
        "guardian_security",
        "guardian_settings"
    )

    fun declarations(): List<JSONObject> = listOf(
        decl(
            TOOL_GET_DASHBOARD,
            "Read complete Arkitak Guardian digital wellness dashboard summary including Shield Score, Focus Streak, today's screen time, Strike Mode status, Focus Mode status, blocked counts, and permission health.",
            emptyMap(),
            emptyList()
        ),
        decl(
            TOOL_GET_DAILY_SCREEN_TIME,
            "Read total daily screen time in minutes for today or recent days from UsageStatsManager.",
            mapOf(
                "days" to prop("INTEGER", "Number of days to summarize (1 for today, up to 30). Default 1.")
            ),
            emptyList()
        ),
        decl(
            TOOL_GET_APP_USAGE,
            "Get per-app foreground usage minutes, launch count, category, and block status for today. Optionally filter by app_name or package_name.",
            mapOf(
                "app_name" to prop("STRING", "Optional app name or package filter."),
                "package_name" to prop("STRING", "Optional exact Android package name."),
                "limit" to prop("INTEGER", "Maximum number of apps to return (1-50, default 15).")
            ),
            emptyList()
        ),
        decl(
            TOOL_GET_BLOCKED_APPS,
            "List all currently blocked apps, app daily quotas, launch limits, cooldowns, and permanently allowlisted apps.",
            emptyMap(),
            emptyList()
        ),
        decl(
            TOOL_BLOCK_APP,
            "Block a specific app (or set daily quota/launch limit) in Arkitak Guardian. Uses Direct Auto-Back (zero Paused overlay) by default when direct_back_mode=true, or shows the Paused overlay when direct_back_mode=false.",
            mapOf(
                "app_name" to prop("STRING", "Human-readable app name such as YouTube, TikTok, Instagram, Facebook, Chrome."),
                "package_name" to prop("STRING", "Exact Android package name (e.g., com.google.android.youtube)."),
                "duration_minutes" to prop("INTEGER", "Optional timed block duration in minutes (0 = permanent until unblocked)."),
                "daily_limit_minutes" to prop("INTEGER", "Optional daily usage quota in minutes before blocking."),
                "launch_limit_per_day" to prop("INTEGER", "Optional daily app launch cap."),
                "cooldown_seconds" to prop("INTEGER", "Optional re-entry cooldown in seconds."),
                "strict_locked" to prop("BOOLEAN", "If true, requires Guardian PIN / delay to unblock."),
                "direct_back_mode" to prop("BOOLEAN", "Optional. true = auto-Back without showing Paused overlay; false = show Paused overlay."),
                "reason" to prop("STRING", "Optional reason recorded in audit logs.")
            ),
            emptyList()
        ),
        decl(
            TOOL_UNBLOCK_APP,
            "Unblock a specific app (or all apps if all=true). Requires explicit owner confirmation (confirmed=true) and Guardian PIN if Strict Mode or strict lock is active.",
            mapOf(
                "app_name" to prop("STRING", "App name to unblock."),
                "package_name" to prop("STRING", "Exact Android package name to unblock."),
                "all" to prop("BOOLEAN", "Set true to unblock all manually blocked non-strict apps (or strict apps with PIN)."),
                "confirmed" to prop("BOOLEAN", "Must be true after explicit user approval."),
                "pin" to prop("STRING", "Guardian PIN if Strict Mode or strict lock is enabled."),
                "reason" to prop("STRING", "Optional reason for unblocking.")
            ),
            listOf("confirmed")
        ),
        decl(
            TOOL_CONFIGURE_APP_BLOCKER,
            "Configure Arkitak Guardian App Blocker globally or for a specific app: enable/disable App Blocker, switch direct_back_mode (true = direct auto-Back with NO Paused overlay, false = Paused overlay), update quotas/launch limits/cooldowns, or allowlist an app (never bypasses Strike Addiction Health Locks).",
            mapOf(
                "enabled" to prop("BOOLEAN", "Enable (true) or disable (false) App Blocker engine. Disabling requires confirmed=true."),
                "direct_back_mode" to prop("BOOLEAN", "true = blocked & Strike-locked apps step back automatically with zero Paused overlay; false = show Paused overlay."),
                "app_name" to prop("STRING", "Optional app name for quota/allowlist changes."),
                "package_name" to prop("STRING", "Optional exact Android package name."),
                "daily_limit_minutes" to prop("INTEGER", "Optional daily quota in minutes (0 = off)."),
                "launch_limit_per_day" to prop("INTEGER", "Optional max launches per day (0 = off)."),
                "cooldown_seconds" to prop("INTEGER", "Optional cooldown in seconds (0 = off)."),
                "allowlist" to prop("BOOLEAN", "Optional true to allowlist / false to un-allowlist target app (refused if Strike Addiction Health Lock is active)."),
                "confirmed" to prop("BOOLEAN", "Must be true when disabling App Blocker or allowlisting an app."),
                "pin" to prop("STRING", "Guardian PIN if Strict Mode is enabled.")
            ),
            emptyList()
        ),
        decl(
            TOOL_CONFIGURE_PROTECTION,
            "Configure Arkitak Guardian global protection layers: master monitoring, Website Blocker, Adult Pack, Family-Safe DNS (1.1.1.3), Search Keyword Filter, custom blocked keywords, and Direct Auto-Back mode.",
            mapOf(
                "monitoring_enabled" to prop("BOOLEAN", "Enable/disable master Guardian monitoring. Disabling requires confirmed=true."),
                "website_blocker_enabled" to prop("BOOLEAN", "Enable/disable browser Website Blocker. Disabling requires confirmed=true."),
                "adult_pack_enabled" to prop("BOOLEAN", "Enable/disable adult domain & keyword pack. Disabling requires confirmed=true."),
                "safe_search_enforced" to prop("BOOLEAN", "Enable/disable family-safe DNS (1.1.1.3) & SafeSearch."),
                "keyword_filter_enabled" to prop("BOOLEAN", "Enable/disable search Keyword Shield. Disabling requires confirmed=true."),
                "add_keyword" to prop("STRING", "Optional blocked search keyword to add."),
                "remove_keyword" to prop("STRING", "Optional blocked search keyword to remove (requires confirmed=true)."),
                "direct_back_mode" to prop("BOOLEAN", "Optional. true = auto-Back without Paused overlay; false = Paused overlay."),
                "confirmed" to prop("BOOLEAN", "Required true when disabling any protection shield or removing a keyword."),
                "pin" to prop("STRING", "Guardian PIN if Strict Mode is enabled.")
            ),
            emptyList()
        ),
        decl(
            TOOL_GET_FOCUS_STATUS,
            "Get current Focus Mode session status, remaining time, active profile, presets, and recent focus sessions.",
            emptyMap(),
            emptyList()
        ),
        decl(
            TOOL_START_FOCUS,
            "Start a Focus Mode session (POMODORO_25, DEEP_WORK_50, DEEP_FOCUS_90, CLASS, OFFICE, STUDY, or CUSTOM) blocking non-essential distraction apps.",
            mapOf(
                "profile" to prop("STRING", "Preset profile: POMODORO_25, DEEP_WORK_50, DEEP_FOCUS_90, CLASS, OFFICE, STUDY, or CUSTOM."),
                "duration_minutes" to prop("INTEGER", "Focus duration in minutes (1-720)."),
                "break_minutes" to prop("INTEGER", "Break duration in minutes (0-60)."),
                "allowed_apps" to prop("STRING", "Optional comma-separated app names or packages allowed during this session."),
                "strict" to prop("BOOLEAN", "If true, prevents ending early without Guardian PIN/delay.")
            ),
            emptyList()
        ),
        decl(
            TOOL_END_FOCUS,
            "End the active Focus Mode session early. Requires explicit confirmation (confirmed=true) and Guardian PIN if Strict Mode or strict session is active.",
            mapOf(
                "confirmed" to prop("BOOLEAN", "Must be true to end an active focus session."),
                "pin" to prop("STRING", "Guardian PIN if strict lock is active."),
                "reason" to prop("STRING", "Optional reason for ending focus early.")
            ),
            listOf("confirmed")
        ),
        decl(
            TOOL_ACTIVATE_STRIKE_MODE,
            "Configure or activate Strike Mode (daily screen-time budget with 80%/90% warnings and 100% category enforcement while keeping calls/essentials safe), or grant an emergency exception when sick/urgent.",
            mapOf(
                "enabled" to prop("BOOLEAN", "Enable (true) or disable (false) Strike Mode. Disabling requires confirmed=true."),
                "daily_limit_minutes" to prop("INTEGER", "Daily screen-time budget in minutes (30-720, default 300 = 5h)."),
                "restricted_categories" to prop("STRING", "Comma-separated categories to restrict at 100%: SOCIAL_MEDIA, ENTERTAINMENT, GAMING, CUSTOM_RESTRICTED, COMMUNICATION, PRODUCTIVITY."),
                "addiction_monitoring_enabled" to prop("BOOLEAN", "Enable daily per-app addiction analysis and unbypassable health locks (default true)."),
                "per_app_addiction_minutes" to prop("INTEGER", "Single-app daily minutes threshold before enforcing an unbypassable Strike Health Lock (15-480, default 90)."),
                "per_app_lock_hours" to prop("INTEGER", "Hours an addicted app stays unbypassably locked once triggered (1-72, default 12)."),
                "force_immediate_strike" to prop("BOOLEAN", "Set true to immediately enforce Strike Mode restrictions."),
                "direct_back_mode" to prop("BOOLEAN", "Optional. true = blocked/Strike-locked apps step back automatically with NO Paused overlay; false = show Paused overlay."),
                "grant_emergency_exception" to prop("BOOLEAN", "Set true to grant a temporary respectful emergency/sick exemption for general Strike categories (does NOT unlock unbypassable addiction locks)."),
                "exception_minutes" to prop("INTEGER", "Duration in minutes for emergency exception (5-720, default 60)."),
                "reason" to prop("STRING", "Reason logged in strike_events & audit log."),
                "confirmed" to prop("BOOLEAN", "Required true when disabling Strike Mode or activating immediate strict restrictions."),
                "pin" to prop("STRING", "Guardian PIN if Strict Mode is enabled.")
            ),
            emptyList()
        ),
        decl(
            TOOL_GET_STRIKE_MODE_STATUS,
            "Inspect current Strike Mode usage percentage, active stage (NORMAL, WARNING_80, WARNING_90, STRIKE_ENFORCED_100), restricted categories, and emergency exceptions.",
            emptyMap(),
            emptyList()
        ),
        decl(
            TOOL_GET_WEBSITE_RULES,
            "List website protection state (DNS VPN status, SafeSearch, enabled block packs, blocked/allowlisted domains, and keyword filters).",
            emptyMap(),
            emptyList()
        ),
        decl(
            TOOL_ADD_WEBSITE_RULE,
            "Add a domain to Arkitak Guardian's Website Blocker or Allowlist (enforced by Browser Accessibility & Local DNS VPN).",
            mapOf(
                "domain" to prop("STRING", "Domain or URL to block or allowlist (e.g., example.com)."),
                "category" to prop("STRING", "Rule category label (custom, adult, gambling, social, streaming, gaming)."),
                "is_allowlist" to prop("BOOLEAN", "Set true to allowlist domain instead of blocking.")
            ),
            listOf("domain")
        ),
        decl(
            TOOL_REMOVE_WEBSITE_RULE,
            "Remove a blocked or allowlisted website domain rule. Requires explicit confirmation (confirmed=true) and Guardian PIN if Strict Mode is enabled.",
            mapOf(
                "domain" to prop("STRING", "Domain to remove from rules."),
                "confirmed" to prop("BOOLEAN", "Must be true after explicit user confirmation."),
                "pin" to prop("STRING", "Guardian PIN if Strict Mode is enabled.")
            ),
            listOf("domain", "confirmed")
        ),
        decl(
            TOOL_GET_REELS_BLOCKER_STATUS,
            "Get Reels & Shorts Blocker status across Instagram, YouTube Shorts, TikTok, Facebook Reels, Snapchat Spotlight, browser shorts, IG DM inbox preservation, today's interceptions, and real Accessibility/Overlay enforcement readiness.",
            emptyMap(),
            emptyList()
        ),
        decl(
            TOOL_CONFIGURE_REELS_BLOCKER,
            "Enable, disable, or customize Reels & Shorts Blocker (YouTube Shorts, TikTok, Instagram Reels, Facebook Reels, Snapchat Spotlight, browser shorts) and response mode (direct_back / back = clean 1-step Back with NO Paused overlay, home_feed, hard_block). Always report Accessibility readiness honestly.",
            mapOf(
                "enabled" to prop("BOOLEAN", "Enable (true) or disable (false) master Reels & Shorts Blocker."),
                "response_mode" to prop("STRING", "Response mode: 'direct_back' or 'back' (default, 1-step Back with NO Paused overlay), 'home_feed', or 'hard_block'."),
                "youtube_shorts" to prop("BOOLEAN", "Block YouTube Shorts."),
                "instagram_reels" to prop("BOOLEAN", "Block Instagram Reels."),
                "tiktok" to prop("BOOLEAN", "Block TikTok short-video feed."),
                "facebook_reels" to prop("BOOLEAN", "Block Facebook Reels."),
                "snapchat_spotlight" to prop("BOOLEAN", "Block Snapchat Spotlight."),
                "browser_shorts" to prop("BOOLEAN", "Block short-video URLs inside mobile browsers."),
                "allow_instagram_inbox" to prop("BOOLEAN", "Preserve Instagram Direct Messages inbox."),
                "daily_limit" to prop("INTEGER", "Daily short-video allowance count before blocking (0 = block immediately)."),
                "confirmed" to prop("BOOLEAN", "Must be true when disabling master Reels Blocker."),
                "pin" to prop("STRING", "Guardian PIN if Strict Mode is enabled and disabling protection.")
            ),
            emptyList()
        ),
        decl(
            TOOL_GET_USAGE_REPORT,
            "Build a structured daily, weekly, or monthly screen-time and category breakdown report.",
            mapOf(
                "period" to prop("STRING", "Report period: daily, weekly, or monthly.")
            ),
            emptyList()
        ),
        decl(
            TOOL_GET_SECURITY_STATUS,
            "Check Arkitak Guardian permissions (Accessibility, UsageStats, Overlay, Notifications, VPN consent, Device Admin, Battery Optimization) and anti-tamper Strict Mode status.",
            emptyMap(),
            emptyList()
        ),
        decl(
            TOOL_OPEN_SCREEN,
            "Open a specific Arkitak Guardian Jetpack Compose screen directly for the user.",
            mapOf(
                "destination" to prop(
                    "STRING",
                    "Destination key: guardian_home, screen_time_dashboard, app_blocker, reels_blocker, website_protection, keyword_filter, focus_mode, strike_mode, schedule_manager, usage_analytics, guardian_security, guardian_settings."
                )
            ),
            listOf("destination")
        )
    )

    suspend fun handle(
        name: String,
        context: Context,
        args: JSONObject = JSONObject()
    ): JSONObject = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val norm = name.trim().lowercase(Locale.ROOT)
        val riskTier = RISK_TIERS[norm] ?: ToolRiskTier.READ_ONLY

        val result = try {
            when (norm) {
                TOOL_GET_DASHBOARD -> handleGetDashboard(app)
                TOOL_GET_DAILY_SCREEN_TIME -> handleGetDailyScreenTime(app, args)
                TOOL_GET_APP_USAGE -> handleGetAppUsage(app, args)
                TOOL_GET_BLOCKED_APPS -> handleGetBlockedApps(app)
                TOOL_BLOCK_APP -> handleBlockApp(app, args)
                TOOL_UNBLOCK_APP -> handleUnblockApp(app, args)
                TOOL_CONFIGURE_APP_BLOCKER -> handleConfigureAppBlocker(app, args)
                TOOL_CONFIGURE_PROTECTION -> handleConfigureProtection(app, args)
                TOOL_GET_FOCUS_STATUS -> handleGetFocusStatus(app)
                TOOL_START_FOCUS -> handleStartFocus(app, args)
                TOOL_END_FOCUS -> handleEndFocus(app, args)
                TOOL_ACTIVATE_STRIKE_MODE -> handleActivateStrikeMode(app, args)
                TOOL_GET_STRIKE_MODE_STATUS -> handleGetStrikeStatus(app)
                TOOL_GET_WEBSITE_RULES -> handleGetWebsiteRules(app)
                TOOL_ADD_WEBSITE_RULE -> handleAddWebsiteRule(app, args)
                TOOL_REMOVE_WEBSITE_RULE -> handleRemoveWebsiteRule(app, args)
                TOOL_GET_REELS_BLOCKER_STATUS -> handleGetReelsStatus(app)
                TOOL_CONFIGURE_REELS_BLOCKER -> handleConfigureReelsBlocker(app, args)
                TOOL_GET_USAGE_REPORT -> handleGetUsageReport(app, args)
                TOOL_GET_SECURITY_STATUS -> handleGetSecurityStatus(app)
                TOOL_OPEN_SCREEN -> handleOpenScreen(app, args)
                else -> errorJson("Unknown Guardian tool: $name")
            }
        } catch (t: Throwable) {
            errorJson("${t.javaClass.simpleName}: ${t.message}")
        }

        result.put("tool", norm)
        result.put("riskTier", riskTier.name)
        GuardianAuditLogger.logBlocking(
            context = app,
            domainType = "AGENT_TOOL",
            target = norm,
            action = if (result.optBoolean("success", false)) "EXECUTED" else "REJECTED",
            source = "AGENT_TOOL",
            details = result.optString("message").take(160)
        )
        result
    }

    private suspend fun handleGetDashboard(ctx: Context): JSONObject {
        val summary = GuardianStatsEngine.buildDashboardSummary(ctx)
        val topArr = JSONArray()
        summary.topApps.take(5).forEach { a ->
            topArr.put(
                JSONObject()
                    .put("packageName", a.packageName)
                    .put("appLabel", a.appLabel)
                    .put("minutesToday", a.foregroundMinutes)
                    .put("category", a.category.name)
            )
        }
        val directBack = GuardianRepository.getInstance(ctx).dataStore.getSnapshot().appBlockDirectBack
        return summary.toJson()
            .put("success", true)
            .put("appBlockDirectBack", directBack)
            .put("topAppsPreview", topArr)
            .put(
                "message",
                "Guardian Shield Score ${summary.shieldScore}/100. Screen time ${summary.todayScreenTimeMinutes}m/${summary.dailyLimitMinutes}m, blocked ${summary.blockedAppsCount} app(s) (directBack=$directBack), Reels intercepted today=${summary.reelsBlockedToday}, Strike=${summary.strikeStatus.stage.label}, Focus=${if (summary.focusStatus.isActive) summary.focusStatus.profileName else "Idle"}."
            )
    }

    private suspend fun handleGetDailyScreenTime(ctx: Context, args: JSONObject): JSONObject {
        val days = args.optInt("days", 1).coerceIn(1, 30)
        val todayMin = ScreenTimeCalculator.getTodayScreenTimeMinutes(ctx)
        val history = ScreenTimeCalculator.getScreenTimeHistory(ctx, days)
        val limit = GuardianRepository.getInstance(ctx).dataStore.getSnapshot().strikeDailyLimitMinutes
        val historyJson = JSONArray().apply {
            history.forEach {
                put(JSONObject().put("date", it.dateKey).put("day", it.dayOfWeek).put("minutes", it.minutes))
            }
        }
        return JSONObject()
            .put("success", true)
            .put("todayMinutes", todayMin)
            .put("dailyLimitMinutes", limit)
            .put("remainingMinutes", (limit - todayMin).coerceAtLeast(0))
            .put("usageGranted", PermissionHelper.hasUsageStatsPermission(ctx))
            .put("history", historyJson)
            .put("message", "Today's screen time: ${todayMin}m of ${limit}m daily budget.")
    }

    private fun handleGetAppUsage(ctx: Context, args: JSONObject): JSONObject {
        val filterApp = args.optString("app_name", "").trim()
        val filterPkg = args.optString("package_name", "").trim()
        val limit = args.optInt("limit", 15).coerceIn(1, 50)
        val stats = ScreenTimeCalculator.getTopAppsToday(ctx, limit = 60)
        val filtered = if (filterPkg.isNotBlank() || filterApp.isNotBlank()) {
            val q = (filterPkg.ifBlank { filterApp }).lowercase(Locale.ROOT)
            stats.filter {
                it.packageName.equals(q, true) ||
                    it.packageName.lowercase(Locale.ROOT).contains(q) ||
                    it.appLabel.lowercase(Locale.ROOT).contains(q)
            }
        } else {
            stats.take(limit)
        }
        val arr = JSONArray()
        filtered.forEach { a ->
            arr.put(
                JSONObject()
                    .put("packageName", a.packageName)
                    .put("appLabel", a.appLabel)
                    .put("category", a.category.name)
                    .put("foregroundMinutes", a.foregroundMinutes)
                    .put("launchCount", a.launchCount)
                    .put("isBlockedNow", a.isBlockedNow)
                    .put("dailyQuotaMinutes", a.dailyQuotaMinutes)
                    .put("dailyLaunchLimit", a.dailyLaunchLimit)
            )
        }
        return JSONObject()
            .put("success", true)
            .put("count", filtered.size)
            .put("apps", arr)
            .put(
                "message",
                if (filtered.isEmpty()) "No app usage records matched."
                else "Top app: ${filtered.first().appLabel} (${filtered.first().foregroundMinutes}m today, ${filtered.first().launchCount} launches)."
            )
    }

    private suspend fun handleGetBlockedApps(ctx: Context): JSONObject {
        val repo = GuardianRepository.getInstance(ctx)
        val nowMs = System.currentTimeMillis()
        val rules = repo.db.appRuleDao().getAll()
        val allow = repo.db.allowlistDao().getAll()
        val blockedArr = JSONArray()
        val activeRules = rules.filter {
            (it.isBlocked && (it.blockedUntilMs == 0L || it.blockedUntilMs > nowMs)) ||
                it.dailyLimitMinutes > 0 || it.launchLimitPerDay > 0
        }
        activeRules.forEach { r ->
            blockedArr.put(
                JSONObject()
                    .put("packageName", r.packageName)
                    .put("appLabel", r.appLabel)
                    .put("category", r.category)
                    .put("isBlocked", r.isBlocked)
                    .put("blockedUntilMs", r.blockedUntilMs)
                    .put("dailyLimitMinutes", r.dailyLimitMinutes)
                    .put("launchLimitPerDay", r.launchLimitPerDay)
                    .put("cooldownSeconds", r.cooldownSeconds)
                    .put("strictLocked", r.strictLocked)
                    .put("addictionLocked", r.addictionLocked)
                    .put("unbypassableUntilMs", r.unbypassableUntilMs)
                    .put(
                        "unbypassableRemainingMinutes",
                        if (r.addictionLocked && r.unbypassableUntilMs > nowMs) {
                            ((r.unbypassableUntilMs - nowMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                        } else 0
                    )
                    .put("lockReasonType", r.lockReasonType)
                    .put("reason", r.reason)
            )
        }
        val allowArr = JSONArray().apply {
            allow.forEach { put(JSONObject().put("packageName", it.packageName).put("appLabel", it.appLabel)) }
        }
        val snap = repo.dataStore.getSnapshot()
        return JSONObject()
            .put("success", true)
            .put("appBlockerEnabled", snap.appBlockerEnabled)
            .put("appBlockDirectBack", snap.appBlockDirectBack)
            .put("blockedCount", activeRules.count { it.isBlocked })
            .put("rulesCount", activeRules.size)
            .put("blockedApps", blockedArr)
            .put("allowlist", allowArr)
            .put(
                "message",
                if (activeRules.isEmpty()) "No apps are currently blocked or quota-limited (directBack=${snap.appBlockDirectBack})."
                else "${activeRules.count { it.isBlocked }} blocked app(s), ${activeRules.size} total app rule(s), directBack=${snap.appBlockDirectBack}."
            )
    }

    private suspend fun handleBlockApp(ctx: Context, args: JSONObject): JSONObject {
        val rawPkg = args.optString("package_name", "").trim()
        val rawApp = args.optString("app_name", "").trim()
        val query = rawPkg.ifBlank { rawApp }
        if (query.isBlank()) {
            return errorJson("Validation failed: provide 'app_name' or 'package_name'.")
        }

        val repo = GuardianRepository.getInstance(ctx)
        val targets = if (rawPkg.contains('.')) {
            listOf(rawPkg to repo.resolveAppLabel(rawPkg))
        } else {
            repo.resolveTargets(query)
        }
        if (targets.isEmpty()) {
            return errorJson("Could not find an installed or known app matching '$query'.")
        }

        val durationMin = args.optInt("duration_minutes", 0).coerceIn(0, 10_080)
        val dailyQuotaMin = args.optInt("daily_limit_minutes", 0).coerceIn(0, 1440)
        val launchLimit = args.optInt("launch_limit_per_day", 0).coerceIn(0, 500)
        val cooldownSec = args.optInt("cooldown_seconds", 0).coerceIn(0, 3600)
        val strictLocked = args.optBoolean("strict_locked", false)
        val reason = args.optString("reason", "Blocked via Arkitak Agent").trim()

        val blocked = mutableListOf<String>()
        val skippedEssential = mutableListOf<String>()
        for ((pkg, label) in targets) {
            if (SystemExclusionManager.isEssentialForSafety(ctx, pkg, allowUserRulesToOverride = false)) {
                skippedEssential += label
                continue
            }
            repo.blockApp(
                packageName = pkg,
                appLabel = label,
                durationMinutes = durationMin,
                dailyLimitMinutes = dailyQuotaMin,
                launchLimitPerDay = launchLimit,
                cooldownSeconds = cooldownSec,
                strictLocked = strictLocked,
                reason = reason
            )
            blocked += "$label ($pkg)"
        }

        if (blocked.isEmpty()) {
            return errorJson("Safety protection prevented blocking essential app(s): ${skippedEssential.joinToString()}.")
        }
        if (args.has("direct_back_mode")) {
            val directBack = args.optBoolean("direct_back_mode", true)
            repo.dataStore.update { it[GuardianKeys.APP_BLOCK_DIRECT_BACK] = directBack }
        }
        val activeDirectBack = repo.dataStore.getSnapshot().appBlockDirectBack
        return JSONObject()
            .put("success", true)
            .put("blocked", JSONArray(blocked))
            .put("skippedEssential", JSONArray(skippedEssential))
            .put("durationMinutes", durationMin)
            .put("appBlockDirectBack", activeDirectBack)
            .put(
                "message",
                "Blocked ${blocked.joinToString()} via Arkitak Guardian (mode=${if (activeDirectBack) "Direct Auto-Back (No Paused Overlay)" else "Paused Overlay"})."
            )
    }

    private suspend fun handleUnblockApp(ctx: Context, args: JSONObject): JSONObject {
        val confirmed = args.optBoolean("confirmed", false)
        if (!confirmed) {
            return JSONObject()
                .put("success", false)
                .put("requires_confirmation", true)
                .put("message", "Explicit confirmation required (confirmed=true) before unblocking apps.")
        }

        val pin = args.optString("pin", "").trim().ifBlank { null }
        val repo = GuardianRepository.getInstance(ctx)
        val unblockAll = args.optBoolean("all", false)
        val rawPkg = args.optString("package_name", "").trim()
        val rawApp = args.optString("app_name", "").trim()
        val reason = args.optString("reason", "Unblocked via Arkitak Agent").trim()

        val targets: List<Pair<String, String>> = if (unblockAll) {
            repo.db.appRuleDao().getAll().filter { it.isBlocked }.map { it.packageName to it.appLabel }
        } else {
            val query = rawPkg.ifBlank { rawApp }
            if (query.isBlank()) return errorJson("Validation failed: provide 'app_name', 'package_name', or all=true.")
            if (rawPkg.contains('.')) listOf(rawPkg to repo.resolveAppLabel(rawPkg))
            else repo.resolveTargets(query)
        }

        if (targets.isEmpty()) {
            return JSONObject().put("success", true).put("unblockedCount", 0).put("message", "No matching blocked apps found.")
        }

        val nowMs = System.currentTimeMillis()
        val unbypassableRules = targets.mapNotNull { (pkg, label) ->
            repo.isUnbypassableLockActive(pkg, nowMs)?.let { rule ->
                val remMin = ((rule.unbypassableUntilMs - nowMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                Triple(pkg, label, remMin)
            }
        }
        val unbypassablePkgs = unbypassableRules.map { it.first }.toSet()
        val deniedJson = JSONArray().apply {
            unbypassableRules.forEach { (pkg, label, remMin) ->
                val rule = repo.isUnbypassableLockActive(pkg, nowMs)
                put(
                    JSONObject()
                        .put("packageName", pkg)
                        .put("appLabel", label)
                        .put("remainingMinutes", remMin)
                        .put("lockedUntilMs", rule?.unbypassableUntilMs ?: 0L)
                        .put("reason", rule?.reason.orEmpty())
                )
            }
        }

        // If every requested target (or the specific requested app) is under Strike Addiction Health Lock,
        // refuse unconditionally even when confirmed=true and PIN is provided.
        val eligibleTargets = targets.filterNot { (pkg, _) -> pkg in unbypassablePkgs }
        if (eligibleTargets.isEmpty() && unbypassableRules.isNotEmpty()) {
            val summary = unbypassableRules.joinToString { (_, label, remMin) ->
                val hrs = remMin / 60
                val mins = remMin % 60
                val remStr = if (hrs > 0) "${hrs}h ${mins}m" else "${mins}m"
                "$label ($remStr remaining)"
            }
            return JSONObject()
                .put("success", false)
                .put("unbypassable_lock", true)
                .put("deniedUnbypassable", deniedJson)
                .put(
                    "message",
                    "UNBLOCK REFUSED: ARKITAK Strike Addiction Protection locked $summary to protect your physical and mental health. Even on explicit request or with Guardian PIN, ARKITAK Guardian cannot unblock it until the lock expires."
                )
        }

        val anyStrictRule = eligibleTargets.any { (pkg, _) -> repo.getCachedAppRule(pkg)?.strictLocked == true }
        val gate = StrictModeController.checkMutationAllowed(ctx, isStrictRule = anyStrictRule, pin = pin)
        if (!gate.allowed) {
            return JSONObject()
                .put("success", false)
                .put("requires_pin", gate.requiresPin)
                .put("remainingDelaySeconds", gate.remainingDelaySeconds)
                .put("deniedUnbypassable", deniedJson)
                .put("message", gate.message)
        }

        val unblocked = mutableListOf<String>()
        eligibleTargets.forEach { (pkg, label) ->
            if (repo.unblockApp(pkg, reason, nowMs = nowMs)) {
                unblocked += "$label ($pkg)"
            }
        }
        val deniedNote = if (unbypassableRules.isNotEmpty()) {
            " Skipped unbypassable Strike Addiction locks: ${unbypassableRules.joinToString { it.second }}."
        } else ""
        return JSONObject()
            .put("success", unbypassableRules.isEmpty() || unblocked.isNotEmpty())
            .put("unblockedCount", unblocked.size)
            .put("unblocked", JSONArray(unblocked))
            .put("unbypassable_lock", unbypassableRules.isNotEmpty())
            .put("deniedUnbypassable", deniedJson)
            .put(
                "message",
                (if (unblocked.isEmpty()) "Target app was not blocked." else "Unblocked ${unblocked.joinToString()}.") + deniedNote
            )
    }

    private suspend fun handleConfigureAppBlocker(ctx: Context, args: JSONObject): JSONObject {
        val repo = GuardianRepository.getInstance(ctx)
        val disablingEngine = args.has("enabled") && !args.optBoolean("enabled", true)
        val allowlistingApp = args.has("allowlist") && args.optBoolean("allowlist", false)
        val confirmed = args.optBoolean("confirmed", false)

        if ((disablingEngine || allowlistingApp) && !confirmed) {
            return JSONObject()
                .put("success", false)
                .put("requires_confirmation", true)
                .put(
                    "message",
                    if (disablingEngine) "Explicit confirmation required (confirmed=true) to disable App Blocker."
                    else "Explicit confirmation required (confirmed=true) to allowlist an app."
                )
        }
        if (disablingEngine || allowlistingApp) {
            val pin = args.optString("pin", "").trim().ifBlank { null }
            val gate = StrictModeController.checkMutationAllowed(ctx, isStrictRule = disablingEngine, pin = pin)
            if (!gate.allowed) {
                return JSONObject()
                    .put("success", false)
                    .put("requires_pin", gate.requiresPin)
                    .put("remainingDelaySeconds", gate.remainingDelaySeconds)
                    .put("message", gate.message)
            }
        }

        val rawPkg = args.optString("package_name", "").trim()
        val rawApp = args.optString("app_name", "").trim()
        val targetQuery = rawPkg.ifBlank { rawApp }
        val updatedApps = mutableListOf<String>()

        if (targetQuery.isNotBlank()) {
            val targets = if (rawPkg.contains('.')) {
                listOf(rawPkg to repo.resolveAppLabel(rawPkg))
            } else {
                repo.resolveTargets(targetQuery)
            }
            if (targets.isEmpty()) {
                return errorJson("Could not find an installed or known app matching '$targetQuery'.")
            }

            val hasQuotaUpdate = args.has("daily_limit_minutes") ||
                args.has("launch_limit_per_day") ||
                args.has("cooldown_seconds")

            for ((pkg, label) in targets) {
                if (args.has("allowlist")) {
                    val allow = args.optBoolean("allowlist", false)
                    if (allow && repo.isUnbypassableLockActive(pkg) != null) {
                        return JSONObject()
                            .put("success", false)
                            .put("unbypassable_lock", true)
                            .put(
                                "message",
                                "ALLOWLIST REFUSED: $label is under ARKITAK Strike Health Lock and cannot be allowlisted until expiry."
                            )
                    }
                    repo.setAllowlisted(pkg, allow, reason = "Configured via Arkitak Agent")
                }
                if (hasQuotaUpdate) {
                    val existing = repo.getCachedAppRule(pkg)
                    val quota = if (args.has("daily_limit_minutes")) {
                        args.optInt("daily_limit_minutes", 0).coerceIn(0, 1440)
                    } else existing?.dailyLimitMinutes ?: 0
                    val launches = if (args.has("launch_limit_per_day")) {
                        args.optInt("launch_limit_per_day", 0).coerceIn(0, 500)
                    } else existing?.launchLimitPerDay ?: 0
                    val cooldown = if (args.has("cooldown_seconds")) {
                        args.optInt("cooldown_seconds", 0).coerceIn(0, 3600)
                    } else existing?.cooldownSeconds ?: 0
                    repo.setAppQuotaAndLaunchLimit(pkg, quota, launches, cooldown)
                }
                updatedApps += "$label ($pkg)"
            }
        }

        if (args.has("enabled") || args.has("direct_back_mode")) {
            repo.dataStore.update { prefs ->
                if (args.has("enabled")) {
                    val en = args.optBoolean("enabled", true)
                    prefs[GuardianKeys.APP_BLOCKER_ENABLED] = en
                    if (en) prefs[GuardianKeys.MONITORING_ENABLED] = true
                }
                if (args.has("direct_back_mode")) {
                    prefs[GuardianKeys.APP_BLOCK_DIRECT_BACK] = args.optBoolean("direct_back_mode", true)
                }
            }
        }

        val snap = repo.dataStore.getSnapshot()
        return JSONObject()
            .put("success", true)
            .put("monitoringEnabled", snap.monitoringEnabled)
            .put("appBlockerEnabled", snap.appBlockerEnabled)
            .put("appBlockDirectBack", snap.appBlockDirectBack)
            .put("updatedApps", JSONArray(updatedApps))
            .put(
                "message",
                buildString {
                    append("App Blocker=${if (snap.appBlockerEnabled) "ON" else "OFF"}, ")
                    append("mode=${if (snap.appBlockDirectBack) "Direct Auto-Back (No Paused Overlay)" else "Paused Overlay"}")
                    if (updatedApps.isNotEmpty()) append(", updated=${updatedApps.joinToString()}")
                    append(".")
                }
            )
    }

    private suspend fun handleConfigureProtection(ctx: Context, args: JSONObject): JSONObject {
        val repo = GuardianRepository.getInstance(ctx)
        val disablingMaster = args.has("monitoring_enabled") && !args.optBoolean("monitoring_enabled", true)
        val removeKw = args.optString("remove_keyword", "").trim()
        val disablingAny = disablingMaster ||
            (args.has("website_blocker_enabled") && !args.optBoolean("website_blocker_enabled", true)) ||
            (args.has("adult_pack_enabled") && !args.optBoolean("adult_pack_enabled", true)) ||
            (args.has("keyword_filter_enabled") && !args.optBoolean("keyword_filter_enabled", true)) ||
            removeKw.isNotBlank()

        if (disablingAny && !args.optBoolean("confirmed", false)) {
            return JSONObject()
                .put("success", false)
                .put("requires_confirmation", true)
                .put("message", "Explicit confirmation required (confirmed=true) to disable Guardian protection layers or remove keywords.")
        }
        if (disablingAny) {
            val pin = args.optString("pin", "").trim().ifBlank { null }
            val gate = StrictModeController.checkMutationAllowed(ctx, isStrictRule = disablingMaster, pin = pin)
            if (!gate.allowed) {
                return JSONObject()
                    .put("success", false)
                    .put("requires_pin", gate.requiresPin)
                    .put("remainingDelaySeconds", gate.remainingDelaySeconds)
                    .put("message", gate.message)
            }
        }

        val addKw = args.optString("add_keyword", "").trim()
        if (addKw.isNotBlank()) {
            if (addKw.length < 2) {
                return errorJson("Validation failed: keyword '$addKw' must be at least 2 characters.")
            }
            repo.addKeyword(addKw)
        }
        if (removeKw.isNotBlank()) {
            repo.removeKeyword(removeKw)
        }

        repo.dataStore.update { prefs ->
            if (args.has("monitoring_enabled")) {
                prefs[GuardianKeys.MONITORING_ENABLED] = args.optBoolean("monitoring_enabled", true)
            }
            if (args.has("website_blocker_enabled")) {
                prefs[GuardianKeys.WEBSITE_BLOCKER_ENABLED] = args.optBoolean("website_blocker_enabled", true)
            }
            if (args.has("adult_pack_enabled")) {
                prefs[GuardianKeys.ADULT_PACK_ENABLED] = args.optBoolean("adult_pack_enabled", true)
            }
            if (args.has("safe_search_enforced")) {
                prefs[GuardianKeys.SAFE_SEARCH_ENFORCED] = args.optBoolean("safe_search_enforced", true)
            }
            if (args.has("keyword_filter_enabled")) {
                prefs[GuardianKeys.KEYWORD_FILTER_ENABLED] = args.optBoolean("keyword_filter_enabled", true)
            }
            if (args.has("direct_back_mode")) {
                prefs[GuardianKeys.APP_BLOCK_DIRECT_BACK] = args.optBoolean("direct_back_mode", true)
            }
        }
        repo.warmCaches()

        val snap = repo.dataStore.getSnapshot()
        return JSONObject()
            .put("success", true)
            .put("monitoringEnabled", snap.monitoringEnabled)
            .put("websiteBlockerEnabled", snap.websiteBlockerEnabled)
            .put("adultPackEnabled", snap.adultPackEnabled)
            .put("safeSearchEnforced", snap.safeSearchEnforced)
            .put("keywordFilterEnabled", snap.keywordFilterEnabled)
            .put("appBlockDirectBack", snap.appBlockDirectBack)
            .put("addedKeyword", addKw)
            .put("removedKeyword", removeKw)
            .put(
                "message",
                "Guardian protection updated: monitoring=${snap.monitoringEnabled}, website=${snap.websiteBlockerEnabled}, adultPack=${snap.adultPackEnabled}, safeSearch=${snap.safeSearchEnforced}, keywordFilter=${snap.keywordFilterEnabled}, directBack=${snap.appBlockDirectBack}."
            )
    }

    private suspend fun handleGetFocusStatus(ctx: Context): JSONObject {
        val state = FocusEngine.getStatus(ctx)
        val repo = GuardianRepository.getInstance(ctx)
        val recent = repo.db.focusSessionDao().getRecent(10)
        val presetsArr = JSONArray().apply {
            FocusEngine.PRESETS.forEach {
                put(JSONObject().put("id", it.id).put("label", it.label).put("minutes", it.focusMinutes).put("breakMinutes", it.breakMinutes))
            }
        }
        return state.toJson()
            .put("success", true)
            .put("presets", presetsArr)
            .put("recentSessionsCount", recent.size)
            .put(
                "message",
                if (state.isActive) "Focus Mode '${state.profileName}' active (${state.remainingMinutes()}m remaining, strict=${state.isStrict})."
                else "No Focus Mode session currently active."
            )
    }

    private suspend fun handleStartFocus(ctx: Context, args: JSONObject): JSONObject {
        val profile = args.optString("profile", GuardianConstants.FOCUS_PROFILE_POMODORO_25).trim()
        val preset = FocusEngine.PRESETS.firstOrNull { it.id.equals(profile, true) }
        val duration = args.optInt("duration_minutes", preset?.focusMinutes ?: 25)
        val breakMin = args.optInt("break_minutes", preset?.breakMinutes ?: 5)
        val strict = args.optBoolean("strict", false)
        val allowedRaw = args.optString("allowed_apps", "").trim()
        val allowedSet = allowedRaw.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()

        val res = FocusEngine.startFocus(
            context = ctx,
            profile = profile,
            durationMinutes = duration,
            breakMinutes = breakMin,
            allowedPackages = allowedSet,
            isStrict = strict
        )
        return res.state.toJson()
            .put("success", res.success)
            .put("message", res.message)
    }

    private suspend fun handleEndFocus(ctx: Context, args: JSONObject): JSONObject {
        val confirmed = args.optBoolean("confirmed", false)
        val pin = args.optString("pin", "").trim().ifBlank { null }
        val reason = args.optString("reason", "Ended via Arkitak Agent").trim()
        val res = FocusEngine.endFocus(ctx, confirmed = confirmed, pin = pin, reason = reason)
        return res.state.toJson()
            .put("success", res.success)
            .put("requires_confirmation", res.requiresConfirmation)
            .put("requires_pin", res.requiresPin)
            .put("message", res.message)
    }

    private suspend fun handleActivateStrikeMode(ctx: Context, args: JSONObject): JSONObject {
        val grantEx = args.optBoolean("grant_emergency_exception", false)
        val confirmed = args.optBoolean("confirmed", false)
        val pin = args.optString("pin", "").trim().ifBlank { null }
        val reason = args.optString("reason", "Updated via Arkitak Agent").trim()

        if (grantEx) {
            val mins = args.optInt("exception_minutes", 60).coerceIn(5, 720)
            val status = StrikeModeEngine.grantEmergencyException(ctx, durationMinutes = mins, reason = reason)
            val addictionNote = if (status.activeAddictionLocksCount > 0) {
                " Note: ${status.activeAddictionLocksCount} unbypassable addiction health lock(s) (${status.addictedAppsDetected.joinToString()}) remain locked until expiry."
            } else ""
            return status.toJson()
                .put("success", true)
                .put("message", "Emergency exception granted for ${mins}m ($reason).$addictionNote")
        }

        val enabled = if (args.has("enabled")) args.optBoolean("enabled", true) else true
        if (!enabled) {
            if (!confirmed) {
                return JSONObject()
                    .put("success", false)
                    .put("requires_confirmation", true)
                    .put("message", "Explicit confirmation required (confirmed=true) to disable Strike Mode.")
            }
            val gate = StrictModeController.checkMutationAllowed(ctx, isStrictRule = true, pin = pin)
            if (!gate.allowed) {
                return JSONObject()
                    .put("success", false)
                    .put("requires_pin", gate.requiresPin)
                    .put("remainingDelaySeconds", gate.remainingDelaySeconds)
                    .put("message", gate.message)
            }
        }

        val limit = if (args.has("daily_limit_minutes")) args.optInt("daily_limit_minutes", 300).coerceIn(30, 720) else null
        val catsRaw = args.optString("restricted_categories", "").trim()
        val cats = if (catsRaw.isNotBlank()) {
            catsRaw.split(',').map { GuardianAppCategory.fromString(it) }
                .filter { it != GuardianAppCategory.ESSENTIAL }
                .toSet()
        } else null
        val forceImmediate = args.optBoolean("force_immediate_strike", false)
        val addictionMon = if (args.has("addiction_monitoring_enabled")) args.optBoolean("addiction_monitoring_enabled", true) else null
        val perAppAddictionMin = if (args.has("per_app_addiction_minutes")) args.optInt("per_app_addiction_minutes", 90).coerceIn(15, 480) else null
        val perAppLockHours = if (args.has("per_app_lock_hours")) args.optInt("per_app_lock_hours", 12).coerceIn(1, 72) else null

        if (args.has("direct_back_mode")) {
            val directBack = args.optBoolean("direct_back_mode", true)
            GuardianRepository.getInstance(ctx).dataStore.update {
                it[GuardianKeys.APP_BLOCK_DIRECT_BACK] = directBack
            }
        }
        val status = StrikeModeEngine.activateStrikeMode(
            context = ctx,
            enabled = enabled,
            dailyLimitMinutes = limit,
            restrictedCategories = cats,
            forceImmediateStrike = forceImmediate,
            addictionMonitoringEnabled = addictionMon,
            perAppAddictionMinutes = perAppAddictionMin,
            perAppLockHours = perAppLockHours,
            reason = reason
        )
        val directBack = GuardianRepository.getInstance(ctx).dataStore.getSnapshot().appBlockDirectBack
        return status.toJson()
            .put("success", true)
            .put("appBlockDirectBack", directBack)
            .put(
                "message",
                "Strike Mode ${if (status.enabled) "enabled" else "disabled"}: ${status.todayScreenTimeMinutes}m/${status.dailyLimitMinutes}m (${status.usagePercent}%), stage=${status.stage.label}, enforcedNow=${status.enforcedNow}, activeAddictionLocks=${status.activeAddictionLocksCount}, directBack=$directBack."
            )
    }

    private suspend fun handleGetStrikeStatus(ctx: Context): JSONObject {
        val repo = GuardianRepository.getInstance(ctx)
        val status = StrikeModeEngine.evaluateStrike(ctx)
        val directBack = repo.dataStore.getSnapshot().appBlockDirectBack
        val recent = repo.db.strikeEventDao().getRecent(10)
        val eventsArr = JSONArray().apply {
            recent.forEach { e ->
                put(
                    JSONObject()
                        .put("dateKey", e.dateKey)
                        .put("thresholdPercent", e.thresholdPercent)
                        .put("actionTaken", e.actionTaken)
                        .put("reason", e.reason)
                )
            }
        }
        return status.toJson()
            .put("success", true)
            .put("appBlockDirectBack", directBack)
            .put("recentEvents", eventsArr)
            .put(
                "message",
                "Strike Mode ${if (status.enabled) "ON" else "OFF"}: ${status.todayScreenTimeMinutes}m / ${status.dailyLimitMinutes}m (${status.usagePercent}%), stage=${status.stage.label}, enforcedNow=${status.enforcedNow}, activeAddictionLocks=${status.activeAddictionLocksCount} (${status.addictedAppsDetected.joinToString().ifBlank { "none" }}), directBack=$directBack."
            )
    }

    private suspend fun handleGetWebsiteRules(ctx: Context): JSONObject {
        val repo = GuardianRepository.getInstance(ctx)
        val snap = repo.dataStore.getSnapshot()
        val rules = repo.db.websiteRuleDao().getAll()
        val kwRules = repo.db.keywordRuleDao().getAll()
        val blockedArr = JSONArray()
        val allowArr = JSONArray()
        rules.forEach { r ->
            if (r.isAllowlist) allowArr.put(r.domain) else blockedArr.put(r.domain)
        }
        return JSONObject()
            .put("success", true)
            .put("websiteBlockerEnabled", snap.websiteBlockerEnabled)
            .put("keywordFilterEnabled", snap.keywordFilterEnabled)
            .put("dnsVpnEnabled", snap.dnsVpnEnabled)
            .put("dnsVpnRunning", GuardianDnsVpnService.isRunning.value)
            .put("adultPackEnabled", snap.adultPackEnabled)
            .put("safeSearchEnforced", snap.safeSearchEnforced)
            .put("bundledAdultDomainsCount", PreloadedPacks.loadBundledAdultDomains(ctx).size)
            .put("customBlockedDomains", blockedArr)
            .put("allowlistedDomains", allowArr)
            .put("customKeywords", JSONArray(kwRules.map { it.keyword }))
            .put(
                "message",
                "Website protection=${snap.websiteBlockerEnabled}, DNS VPN=${GuardianDnsVpnService.isRunning.value}, custom blocked=${blockedArr.length()}, allowlisted=${allowArr.length()}, keywords=${kwRules.size}."
            )
    }

    private suspend fun handleAddWebsiteRule(ctx: Context, args: JSONObject): JSONObject {
        val rawDomain = args.optString("domain", "").trim()
        val host = WebsiteBlockerDetector.extractHost(rawDomain)
        if (host.isBlank() || !host.contains('.') || host.length > 253) {
            return errorJson("Validation failed: provide a valid domain name such as 'example.com'.")
        }
        val category = args.optString("category", "custom").trim().ifBlank { "custom" }
        val isAllowlist = args.optBoolean("is_allowlist", false)
        val saved = GuardianRepository.getInstance(ctx).addWebsiteRule(
            rawDomain = host,
            category = category,
            isAllowlist = isAllowlist
        )
        return JSONObject()
            .put("success", true)
            .put("domain", saved)
            .put("isAllowlist", isAllowlist)
            .put("category", category)
            .put("message", "${if (isAllowlist) "Allowlisted" else "Blocked"} domain '$saved'.")
    }

    private suspend fun handleRemoveWebsiteRule(ctx: Context, args: JSONObject): JSONObject {
        val rawDomain = args.optString("domain", "").trim()
        val host = WebsiteBlockerDetector.extractHost(rawDomain)
        if (host.isBlank() || !host.contains('.')) {
            return errorJson("Validation failed: provide a valid domain name.")
        }
        if (!args.optBoolean("confirmed", false)) {
            return JSONObject()
                .put("success", false)
                .put("requires_confirmation", true)
                .put("message", "Explicit confirmation required (confirmed=true) to remove website rule '$host'.")
        }
        val pin = args.optString("pin", "").trim().ifBlank { null }
        val gate = StrictModeController.checkMutationAllowed(ctx, isStrictRule = false, pin = pin)
        if (!gate.allowed) {
            return JSONObject()
                .put("success", false)
                .put("requires_pin", gate.requiresPin)
                .put("remainingDelaySeconds", gate.remainingDelaySeconds)
                .put("message", gate.message)
        }
        val removed = GuardianRepository.getInstance(ctx).removeWebsiteRule(host)
        return JSONObject()
            .put("success", true)
            .put("domain", host)
            .put("removed", removed)
            .put("message", if (removed) "Removed rule for '$host'." else "No active rule found for '$host' (checked DB/cache).")
    }

    private suspend fun handleGetReelsStatus(ctx: Context): JSONObject {
        val repo = GuardianRepository.getInstance(ctx)
        val snap = repo.dataStore.getSnapshot()
        val interceptedToday = repo.dataStore.getTodayCounter("reels_intercepted")
        val sec = PermissionHelper.getSecurityStatus(ctx)
        val readyToEnforce = snap.monitoringEnabled && snap.reelsBlockerEnabled && sec.accessibilityEnabled
        val missingHint = buildString {
            if (!snap.monitoringEnabled) append(" Master Guardian monitoring is OFF.")
            if (!sec.accessibilityEnabled) append(" WARNING: Accessibility Service is OFF so Reels/Shorts cannot be intercepted yet.")
        }
        return JSONObject()
            .put("success", true)
            .put("enabled", snap.reelsBlockerEnabled)
            .put("monitoringEnabled", snap.monitoringEnabled)
            .put("accessibilityEnabled", sec.accessibilityEnabled)
            .put("overlayGranted", sec.overlayGranted)
            .put("readyToEnforce", readyToEnforce)
            .put("responseMode", snap.reelsResponseMode)
            .put("responseModeLabel", responseModeLabel(snap.reelsResponseMode))
            .put("instagramEnabled", snap.reelsInstagramEnabled)
            .put("youtubeShortsEnabled", snap.reelsYoutubeEnabled)
            .put("tiktokEnabled", snap.reelsTiktokEnabled)
            .put("facebookReelsEnabled", snap.reelsFacebookEnabled)
            .put("snapchatSpotlightEnabled", snap.reelsSnapchatEnabled)
            .put("browserShortsEnabled", snap.reelsBrowserShortsEnabled)
            .put("allowInstagramInbox", snap.reelsAllowIgInbox)
            .put("dailyLimit", snap.reelsDailyLimit)
            .put("interceptedToday", interceptedToday)
            .put(
                "message",
                "Reels & Shorts Blocker is ${if (snap.reelsBlockerEnabled) "ON" else "OFF"} (mode=${responseModeLabel(snap.reelsResponseMode)}, readyToEnforce=$readyToEnforce); intercepted $interceptedToday short-form feed event(s) today; IG DM inbox preservation=${snap.reelsAllowIgInbox}.$missingHint"
            )
    }

    private suspend fun handleConfigureReelsBlocker(ctx: Context, args: JSONObject): JSONObject {
        val repo = GuardianRepository.getInstance(ctx)
        val disablingMaster = args.has("enabled") && !args.optBoolean("enabled", true)
        val disablingAnyPlatform = (args.has("youtube_shorts") && !args.optBoolean("youtube_shorts", true)) ||
            (args.has("tiktok") && !args.optBoolean("tiktok", true)) ||
            (args.has("instagram_reels") && !args.optBoolean("instagram_reels", true)) ||
            (args.has("facebook_reels") && !args.optBoolean("facebook_reels", true)) ||
            (args.has("snapchat_spotlight") && !args.optBoolean("snapchat_spotlight", true)) ||
            (args.has("browser_shorts") && !args.optBoolean("browser_shorts", true))

        if (disablingMaster && !args.optBoolean("confirmed", false)) {
            return JSONObject()
                .put("success", false)
                .put("requires_confirmation", true)
                .put("message", "Explicit confirmation required (confirmed=true) before disabling Reels & Shorts Blocker.")
        }
        if (disablingMaster || disablingAnyPlatform) {
            val pin = args.optString("pin", "").trim().ifBlank { null }
            val gate = StrictModeController.checkMutationAllowed(ctx, isStrictRule = disablingMaster, pin = pin)
            if (!gate.allowed) {
                return JSONObject()
                    .put("success", false)
                    .put("requires_pin", gate.requiresPin)
                    .put("remainingDelaySeconds", gate.remainingDelaySeconds)
                    .put("message", gate.message)
            }
        }

        val parsedMode: Int? = if (args.has("response_mode")) {
            val raw = args.opt("response_mode")
            when (raw) {
                is Number -> raw.toInt().coerceIn(0, 3)
                else -> when (raw?.toString()?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_')?.replace(' ', '_')) {
                    "0", "home", "home_feed", "redirect" -> GuardianConstants.RESPONSE_HOME_FEED_REDIRECT
                    "1", "back", "navigate_back", "direct_back", "1_step_back", "single_back", "no_overlay" -> GuardianConstants.RESPONSE_BACK
                    "2", "pause", "mindful", "mindful_pause", "overlay" -> GuardianConstants.RESPONSE_PAUSE_MINDFUL
                    "3", "hard", "hard_block", "block" -> GuardianConstants.RESPONSE_HARD_BLOCK
                    else -> return errorJson("Invalid response_mode '$raw'. Use direct_back, home_feed, or hard_block.")
                }
            }
        } else {
            null
        }

        repo.dataStore.update { prefs ->
            // When enabling Reels blocker, also ensure master monitoring is enabled
            if (args.optBoolean("enabled", false)) {
                prefs[GuardianKeys.MONITORING_ENABLED] = true
                prefs[GuardianKeys.REELS_BLOCKER_ENABLED] = true
            } else if (args.has("enabled")) {
                prefs[GuardianKeys.REELS_BLOCKER_ENABLED] = args.optBoolean("enabled")
            }
            if (parsedMode != null) {
                prefs[GuardianKeys.REELS_RESPONSE_MODE] = parsedMode
            }
            if (args.has("youtube_shorts")) prefs[GuardianKeys.REELS_YOUTUBE_ENABLED] = args.optBoolean("youtube_shorts")
            if (args.has("instagram_reels")) prefs[GuardianKeys.REELS_INSTAGRAM_ENABLED] = args.optBoolean("instagram_reels")
            if (args.has("tiktok")) prefs[GuardianKeys.REELS_TIKTOK_ENABLED] = args.optBoolean("tiktok")
            if (args.has("facebook_reels")) prefs[GuardianKeys.REELS_FACEBOOK_ENABLED] = args.optBoolean("facebook_reels")
            if (args.has("snapchat_spotlight")) prefs[GuardianKeys.REELS_SNAPCHAT_ENABLED] = args.optBoolean("snapchat_spotlight")
            if (args.has("browser_shorts")) prefs[GuardianKeys.REELS_BROWSER_SHORTS_ENABLED] = args.optBoolean("browser_shorts")
            if (args.has("allow_instagram_inbox")) prefs[GuardianKeys.REELS_ALLOW_IG_INBOX] = args.optBoolean("allow_instagram_inbox")
            if (args.has("daily_limit")) prefs[GuardianKeys.REELS_DAILY_LIMIT] = args.optInt("daily_limit", 0).coerceIn(0, 500)
        }
        return handleGetReelsStatus(ctx)
    }

    private fun responseModeLabel(mode: Int): String = when (mode) {
        GuardianConstants.RESPONSE_HOME_FEED_REDIRECT -> "Home Feed Redirect"
        GuardianConstants.RESPONSE_BACK -> "1-Step Back (No Overlay)"
        GuardianConstants.RESPONSE_PAUSE_MINDFUL -> "1-Step Back (No Overlay)"
        else -> "Hard Block"
    }

    private suspend fun handleGetUsageReport(ctx: Context, args: JSONObject): JSONObject {
        val period = args.optString("period", "weekly").trim().lowercase(Locale.ROOT)
        if (period !in setOf("daily", "today", "weekly", "week", "monthly", "month")) {
            return errorJson("Validation failed: period must be 'daily', 'weekly', or 'monthly'.")
        }
        return GuardianStatsEngine.buildUsageReportJson(ctx, period)
    }

    private fun handleGetSecurityStatus(ctx: Context): JSONObject {
        val status = PermissionHelper.getSecurityStatus(ctx)
        val missing = buildList {
            if (!status.accessibilityEnabled) add("accessibility_service")
            if (!status.usageAccessGranted) add("usage_stats")
            if (!status.notificationsGranted) add("notifications")
            if (!status.vpnConsentGranted) add("vpn_consent")
            if (!status.deviceAdminEnabled) add("device_admin")
            if (!status.batteryOptimizationIgnored) add("battery_optimization")
        }
        return status.toJson()
            .put("success", true)
            .put("missingPermissions", JSONArray(missing))
            .put("pinSessionVerified", GuardianRepository.getInstance(ctx).dataStore.isPinVerifiedInSession())
            .put(
                "message",
                "Security: Accessibility=${status.accessibilityEnabled}, UsageStats=${status.usageAccessGranted}, DNS_VPN=${status.dnsVpnRunning}, StrictMode=${status.strictModeEnabled}, AntiTamper=${status.antiUninstallEnabled}, missing=$missing."
            )
    }

    private fun handleOpenScreen(ctx: Context, args: JSONObject): JSONObject {
        val rawDest = args.optString("destination", "guardian_home").trim()
        val normalized = normalizeDestinationKey(rawDest)
        val intent = Intent().apply {
            setClassName(ctx.packageName, "com.arkitak.guardian.ui.GuardianActivity")
            putExtra(GuardianConstants.EXTRA_DESTINATION, normalized)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val launched = runCatching {
            ctx.startActivity(intent)
            true
        }.getOrElse { false }

        return JSONObject()
            .put("success", launched)
            .put("destination", normalized)
            .put("knownDestinations", JSONArray(KNOWN_DESTINATIONS))
            .put(
                "message",
                if (launched) "Opened Arkitak Guardian screen '$normalized'."
                else "Unable to launch Arkitak Guardian screen '$normalized'."
            )
    }

    fun normalizeDestinationKey(raw: String): String {
        val clean = raw.trim().lowercase(Locale.ROOT)
            .replace('-', '_')
            .replace(' ', '_')
        return when (clean) {
            "", "home", "dashboard", "guardian", "guardian_home" -> "guardian_home"
            "screen_time", "screentime", "screen_time_dashboard" -> "screen_time_dashboard"
            "apps", "app_blocker", "app_blocking", "block_apps" -> "app_blocker"
            "reels", "shorts", "reels_blocker", "shorts_blocker" -> "reels_blocker"
            "website", "websites", "website_protection", "dns", "vpn" -> "website_protection"
            "keyword", "keywords", "keyword_filter", "keyword_blocker" -> "keyword_filter"
            "focus", "focus_mode", "pomodoro" -> "focus_mode"
            "strike", "strike_mode" -> "strike_mode"
            "schedule", "schedules", "schedule_manager" -> "schedule_manager"
            "analytics", "reports", "usage_analytics", "usage_report" -> "usage_analytics"
            "security", "permissions", "strict_mode", "guardian_security" -> "guardian_security"
            "settings", "license", "about", "guardian_settings" -> "guardian_settings"
            else -> if (clean in KNOWN_DESTINATIONS) clean else "guardian_home"
        }
    }

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private fun decl(
        name: String,
        description: String,
        properties: Map<String, JSONObject>,
        required: List<String>
    ): JSONObject {
        val propsObj = JSONObject().apply {
            properties.forEach { (k, v) -> put(k, v) }
        }
        val paramsObj = JSONObject()
            .put("type", "OBJECT")
            .put("properties", propsObj)
            .put("required", JSONArray(required))
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", paramsObj)
    }

    private fun errorJson(msg: String): JSONObject =
        JSONObject().put("success", false).put("message", msg)
}
