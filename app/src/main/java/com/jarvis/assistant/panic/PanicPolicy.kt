package com.jarvis.assistant.panic

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

enum class PanicState {
    DISARMED,
    ARMED
}

enum class ArmSource {
    TELEGRAM_OWNER,
    LOCAL_OWNER
}

enum class DisarmSource {
    PIN,
    STRICT_OWNER_VOICE,
    TELEGRAM_OWNER
}

data class PanicSnapshot(
    val state: PanicState,
    val armedAtMs: Long,
    val armSource: ArmSource?,
    val lastDisarmedAtMs: Long,
    val lastDisarmSource: DisarmSource?,
    val failedPinAttempts: Int
)

/**
 * Pure JVM-testable security, state-machine, authorization, and emergency-dialer policy for Panic Mode.
 *
 * Zero Android runtime dependencies so all authorization, PIN, strict-voice, and state-transition rules
 * run deterministically under local JUnit tests.
 */
object PanicPolicy {

    const val PIN_MIN_LEN = 4
    const val PIN_MAX_LEN = 12
    const val STRICT_VOICE_THRESHOLD = 0.62f
    const val STRICT_VOICE_MAX_AGE_MS = 15_000L
    const val PIN_COOLDOWN_THRESHOLD = 5
    const val MAX_TRACKING_DURATION_MS = 3L * 60L * 60L * 1000L // 3 hours hard upper bound
    const val EMERGENCY_GRACE_WINDOW_MS = 120_000L

    private const val HASH_ITERATIONS = 10_000

    private val EMERGENCY_PACKAGES = setOf(
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.emergency",
        "com.google.android.emergency"
    )

    private val EMERGENCY_ACTIONS = setOf(
        "android.intent.action.DIAL",
        "android.intent.action.CALL_EMERGENCY",
        "com.android.phone.EmergencyDialer.DIAL"
    )

    private val FORBIDDEN_TELEMETRY_KEY_FRAGMENTS = listOf(
        "imei", "imsi", "iccid", "sim", "phone_number", "phonenumber", "msisdn", "serial", "android_id"
    )

    private val ARM_COMMANDS = setOf("panic", "panic on", "arm panic", "panic arm")
    private val DISARM_COMMANDS = setOf("disarm", "panic off", "unpanic", "panic disarm")

    /**
     * Allowlist check: only a non-blank sender chatId strictly matching the linked owner chatId is authorized.
     */
    fun isSenderAllowed(senderChatId: String?, allowlistedChatId: String?): Boolean {
        val sender = senderChatId?.trim().orEmpty()
        val allowed = allowlistedChatId?.trim().orEmpty()
        return sender.isNotEmpty() && allowed.isNotEmpty() && sender == allowed
    }

    fun normalizeCmd(raw: String): String =
        raw.trim()
            .removePrefix("/")
            .substringBefore('@')
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()

    fun isPanicArmCommand(raw: String): Boolean = normalizeCmd(raw) in ARM_COMMANDS

    fun isPanicDisarmCommand(raw: String): Boolean = normalizeCmd(raw) in DISARM_COMMANDS

    fun isValidPinFormat(pin: String): Boolean =
        pin.length in PIN_MIN_LEN..PIN_MAX_LEN && pin.all { it.isDigit() }

    fun generateSalt(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun hashPin(pin: String, salt: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var current = "$salt:$pin".toByteArray(Charsets.UTF_8)
        repeat(HASH_ITERATIONS) {
            digest.reset()
            current = digest.digest(current)
        }
        return current.joinToString("") { "%02x".format(it) }
    }

    /** Constant-time PIN verification against stored salted hash. */
    fun verifyPin(input: String, expectedHash: String, expectedSalt: String): Boolean {
        if (input.isEmpty() || expectedHash.isEmpty() || expectedSalt.isEmpty()) return false
        if (!isValidPinFormat(input)) return false
        val actual = hashPin(input, expectedSalt)
        return MessageDigest.isEqual(
            actual.toByteArray(Charsets.UTF_8),
            expectedHash.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Bounded cool-down after repeated wrong PIN attempts.
     * NEVER causes a permanent lockout: max wait is capped at 15 seconds.
     */
    fun cooldownRemainingMs(failedAttempts: Int, lastFailedAtMs: Long, nowMs: Long): Long {
        if (failedAttempts < PIN_COOLDOWN_THRESHOLD || lastFailedAtMs <= 0L) return 0L
        val delayMs = when {
            failedAttempts >= 10 -> 15_000L
            else -> 5_000L
        }
        val elapsed = (nowMs - lastFailedAtMs).coerceAtLeast(0L)
        return (delayMs - elapsed).coerceAtLeast(0L)
    }

    /**
     * Strict owner voice match required for Panic Mode disarm:
     * - Requires an enrolled owner voice profile ([hasProfile] == true) so an unconfigured device cannot be
     *   voice-unlocked by anyone.
     * - Enforces cosine distance <= min([effectiveThreshold], [strictConstant]) and a fresh utterance.
     */
    fun isStrictVoiceMatch(
        hasProfile: Boolean,
        hasExtractedVector: Boolean,
        distance: Float,
        effectiveThreshold: Float,
        strictConstant: Float = STRICT_VOICE_THRESHOLD,
        ageMs: Long = 0L
    ): Boolean {
        if (!hasProfile || !hasExtractedVector) return false
        if (ageMs < 0L || ageMs > STRICT_VOICE_MAX_AGE_MS) return false
        val strictLimit = minOf(effectiveThreshold, strictConstant)
        return distance <= strictLimit
    }

    /**
     * Identifies OS Emergency Dialer, Phone, or Telecom UI/actions that Panic Mode must NEVER block,
     * dim, cover, or intercept.
     */
    fun isEmergencyPackageOrAction(
        packageName: String?,
        className: String? = null,
        action: String? = null
    ): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val cls = className?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val act = action?.trim().orEmpty()
        if (act in EMERGENCY_ACTIONS) return true
        if (pkg in EMERGENCY_PACKAGES) return true
        if (cls.contains("emergencydialer") || cls.contains("incallactivity") || cls.contains("outgoingcall")) {
            return true
        }
        return false
    }

    /** Strips any hardware/SIM identifying keys (IMEI, SIM, phone number, IMSI, serial, Android ID). */
    fun sanitizeTelemetryMap(raw: Map<String, String>): Map<String, String> =
        raw.filterKeys { key ->
            val lower = key.trim().lowercase(Locale.ROOT)
            FORBIDDEN_TELEMETRY_KEY_FRAGMENTS.none { frag -> lower.contains(frag) }
        }

    fun formatPanicStatusText(
        batteryPct: Int,
        charging: Boolean,
        networkStatus: String,
        screenLocked: Boolean,
        lastLocationLine: String,
        timestampText: String
    ): String {
        val cleanMap = sanitizeTelemetryMap(
            mapOf(
                "battery" to "${if (batteryPct >= 0) "$batteryPct%" else "unknown"}${if (charging) " (charging)" else ""}",
                "network" to networkStatus.ifBlank { "unknown" },
                "screen" to if (screenLocked) "LOCKED" else "unlocked",
                "time" to timestampText
            )
        )
        return buildString {
            appendLine("PANIC MODE ACTIVATED")
            appendLine("Time: ${cleanMap["time"]}")
            appendLine("Battery: ${cleanMap["battery"]}")
            appendLine("Network: ${cleanMap["network"]}")
            appendLine("Screen: ${cleanMap["screen"]}")
            append(lastLocationLine)
        }
    }

    /**
     * Thread-safe Panic Mode state machine.
     * Guarantees all three authorized disarm paths ([DisarmSource.PIN], [DisarmSource.STRICT_OWNER_VOICE],
     * [DisarmSource.TELEGRAM_OWNER]) always transition [PanicState.ARMED] -> [PanicState.DISARMED].
     */
    class PanicStateMachine {
        @Volatile
        private var state: PanicState = PanicState.DISARMED
        private var armedAtMs: Long = 0L
        private var armSource: ArmSource? = null
        private var lastDisarmedAtMs: Long = 0L
        private var lastDisarmSource: DisarmSource? = null
        private var failedPinAttempts: Int = 0
        private var lastFailedPinAtMs: Long = 0L
        private var emergencyAllowUntilMs: Long = 0L
        private var emergencyAllowSetAtMs: Long = 0L

        @Synchronized
        fun currentState(): PanicState = state

        @Synchronized
        fun isArmed(): Boolean = state == PanicState.ARMED

        @Synchronized
        fun arm(source: ArmSource, authorized: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean {
            if (!authorized) return false
            state = PanicState.ARMED
            if (armedAtMs == 0L) armedAtMs = nowMs
            armSource = source
            failedPinAttempts = 0
            lastFailedPinAtMs = 0L
            return true
        }

        @Synchronized
        fun disarm(source: DisarmSource, authorized: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean {
            if (!authorized) return false
            if (state == PanicState.DISARMED) return true
            state = PanicState.DISARMED
            armedAtMs = 0L
            armSource = null
            lastDisarmedAtMs = nowMs
            lastDisarmSource = source
            failedPinAttempts = 0
            lastFailedPinAtMs = 0L
            emergencyAllowUntilMs = 0L
            emergencyAllowSetAtMs = 0L
            return true
        }

        @Synchronized
        fun recordFailedPin(nowMs: Long = System.currentTimeMillis()) {
            failedPinAttempts++
            lastFailedPinAtMs = nowMs
        }

        @Synchronized
        fun pinCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
            cooldownRemainingMs(failedPinAttempts, lastFailedPinAtMs, nowMs)

        @Synchronized
        fun allowEmergencyWindow(nowMs: Long = System.currentTimeMillis(), durationMs: Long = EMERGENCY_GRACE_WINDOW_MS) {
            emergencyAllowSetAtMs = nowMs
            emergencyAllowUntilMs = maxOf(emergencyAllowUntilMs, nowMs + durationMs)
        }

        @Synchronized
        fun clearEmergencyWindowIfSettled(nowMs: Long = System.currentTimeMillis(), settleDelayMs: Long = 2_000L): Boolean {
            if (nowMs - emergencyAllowSetAtMs < settleDelayMs) return false
            emergencyAllowUntilMs = 0L
            emergencyAllowSetAtMs = 0L
            return true
        }

        @Synchronized
        fun isEmergencyWindowActive(nowMs: Long = System.currentTimeMillis()): Boolean =
            nowMs < emergencyAllowUntilMs

        @Synchronized
        fun snapshot(): PanicSnapshot = PanicSnapshot(
            state = state,
            armedAtMs = armedAtMs,
            armSource = armSource,
            lastDisarmedAtMs = lastDisarmedAtMs,
            lastDisarmSource = lastDisarmSource,
            failedPinAttempts = failedPinAttempts
        )
    }
}
