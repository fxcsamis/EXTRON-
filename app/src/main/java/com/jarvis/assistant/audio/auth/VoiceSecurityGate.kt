package com.jarvis.assistant.audio.auth

import android.content.Context
import android.util.Log
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.audio.VoiceMatchResult
import com.jarvis.assistant.audio.VoiceVerdict
import com.jarvis.assistant.data.preferences.AppPreferences
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

data class VoiceGateDecision(
    val allowed: Boolean,
    val requiresChallenge: Boolean = false,
    val requiresNativeFallback: Boolean = false,
    val challengePrompt: String? = null,
    val message: String,
    val matchedRole: VoiceRole = VoiceRole.UNTRUSTED,
    val profileUnavailable: Boolean = false
)

/**
 * Unified security policy & challenge-response gate enforcing:
 * - Separate GENERAL_CONVERSATION vs SENSITIVE_OPERATION thresholds
 * - Immutable anchor caps against drift poisoning
 * - Registered SD card & encrypted vault availability enforcement
 * - Anti-spoofing (replay/synthetic + single-use challenge-response)
 * - RBAC role checks (`PRIMARY_OWNER` vs future `TRUSTED_SECONDARY`)
 * - Consecutive failure tracking + Telegram Chat-LLM security notifications
 */
object VoiceSecurityGate {
    private const val TAG = "VoiceSecurityGate"
    const val REPEATED_FAILURE_THRESHOLD = 3
    private val consecutiveFailures = AtomicInteger(0)

    fun resetCountersForTest() {
        consecutiveFailures.set(0)
        VoiceAntiSpoofingEngine.resetStateForTest()
    }

    /**
     * Evaluates whether Voice Auth is actively protecting the device and whether storage is healthy.
     * When Voice Lock is configured/expected yet SD/vault is unavailable or corrupted, keeps Voice Auth
     * INACTIVE and returns an explicit unavailability decision.
     */
    fun checkAvailability(ctx: Context, prefs: AppPreferences): VoiceGateDecision {
        val app = ctx.applicationContext
        val expected = VoiceCryptoStore.isVoiceLockExpected(app)
        if (!expected && !(prefs.isOwnerVoiceEnabled && prefs.hasOwnerVoiceProfile())) {
            return VoiceGateDecision(allowed = true, message = "Voice lock is not configured.")
        }

        val health = SdCardStateMonitor.checkStorageHealth(app, prefs, triggeredByRemovalEvent = false)
        if (expected && health != VoiceStorageHealth.ACTIVE_VERIFIED) {
            VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.VOICE_PROFILE_UNAVAILABLE)
            return VoiceGateDecision(
                allowed = false,
                requiresNativeFallback = true,
                message = VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE,
                profileUnavailable = true
            )
        }
        return VoiceGateDecision(allowed = true, message = "Voice profile verified and active.", matchedRole = VoiceRole.PRIMARY_OWNER)
    }

    /**
     * Authorizes a sensitive tool/operation (SMS, calls, files, unlock, vault, panic, remote bot).
     * Never accepts generic voice similarity alone when Strict Voice Lock is active:
     * requires verified owner vector (within immutable anchor cap), liveness check, RBAC permission,
     * and an active single-use random challenge-response grant.
     */
    fun authorizeSensitiveOperation(
        ctx: Context,
        prefs: AppPreferences,
        toolName: String,
        toolArgs: JSONObject?,
        speakerVector: FloatArray?,
        pcmAudio: ByteArray?,
        isTurnOwnerVerified: Boolean,
        lastMatchDistance: Float,
        lastThreshold: Float,
        lastMatchAgeMs: Long
    ): VoiceGateDecision {
        val app = ctx.applicationContext
        val expected = VoiceCryptoStore.isVoiceLockExpected(app)
        val legacyEnrolled = prefs.isOwnerVoiceEnabled && prefs.hasOwnerVoiceProfile()
        if (!expected && !legacyEnrolled) {
            return VoiceGateDecision(allowed = true, message = "Voice lock not active.", matchedRole = VoiceRole.PRIMARY_OWNER)
        }

        val availability = checkAvailability(app, prefs)
        if (!availability.allowed) {
            VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.UNAUTHORIZED_PROTECTED_ACTION, "Blocked $toolName while profile unavailable.")
            return availability
        }

        val vault = VoiceCryptoStore.loadVerifiedVault(app)
        val requiredPerm = VoicePermissionPolicy.permissionForTool(toolName)

        // Identify matching profile from vault (supports primary + future secondary roles)
        val matchIdentity = if (vault != null && speakerVector != null) {
            resolveIdentityMatch(vault, speakerVector, prefs, VoiceSecurityLevel.SENSITIVE_OPERATION)
        } else null

        if (matchIdentity != null) {
            val (profile, distAdapted, distAnchor) = matchIdentity
            if (!VoicePermissionPolicy.isAllowed(profile.role, profile.permissions, requiredPerm)) {
                recordFailedAuth(app, "Role ${profile.role} lacks $requiredPerm for $toolName")
                VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.UNAUTHORIZED_PROTECTED_ACTION, "Role ${profile.role} attempted $toolName.")
                return VoiceGateDecision(
                    allowed = false,
                    message = "Your voice role (${profile.role}) does not have permission for $toolName.",
                    matchedRole = profile.role
                )
            }

            // Immutable anchor drift cap prevents gradual adaptation hijacking
            if (distAnchor > OwnerVoiceManager.SENSITIVE_ANCHOR_MAX_DISTANCE) {
                recordFailedAuth(app, "Anchor drift cap exceeded ($distAnchor) on $toolName")
                VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.SUSPICIOUS_OR_REPLAY_DETECTED, "Voice deviated too far from original anchor.")
                return VoiceGateDecision(
                    allowed = false,
                    requiresNativeFallback = true,
                    message = "Voice drifted too far from original owner anchor for $toolName. Native PIN/biometric confirmation or recalibration is required."
                )
            }

            if (distAdapted > minOf(lastThreshold.takeIf { it > 0f } ?: prefs.ownerVoiceThreshold, OwnerVoiceManager.STRICT_THRESHOLD)) {
                recordFailedAuth(app, "Strict threshold fail (d=${"%.2f".format(Locale.ROOT, distAdapted)}) for $toolName")
                VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.UNAUTHORIZED_PROTECTED_ACTION, "Strict speaker check failed on $toolName.")
                return VoiceGateDecision(
                    allowed = false,
                    message = "Strict owner voice verification is required for $toolName."
                )
            }
        } else if (!isTurnOwnerVerified || lastMatchAgeMs > 30_000L ||
            lastMatchDistance > minOf(lastThreshold.takeIf { it > 0f } ?: prefs.ownerVoiceThreshold, OwnerVoiceManager.STRICT_THRESHOLD)
        ) {
            recordFailedAuth(app, "Unverified voice tried $toolName")
            VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.UNAUTHORIZED_PROTECTED_ACTION, "Unverified speaker tried $toolName.")
            return VoiceGateDecision(
                allowed = false,
                message = "Owner voice must be strictly verified before executing $toolName."
            )
        }

        // Acoustic anti-spoofing liveness check when live PCM is available
        if (pcmAudio != null && pcmAudio.size >= 3200) {
            val spoof = VoiceAntiSpoofingEngine.analyzeLiveAudio(pcmAudio, speakerVector, recordHistory = false)
            if (!spoof.passed) {
                recordFailedAuth(app, "${spoof.reason}: ${spoof.message}")
                VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.SUSPICIOUS_OR_REPLAY_DETECTED, spoof.message)
                return VoiceGateDecision(
                    allowed = false,
                    requiresNativeFallback = spoof.requiresNativeFallback,
                    message = "Security alert: ${spoof.message} Confirm using your device PIN or biometric."
                )
            }
        }

        // Single-use random challenge-response gate for critical operations
        if (VoicePermissionPolicy.requiresChallengeResponse(toolName)) {
            if (!VoiceAntiSpoofingEngine.consumeVerifiedGrant(toolName)) {
                val challenge = VoiceAntiSpoofingEngine.issueChallenge(
                    actionLabel = toolName,
                    toolName = toolName,
                    toolArgsJson = toolArgs?.toString()
                )
                return VoiceGateDecision(
                    allowed = false,
                    requiresChallenge = true,
                    challengePrompt = challenge.promptText,
                    message = "Anti-spoofing check for $toolName: ${challenge.promptText}",
                    matchedRole = VoiceRole.PRIMARY_OWNER
                )
            }
        }

        consecutiveFailures.set(0)
        return VoiceGateDecision(allowed = true, message = "Authorized.", matchedRole = VoiceRole.PRIMARY_OWNER)
    }

    /**
     * Resolves whether a candidate speaker vector matches PRIMARY_OWNER or a future TRUSTED_SECONDARY,
     * returning `(profile, minDistanceFromAdaptedAndSamples, distanceFromImmutableAnchor)`.
     */
    fun resolveIdentityMatch(
        vault: VoiceIdentityVault,
        vector: FloatArray,
        prefs: AppPreferences,
        level: VoiceSecurityLevel
    ): Triple<VoiceIdentityProfile, Float, Float>? {
        for (identity in vault.allIdentities()) {
            var best = OwnerVoiceManager.calculateCosineDistance(vector, identity.adaptedEmbedding)
            for (s in identity.allSamples()) {
                best = minOf(best, OwnerVoiceManager.calculateCosineDistance(vector, s))
            }
            val anchorDist = OwnerVoiceManager.calculateCosineDistance(vector, identity.anchorEmbedding)
            val limit = when (level) {
                VoiceSecurityLevel.GENERAL_CONVERSATION -> OwnerVoiceManager.effectiveThreshold(prefs)
                VoiceSecurityLevel.SENSITIVE_OPERATION -> minOf(OwnerVoiceManager.effectiveThreshold(prefs), OwnerVoiceManager.STRICT_THRESHOLD)
            }
            if (best <= limit) {
                return Triple(identity, best, anchorDist)
            }
        }
        return null
    }

    /**
     * Strictly verifies that the speaker answering an anti-spoofing challenge is PRIMARY_OWNER
     * matching both strict vector distance + immutable anchor cap, and passes live acoustic anti-spoof checks.
     */
    fun authorizeChallengeResponseUtterance(
        ctx: Context,
        prefs: AppPreferences,
        speakerVector: FloatArray?,
        pcmAudio: ByteArray?
    ): VoiceGateDecision {
        val app = ctx.applicationContext
        val expected = VoiceCryptoStore.isVoiceLockExpected(app)
        val legacyEnrolled = prefs.isOwnerVoiceEnabled && prefs.hasOwnerVoiceProfile()
        if (!expected && !legacyEnrolled) {
            return VoiceGateDecision(allowed = true, message = "Voice lock not active.", matchedRole = VoiceRole.PRIMARY_OWNER)
        }
        val avail = checkAvailability(app, prefs)
        if (!avail.allowed) return avail

        if (speakerVector == null) {
            recordFailedAuth(app, "Challenge response missing speaker embedding")
            return VoiceGateDecision(
                allowed = false,
                message = "Could not biometrically verify your voice on the challenge response. Please speak clearly."
            )
        }

        val vault = VoiceCryptoStore.loadVerifiedVault(app)
        if (vault != null) {
            val identityMatch = resolveIdentityMatch(vault, speakerVector, prefs, VoiceSecurityLevel.SENSITIVE_OPERATION)
            if (identityMatch == null) {
                recordFailedAuth(app, "Challenge response failed strict speaker threshold")
                VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.UNAUTHORIZED_PROTECTED_ACTION, "Non-owner attempted challenge response.")
                return VoiceGateDecision(
                    allowed = false,
                    message = "Challenge speaker did not match the owner's voice."
                )
            }
            val (profile, _, anchorDist) = identityMatch
            if (profile.role != VoiceRole.PRIMARY_OWNER) {
                recordFailedAuth(app, "Secondary role attempted challenge response")
                return VoiceGateDecision(
                    allowed = false,
                    message = "Only the Primary Owner can authorize this challenge.",
                    matchedRole = profile.role
                )
            }
            if (anchorDist > OwnerVoiceManager.SENSITIVE_ANCHOR_MAX_DISTANCE) {
                recordFailedAuth(app, "Challenge response exceeded anchor cap ($anchorDist)")
                return VoiceGateDecision(
                    allowed = false,
                    requiresNativeFallback = true,
                    message = "Voice drifted too far from owner anchor during challenge. Use PIN or biometric."
                )
            }
        } else {
            val m = OwnerVoiceManager.verifySpeakerVector(speakerVector, prefs, wake = false)
            val strictLimit = minOf(OwnerVoiceManager.effectiveThreshold(prefs), OwnerVoiceManager.STRICT_THRESHOLD)
            if (!m.hasExtractedVector || m.distance > strictLimit) {
                recordFailedAuth(app, "Challenge legacy vector mismatch d=${m.distance}")
                return VoiceGateDecision(allowed = false, message = "Challenge speaker did not match the owner's voice.")
            }
        }

        if (pcmAudio != null && pcmAudio.size >= 3200) {
            val spoof = VoiceAntiSpoofingEngine.analyzeLiveAudio(pcmAudio, speakerVector, recordHistory = true)
            if (!spoof.passed) {
                recordFailedAuth(app, "Challenge spoof rejected: ${spoof.message}")
                VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.SUSPICIOUS_OR_REPLAY_DETECTED, spoof.message)
                return VoiceGateDecision(
                    allowed = false,
                    requiresNativeFallback = spoof.requiresNativeFallback,
                    message = "Challenge rejected: ${spoof.message}"
                )
            }
        }

        return VoiceGateDecision(allowed = true, message = "Challenge speaker verified.", matchedRole = VoiceRole.PRIMARY_OWNER)
    }

    fun recordAuthResult(ctx: Context, passed: Boolean, detail: String = "") {
        val app = ctx.applicationContext
        if (passed) {
            consecutiveFailures.set(0)
            return
        }
        recordFailedAuth(app, detail)
    }

    private fun recordFailedAuth(app: Context, detail: String) {
        val count = consecutiveFailures.incrementAndGet()
        Log.w(TAG, "Auth failure #$count: $detail")
        if (count >= REPEATED_FAILURE_THRESHOLD) {
            VoiceSecurityNotifier.notify(
                app,
                VoiceSecurityEvent.REPEATED_FAILED_AUTH,
                "$count consecutive failures ($detail)"
            )
        }
    }
}
