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
import com.arkitak.guardian.core.AppCategoryClassifier
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.core.TimeTools
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.StrikeEventEntity
import com.arkitak.guardian.data.StrikeModeStatus
import com.arkitak.guardian.data.StrikeStage
import com.arkitak.guardian.security.PermissionHelper
import com.arkitak.guardian.security.SystemExclusionManager

object StrikeModeEngine {

    @Volatile
    private var cachedTodayMinutes: Int = 0

    @Volatile
    private var cachedTodayMeasuredAtMs: Long = 0L

    @Volatile
    internal var todayMinutesOverrideForTest: Int? = null

    fun setTodayMinutesCache(minutes: Int, nowMs: Long = System.currentTimeMillis()) {
        cachedTodayMinutes = minutes.coerceAtLeast(0)
        cachedTodayMeasuredAtMs = nowMs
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
        val todayMinutes = todayMinutesOverrideForTest
            ?: ScreenTimeCalculator.getTodayScreenTimeMinutes(app, nowMs)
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
            shieldScore = score
        )
    }

    suspend fun activateStrikeMode(
        context: Context,
        enabled: Boolean = true,
        dailyLimitMinutes: Int? = null,
        restrictedCategories: Set<GuardianAppCategory>? = null,
        forceImmediateStrike: Boolean = false,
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
            if (restrictedCategories != null && restrictedCategories.isNotEmpty()) {
                prefs[GuardianKeys.STRIKE_RESTRICTED_CATEGORIES] = restrictedCategories
                    .filter { it != GuardianAppCategory.ESSENTIAL }
                    .map { it.name }
                    .toSet()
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
                reason = "$reason (${cleanMin}m)"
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
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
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
