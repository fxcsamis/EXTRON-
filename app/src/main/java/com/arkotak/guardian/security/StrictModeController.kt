/*
 * Adapted from AmniShield StrictMode patterns
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkotak.guardian.security

import android.content.Context
import com.arkotak.guardian.core.GuardianAuditLogger
import com.arkotak.guardian.data.GuardianKeys
import com.arkotak.guardian.data.GuardianRepository
import kotlinx.coroutines.runBlocking

object StrictModeController {

    private const val PREF_DELAY = "arkotak_guardian_strict_delay"
    private const val KEY_UNLOCK_REQUESTED_MS = "unlock_requested_ms"

    data class GateOutcome(
        val allowed: Boolean,
        val requiresPin: Boolean = false,
        val remainingDelaySeconds: Int = 0,
        val message: String
    )

    suspend fun setPin(context: Context, rawPin: String): Boolean {
        val clean = rawPin.trim()
        if (clean.length < 4) return false
        val hash = PasswordHasher.hash(clean)
        val repo = GuardianRepository.getInstance(context)
        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.GUARDIAN_PIN_HASH] = hash
        }
        repo.dataStore.markPinVerifiedForSession()
        GuardianAuditLogger.logBlocking(
            context, "SECURITY", "guardian_pin", "PIN_CONFIGURED", "SECURITY_SETTINGS"
        )
        return true
    }

    suspend fun clearPin(context: Context, currentPin: String): GateOutcome {
        val gate = verifyPin(context, currentPin)
        if (!gate.allowed) return gate
        val repo = GuardianRepository.getInstance(context)
        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.GUARDIAN_PIN_HASH] = ""
        }
        GuardianAuditLogger.logBlocking(
            context, "SECURITY", "guardian_pin", "PIN_CLEARED", "SECURITY_SETTINGS"
        )
        return GateOutcome(allowed = true, message = "Guardian PIN removed.")
    }

    fun verifyPin(context: Context, candidatePin: String?): GateOutcome {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        if (snap.pinHash.isBlank()) {
            return GateOutcome(allowed = true, message = "No PIN configured.")
        }
        val clean = candidatePin?.trim().orEmpty()
        if (clean.isBlank()) {
            return GateOutcome(allowed = false, requiresPin = true, message = "Guardian PIN is required.")
        }
        val ok = PasswordHasher.verify(clean, snap.pinHash)
        return if (ok) {
            repo.dataStore.markPinVerifiedForSession()
            GateOutcome(allowed = true, message = "Guardian PIN verified.")
        } else {
            GuardianAuditLogger.logBlockingAsync(
                context, "SECURITY", "guardian_pin", "PIN_FAILED", "SECURITY_GATE"
            )
            GateOutcome(allowed = false, requiresPin = true, message = "Incorrect Guardian PIN.")
        }
    }

    suspend fun setStrictMode(
        context: Context,
        enabled: Boolean,
        antiUninstall: Boolean? = null,
        unlockDelaySeconds: Int? = null,
        pin: String? = null
    ): GateOutcome {
        val repo = GuardianRepository.getInstance(context)
        val current = repo.dataStore.getSnapshot()
        if (!enabled && (current.strictModeEnabled || current.antiUninstallEnabled)) {
            val check = checkMutationAllowed(context, isStrictRule = true, pin = pin)
            if (!check.allowed) return check
        }
        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.STRICT_MODE_ENABLED] = enabled
            if (antiUninstall != null) {
                prefs[GuardianKeys.ANTI_UNINSTALL_ENABLED] = antiUninstall
            }
            if (unlockDelaySeconds != null) {
                prefs[GuardianKeys.UNLOCK_DELAY_SECONDS] = unlockDelaySeconds.coerceIn(5, 120)
            }
        }
        clearUnlockRequest(context)
        GuardianAuditLogger.logBlocking(
            context,
            domainType = "SECURITY",
            target = "strict_mode",
            action = if (enabled) "ENABLED" else "DISABLED",
            source = "SECURITY_CONTROLLER",
            details = "antiUninstall=${antiUninstall ?: current.antiUninstallEnabled}"
        )
        return GateOutcome(
            allowed = true,
            message = if (enabled) "Strict Mode enabled." else "Strict Mode disabled."
        )
    }

    fun requestTimedUnlock(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        val sp = context.applicationContext.getSharedPreferences(PREF_DELAY, Context.MODE_PRIVATE)
        val existing = sp.getLong(KEY_UNLOCK_REQUESTED_MS, 0L)
        if (existing <= 0L) {
            sp.edit().putLong(KEY_UNLOCK_REQUESTED_MS, nowMs).apply()
            return snap.unlockDelaySeconds
        }
        val elapsedSec = ((nowMs - existing) / 1000L).toInt().coerceAtLeast(0)
        return (snap.unlockDelaySeconds - elapsedSec).coerceAtLeast(0)
    }

    fun clearUnlockRequest(context: Context) {
        context.applicationContext.getSharedPreferences(PREF_DELAY, Context.MODE_PRIVATE)
            .edit().remove(KEY_UNLOCK_REQUESTED_MS).apply()
    }

    fun checkMutationAllowed(
        context: Context,
        isStrictRule: Boolean,
        pin: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): GateOutcome {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        val enforceStrict = snap.strictModeEnabled || isStrictRule
        if (!enforceStrict) return GateOutcome(allowed = true, message = "Allowed")

        if (snap.pinHash.isNotBlank() && !repo.dataStore.isPinVerifiedInSession(nowMs)) {
            val pinRes = verifyPin(context, pin)
            if (!pinRes.allowed) return pinRes
        }

        if (snap.strictModeEnabled && snap.unlockDelaySeconds > 0) {
            val sp = context.applicationContext.getSharedPreferences(PREF_DELAY, Context.MODE_PRIVATE)
            val reqMs = sp.getLong(KEY_UNLOCK_REQUESTED_MS, 0L)
            if (reqMs <= 0L) {
                sp.edit().putLong(KEY_UNLOCK_REQUESTED_MS, nowMs).apply()
                return GateOutcome(
                    allowed = false,
                    remainingDelaySeconds = snap.unlockDelaySeconds,
                    message = "Strict Mode delay started: wait ${snap.unlockDelaySeconds}s before unlocking."
                )
            }
            val elapsedSec = ((nowMs - reqMs) / 1000L).toInt().coerceAtLeast(0)
            val remaining = snap.unlockDelaySeconds - elapsedSec
            if (remaining > 0) {
                return GateOutcome(
                    allowed = false,
                    remainingDelaySeconds = remaining,
                    message = "Strict Mode delay active: ${remaining}s remaining."
                )
            }
        }
        return GateOutcome(allowed = true, message = "Strict gate passed.")
    }

    fun verifyPinBlocking(context: Context, pin: String?): Boolean =
        runBlocking { verifyPin(context, pin).allowed }
}
