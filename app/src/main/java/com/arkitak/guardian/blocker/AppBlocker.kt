/*
 * Adapted from AmniShield AppBlocker
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.blocker

import android.content.Context
import android.content.Intent
import com.arkitak.guardian.analytics.ScreenTimeCalculator
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.ScheduleUtils
import com.arkitak.guardian.data.AppBlockRuleEntity
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.focus.FocusEngine
import com.arkitak.guardian.security.SystemExclusionManager
import com.arkitak.guardian.strike.StrikeModeEngine
import java.util.concurrent.ConcurrentHashMap

object AppBlocker : BaseBlocker(defaultCooldownMs = 1_000L) {

    data class BlockDecision(
        val blocked: Boolean,
        val reason: String = "",
        val source: String = "", // MANUAL_RULE, DAILY_QUOTA, LAUNCH_LIMIT, SCHEDULE, FOCUS_MODE, STRIKE_MODE, STRIKE_ADDICTION_LOCK
        val appLabel: String = "",
        val strictLocked: Boolean = false,
        val unbypassable: Boolean = false,
        val unbypassableUntilMs: Long = 0L
    )

    private val lastAppCooldownEnds = ConcurrentHashMap<String, Long>()
    private val lastActiveForegroundPackage = ConcurrentHashMap<String, String>()
    private val lastDirectBackExitAtMs = ConcurrentHashMap<String, Long>()

    @Volatile
    internal var packageMinutesOverrideForTest: ((String) -> Int)? = null

    override fun clearAllCooldowns() {
        super.clearAllCooldowns()
        lastDirectBackExitAtMs.clear()
    }

    fun recordForegroundTransition(context: Context, packageName: String, nowMs: Long = System.currentTimeMillis()) {
        val pkg = packageName.trim()
        if (pkg.isBlank()) return
        val prev = lastActiveForegroundPackage.put("fg", pkg)
        if (prev != pkg && !SystemExclusionManager.isSystemOrLauncherExcluded(context, pkg)) {
            GuardianRepository.getInstance(context).dataStore.incrementPackageLaunchToday(pkg, nowMs)
        }
    }

    fun evaluateApp(
        context: Context,
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ): BlockDecision {
        val app = context.applicationContext
        val pkg = packageName.trim()
        if (pkg.isBlank()) return BlockDecision(false)

        val repo = GuardianRepository.getInstance(app)
        val snap = repo.dataStore.getHotSnapshot()
        if (!snap.monitoringEnabled) return BlockDecision(false)

        if (SystemExclusionManager.isSystemOrLauncherExcluded(app, pkg)) {
            return BlockDecision(false)
        }

        val label = repo.resolveAppLabel(pkg)
        val rule = repo.getCachedAppRule(pkg)

        // 0. Unbypassable Strike Addiction Protection (cannot be bypassed by allowlist or cheat window)
        if (rule != null && rule.isBlocked && rule.addictionLocked && rule.unbypassableUntilMs > nowMs &&
            (rule.blockedUntilMs == 0L || rule.blockedUntilMs > nowMs)
        ) {
            evaluateExplicitRule(app, rule, label, nowMs)?.let { return it }
        }

        // Permanent/temporary allowlist overrides quotas/strike/focus.
        if (repo.isPackageAllowlistedCached(pkg, nowMs)) {
            return BlockDecision(false)
        }

        // 1. Explicit App Blocker rules (permanent/timed, schedule, quota, launch limit, cooldown)
        if (snap.appBlockerEnabled && rule != null) {
            // Cheat window bypass for this app
            val activeCheat = repo.getCachedSchedules().any { sch ->
                sch.isEnabled &&
                    sch.domainType.equals("APP", ignoreCase = true) &&
                    sch.ruleType.equals("CHEAT", ignoreCase = true) &&
                    ScheduleUtils.isRuleActiveNow(sch, nowMs) &&
                    sch.targetsCsv.split(',').any { it.trim().equals(pkg, ignoreCase = true) }
            }
            if (!activeCheat) {
                evaluateExplicitRule(app, rule, label, nowMs)?.let { return it }
            }
        }

        // 2. Recurring Schedule BLOCK rules for this app
        if (snap.appBlockerEnabled) {
            val activeBlockSchedule = repo.getCachedSchedules().firstOrNull { sch ->
                sch.isEnabled &&
                    sch.domainType.equals("APP", ignoreCase = true) &&
                    sch.ruleType.equals("BLOCK", ignoreCase = true) &&
                    ScheduleUtils.isRuleActiveNow(sch, nowMs) &&
                    sch.targetsCsv.split(',').any { it.trim().equals(pkg, ignoreCase = true) }
            }
            if (activeBlockSchedule != null) {
                return BlockDecision(
                    blocked = true,
                    reason = "Blocked by schedule '${activeBlockSchedule.title}'.",
                    source = "SCHEDULE",
                    appLabel = label,
                    strictLocked = activeBlockSchedule.isStrict
                )
            }
        }

        // 3. Focus Mode enforcement
        if (FocusEngine.isPackageBlockedByFocusHot(app, pkg, nowMs)) {
            return BlockDecision(
                blocked = true,
                reason = "Focus Mode (${snap.focusProfile.ifBlank { "Active" }}) is currently blocking distracting apps.",
                source = "FOCUS_MODE",
                appLabel = label,
                strictLocked = snap.focusStrict
            )
        }

        // 4. Strike Mode category enforcement (at 100% daily threshold)
        if (StrikeModeEngine.isPackageBlockedByStrikeHot(app, pkg, nowMs)) {
            return BlockDecision(
                blocked = true,
                reason = "Daily screen-time Strike limit (${snap.strikeDailyLimitMinutes}m) reached.",
                source = "STRIKE_MODE",
                appLabel = label,
                strictLocked = snap.strictModeEnabled
            )
        }

        return BlockDecision(false)
    }

    private fun evaluateExplicitRule(
        context: Context,
        rule: AppBlockRuleEntity,
        label: String,
        nowMs: Long
    ): BlockDecision? {
        if (rule.isBlocked) {
            if (rule.addictionLocked && rule.unbypassableUntilMs > nowMs &&
                (rule.blockedUntilMs == 0L || rule.blockedUntilMs > nowMs)
            ) {
                val remMin = ((rule.unbypassableUntilMs - nowMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                val hrs = remMin / 60
                val mins = remMin % 60
                val remText = if (hrs > 0) "${hrs}h ${mins}m" else "${mins}m"
                return BlockDecision(
                    blocked = true,
                    reason = rule.reason.ifBlank {
                        "$label is under ARKITAK Strike Health Lock ($remText remaining). Cannot be unblocked early."
                    },
                    source = "STRIKE_ADDICTION_LOCK",
                    appLabel = label,
                    strictLocked = true,
                    unbypassable = true,
                    unbypassableUntilMs = rule.unbypassableUntilMs
                )
            }
            if (rule.blockedUntilMs == 0L || rule.blockedUntilMs > nowMs) {
                return BlockDecision(
                    blocked = true,
                    reason = rule.reason.ifBlank { "$label is locked by Arkitak Guardian." },
                    source = "MANUAL_RULE",
                    appLabel = label,
                    strictLocked = rule.strictLocked
                )
            }
        }

        if (rule.scheduleStartMinute >= 0 && rule.scheduleEndMinute >= 0) {
            val days = rule.scheduleDaysCsv.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
            if (ScheduleUtils.isWithinWindow(rule.scheduleStartMinute, rule.scheduleEndMinute, days, nowMs)) {
                return BlockDecision(
                    blocked = true,
                    reason = "$label is inside a scheduled block window.",
                    source = "SCHEDULE",
                    appLabel = label,
                    strictLocked = rule.strictLocked
                )
            }
        }

        if (rule.dailyLimitMinutes > 0) {
            val usedMin = packageMinutesOverrideForTest?.invoke(rule.packageName)
                ?: ScreenTimeCalculator.getPackageScreenTimeMinutesToday(context, rule.packageName, nowMs)
            if (usedMin >= rule.dailyLimitMinutes) {
                return BlockDecision(
                    blocked = true,
                    reason = "$label daily quota reached (${usedMin}m / ${rule.dailyLimitMinutes}m).",
                    source = "DAILY_QUOTA",
                    appLabel = label,
                    strictLocked = rule.strictLocked
                )
            }
        }

        if (rule.launchLimitPerDay > 0) {
            val launches = GuardianRepository.getInstance(context).dataStore.getPackageLaunchesToday(rule.packageName, nowMs)
            if (launches > rule.launchLimitPerDay) {
                return BlockDecision(
                    blocked = true,
                    reason = "$label daily launch limit reached ($launches / ${rule.launchLimitPerDay}).",
                    source = "LAUNCH_LIMIT",
                    appLabel = label,
                    strictLocked = rule.strictLocked
                )
            }
        }

        if (rule.cooldownSeconds > 0) {
            val until = lastAppCooldownEnds[rule.packageName] ?: 0L
            if (until > nowMs) {
                val rem = ((until - nowMs + 999L) / 1000L).toInt()
                return BlockDecision(
                    blocked = true,
                    reason = "$label cooldown active (${rem}s remaining).",
                    source = "COOLDOWN",
                    appLabel = label,
                    strictLocked = rule.strictLocked
                )
            }
        }

        return null
    }

    fun interceptIfBlocked(
        context: Context,
        packageName: String,
        performHome: () -> Unit,
        performBack: () -> Unit = performHome,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val decision = evaluateApp(context, packageName, nowMs)
        if (!decision.blocked) return false
        if (isInCooldown(packageName)) return true
        markCooldown(packageName)

        val repo = GuardianRepository.getInstance(context)
        repo.dataStore.incrementTodayCounter("blocked_apps_events", 1, nowMs)
        GuardianAuditLogger.logBlockingAsync(
            context = context,
            domainType = if (decision.source == "STRIKE_MODE" || decision.source == "STRIKE_ADDICTION_LOCK") "STRIKE_MODE" else "APP",
            target = packageName,
            action = "BLOCKED_${decision.source}",
            source = "ACCESSIBILITY",
            details = decision.reason
        )

        val snap = repo.dataStore.getHotSnapshot()
        if (snap.appBlockDirectBack) {
            GuardianOverlayManager.dismiss()
            val prevBackAt = lastDirectBackExitAtMs[packageName] ?: 0L
            if (prevBackAt > 0L && (nowMs - prevBackAt) in 850L..2_400L) {
                lastDirectBackExitAtMs.remove(packageName)
                runCatching { performHome() }
            } else {
                lastDirectBackExitAtMs[packageName] = nowMs
                runCatching { performBack() }
            }
            return true
        }

        runCatching { performHome() }
        launchBlockScreen(
            context = context,
            targetName = decision.appLabel.ifBlank { packageName },
            packageName = packageName,
            source = decision.source,
            reason = decision.reason,
            strictLocked = decision.strictLocked
        )
        return true
    }

    fun launchBlockScreen(
        context: Context,
        targetName: String,
        packageName: String,
        source: String,
        reason: String,
        strictLocked: Boolean = false
    ): Boolean {
        val app = context.applicationContext
        val shownOverlay = GuardianOverlayManager.show(
            context = app,
            targetName = targetName,
            packageName = packageName,
            source = source,
            reason = reason,
            strictLocked = strictLocked
        )
        if (shownOverlay) {
            return true
        }
        return launchActivityOnlyFallback(app, targetName, packageName, source, reason, strictLocked)
    }

    internal fun launchActivityOnlyFallback(
        app: Context,
        targetName: String,
        packageName: String,
        source: String,
        reason: String,
        strictLocked: Boolean = false
    ): Boolean {
        val intent = Intent(app, GuardianBlockActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
            putExtra(GuardianBlockActivity.EXTRA_TARGET_NAME, targetName)
            putExtra(GuardianBlockActivity.EXTRA_PACKAGE_NAME, packageName)
            putExtra(GuardianBlockActivity.EXTRA_SOURCE, source)
            putExtra(GuardianBlockActivity.EXTRA_REASON, reason)
            putExtra(GuardianBlockActivity.EXTRA_STRICT_LOCKED, strictLocked)
        }
        return runCatching {
            app.startActivity(intent)
            true
        }.getOrElse { false }
    }
}
