package com.jarvis.assistant.lifemonitor

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local-only preferences & state store for ARKITAK Smart Daily Life Monitoring & Automation.
 * Strictly respects user privacy pause controls (Phase 12) and stores no personal activity remotely.
 */
object LifeMonitorPreferences {

    private const val PREFS = "arkitak_life_monitor_prefs"
    private const val K_PAUSED = "monitoring_paused"
    private const val K_BEDTIME_MIN = "target_bedtime_min"
    private const val K_WAKEUP_MIN = "target_wakeup_min"
    private const val K_ENGLISH_HOUR = "english_hour"
    private const val K_ENGLISH_MIN = "english_minute"
    private const val K_LAST_MORNING_DATE = "last_morning_greeting_date"
    private const val K_MORNING_VARIANT = "morning_variant_idx"
    private const val K_DISTRACTION_PKGS = "distraction_packages"
    private const val K_DAILY_DISTRACTION_LIMIT_MIN = "daily_distraction_limit_min"
    private const val K_ACTIVE_FOCUS_MODE = "active_focus_mode"
    private const val K_ACTIVE_FOCUS_TITLE = "active_focus_title"
    private const val K_ACTIVE_FOCUS_TASK_ID = "active_focus_task_id"
    private const val K_ACTIVE_FOCUS_START_MS = "active_focus_start_ms"
    private const val K_ACTIVE_FOCUS_END_MS = "active_focus_end_ms"
    private const val K_AWAITING_END_CONFIRM = "awaiting_end_confirm"
    private const val K_STRIKE_LEVEL = "current_strike_level"
    private const val K_EXCUSE_UNTIL_MS = "excuse_until_ms"
    private const val K_EXCUSE_REASON = "excuse_reason"
    private const val K_IS_CHARGING = "is_charging_now"
    private const val K_LAST_CHARGE_MS = "last_charge_connected_ms"
    private const val K_LAST_SCREEN_OFF_MS = "last_screen_off_ms"
    private const val K_LAST_SCREEN_ON_MS = "last_screen_on_ms"
    private const val K_LAST_UNLOCK_MS = "last_unlock_ms"
    private const val K_FIRST_UNLOCK_DAY_KEY = "first_unlock_day_key"
    private const val K_FIRST_UNLOCK_MS = "first_unlock_ms"
    private const val K_SEEDED_DEFAULTS = "seeded_defaults_v1"
    private const val K_NORMAL_SCREENTIME_MIN = "normal_daily_screentime_min"
    private const val K_LAST_BLOCK_PKG = "last_block_pkg"
    private const val K_LAST_BLOCK_LABEL = "last_block_label"
    private const val K_LAST_BLOCK_MODE = "last_block_mode"
    private const val K_LAST_BLOCK_TITLE = "last_block_title"
    private const val K_LAST_BLOCK_REASON = "last_block_reason"
    private const val K_LAST_BLOCK_END_MS = "last_block_end_ms"
    private const val K_LAST_BLOCK_INTERVENTION_ID = "last_block_intervention_id"
    private const val K_LAST_BLOCK_SUB = "last_block_sub_activity"
    private const val K_LAST_BLOCK_AT_MS = "last_block_recorded_ms"
    private const val K_MANUAL_BLOCKS = "manual_blocked_apps_json"
    private const val K_FOCUS_EXEMPT_PKGS = "focus_exempt_packages"

    const val DEFAULT_NORMAL_SCREENTIME_MINUTES = 300 // 5 hours baseline

    val DEFAULT_DISTRACTION_PACKAGES: Set<String> = linkedSetOf(
        "com.instagram.android",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically.go",
        "com.facebook.katana",
        "com.facebook.lite",
        "com.google.android.youtube",
        "com.snapchat.android",
        "com.twitter.android",
        "com.reddit.frontpage",
        "com.tencent.ig",
        "com.dts.freefireth",
        "com.dts.freefiremax"
    )

    private fun p(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun dateKey(timeMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timeMs))

    var isMonitoringPaused: Boolean
        get() = false // use explicit methods below with Context
        set(_) {}

    fun isMonitoringPaused(ctx: Context): Boolean = p(ctx).getBoolean(K_PAUSED, false)

    fun setMonitoringPaused(ctx: Context, paused: Boolean) {
        p(ctx).edit().putBoolean(K_PAUSED, paused).apply()
    }

    fun getTargetBedtimeMinute(ctx: Context): Int = p(ctx).getInt(K_BEDTIME_MIN, 23 * 60 + 30)
    fun setTargetBedtimeMinute(ctx: Context, minuteOfDay: Int) {
        p(ctx).edit().putInt(K_BEDTIME_MIN, minuteOfDay.coerceIn(0, 1439)).apply()
    }

    fun getTargetWakeupMinute(ctx: Context): Int = p(ctx).getInt(K_WAKEUP_MIN, 7 * 60)
    fun setTargetWakeupMinute(ctx: Context, minuteOfDay: Int) {
        p(ctx).edit().putInt(K_WAKEUP_MIN, minuteOfDay.coerceIn(0, 1439)).apply()
    }

    fun getEnglishSchedule(ctx: Context): Pair<Int, Int> {
        val prefs = p(ctx)
        return prefs.getInt(K_ENGLISH_HOUR, 15).coerceIn(0, 23) to
            prefs.getInt(K_ENGLISH_MIN, 0).coerceIn(0, 59)
    }

    fun setEnglishSchedule(ctx: Context, hour: Int, minute: Int) {
        p(ctx).edit()
            .putInt(K_ENGLISH_HOUR, hour.coerceIn(0, 23))
            .putInt(K_ENGLISH_MIN, minute.coerceIn(0, 59))
            .apply()
    }

    fun getLastMorningGreetingDate(ctx: Context): String =
        p(ctx).getString(K_LAST_MORNING_DATE, "").orEmpty()

    fun markMorningGreetingSent(ctx: Context, dateKey: String): Int {
        val prefs = p(ctx)
        val next = prefs.getInt(K_MORNING_VARIANT, 0) + 1
        prefs.edit()
            .putString(K_LAST_MORNING_DATE, dateKey)
            .putInt(K_MORNING_VARIANT, next)
            .apply()
        return next - 1
    }

    fun getMorningGreetingVariant(ctx: Context): Int = p(ctx).getInt(K_MORNING_VARIANT, 0)

    fun getDistractionPackages(ctx: Context): Set<String> {
        val raw = p(ctx).getString(K_DISTRACTION_PKGS, null) ?: return DEFAULT_DISTRACTION_PACKAGES
        return try {
            val arr = JSONArray(raw)
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val pkg = arr.optString(i).trim()
                if (pkg.isNotEmpty()) out.add(pkg)
            }
            if (out.isEmpty()) DEFAULT_DISTRACTION_PACKAGES else out
        } catch (_: Exception) {
            DEFAULT_DISTRACTION_PACKAGES
        }
    }

    fun setDistractionPackages(ctx: Context, packages: Set<String>) {
        val arr = JSONArray()
        packages.map { it.trim() }.filter { it.isNotEmpty() }.forEach { arr.put(it) }
        p(ctx).edit().putString(K_DISTRACTION_PKGS, arr.toString()).apply()
    }

    fun getDailyDistractionLimitMinutes(ctx: Context): Int =
        p(ctx).getInt(K_DAILY_DISTRACTION_LIMIT_MIN, 90).coerceIn(15, 600)

    fun setDailyDistractionLimitMinutes(ctx: Context, minutes: Int) {
        p(ctx).edit().putInt(K_DAILY_DISTRACTION_LIMIT_MIN, minutes.coerceIn(15, 600)).apply()
    }

    fun getNormalDailyScreenTimeMinutes(ctx: Context): Int =
        p(ctx).getInt(K_NORMAL_SCREENTIME_MIN, DEFAULT_NORMAL_SCREENTIME_MINUTES).coerceIn(60, 720)

    fun setNormalDailyScreenTimeMinutes(ctx: Context, minutes: Int) {
        p(ctx).edit().putInt(K_NORMAL_SCREENTIME_MIN, minutes.coerceIn(60, 720)).apply()
    }

    data class LastBlockContext(
        val packageName: String,
        val appLabel: String,
        val mode: String,
        val title: String,
        val reason: String,
        val endMs: Long,
        val interventionId: String,
        val subActivity: String,
        val recordedAtMs: Long
    )

    fun recordLastBlockContext(
        ctx: Context,
        packageName: String,
        appLabel: String,
        mode: String,
        title: String,
        reason: String,
        endMs: Long,
        interventionId: String = "",
        subActivity: String = "",
        recordedAtMs: Long = System.currentTimeMillis()
    ) {
        p(ctx).edit()
            .putString(K_LAST_BLOCK_PKG, packageName)
            .putString(K_LAST_BLOCK_LABEL, appLabel)
            .putString(K_LAST_BLOCK_MODE, mode)
            .putString(K_LAST_BLOCK_TITLE, title)
            .putString(K_LAST_BLOCK_REASON, reason)
            .putLong(K_LAST_BLOCK_END_MS, endMs)
            .putString(K_LAST_BLOCK_INTERVENTION_ID, interventionId)
            .putString(K_LAST_BLOCK_SUB, subActivity)
            .putLong(K_LAST_BLOCK_AT_MS, recordedAtMs)
            .apply()
    }

    fun getLastBlockContext(ctx: Context): LastBlockContext? {
        val prefs = p(ctx)
        val pkg = prefs.getString(K_LAST_BLOCK_PKG, "").orEmpty()
        val mode = prefs.getString(K_LAST_BLOCK_MODE, "").orEmpty()
        if (pkg.isBlank() && mode.isBlank()) return null
        return LastBlockContext(
            packageName = pkg,
            appLabel = prefs.getString(K_LAST_BLOCK_LABEL, "").orEmpty(),
            mode = mode,
            title = prefs.getString(K_LAST_BLOCK_TITLE, "").orEmpty(),
            reason = prefs.getString(K_LAST_BLOCK_REASON, "").orEmpty(),
            endMs = prefs.getLong(K_LAST_BLOCK_END_MS, 0L),
            interventionId = prefs.getString(K_LAST_BLOCK_INTERVENTION_ID, "").orEmpty(),
            subActivity = prefs.getString(K_LAST_BLOCK_SUB, "").orEmpty(),
            recordedAtMs = prefs.getLong(K_LAST_BLOCK_AT_MS, 0L)
        )
    }

    data class ActiveFocusState(
        val mode: String,
        val title: String,
        val taskId: Long,
        val startedAtMs: Long,
        val scheduledEndMs: Long,
        val awaitingEndConfirmation: Boolean
    ) {
        val isActive: Boolean get() = mode != "NONE" && startedAtMs > 0L
    }

    fun getActiveFocusState(ctx: Context): ActiveFocusState {
        val prefs = p(ctx)
        return ActiveFocusState(
            mode = prefs.getString(K_ACTIVE_FOCUS_MODE, "NONE").orEmpty().ifBlank { "NONE" },
            title = prefs.getString(K_ACTIVE_FOCUS_TITLE, "").orEmpty(),
            taskId = prefs.getLong(K_ACTIVE_FOCUS_TASK_ID, 0L),
            startedAtMs = prefs.getLong(K_ACTIVE_FOCUS_START_MS, 0L),
            scheduledEndMs = prefs.getLong(K_ACTIVE_FOCUS_END_MS, 0L),
            awaitingEndConfirmation = prefs.getBoolean(K_AWAITING_END_CONFIRM, false)
        )
    }

    fun setActiveFocusState(ctx: Context, state: ActiveFocusState) {
        p(ctx).edit()
            .putString(K_ACTIVE_FOCUS_MODE, state.mode)
            .putString(K_ACTIVE_FOCUS_TITLE, state.title)
            .putLong(K_ACTIVE_FOCUS_TASK_ID, state.taskId)
            .putLong(K_ACTIVE_FOCUS_START_MS, state.startedAtMs)
            .putLong(K_ACTIVE_FOCUS_END_MS, state.scheduledEndMs)
            .putBoolean(K_AWAITING_END_CONFIRM, state.awaitingEndConfirmation)
            .apply()
    }

    fun clearActiveFocusState(ctx: Context) {
        setActiveFocusState(ctx, ActiveFocusState("NONE", "", 0L, 0L, 0L, false))
        clearFocusExemptPackages(ctx)
    }

    data class ManualBlockEntry(
        val packageName: String,
        val appLabel: String,
        val reason: String,
        val blockedAtMs: Long,
        val untilMs: Long
    ) {
        fun isActive(nowMs: Long): Boolean = untilMs <= 0L || untilMs > nowMs
    }

    fun getManualBlockedApps(ctx: Context, nowMs: Long = System.currentTimeMillis()): Map<String, ManualBlockEntry> {
        val raw = p(ctx).getString(K_MANUAL_BLOCKS, null).orEmpty()
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, ManualBlockEntry>()
        var expiredAny = false
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pkg = obj.optString("packageName").trim()
                if (pkg.isBlank()) continue
                val untilMs = obj.optLong("untilMs", 0L)
                if (untilMs > 0L && untilMs <= nowMs) {
                    expiredAny = true
                    continue
                }
                out[pkg] = ManualBlockEntry(
                    packageName = pkg,
                    appLabel = obj.optString("appLabel").ifBlank { pkg.substringAfterLast('.') },
                    reason = obj.optString("reason"),
                    blockedAtMs = obj.optLong("blockedAtMs", 0L),
                    untilMs = untilMs
                )
            }
        } catch (_: Exception) {
        }
        if (expiredAny) {
            saveManualBlockedApps(ctx, out.values.toList())
        }
        return out
    }

    private fun saveManualBlockedApps(ctx: Context, entries: List<ManualBlockEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("packageName", e.packageName)
                    .put("appLabel", e.appLabel)
                    .put("reason", e.reason)
                    .put("blockedAtMs", e.blockedAtMs)
                    .put("untilMs", e.untilMs)
            )
        }
        p(ctx).edit().putString(K_MANUAL_BLOCKS, arr.toString()).apply()
    }

    fun addManualBlockedApps(ctx: Context, entries: List<ManualBlockEntry>, nowMs: Long = System.currentTimeMillis()) {
        val map = LinkedHashMap(getManualBlockedApps(ctx, nowMs))
        entries.forEach { entry ->
            if (entry.packageName.isNotBlank()) {
                map[entry.packageName] = entry
            }
        }
        saveManualBlockedApps(ctx, map.values.toList())
    }

    fun removeManualBlockedApps(ctx: Context, packages: Collection<String>, nowMs: Long = System.currentTimeMillis()): List<String> {
        if (packages.isEmpty()) return emptyList()
        val map = LinkedHashMap(getManualBlockedApps(ctx, nowMs))
        val removed = ArrayList<String>()
        packages.forEach { pkg ->
            if (map.remove(pkg) != null) removed += pkg
        }
        saveManualBlockedApps(ctx, map.values.toList())
        return removed
    }

    fun clearAllManualBlockedApps(ctx: Context) {
        p(ctx).edit().remove(K_MANUAL_BLOCKS).apply()
    }

    fun getFocusExemptPackages(ctx: Context): Set<String> {
        val raw = p(ctx).getString(K_FOCUS_EXEMPT_PKGS, null).orEmpty()
        if (raw.isBlank()) return emptySet()
        return try {
            val arr = JSONArray(raw)
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotEmpty()) out += s
            }
            out
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun addFocusExemptPackages(ctx: Context, packages: Collection<String>) {
        if (packages.isEmpty()) return
        val out = LinkedHashSet(getFocusExemptPackages(ctx))
        packages.map { it.trim() }.filter { it.isNotEmpty() }.forEach { out += it }
        p(ctx).edit().putString(K_FOCUS_EXEMPT_PKGS, JSONArray(out.toList()).toString()).apply()
    }

    fun clearFocusExemptPackages(ctx: Context) {
        p(ctx).edit().remove(K_FOCUS_EXEMPT_PKGS).apply()
    }

    fun resolveTargetAppPackages(ctx: Context, rawTarget: String): List<Pair<String, String>> {
        val q = rawTarget.trim()
        if (q.isBlank()) return emptyList()
        val lower = q.lowercase(Locale.US)
        val selfPkg = ctx.packageName
        val results = LinkedHashMap<String, String>()

        if (q.contains('.') && !q.contains(' ') && q != selfPkg) {
            val label = try {
                val pm = ctx.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(q, 0)).toString()
            } catch (_: Throwable) {
                q.substringAfterLast('.').replaceFirstChar { it.titlecase(Locale.US) }
            }
            results[q] = label
            return results.entries.map { it.key to it.value }
        }

        val knownAliases: List<Pair<List<String>, List<Pair<String, String>>>> = listOf(
            listOf("youtube music", "yt music") to listOf(
                "com.google.android.apps.youtube.music" to "YouTube Music"
            ),
            listOf("youtube", "ইউটিউব", "yt") to listOf(
                "com.google.android.youtube" to "YouTube",
                "app.revanced.android.youtube" to "YouTube ReVanced"
            ),
            listOf("tiktok", "tik tok", "টিকটক", "টেকটক", "টিক টক") to listOf(
                "com.zhiliaoapp.musically" to "TikTok",
                "com.ss.android.ugc.trill" to "TikTok",
                "com.zhiliaoapp.musically.go" to "TikTok Lite"
            ),
            listOf("instagram", "insta", "ig", "ইনস্টাগ্রাম") to listOf(
                "com.instagram.android" to "Instagram"
            ),
            listOf("facebook", "fb", "ফেসবুক") to listOf(
                "com.facebook.katana" to "Facebook",
                "com.facebook.lite" to "Facebook Lite"
            ),
            listOf("messenger", "মেসেঞ্জার") to listOf(
                "com.facebook.orca" to "Messenger",
                "com.facebook.mlite" to "Messenger Lite"
            ),
            listOf("whatsapp", "হোয়াটসঅ্যাপ", "ওয়াটসঅ্যাপ") to listOf(
                "com.whatsapp" to "WhatsApp",
                "com.whatsapp.w4b" to "WhatsApp Business"
            ),
            listOf("telegram", "টেলিগ্রাম") to listOf(
                "org.telegram.messenger" to "Telegram",
                "org.thunderdog.challegram" to "Telegram X"
            ),
            listOf("snapchat", "স্ন্যাপচ্যাট") to listOf(
                "com.snapchat.android" to "Snapchat"
            ),
            listOf("twitter", "টুইটার") to listOf(
                "com.twitter.android" to "X (Twitter)"
            ),
            listOf("reddit", "রেডিট") to listOf(
                "com.reddit.frontpage" to "Reddit"
            ),
            listOf("free fire", "freefire", "ফ্রি ফায়ার") to listOf(
                "com.dts.freefireth" to "Free Fire",
                "com.dts.freefiremax" to "Free Fire MAX"
            ),
            listOf("pubg", "bgmi", "পাবজি") to listOf(
                "com.tencent.ig" to "PUBG Mobile",
                "com.pubg.imobile" to "BGMI"
            ),
            listOf("chrome", "ক্রোম") to listOf(
                "com.android.chrome" to "Chrome"
            )
        )

        knownAliases.forEach { (keys, pkgs) ->
            if (keys.any { k -> lower == k || lower.contains(k) }) {
                pkgs.forEach { (pkg, label) -> results[pkg] = label }
            }
        }
        if (lower == "x") {
            results["com.twitter.android"] = "X (Twitter)"
        }

        // Also match installed app labels dynamically via PackageManager
        try {
            val pm = ctx.packageManager
            @Suppress("DEPRECATION")
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            for (info in apps) {
                if (info.packageName == selfPkg) continue
                val appLabel = runCatching { pm.getApplicationLabel(info).toString() }.getOrNull().orEmpty()
                if (appLabel.isBlank()) continue
                val labelLower = appLabel.lowercase(Locale.US)
                if (labelLower == lower || labelLower.contains(lower) || lower.contains(labelLower)) {
                    results.putIfAbsent(info.packageName, appLabel)
                }
            }
        } catch (_: Throwable) {
        }

        return results.entries.map { it.key to it.value }
    }

    @Volatile
    private var cachedLauncherPackages: Set<String>? = null

    fun getLauncherPackages(ctx: Context): Set<String> {
        cachedLauncherPackages?.let { return it }
        val resolved = linkedSetOf(
            "com.miui.home",
            "com.mi.android.globallauncher",
            "com.sec.android.app.launcher",
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher",
            "com.android.launcher3",
            "com.oppo.launcher",
            "com.oneplus.launcher",
            "com.bbk.launcher2",
            "com.huawei.android.launcher",
            "com.hihonor.android.launcher",
            "com.motorola.launcher3",
            "com.transsion.XOSLauncher",
            "com.transsion.hilauncher"
        )
        runCatching {
            val homeIntent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_HOME)
            }
            @Suppress("DEPRECATION")
            val infos = ctx.packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            for (ri in infos) {
                val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                if (pkg.isNotEmpty()) resolved += pkg
            }
        }
        cachedLauncherPackages = resolved
        return resolved
    }

    fun getStrikeLevel(ctx: Context): Int = p(ctx).getInt(K_STRIKE_LEVEL, 0).coerceIn(0, 4)

    fun setStrikeLevel(ctx: Context, level: Int) {
        p(ctx).edit().putInt(K_STRIKE_LEVEL, level.coerceIn(0, 4)).apply()
    }

    fun getActiveExcuse(ctx: Context, nowMs: Long = System.currentTimeMillis()): String? {
        val prefs = p(ctx)
        val until = prefs.getLong(K_EXCUSE_UNTIL_MS, 0L)
        if (until <= nowMs) return null
        return prefs.getString(K_EXCUSE_REASON, null)?.takeIf { it.isNotBlank() }
    }

    fun setExcuse(ctx: Context, reason: String, untilMs: Long) {
        p(ctx).edit()
            .putLong(K_EXCUSE_UNTIL_MS, untilMs)
            .putString(K_EXCUSE_REASON, reason.trim())
            .apply()
    }

    fun clearExcuse(ctx: Context) {
        p(ctx).edit().remove(K_EXCUSE_UNTIL_MS).remove(K_EXCUSE_REASON).apply()
    }

    fun recordChargeState(ctx: Context, charging: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val ed = p(ctx).edit().putBoolean(K_IS_CHARGING, charging)
        if (charging) ed.putLong(K_LAST_CHARGE_MS, nowMs)
        ed.apply()
    }

    fun isChargingNow(ctx: Context): Boolean = p(ctx).getBoolean(K_IS_CHARGING, false)
    fun lastChargeConnectedAtMs(ctx: Context): Long = p(ctx).getLong(K_LAST_CHARGE_MS, 0L)

    fun recordScreenOff(ctx: Context, nowMs: Long = System.currentTimeMillis()) {
        p(ctx).edit().putLong(K_LAST_SCREEN_OFF_MS, nowMs).apply()
    }

    fun lastScreenOffAtMs(ctx: Context): Long = p(ctx).getLong(K_LAST_SCREEN_OFF_MS, 0L)

    fun recordScreenOn(ctx: Context, nowMs: Long = System.currentTimeMillis()) {
        p(ctx).edit().putLong(K_LAST_SCREEN_ON_MS, nowMs).apply()
    }

    fun lastScreenOnAtMs(ctx: Context): Long = p(ctx).getLong(K_LAST_SCREEN_ON_MS, 0L)

    fun recordUnlock(ctx: Context, nowMs: Long = System.currentTimeMillis()) {
        val prefs = p(ctx)
        val today = dateKey(nowMs)
        val savedDay = prefs.getString(K_FIRST_UNLOCK_DAY_KEY, "")
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val ed = prefs.edit().putLong(K_LAST_UNLOCK_MS, nowMs)
        // Record first morning unlock once per day (after 04:00 AM, or first unlock if none today yet)
        if (savedDay != today && hour >= 4) {
            ed.putString(K_FIRST_UNLOCK_DAY_KEY, today)
            ed.putLong(K_FIRST_UNLOCK_MS, nowMs)
        }
        ed.apply()
    }

    fun lastUnlockAtMs(ctx: Context): Long = p(ctx).getLong(K_LAST_UNLOCK_MS, 0L)

    fun firstUnlockTodayMs(ctx: Context, todayKey: String = dateKey()): Long? {
        val prefs = p(ctx)
        if (prefs.getString(K_FIRST_UNLOCK_DAY_KEY, "") != todayKey) return null
        val v = prefs.getLong(K_FIRST_UNLOCK_MS, 0L)
        return if (v > 0L) v else null
    }

    fun isDefaultsSeeded(ctx: Context): Boolean = p(ctx).getBoolean(K_SEEDED_DEFAULTS, false)
    fun markDefaultsSeeded(ctx: Context) {
        p(ctx).edit().putBoolean(K_SEEDED_DEFAULTS, true).apply()
    }

    fun getLastAutoSyncMs(ctx: Context): Long = p(ctx).getLong("last_auto_sync_ms", 0L)
    fun setLastAutoSyncMs(ctx: Context, ts: Long) {
        p(ctx).edit().putLong("last_auto_sync_ms", ts).apply()
    }

    fun clearAllPreferences(ctx: Context) {
        p(ctx).edit().clear().apply()
    }
}
