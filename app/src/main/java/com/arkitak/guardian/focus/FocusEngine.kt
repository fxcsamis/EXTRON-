/*
 * Adapted from AmniShield FocusMode & Timer Engine patterns
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.focus

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.arkitak.guardian.core.AppCategoryClassifier
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.FocusSessionEntity
import com.arkitak.guardian.data.FocusSessionState
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.scheduler.GuardianScheduler
import com.arkitak.guardian.security.StrictModeController
import com.arkitak.guardian.security.SystemExclusionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object FocusEngine {

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class FocusPreset(
        val id: String,
        val label: String,
        val focusMinutes: Int,
        val breakMinutes: Int
    )

    val PRESETS: List<FocusPreset> = listOf(
        FocusPreset(GuardianConstants.FOCUS_PROFILE_POMODORO_25, "Pomodoro (25m / 5m)", 25, 5),
        FocusPreset(GuardianConstants.FOCUS_PROFILE_DEEP_WORK_50, "Deep Work (50m / 10m)", 50, 10),
        FocusPreset(GuardianConstants.FOCUS_PROFILE_DEEP_FOCUS_90, "Deep Focus (90m / 15m)", 90, 15),
        FocusPreset(GuardianConstants.FOCUS_PROFILE_CLASS, "Class Focus (60m)", 60, 10),
        FocusPreset(GuardianConstants.FOCUS_PROFILE_OFFICE, "Office Focus (120m)", 120, 15),
        FocusPreset(GuardianConstants.FOCUS_PROFILE_STUDY, "Study Block (45m)", 45, 10)
    )

    data class FocusResult(
        val success: Boolean,
        val requiresConfirmation: Boolean = false,
        val requiresPin: Boolean = false,
        val state: FocusSessionState,
        val message: String
    )

    suspend fun startFocus(
        context: Context,
        profile: String = GuardianConstants.FOCUS_PROFILE_POMODORO_25,
        durationMinutes: Int = 25,
        breakMinutes: Int = 5,
        allowedPackages: Set<String> = emptySet(),
        blockAllExceptAllowed: Boolean = true,
        isStrict: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): FocusResult {
        val app = context.applicationContext
        val repo = GuardianRepository.getInstance(app)
        val normProfile = profile.trim().uppercase().ifBlank { GuardianConstants.FOCUS_PROFILE_CUSTOM }
        val preset = PRESETS.firstOrNull { it.id == normProfile }
        val cleanDuration = (if (durationMinutes > 0) durationMinutes else preset?.focusMinutes ?: 25).coerceIn(1, 720)
        val cleanBreak = (if (breakMinutes >= 0) breakMinutes else preset?.breakMinutes ?: 5).coerceIn(0, 60)
        val endMs = nowMs + cleanDuration * 60_000L

        val resolvedAllowed = LinkedHashSet<String>()
        allowedPackages.forEach { raw ->
            val clean = raw.trim()
            if (clean.contains('.')) {
                resolvedAllowed += clean
            } else if (clean.isNotBlank()) {
                repo.resolveTargets(clean).forEach { (p, _) -> resolvedAllowed += p }
            }
        }

        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.FOCUS_ACTIVE] = true
            prefs[GuardianKeys.FOCUS_PROFILE] = normProfile
            prefs[GuardianKeys.FOCUS_STARTED_AT_MS] = nowMs
            prefs[GuardianKeys.FOCUS_END_AT_MS] = endMs
            prefs[GuardianKeys.FOCUS_BREAK_MIN] = cleanBreak
            prefs[GuardianKeys.FOCUS_STRICT] = isStrict
            prefs[GuardianKeys.FOCUS_ALLOWED_PKGS] = resolvedAllowed
            prefs[GuardianKeys.FOCUS_BLOCK_ALL_EXCEPT_ALLOWED] = blockAllExceptAllowed
        }

        GuardianScheduler.scheduleFocusAutoEnd(app, endMs)
        postFocusNotification(app, normProfile, cleanDuration, isStrict)

        GuardianAuditLogger.logBlocking(
            context = app,
            domainType = "FOCUS_MODE",
            target = normProfile,
            action = "FOCUS_STARTED",
            source = "FOCUS_ENGINE",
            details = "durationMin=$cleanDuration, breakMin=$cleanBreak, strict=$isStrict, allowed=${resolvedAllowed.size}"
        )

        val state = getStatus(app, nowMs)
        return FocusResult(
            success = true,
            state = state,
            message = "Focus Mode ($normProfile) started for ${cleanDuration}m (break ${cleanBreak}m)."
        )
    }

    suspend fun endFocus(
        context: Context,
        confirmed: Boolean = true,
        pin: String? = null,
        completedNormally: Boolean = false,
        reason: String = "Ended focus session",
        nowMs: Long = System.currentTimeMillis()
    ): FocusResult {
        val app = context.applicationContext
        val repo = GuardianRepository.getInstance(app)
        val snap = repo.dataStore.getSnapshot()
        val currentState = getStatus(app, nowMs)

        if (!snap.focusActive) {
            return FocusResult(
                success = true,
                state = currentState,
                message = "No active focus session."
            )
        }

        if (!confirmed) {
            return FocusResult(
                success = false,
                requiresConfirmation = true,
                state = currentState,
                message = "Confirmation required to end active focus session (${snap.focusProfile})."
            )
        }

        if ((snap.focusStrict || snap.strictModeEnabled) && !completedNormally) {
            val gate = StrictModeController.checkMutationAllowed(app, isStrictRule = true, pin = pin, nowMs = nowMs)
            if (!gate.allowed) {
                return FocusResult(
                    success = false,
                    requiresPin = gate.requiresPin,
                    state = currentState,
                    message = gate.message
                )
            }
        }

        val elapsedMinutes = ((nowMs - snap.focusStartedAtMs).coerceAtLeast(60_000L) / 60_000L).toInt()
        val plannedMinutes = ((snap.focusEndAtMs - snap.focusStartedAtMs).coerceAtLeast(60_000L) / 60_000L).toInt()
        val wasCompleted = completedNormally || (snap.focusEndAtMs in 1..nowMs)

        repo.db.focusSessionDao().insert(
            FocusSessionEntity(
                profileName = snap.focusProfile.ifBlank { GuardianConstants.FOCUS_PROFILE_CUSTOM },
                durationMinutes = if (wasCompleted) plannedMinutes else elapsedMinutes,
                breakMinutes = snap.focusBreakMinutes,
                startedAtMs = snap.focusStartedAtMs,
                endedAtMs = nowMs,
                completed = wasCompleted,
                isStrict = snap.focusStrict,
                notes = reason
            )
        )

        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.FOCUS_ACTIVE] = false
            prefs[GuardianKeys.FOCUS_PROFILE] = ""
            prefs[GuardianKeys.FOCUS_STARTED_AT_MS] = 0L
            prefs[GuardianKeys.FOCUS_END_AT_MS] = 0L
            prefs[GuardianKeys.FOCUS_STRICT] = false
            prefs[GuardianKeys.FOCUS_ALLOWED_PKGS] = emptySet()
        }

        GuardianScheduler.cancelFocusAutoEnd(app)
        runCatching { NotificationManagerCompat.from(app).cancel(GuardianConstants.NOTIF_ID_FOCUS_STATUS) }

        GuardianAuditLogger.logBlocking(
            context = app,
            domainType = "FOCUS_MODE",
            target = snap.focusProfile,
            action = if (wasCompleted) "FOCUS_COMPLETED" else "FOCUS_ENDED_EARLY",
            source = "FOCUS_ENGINE",
            details = reason
        )

        return FocusResult(
            success = true,
            state = getStatus(app, nowMs),
            message = if (wasCompleted) {
                "Focus session '${snap.focusProfile}' completed!"
            } else {
                "Focus session '${snap.focusProfile}' ended ($reason)."
            }
        )
    }

    fun getStatus(context: Context, nowMs: Long = System.currentTimeMillis()): FocusSessionState {
        val snap = GuardianRepository.getInstance(context).dataStore.getHotSnapshot()
        val expired = snap.focusActive && snap.focusEndAtMs in 1..nowMs
        if (expired) {
            engineScope.launch {
                endFocus(context.applicationContext, confirmed = true, completedNormally = true, reason = "Timer finished", nowMs = nowMs)
            }
        }
        return FocusSessionState(
            isActive = snap.focusActive && !expired,
            profileName = snap.focusProfile,
            startedAtMs = snap.focusStartedAtMs,
            endAtMs = snap.focusEndAtMs,
            breakMinutes = snap.focusBreakMinutes,
            isStrict = snap.focusStrict,
            allowedPackages = snap.focusAllowedPackages,
            blockAllExceptAllowed = snap.focusBlockAllExceptAllowed
        )
    }

    /**
     * Lock-free accessibility hot-path check for active Focus session.
     */
    fun isPackageBlockedByFocusHot(
        context: Context,
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        if (!snap.focusActive) return false
        if (snap.focusEndAtMs in 1..nowMs) {
            engineScope.launch {
                endFocus(context.applicationContext, confirmed = true, completedNormally = true, reason = "Timer expired", nowMs = nowMs)
            }
            return false
        }
        if (SystemExclusionManager.isEssentialForSafety(context, packageName, allowUserRulesToOverride = false)) {
            return false
        }
        if (packageName in snap.focusAllowedPackages) return false
        if (snap.focusBlockAllExceptAllowed) return true

        val cat = AppCategoryClassifier.classify(packageName, repo.resolveAppLabel(packageName))
        return cat in setOf(
            GuardianAppCategory.SOCIAL_MEDIA,
            GuardianAppCategory.ENTERTAINMENT,
            GuardianAppCategory.GAMING,
            GuardianAppCategory.CUSTOM_RESTRICTED
        )
    }

    private fun postFocusNotification(
        context: Context,
        profile: String,
        durationMin: Int,
        isStrict: Boolean
    ) {
        val app = context.applicationContext
        runCatching {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        GuardianConstants.NOTIFICATION_CHANNEL_FOCUS,
                        "Arkitak Focus Sessions",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
            val openIntent = app.packageManager.getLaunchIntentForPackage(app.packageName)
                ?: Intent().setClassName(app, "com.arkitak.guardian.ui.GuardianActivity")
            val pi = PendingIntent.getActivity(
                app, GuardianConstants.NOTIF_ID_FOCUS_STATUS, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(app, GuardianConstants.NOTIFICATION_CHANNEL_FOCUS)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle("Focus Mode Active: $profile")
                .setContentText("${durationMin}m session" + if (isStrict) " • Strict Lock ON" else "")
                .setOngoing(true)
                .setContentIntent(pi)
                .build()
            NotificationManagerCompat.from(app).notify(GuardianConstants.NOTIF_ID_FOCUS_STATUS, n)
        }
    }
}
