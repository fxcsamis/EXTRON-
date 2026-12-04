/*
 * ARKITAK GUARDIAN — Adaptive Strike Mode Engine
 * Threshold warnings (80%, 90%) & Category Enforcement (100%) with Essential/Emergency exemptions.
 */
package com.arkitak.guardian.strike

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.arkitak.guardian.analytics.GuardianStatsEngine
import com.arkitak.guardian.analytics.ScreenTimeCalculator
import com.arkitak.guardian.analytics.UsageStatsHelper
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.core.AppCategoryClassifier
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.core.TimeTools
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.GuardianSettingsSnapshot
import com.arkitak.guardian.data.StrikeEventEntity
import com.arkitak.guardian.data.StrikeModeStatus
import com.arkitak.guardian.data.StrikeStage
import com.arkitak.guardian.security.PermissionHelper
import com.arkitak.guardian.security.SystemExclusionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

object StrikeModeEngine {

    @Volatile
    private var cachedTodayMinutes: Int = 0

    @Volatile
    private var cachedTodayMeasuredAtMs: Long = 0L

    @Volatile
    internal var todayMinutesOverrideForTest: Int? = null

    private val strikeEvalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val backgroundEvalRunning = AtomicBoolean(false)

    fun setTodayMinutesCache(minutes: Int, nowMs: Long = System.currentTimeMillis()) {
        cachedTodayMinutes = minutes.coerceAtLeast(0)
        cachedTodayMeasuredAtMs = nowMs
    }

    private fun warmStrikeEvaluationIfStale(context: Context, nowMs: Long) {
        if ((nowMs - cachedTodayMeasuredAtMs) < 60_000L) return
        if (!backgroundEvalRunning.compareAndSet(false, true)) return
        val app = context.applicationContext
        strikeEvalScope.launch {
            try {
                evaluateStrike(app, nowMs = System.currentTimeMillis())
            } catch (_: Throwable) {
            } finally {
                backgroundEvalRunning.set(false)
            }
        }
    }

    suspend fun evaluateStrike(
        context: Context,
        nowMs: Long = System.currentTimeMillis()
    ): StrikeModeStatus {
        val app = context.applicationContext
        val repo = GuardianRepository.getInstance(app)
        ScreenTimeCalculator.checkAndHandleDayOrTimezoneChange(app, nowMs)

        val snap = repo.dataStore.getSnapshot()
        val dateKey = TimeTools.getCurrentDate(nowMs)
        val todayUsage = UsageStatsHelper.queryWindowUsage(app, TimeTools.getStartOfDayMs(nowMs), nowMs)
        val todayMinutes = todayMinutesOverrideForTest
            ?: ScreenTimeCalculator.getTodayScreenTimeMinutes(app, nowMs, preQueriedTodayUsage = todayUsage)
        setTodayMinutesCache(todayMinutes, nowMs)

        val limit = snap.strikeDailyLimitMinutes.coerceAtLeast(30)
        val usagePercent = ((todayMinutes * 100.0) / limit).toInt().coerceAtLeast(0)
        val exceptionActive = snap.strikeExceptionUntilMs > nowMs
        val restrictedCategories = snap.strikeRestrictedCategories
            .map { GuardianAppCategory.fromString(it) }
            .filter { it != GuardianAppCategory.ESSENTIAL }
            .toSet()

        val stage = when {
            !snap.strikeModeEnabled -> StrikeStage.NORMAL
            usagePercent >= GuardianConstants.STRIKE_ENFORCE_100_PERCENT ||
                snap.strikeEnforcedDate == dateKey -> StrikeStage.STRIKE_ENFORCED_100
            usagePercent >= GuardianConstants.STRIKE_WARN_90_PERCENT -> StrikeStage.WARNING_90
            usagePercent >= GuardianConstants.STRIKE_WARN_80_PERCENT -> StrikeStage.WARNING_80
            else -> StrikeStage.NORMAL
        }

        if (snap.strikeModeEnabled && !exceptionActive) {
            when (stage) {
                StrikeStage.WARNING_80 -> {
                    if (snap.strikeWarn80Date != dateKey) {
                        repo.dataStore.update { it[GuardianKeys.STRIKE_WARN_80_DATE] = dateKey }
                        recordStrikeEvent(
                            app, repo, dateKey, nowMs, 80, todayMinutes, limit,
                            "WARNING_80", restrictedCategories,
                            "Reached $usagePercent% (${todayMinutes}m / ${limit}m) daily threshold."
                        )
                        postStrikeNotification(
                            app,
                            GuardianConstants.NOTIF_ID_STRIKE_80,
                            "Screen Time Advisory (80%)",
                            "You've used ${todayMinutes}m of your ${limit}m daily allowance. Consider wrapping up distracting apps."
                        )
                    }
                }
                StrikeStage.WARNING_90 -> {
                    if (snap.strikeWarn90Date != dateKey) {
                        repo.dataStore.update { it[GuardianKeys.STRIKE_WARN_90_DATE] = dateKey }
                        recordStrikeEvent(
                            app, repo, dateKey, nowMs, 90, todayMinutes, limit,
                            "WARNING_90", restrictedCategories,
                            "Reached $usagePercent% (${todayMinutes}m / ${limit}m) daily threshold."
                        )
                        postStrikeNotification(
                            app,
                            GuardianConstants.NOTIF_ID_STRIKE_90,
                            "Strike Mode High Alert (90%)",
                            "${(limit - todayMinutes).coerceAtLeast(0)}m remaining before Strike Mode restricts non-essential apps."
                        )
                    }
                }
                StrikeStage.STRIKE_ENFORCED_100 -> {
                    if (snap.strikeEnforcedDate != dateKey) {
                        repo.dataStore.update { it[GuardianKeys.STRIKE_ENFORCED_DATE] = dateKey }
                        recordStrikeEvent(
                            app, repo, dateKey, nowMs, 100, todayMinutes, limit,
                            "STRIKE_ENFORCED_100", restrictedCategories,
                            "Exceeded daily limit (${todayMinutes}m / ${limit}m). Restricted categories enforced; essential apps preserved."
                        )
                        postStrikeNotification(
                            app,
                            GuardianConstants.NOTIF_ID_STRIKE_100,
                            "Strike Mode Enforced",
                            "Daily limit (${limit}m) reached. Distraction apps paused while calls & essentials remain active."
                        )
                    }
                }
                StrikeStage.NORMAL -> Unit
            }
        }

        // Daily per-app addiction analysis & unbypassable health-protection locks
        if (snap.strikeModeEnabled && snap.strikeAddictionMonitoringEnabled) {
            evaluateDailyActivityAndDetectAddiction(
                context = app,
                nowMs = nowMs,
                preQueriedUsage = todayUsage,
                totalUsagePercent = usagePercent,
                totalMinutes = todayMinutes,
                snapOverride = snap
            )
        }

        val activeAddictionRules = repo.db.appRuleDao().getAll()
            .filter {
                it.isBlocked &&
                    it.addictionLocked &&
                    it.unbypassableUntilMs > nowMs &&
                    (it.blockedUntilMs == 0L || it.blockedUntilMs > nowMs)
            }

        val sec = PermissionHelper.getSecurityStatus(app)
        val score = GuardianStatsEngine.calculateShieldScore(
            todayMinutes = todayMinutes,
            dailyLimitMinutes = limit,
            accessibilityEnabled = sec.accessibilityEnabled,
            usageGranted = sec.usageAccessGranted,
            reelsEnabled = snap.reelsBlockerEnabled,
            websiteEnabled = snap.websiteBlockerEnabled,
            strictModeEnabled = snap.strictModeEnabled,
            focusActive = snap.focusActive
        )

        return StrikeModeStatus(
            enabled = snap.strikeModeEnabled,
            todayScreenTimeMinutes = todayMinutes,
            dailyLimitMinutes = limit,
            usagePercent = usagePercent,
            stage = stage,
            enforcedNow = snap.strikeModeEnabled && stage == StrikeStage.STRIKE_ENFORCED_100 && !exceptionActive,
            emergencyExceptionActive = exceptionActive,
            exceptionReason = if (exceptionActive) snap.strikeExceptionReason else "",
            exceptionUntilMs = snap.strikeExceptionUntilMs,
            restrictedCategories = restrictedCategories,
            shieldScore = score,
            activeAddictionLocksCount = activeAddictionRules.size,
            addictedAppsDetected = activeAddictionRules.map { "${it.appLabel} (${it.packageName})" },
            addictionMonitoringEnabled = snap.strikeAddictionMonitoringEnabled,
            perAppAddictionMinutes = snap.strikePerAppAddictionMinutes,
            perAppLockHours = snap.strikePerAppLockHours
        )
    }

    /**
     * Analyzes daily per-app foreground time & launch frequency to detect unhealthy addiction.
     * When signs of excessive addiction are detected, enforces an unbypassable timed lock
     * on the specific app to protect physical & mental wellbeing.
     */
    suspend fun evaluateDailyActivityAndDetectAddiction(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        preQueriedUsage: Map<String, UsageStatsHelper.RawAppUsage>? = null,
        totalUsagePercent: Int? = null,
        totalMinutes: Int? = null,
        snapOverride: GuardianSettingsSnapshot? = null
    ): List<String> {
        val app = context.applicationContext
        val repo = GuardianRepository.getInstance(app)
        val snap = snapOverride ?: repo.dataStore.getSnapshot()
        if (!snap.strikeModeEnabled || !snap.strikeAddictionMonitoringEnabled) return emptyList()

        val usage = preQueriedUsage
            ?: UsageStatsHelper.queryWindowUsage(app, TimeTools.getStartOfDayMs(nowMs), nowMs)
        val dayMinutes = totalMinutes ?: todayMinutesOverrideForTest
            ?: ScreenTimeCalculator.getTodayScreenTimeMinutes(app, nowMs, preQueriedTodayUsage = usage)
        val limit = snap.strikeDailyLimitMinutes.coerceAtLeast(30)
        val dayPercent = totalUsagePercent ?: ((dayMinutes * 100.0) / limit).toInt().coerceAtLeast(0)

        val perAppThresholdMin = snap.strikePerAppAddictionMinutes.coerceIn(15, 480)
        val lockHours = snap.strikePerAppLockHours.coerceIn(1, 72)
        val lockMinutes = lockHours * 60
        val dateKey = TimeTools.getCurrentDate(nowMs)

        // Collect candidate packages from real usage + any test override packages/cached rules
        val candidatePackages = LinkedHashSet<String>()
        candidatePackages.addAll(usage.keys)
        if (AppBlocker.packageMinutesOverrideForTest != null) {
            repo.getCachedAllAppRules().forEach { candidatePackages.add(it.packageName) }
            AppCategoryClassifier.knownAliases().forEach { (_, targets) ->
                targets.forEach { (pkg, _) -> candidatePackages.add(pkg) }
            }
        }

        val lockedNow = mutableListOf<String>()
        for (pkg in candidatePackages) {
            if (pkg.isBlank() || pkg == app.packageName) continue
            if (SystemExclusionManager.isEssentialForSafety(app, pkg, allowUserRulesToOverride = false)) continue
            if (repo.isPackageAllowlistedCached(pkg, nowMs)) continue

            val label = repo.resolveAppLabel(pkg)
            val existingRule = repo.getCachedAppRule(pkg)
            val category = existingRule?.let { GuardianAppCategory.fromString(it.category) }
                ?: AppCategoryClassifier.classify(pkg, label)
            if (category == GuardianAppCategory.ESSENTIAL) continue

            val isMonitoredCategory = category.name in snap.strikeRestrictedCategories ||
                category == GuardianAppCategory.SOCIAL_MEDIA ||
                category == GuardianAppCategory.ENTERTAINMENT ||
                category == GuardianAppCategory.GAMING ||
                category == GuardianAppCategory.CUSTOM_RESTRICTED
            if (!isMonitoredCategory) continue

            val raw = usage[pkg]
            val usedMin = AppBlocker.packageMinutesOverrideForTest?.invoke(pkg)
                ?: ((raw?.foregroundMs ?: 0L) / 60_000L).toInt()
            val launches = maxOf(
                raw?.launchCount ?: 0,
                repo.dataStore.getPackageLaunchesToday(pkg, nowMs)
            )

            val highSingleAppTime = usedMin >= perAppThresholdMin
            val compulsiveLaunches = launches >= GuardianConstants.DEFAULT_STRIKE_PER_APP_LAUNCH_ADDICTION &&
                usedMin >= minOf(30, perAppThresholdMin / 2)
            val overloadWithHighDay = dayPercent >= GuardianConstants.STRIKE_WARN_90_PERCENT &&
                usedMin >= maxOf(30, perAppThresholdMin / 2)

            if (!highSingleAppTime && !compulsiveLaunches && !overloadWithHighDay) continue

            if (repo.isUnbypassableLockActive(pkg, nowMs) != null) {
                continue
            }

            val triggerSignal = when {
                highSingleAppTime -> "${usedMin}m used today (limit ${perAppThresholdMin}m)"
                compulsiveLaunches -> "$launches compulsive launches & ${usedMin}m used today"
                else -> "excessive usage (${usedMin}m) at ${dayPercent}% daily Strike load"
            }
            val reasonText = "ARKITAK Strike Health Lock: $label showed signs of excessive addiction ($triggerSignal). Locked unbypassably for ${lockHours}h to protect your physical & mental health."

            repo.blockApp(
                packageName = pkg,
                appLabel = label,
                durationMinutes = lockMinutes,
                strictLocked = true,
                nowMs = nowMs,
                unbypassableMinutes = lockMinutes,
                addictionLocked = true,
                lockReasonType = "ADDICTION_PROTECTION",
                reason = reasonText
            )

            recordStrikeEvent(
                context = app,
                repo = repo,
                dateKey = dateKey,
                nowMs = nowMs,
                percent = ((usedMin * 100.0) / perAppThresholdMin).toInt().coerceAtLeast(100),
                usageMin = usedMin,
                limitMin = perAppThresholdMin,
                action = "ADDICTION_LOCK_ENFORCED",
                categories = setOf(category),
                reason = reasonText
            )
            postStrikeNotification(
                context = app,
                id = GuardianConstants.NOTIF_ID_STRIKE_100 + (pkg.hashCode() and 0xFF),
                title = "ARKITAK Health Lock: $label",
                body = "Addiction signs detected ($triggerSignal). Locked for ${lockHours}h and cannot be unblocked early."
            )
            lockedNow += "$label ($pkg)"
        }
        return lockedNow
    }

    suspend fun activateStrikeMode(
        context: Context,
        enabled: Boolean = true,
        dailyLimitMinutes: Int? = null,
        restrictedCategories: Set<GuardianAppCategory>? = null,
        forceImmediateStrike: Boolean = false,
        addictionMonitoringEnabled: Boolean? = null,
        perAppAddictionMinutes: Int? = null,
        perAppLockHours: Int? = null,
        reason: String = "Configured via Arkitak Guardian",
        nowMs: Long = System.currentTimeMillis()
    ): StrikeModeStatus {
        val app = context.applicationContext
        val repo = GuardianRepository.getInstance(app)
        val dateKey = TimeTools.getCurrentDate(nowMs)
        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.STRIKE_MODE_ENABLED] = enabled
            if (dailyLimitMinutes != null) {
                prefs[GuardianKeys.STRIKE_DAILY_LIMIT_MIN] = dailyLimitMinutes.coerceIn(30, 720)
            }
            if (restrictedCategories != null) {
                prefs[GuardianKeys.STRIKE_RESTRICTED_CATEGORIES] = restrictedCategories
                    .filter { it != GuardianAppCategory.ESSENTIAL }
                    .map { it.name }
                    .toSet()
            }
            if (addictionMonitoringEnabled != null) {
                prefs[GuardianKeys.STRIKE_ADDICTION_MONITORING_ENABLED] = addictionMonitoringEnabled
            }
            if (perAppAddictionMinutes != null) {
                prefs[GuardianKeys.STRIKE_PER_APP_ADDICTION_MINUTES] = perAppAddictionMinutes.coerceIn(15, 480)
            }
            if (perAppLockHours != null) {
                prefs[GuardianKeys.STRIKE_PER_APP_LOCK_HOURS] = perAppLockHours.coerceIn(1, 72)
            }
            if (forceImmediateStrike && enabled) {
                prefs[GuardianKeys.STRIKE_ENFORCED_DATE] = dateKey
                prefs[GuardianKeys.STRIKE_EXCEPTION_UNTIL_MS] = 0L
                prefs[GuardianKeys.STRIKE_EXCEPTION_REASON] = ""
            } else if (!enabled) {
                prefs[GuardianKeys.STRIKE_ENFORCED_DATE] = ""
            }
        }
        if (forceImmediateStrike && enabled) {
            GuardianAuditLogger.logBlocking(
                app, "STRIKE_MODE", dateKey, "MANUAL_STRIKE_ACTIVATED", "STRIKE_ENGINE", reason
            )
            repo.db.strikeEventDao().insert(
                StrikeEventEntity(
                    dateKey = dateKey,
                    timestampMs = nowMs,
                    thresholdPercent = 100,
                    dailyUsageMinutes = todayMinutesOverrideForTest ?: ScreenTimeCalculator.getTodayScreenTimeMinutes(app, nowMs),
                    limitMinutes = repo.dataStore.getHotSnapshot().strikeDailyLimitMinutes,
                    actionTaken = "MANUAL_STRIKE_ACTIVATED",
                    categoriesRestrictedCsv = repo.dataStore.getHotSnapshot().strikeRestrictedCategories.joinToString(","),
                    reason = reason
                )
            )
        }
        return evaluateStrike(app, nowMs)
    }

    suspend fun grantEmergencyException(
        context: Context,
        durationMinutes: Int = 60,
        reason: String = "Emergency exception granted by owner",
        nowMs: Long = System.currentTimeMillis()
    ): StrikeModeStatus {
        val app = context.applicationContext
        val repo = GuardianRepository.getInstance(app)
        val cleanMin = durationMinutes.coerceIn(5, 720)
        val until = nowMs + cleanMin * 60_000L
        val dateKey = TimeTools.getCurrentDate(nowMs)

        // Note: Emergency exception temporarily eases general category Strike Mode,
        // but NEVER lifts per-app unbypassable Strike Addiction Health Locks.
        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.STRIKE_EXCEPTION_UNTIL_MS] = until
            prefs[GuardianKeys.STRIKE_EXCEPTION_REASON] = reason.trim().ifBlank { "Emergency exception" }
        }
        repo.db.strikeEventDao().insert(
            StrikeEventEntity(
                dateKey = dateKey,
                timestampMs = nowMs,
                thresholdPercent = 100,
                dailyUsageMinutes = cachedTodayMinutes,
                limitMinutes = repo.dataStore.getHotSnapshot().strikeDailyLimitMinutes,
                actionTaken = "EMERGENCY_EXCEPTION_GRANTED",
                categoriesRestrictedCsv = "",
                reason = "$reason (${cleanMin}m; unbypassable addiction locks preserved)"
            )
        )
        GuardianAuditLogger.logBlocking(
            app, "STRIKE_MODE", dateKey, "EMERGENCY_EXCEPTION", "STRIKE_ENGINE", "$reason (${cleanMin}m)"
        )
        return evaluateStrike(app, nowMs)
    }

    suspend fun clearEmergencyException(context: Context, nowMs: Long = System.currentTimeMillis()): StrikeModeStatus {
        val app = context.applicationContext
        val repo = GuardianRepository.getInstance(app)
        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.STRIKE_EXCEPTION_UNTIL_MS] = 0L
            prefs[GuardianKeys.STRIKE_EXCEPTION_REASON] = ""
        }
        return evaluateStrike(app, nowMs)
    }

    /**
     * Lock-free accessibility hot-path check for Strike Mode enforcement.
     */
    fun isPackageBlockedByStrikeHot(
        context: Context,
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        if (!snap.strikeModeEnabled) return false
        warmStrikeEvaluationIfStale(context, nowMs)
        if (snap.strikeExceptionUntilMs > nowMs) return false

        val dateKey = TimeTools.getCurrentDate(nowMs)
        val todayMin = todayMinutesOverrideForTest ?: cachedTodayMinutes
        val thresholdReached = todayMin >= snap.strikeDailyLimitMinutes || snap.strikeEnforcedDate == dateKey
        if (!thresholdReached) return false

        if (SystemExclusionManager.isEssentialForSafety(context, packageName, allowUserRulesToOverride = false)) {
            return false
        }

        val ruleCat = repo.getCachedAppRule(packageName)?.let { GuardianAppCategory.fromString(it.category) }
        val category = ruleCat ?: AppCategoryClassifier.classify(packageName, repo.resolveAppLabel(packageName))
        if (category == GuardianAppCategory.ESSENTIAL) return false

        return category.name in snap.strikeRestrictedCategories
    }

    private suspend fun recordStrikeEvent(
        context: Context,
        repo: GuardianRepository,
        dateKey: String,
        nowMs: Long,
        percent: Int,
        usageMin: Int,
        limitMin: Int,
        action: String,
        categories: Set<GuardianAppCategory>,
        reason: String
    ) {
        repo.db.strikeEventDao().insert(
            StrikeEventEntity(
                dateKey = dateKey,
                timestampMs = nowMs,
                thresholdPercent = percent,
                dailyUsageMinutes = usageMin,
                limitMinutes = limitMin,
                actionTaken = action,
                categoriesRestrictedCsv = categories.joinToString(",") { it.name },
                reason = reason
            )
        )
        GuardianAuditLogger.logBlocking(
            context = context,
            domainType = "STRIKE_MODE",
            target = dateKey,
            action = action,
            source = "STRIKE_ENGINE",
            details = reason
        )
    }

    private fun postStrikeNotification(context: Context, id: Int, title: String, body: String) {
        val app = context.applicationContext
        runCatching {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        GuardianConstants.NOTIFICATION_CHANNEL_GUARDIAN,
                        "Arkitak Guardian Alerts",
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val n = NotificationCompat.Builder(app, GuardianConstants.NOTIFICATION_CHANNEL_GUARDIAN)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(app).notify(id, n)
        }
    }
}
