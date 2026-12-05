/*
 * Adapted from AmniShield DataStore & SavedPreferencesLoader patterns
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 * Integrated with Jetpack DataStore Preferences & lock-free accessibility hot-path mirror.
 */
package com.arkitak.guardian.data

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.core.TimeTools
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object GuardianKeys {
    val MONITORING_ENABLED = booleanPreferencesKey("monitoring_enabled")
    val APP_BLOCKER_ENABLED = booleanPreferencesKey("app_blocker_enabled")
    val APP_BLOCK_DIRECT_BACK = booleanPreferencesKey("app_block_direct_back")
    val WEBSITE_BLOCKER_ENABLED = booleanPreferencesKey("website_blocker_enabled")
    val KEYWORD_FILTER_ENABLED = booleanPreferencesKey("keyword_filter_enabled")
    val DNS_VPN_ENABLED = booleanPreferencesKey("dns_vpn_enabled")
    val ADULT_PACK_ENABLED = booleanPreferencesKey("adult_pack_enabled")
    val SAFE_SEARCH_ENFORCED = booleanPreferencesKey("safe_search_enforced")
    val REELS_BLOCKER_ENABLED = booleanPreferencesKey("reels_blocker_enabled")
    val REELS_RESPONSE_MODE = intPreferencesKey("reels_response_mode")
    val REELS_YOUTUBE_ENABLED = booleanPreferencesKey("reels_youtube_enabled")
    val REELS_INSTAGRAM_ENABLED = booleanPreferencesKey("reels_instagram_enabled")
    val REELS_TIKTOK_ENABLED = booleanPreferencesKey("reels_tiktok_enabled")
    val REELS_FACEBOOK_ENABLED = booleanPreferencesKey("reels_facebook_enabled")
    val REELS_SNAPCHAT_ENABLED = booleanPreferencesKey("reels_snapchat_enabled")
    val REELS_BROWSER_SHORTS_ENABLED = booleanPreferencesKey("reels_browser_shorts_enabled")
    val REELS_ALLOW_IG_INBOX = booleanPreferencesKey("reels_allow_ig_inbox")
    val REELS_DAILY_LIMIT = intPreferencesKey("reels_daily_limit")

    val STRIKE_MODE_ENABLED = booleanPreferencesKey("strike_mode_enabled")
    val STRIKE_DAILY_LIMIT_MIN = intPreferencesKey("strike_daily_limit_min")
    val STRIKE_RESTRICTED_CATEGORIES = stringSetPreferencesKey("strike_restricted_categories")
    val STRIKE_WARN_80_DATE = stringPreferencesKey("strike_warn_80_date")
    val STRIKE_WARN_90_DATE = stringPreferencesKey("strike_warn_90_date")
    val STRIKE_ENFORCED_DATE = stringPreferencesKey("strike_enforced_date")
    val STRIKE_EXCEPTION_UNTIL_MS = longPreferencesKey("strike_exception_until_ms")
    val STRIKE_EXCEPTION_REASON = stringPreferencesKey("strike_exception_reason")
    val STRIKE_ADDICTION_MONITORING_ENABLED = booleanPreferencesKey("strike_addiction_monitoring_enabled")
    val STRIKE_PER_APP_ADDICTION_MINUTES = intPreferencesKey("strike_per_app_addiction_min")
    val STRIKE_PER_APP_LOCK_HOURS = intPreferencesKey("strike_per_app_lock_hours")

    val FOCUS_ACTIVE = booleanPreferencesKey("focus_active")
    val FOCUS_PROFILE = stringPreferencesKey("focus_profile")
    val FOCUS_STARTED_AT_MS = longPreferencesKey("focus_started_at_ms")
    val FOCUS_END_AT_MS = longPreferencesKey("focus_end_at_ms")
    val FOCUS_BREAK_MIN = intPreferencesKey("focus_break_min")
    val FOCUS_STRICT = booleanPreferencesKey("focus_strict")
    val FOCUS_ALLOWED_PKGS = stringSetPreferencesKey("focus_allowed_pkgs")
    val FOCUS_BLOCK_ALL_EXCEPT_ALLOWED = booleanPreferencesKey("focus_block_all_except_allowed")

    val STRICT_MODE_ENABLED = booleanPreferencesKey("strict_mode_enabled")
    val ANTI_UNINSTALL_ENABLED = booleanPreferencesKey("anti_uninstall_enabled")
    val UNLOCK_DELAY_SECONDS = intPreferencesKey("unlock_delay_seconds")
    val GUARDIAN_PIN_HASH = stringPreferencesKey("guardian_pin_hash")
    val GUARDIAN_THEME = stringPreferencesKey("guardian_theme")
}

data class GuardianSettingsSnapshot(
    val monitoringEnabled: Boolean = true,
    val appBlockerEnabled: Boolean = true,
    val appBlockDirectBack: Boolean = true,
    val websiteBlockerEnabled: Boolean = true,
    val keywordFilterEnabled: Boolean = true,
    val dnsVpnEnabled: Boolean = false,
    val adultPackEnabled: Boolean = true,
    val safeSearchEnforced: Boolean = true,
    val reelsBlockerEnabled: Boolean = true,
    val reelsResponseMode: Int = GuardianConstants.RESPONSE_BACK,
    val reelsYoutubeEnabled: Boolean = true,
    val reelsInstagramEnabled: Boolean = true,
    val reelsTiktokEnabled: Boolean = true,
    val reelsFacebookEnabled: Boolean = true,
    val reelsSnapchatEnabled: Boolean = true,
    val reelsBrowserShortsEnabled: Boolean = true,
    val reelsAllowIgInbox: Boolean = true,
    val reelsDailyLimit: Int = 0,
    val strikeModeEnabled: Boolean = true,
    val strikeDailyLimitMinutes: Int = GuardianConstants.DEFAULT_STRIKE_LIMIT_MINUTES,
    val strikeRestrictedCategories: Set<String> = setOf(
        GuardianAppCategory.SOCIAL_MEDIA.name,
        GuardianAppCategory.ENTERTAINMENT.name,
        GuardianAppCategory.GAMING.name,
        GuardianAppCategory.CUSTOM_RESTRICTED.name
    ),
    val strikeWarn80Date: String = "",
    val strikeWarn90Date: String = "",
    val strikeEnforcedDate: String = "",
    val strikeExceptionUntilMs: Long = 0L,
    val strikeExceptionReason: String = "",
    val strikeAddictionMonitoringEnabled: Boolean = true,
    val strikePerAppAddictionMinutes: Int = GuardianConstants.DEFAULT_STRIKE_PER_APP_ADDICTION_MINUTES,
    val strikePerAppLockHours: Int = GuardianConstants.DEFAULT_STRIKE_ADDICTION_LOCK_HOURS,
    val focusActive: Boolean = false,
    val focusProfile: String = "",
    val focusStartedAtMs: Long = 0L,
    val focusEndAtMs: Long = 0L,
    val focusBreakMinutes: Int = 5,
    val focusStrict: Boolean = false,
    val focusAllowedPackages: Set<String> = emptySet(),
    val focusBlockAllExceptAllowed: Boolean = true,
    val strictModeEnabled: Boolean = false,
    val antiUninstallEnabled: Boolean = false,
    val unlockDelaySeconds: Int = 15,
    val pinHash: String = "",
    val guardianTheme: String = "emerald"
)

class GuardianDataStore(private val context: Context) {

    private val appCtx = context.applicationContext
    private val hotSp: SharedPreferences =
        appCtx.getSharedPreferences("arkitak_guardian_hot_cache", Context.MODE_PRIVATE)
    private val dataStore: DataStore<Preferences> = getOrCreateDataStore(appCtx)

    val settingsFlow: Flow<GuardianSettingsSnapshot> = dataStore.data.map { p ->
        fromPrefs(p)
    }

    suspend fun getSnapshot(): GuardianSettingsSnapshot {
        val snap = settingsFlow.first()
        syncHotCache(snap)
        return snap
    }

    suspend fun update(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        val updated = dataStore.edit { block(it) }
        syncHotCache(fromPrefs(updated))
    }

    suspend fun clearAllForTest() {
        runCatching { dataStore.edit { it.clear() } }
        hotSp.edit().clear().commit()
        syncHotCache(GuardianSettingsSnapshot(), commitSync = true)
    }

    companion object {
        private val storeCache = ConcurrentHashMap<String, DataStore<Preferences>>()

        private fun keyFor(ctx: Context): String =
            runCatching { ctx.filesDir.canonicalPath }.getOrElse { ctx.filesDir.absolutePath }

        private fun getOrCreateDataStore(ctx: Context): DataStore<Preferences> {
            val key = keyFor(ctx)
            return storeCache.getOrPut(key) {
                PreferenceDataStoreFactory.create(
                    produceFile = { File(ctx.filesDir, "datastore/arkitak_guardian_datastore.preferences_pb").also { it.parentFile?.mkdirs() } }
                )
            }
        }
    }

    /**
     * Synchronous snapshot for AccessibilityService hot path (never blocks on DataStore coroutine I/O).
     */
    fun getHotSnapshot(): GuardianSettingsSnapshot {
        return GuardianSettingsSnapshot(
            monitoringEnabled = hotSp.getBoolean("monitoring_enabled", true),
            appBlockerEnabled = hotSp.getBoolean("app_blocker_enabled", true),
            appBlockDirectBack = hotSp.getBoolean("app_block_direct_back", true),
            websiteBlockerEnabled = hotSp.getBoolean("website_blocker_enabled", true),
            keywordFilterEnabled = hotSp.getBoolean("keyword_filter_enabled", true),
            dnsVpnEnabled = hotSp.getBoolean("dns_vpn_enabled", false),
            adultPackEnabled = hotSp.getBoolean("adult_pack_enabled", true),
            safeSearchEnforced = hotSp.getBoolean("safe_search_enforced", true),
            reelsBlockerEnabled = hotSp.getBoolean("reels_blocker_enabled", true),
            reelsResponseMode = hotSp.getInt("reels_response_mode", GuardianConstants.RESPONSE_BACK),
            reelsYoutubeEnabled = hotSp.getBoolean("reels_youtube_enabled", true),
            reelsInstagramEnabled = hotSp.getBoolean("reels_instagram_enabled", true),
            reelsTiktokEnabled = hotSp.getBoolean("reels_tiktok_enabled", true),
            reelsFacebookEnabled = hotSp.getBoolean("reels_facebook_enabled", true),
            reelsSnapchatEnabled = hotSp.getBoolean("reels_snapchat_enabled", true),
            reelsBrowserShortsEnabled = hotSp.getBoolean("reels_browser_shorts_enabled", true),
            reelsAllowIgInbox = hotSp.getBoolean("reels_allow_ig_inbox", true),
            reelsDailyLimit = hotSp.getInt("reels_daily_limit", 0),
            strikeModeEnabled = hotSp.getBoolean("strike_mode_enabled", true),
            strikeDailyLimitMinutes = hotSp.getInt("strike_daily_limit_min", GuardianConstants.DEFAULT_STRIKE_LIMIT_MINUTES),
            strikeRestrictedCategories = hotSp.getStringSet(
                "strike_restricted_categories",
                setOf(
                    GuardianAppCategory.SOCIAL_MEDIA.name,
                    GuardianAppCategory.ENTERTAINMENT.name,
                    GuardianAppCategory.GAMING.name,
                    GuardianAppCategory.CUSTOM_RESTRICTED.name
                )
            ) ?: emptySet(),
            strikeWarn80Date = hotSp.getString("strike_warn_80_date", "").orEmpty(),
            strikeWarn90Date = hotSp.getString("strike_warn_90_date", "").orEmpty(),
            strikeEnforcedDate = hotSp.getString("strike_enforced_date", "").orEmpty(),
            strikeExceptionUntilMs = hotSp.getLong("strike_exception_until_ms", 0L),
            strikeExceptionReason = hotSp.getString("strike_exception_reason", "").orEmpty(),
            strikeAddictionMonitoringEnabled = hotSp.getBoolean("strike_addiction_monitoring_enabled", true),
            strikePerAppAddictionMinutes = hotSp.getInt("strike_per_app_addiction_min", GuardianConstants.DEFAULT_STRIKE_PER_APP_ADDICTION_MINUTES).coerceIn(15, 480),
            strikePerAppLockHours = hotSp.getInt("strike_per_app_lock_hours", GuardianConstants.DEFAULT_STRIKE_ADDICTION_LOCK_HOURS).coerceIn(1, 72),
            focusActive = hotSp.getBoolean("focus_active", false),
            focusProfile = hotSp.getString("focus_profile", "").orEmpty(),
            focusStartedAtMs = hotSp.getLong("focus_started_at_ms", 0L),
            focusEndAtMs = hotSp.getLong("focus_end_at_ms", 0L),
            focusBreakMinutes = hotSp.getInt("focus_break_min", 5),
            focusStrict = hotSp.getBoolean("focus_strict", false),
            focusAllowedPackages = hotSp.getStringSet("focus_allowed_pkgs", emptySet()) ?: emptySet(),
            focusBlockAllExceptAllowed = hotSp.getBoolean("focus_block_all_except_allowed", true),
            strictModeEnabled = hotSp.getBoolean("strict_mode_enabled", false),
            antiUninstallEnabled = hotSp.getBoolean("anti_uninstall_enabled", false),
            unlockDelaySeconds = hotSp.getInt("unlock_delay_seconds", 15),
            pinHash = hotSp.getString("guardian_pin_hash", "").orEmpty(),
            guardianTheme = hotSp.getString("guardian_theme", "emerald").orEmpty().ifBlank { "emerald" }
        )
    }

    private val counterLock = Any()

    fun getTodayCounter(key: String, nowMs: Long = System.currentTimeMillis()): Int {
        synchronized(counterLock) {
            val dateKey = TimeTools.getCurrentDate(nowMs)
            val storedDate = hotSp.getString("counter_date_$key", "")
            if (storedDate != dateKey) return 0
            return hotSp.getInt("counter_val_$key", 0)
        }
    }

    fun incrementTodayCounter(key: String, delta: Int = 1, nowMs: Long = System.currentTimeMillis()): Int {
        synchronized(counterLock) {
            val dateKey = TimeTools.getCurrentDate(nowMs)
            val storedDate = hotSp.getString("counter_date_$key", "")
            val next = (if (storedDate == dateKey) hotSp.getInt("counter_val_$key", 0) else 0) + delta
            hotSp.edit()
                .putString("counter_date_$key", dateKey)
                .putInt("counter_val_$key", next)
                .apply()
            return next
        }
    }

    fun getPackageLaunchesToday(pkg: String, nowMs: Long = System.currentTimeMillis()): Int =
        getTodayCounter("launch_$pkg", nowMs)

    fun incrementPackageLaunchToday(pkg: String, nowMs: Long = System.currentTimeMillis()): Int =
        incrementTodayCounter("launch_$pkg", 1, nowMs)

    fun getLastTimezoneId(): String = hotSp.getString("last_timezone_id", "").orEmpty()
    fun setLastTimezoneId(tzId: String) {
        hotSp.edit().putString("last_timezone_id", tzId).apply()
    }

    fun getLastActiveDateKey(): String = hotSp.getString("last_active_date_key", "").orEmpty()
    fun setLastActiveDateKey(dateKey: String) {
        hotSp.edit().putString("last_active_date_key", dateKey).apply()
    }

    fun isPinVerifiedInSession(nowMs: Long = System.currentTimeMillis()): Boolean =
        hotSp.getLong("pin_verified_until_ms", 0L) > nowMs

    fun markPinVerifiedForSession(durationMs: Long = 5 * 60_000L, nowMs: Long = System.currentTimeMillis()) {
        hotSp.edit().putLong("pin_verified_until_ms", nowMs + durationMs).apply()
    }

    private fun fromPrefs(p: Preferences): GuardianSettingsSnapshot = GuardianSettingsSnapshot(
        monitoringEnabled = p[GuardianKeys.MONITORING_ENABLED] ?: true,
        appBlockerEnabled = p[GuardianKeys.APP_BLOCKER_ENABLED] ?: true,
        appBlockDirectBack = p[GuardianKeys.APP_BLOCK_DIRECT_BACK] ?: true,
        websiteBlockerEnabled = p[GuardianKeys.WEBSITE_BLOCKER_ENABLED] ?: true,
        keywordFilterEnabled = p[GuardianKeys.KEYWORD_FILTER_ENABLED] ?: true,
        dnsVpnEnabled = p[GuardianKeys.DNS_VPN_ENABLED] ?: false,
        adultPackEnabled = p[GuardianKeys.ADULT_PACK_ENABLED] ?: true,
        safeSearchEnforced = p[GuardianKeys.SAFE_SEARCH_ENFORCED] ?: true,
        reelsBlockerEnabled = p[GuardianKeys.REELS_BLOCKER_ENABLED] ?: true,
        reelsResponseMode = p[GuardianKeys.REELS_RESPONSE_MODE] ?: GuardianConstants.RESPONSE_BACK,
        reelsYoutubeEnabled = p[GuardianKeys.REELS_YOUTUBE_ENABLED] ?: true,
        reelsInstagramEnabled = p[GuardianKeys.REELS_INSTAGRAM_ENABLED] ?: true,
        reelsTiktokEnabled = p[GuardianKeys.REELS_TIKTOK_ENABLED] ?: true,
        reelsFacebookEnabled = p[GuardianKeys.REELS_FACEBOOK_ENABLED] ?: true,
        reelsSnapchatEnabled = p[GuardianKeys.REELS_SNAPCHAT_ENABLED] ?: true,
        reelsBrowserShortsEnabled = p[GuardianKeys.REELS_BROWSER_SHORTS_ENABLED] ?: true,
        reelsAllowIgInbox = p[GuardianKeys.REELS_ALLOW_IG_INBOX] ?: true,
        reelsDailyLimit = p[GuardianKeys.REELS_DAILY_LIMIT] ?: 0,
        strikeModeEnabled = p[GuardianKeys.STRIKE_MODE_ENABLED] ?: true,
        strikeDailyLimitMinutes = (p[GuardianKeys.STRIKE_DAILY_LIMIT_MIN] ?: GuardianConstants.DEFAULT_STRIKE_LIMIT_MINUTES).coerceIn(30, 720),
        strikeRestrictedCategories = p[GuardianKeys.STRIKE_RESTRICTED_CATEGORIES] ?: setOf(
            GuardianAppCategory.SOCIAL_MEDIA.name,
            GuardianAppCategory.ENTERTAINMENT.name,
            GuardianAppCategory.GAMING.name,
            GuardianAppCategory.CUSTOM_RESTRICTED.name
        ),
        strikeWarn80Date = p[GuardianKeys.STRIKE_WARN_80_DATE] ?: "",
        strikeWarn90Date = p[GuardianKeys.STRIKE_WARN_90_DATE] ?: "",
        strikeEnforcedDate = p[GuardianKeys.STRIKE_ENFORCED_DATE] ?: "",
        strikeExceptionUntilMs = p[GuardianKeys.STRIKE_EXCEPTION_UNTIL_MS] ?: 0L,
        strikeExceptionReason = p[GuardianKeys.STRIKE_EXCEPTION_REASON] ?: "",
        strikeAddictionMonitoringEnabled = p[GuardianKeys.STRIKE_ADDICTION_MONITORING_ENABLED] ?: true,
        strikePerAppAddictionMinutes = (p[GuardianKeys.STRIKE_PER_APP_ADDICTION_MINUTES] ?: GuardianConstants.DEFAULT_STRIKE_PER_APP_ADDICTION_MINUTES).coerceIn(15, 480),
        strikePerAppLockHours = (p[GuardianKeys.STRIKE_PER_APP_LOCK_HOURS] ?: GuardianConstants.DEFAULT_STRIKE_ADDICTION_LOCK_HOURS).coerceIn(1, 72),
        focusActive = p[GuardianKeys.FOCUS_ACTIVE] ?: false,
        focusProfile = p[GuardianKeys.FOCUS_PROFILE] ?: "",
        focusStartedAtMs = p[GuardianKeys.FOCUS_STARTED_AT_MS] ?: 0L,
        focusEndAtMs = p[GuardianKeys.FOCUS_END_AT_MS] ?: 0L,
        focusBreakMinutes = p[GuardianKeys.FOCUS_BREAK_MIN] ?: 5,
        focusStrict = p[GuardianKeys.FOCUS_STRICT] ?: false,
        focusAllowedPackages = p[GuardianKeys.FOCUS_ALLOWED_PKGS] ?: emptySet(),
        focusBlockAllExceptAllowed = p[GuardianKeys.FOCUS_BLOCK_ALL_EXCEPT_ALLOWED] ?: true,
        strictModeEnabled = p[GuardianKeys.STRICT_MODE_ENABLED] ?: false,
        antiUninstallEnabled = p[GuardianKeys.ANTI_UNINSTALL_ENABLED] ?: false,
        unlockDelaySeconds = (p[GuardianKeys.UNLOCK_DELAY_SECONDS] ?: 15).coerceIn(5, 120),
        pinHash = p[GuardianKeys.GUARDIAN_PIN_HASH] ?: "",
        guardianTheme = p[GuardianKeys.GUARDIAN_THEME] ?: "emerald"
    )

    private fun syncHotCache(s: GuardianSettingsSnapshot, commitSync: Boolean = false) {
        val editor = hotSp.edit()
            .putBoolean("monitoring_enabled", s.monitoringEnabled)
            .putBoolean("app_blocker_enabled", s.appBlockerEnabled)
            .putBoolean("app_block_direct_back", s.appBlockDirectBack)
            .putBoolean("website_blocker_enabled", s.websiteBlockerEnabled)
            .putBoolean("keyword_filter_enabled", s.keywordFilterEnabled)
            .putBoolean("dns_vpn_enabled", s.dnsVpnEnabled)
            .putBoolean("adult_pack_enabled", s.adultPackEnabled)
            .putBoolean("safe_search_enforced", s.safeSearchEnforced)
            .putBoolean("reels_blocker_enabled", s.reelsBlockerEnabled)
            .putInt("reels_response_mode", s.reelsResponseMode)
            .putBoolean("reels_youtube_enabled", s.reelsYoutubeEnabled)
            .putBoolean("reels_instagram_enabled", s.reelsInstagramEnabled)
            .putBoolean("reels_tiktok_enabled", s.reelsTiktokEnabled)
            .putBoolean("reels_facebook_enabled", s.reelsFacebookEnabled)
            .putBoolean("reels_snapchat_enabled", s.reelsSnapchatEnabled)
            .putBoolean("reels_browser_shorts_enabled", s.reelsBrowserShortsEnabled)
            .putBoolean("reels_allow_ig_inbox", s.reelsAllowIgInbox)
            .putInt("reels_daily_limit", s.reelsDailyLimit)
            .putBoolean("strike_mode_enabled", s.strikeModeEnabled)
            .putInt("strike_daily_limit_min", s.strikeDailyLimitMinutes)
            .putStringSet("strike_restricted_categories", s.strikeRestrictedCategories)
            .putString("strike_warn_80_date", s.strikeWarn80Date)
            .putString("strike_warn_90_date", s.strikeWarn90Date)
            .putString("strike_enforced_date", s.strikeEnforcedDate)
            .putLong("strike_exception_until_ms", s.strikeExceptionUntilMs)
            .putString("strike_exception_reason", s.strikeExceptionReason)
            .putBoolean("strike_addiction_monitoring_enabled", s.strikeAddictionMonitoringEnabled)
            .putInt("strike_per_app_addiction_min", s.strikePerAppAddictionMinutes)
            .putInt("strike_per_app_lock_hours", s.strikePerAppLockHours)
            .putBoolean("focus_active", s.focusActive)
            .putString("focus_profile", s.focusProfile)
            .putLong("focus_started_at_ms", s.focusStartedAtMs)
            .putLong("focus_end_at_ms", s.focusEndAtMs)
            .putInt("focus_break_min", s.focusBreakMinutes)
            .putBoolean("focus_strict", s.focusStrict)
            .putStringSet("focus_allowed_pkgs", s.focusAllowedPackages)
            .putBoolean("focus_block_all_except_allowed", s.focusBlockAllExceptAllowed)
            .putBoolean("strict_mode_enabled", s.strictModeEnabled)
            .putBoolean("anti_uninstall_enabled", s.antiUninstallEnabled)
            .putInt("unlock_delay_seconds", s.unlockDelaySeconds)
            .putString("guardian_pin_hash", s.pinHash)
            .putString("guardian_theme", s.guardianTheme)
        if (commitSync) editor.commit() else editor.apply()
    }
}
