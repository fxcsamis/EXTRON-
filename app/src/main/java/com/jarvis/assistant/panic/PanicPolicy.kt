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
    LOCAL_OWNER,
    OFFLINE_SMS
}

enum class DisarmSource {
    PIN,
    STRICT_OWNER_VOICE,
    TELEGRAM_OWNER,
    TIMER_EXPIRED
}

enum class TelegramPanicPromptStage {
    IDLE,
    AWAITING_USE_EXISTING_YN,
    AWAITING_NEW_PIN
}

data class TelegramPanicSession(
    val stage: TelegramPanicPromptStage = TelegramPanicPromptStage.IDLE,
    val requestedDurationMs: Long = 0L,
    val updatedAtMs: Long = 0L
)

sealed interface TelegramPanicDecision {
    data class AskUseExistingPin(val durationMs: Long) : TelegramPanicDecision
    data class PromptForTempPin(val durationMs: Long, val noExistingPin: Boolean) : TelegramPanicDecision
    data class ArmWithExistingPin(val durationMs: Long) : TelegramPanicDecision
    data class SaveTempPinAndArm(val newPin: String, val durationMs: Long) : TelegramPanicDecision
    object PromptYesNo : TelegramPanicDecision
    object InvalidPinFormat : TelegramPanicDecision
    object Cancelled : TelegramPanicDecision
    object PassThrough : TelegramPanicDecision
}

sealed interface DurationParseResult {
    object Indefinite : DurationParseResult
    data class Timed(val durationMs: Long) : DurationParseResult
    data class Invalid(val reason: String) : DurationParseResult
}

data class PanicSnapshot(
    val state: PanicState,
    val armedAtMs: Long,
    val armSource: ArmSource?,
    val lastDisarmedAtMs: Long,
    val lastDisarmSource: DisarmSource?,
    val failedPinAttempts: Int,
    val armedUntilMs: Long = 0L,
    val armedDurationMs: Long = 0L
)

/**
 * Pure JVM-testable security, state-machine, authorization, timed-expiry, Telegram PIN session,
 * offline SMS trigger, and emergency-dialer policy for Panic Mode.
 *
 * Zero Android runtime dependencies so all authorization, PIN, strict-voice, timing, and state-transition
 * rules run deterministically under local JUnit tests.
 */
object PanicPolicy {

    const val PIN_MIN_LEN = 4
    const val PIN_MAX_LEN = 32
    const val PIN_LOCKOUT_DURATION_MS = 30L * 60_000L
    const val SMS_PASSWORD_MIN_LEN = 6
    const val SMS_PASSWORD_MAX_LEN = 64
    const val SMS_TRIGGER_COOLDOWN_MS = 60_000L
    const val TELEGRAM_PROMPT_TIMEOUT_MS = 5L * 60_000L
    const val MIN_PANIC_DURATION_MS = 60_000L
    const val MAX_PANIC_DURATION_MS = 24L * 60L * 60L * 1000L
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

    private val ARM_COMMANDS = setOf(
        "panic", "panic on", "panic mode", "panic mode on", "arm panic", "panic arm"
    )
    private val DISARM_COMMANDS = setOf(
        "disarm", "panic off", "panic mode off", "unpanic", "panic disarm"
    )
    private val YES_TOKENS = setOf("yes", "y", "yeah", "yep", "ok", "okay", "sure", "haan", "ha", "hya", "hae")
    private val NO_TOKENS = setOf("no", "n", "nah", "nope", "na")
    private val CANCEL_TOKENS = setOf("cancel", "abort", "stop")
    private val WEAK_SMS_PASSWORDS = setOf(
        "123456", "12345678", "123456789", "000000", "111111", "password", "passcode",
        "qwerty", "qwerty123", "panic", "panic123", "arkitak", "unlock", "admin123", "letmein"
    )

    /**
     * Allowlist check: only a non-blank sender chatId strictly matching the linked owner chatId is authorized.
     */
    fun isSenderAllowed(senderChatId: String?, allowlistedChatId: String?): Boolean {
        val sender = senderChatId?.trim().orEmpty()
        val allowed = allowlistedChatId?.trim().orEmpty()
        return sender.isNotEmpty() && allowed.isNotEmpty() && sender == allowed
    }

    /** Returns true only when Panic Mode is DISARMED; false whenever ARMED (Settings UI launch is blocked). */
    fun isSettingsLaunchAllowed(state: PanicState): Boolean = state == PanicState.DISARMED

    fun normalizeCmd(raw: String): String =
        raw.trim()
            .removePrefix("/")
            .substringBefore('@')
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()

    fun isPanicArmCommand(raw: String): Boolean {
        val norm = normalizeCmd(raw)
        if (norm in ARM_COMMANDS) return true
        return Regex("^(?:panic(?:\\s+mode)?(?:\\s+on)?|arm\\s+panic)(?:\\s+for)?\\s+\\d+(?:\\s*(?:m|min|mins|minute|minutes|h|hr|hrs|hour|hours))?$")
            .matches(norm)
    }

    fun isPanicDisarmCommand(raw: String): Boolean = normalizeCmd(raw) in DISARM_COMMANDS

    fun parseYesNo(raw: String): Boolean? {
        val norm = normalizeCmd(raw)
        return when {
            norm in YES_TOKENS -> true
            norm in NO_TOKENS -> false
            else -> null
        }
    }

    fun isCancelCommand(raw: String): Boolean = normalizeCmd(raw) in CANCEL_TOKENS

    /**
     * Matches standalone `"set pin <value>"` or `"panic set pin <value>"` outside an interactive session.
     * Returns candidate pin string (unvalidated so caller can report format errors) or null if not a set-pin attempt.
     */
    fun extractStandaloneSetPinCandidate(raw: String): String? {
        val trimmed = raw.trim().removePrefix("/")
        val m = Regex("^(?:panic\\s+)?set\\s+pin\\s+(.+)$", RegexOption.IGNORE_CASE).find(trimmed)
        return m?.groupValues?.getOrNull(1)?.trim()
    }

    /**
     * Extracts PIN digits from `"set pin 4821"`, `"pin 4821"`, or bare digits when in prompt mode.
     * Returns `Pair(isSetPinAttempt, digitsOrNull)`.
     */
    fun extractPinInput(raw: String, allowBareDigits: Boolean): Pair<Boolean, String?> {
        val trimmed = raw.trim()
        val explicit = Regex("^(?:set\\s*pin|pin)\\s+(.+)$", RegexOption.IGNORE_CASE).find(trimmed)
        if (explicit != null) {
            val candidate = explicit.groupValues[1].trim()
            return true to candidate
        }
        if (allowBareDigits && trimmed.isNotEmpty()) {
            return true to trimmed
        }
        return false to null
    }

    /**
     * Pure state machine for interactive Telegram Panic PIN setup & confirmation.
     * Guarantees raw PINs are never echoed in any message or logged.
     */
    fun stepTelegramPanicCommand(
        session: TelegramPanicSession,
        hasExistingPin: Boolean,
        rawInput: String,
        nowMs: Long
    ): Pair<TelegramPanicSession, TelegramPanicDecision> {
        val activeSession = if (session.stage != TelegramPanicPromptStage.IDLE &&
            nowMs - session.updatedAtMs > TELEGRAM_PROMPT_TIMEOUT_MS
        ) {
            TelegramPanicSession()
        } else {
            session
        }

        if (isPanicArmCommand(rawInput)) {
            val durationMs = parsePanicDurationMs(rawInput) ?: 0L
            return if (hasExistingPin) {
                TelegramPanicSession(TelegramPanicPromptStage.AWAITING_USE_EXISTING_YN, durationMs, nowMs) to
                    TelegramPanicDecision.AskUseExistingPin(durationMs)
            } else {
                TelegramPanicSession(TelegramPanicPromptStage.AWAITING_NEW_PIN, durationMs, nowMs) to
                    TelegramPanicDecision.PromptForTempPin(durationMs, noExistingPin = true)
            }
        }

        if (activeSession.stage == TelegramPanicPromptStage.IDLE) {
            return TelegramPanicSession() to TelegramPanicDecision.PassThrough
        }

        if (isCancelCommand(rawInput) || isPanicDisarmCommand(rawInput)) {
            return TelegramPanicSession() to TelegramPanicDecision.Cancelled
        }

        return when (activeSession.stage) {
            TelegramPanicPromptStage.AWAITING_USE_EXISTING_YN -> {
                when (parseYesNo(rawInput)) {
                    true -> TelegramPanicSession() to TelegramPanicDecision.ArmWithExistingPin(activeSession.requestedDurationMs)
                    false -> TelegramPanicSession(
                        TelegramPanicPromptStage.AWAITING_NEW_PIN,
                        activeSession.requestedDurationMs,
                        nowMs
                    ) to TelegramPanicDecision.PromptForTempPin(activeSession.requestedDurationMs, noExistingPin = false)
                    null -> activeSession.copy(updatedAtMs = nowMs) to TelegramPanicDecision.PromptYesNo
                }
            }
            TelegramPanicPromptStage.AWAITING_NEW_PIN -> {
                val (attempted, candidate) = extractPinInput(rawInput, allowBareDigits = true)
                if (!attempted || candidate == null || !isValidPinFormat(candidate)) {
                    activeSession.copy(updatedAtMs = nowMs) to TelegramPanicDecision.InvalidPinFormat
                } else {
                    TelegramPanicSession() to TelegramPanicDecision.SaveTempPinAndArm(
                        newPin = candidate.trim(),
                        durationMs = activeSession.requestedDurationMs
                    )
                }
            }
            TelegramPanicPromptStage.IDLE -> TelegramPanicSession() to TelegramPanicDecision.PassThrough
        }
    }

    /**
     * Parses timed Panic duration from commands such as `"panic 10"`, `"panic mode on for 10 minutes"`,
     * `"panic for 2 hours"`, `"panic 15m"`. Returns `null` when indefinite (no duration requested).
     */
    fun parsePanicDurationMs(rawCommand: String): Long? =
        when (val res = parsePanicDurationResult(rawCommand)) {
            is DurationParseResult.Timed -> res.durationMs
            DurationParseResult.Indefinite, is DurationParseResult.Invalid -> null
        }

    fun parsePanicDurationResult(rawCommand: String): DurationParseResult {
        val norm = normalizeCmd(rawCommand)
        if (norm in ARM_COMMANDS) return DurationParseResult.Indefinite
        val match = Regex("(-?\\d+)\\s*(m|min|mins|minute|minutes|h|hr|hrs|hour|hours)?$")
            .find(norm) ?: return DurationParseResult.Indefinite
        val amount = match.groupValues[1].toLongOrNull()
            ?: return DurationParseResult.Invalid("Could not read Panic duration.")
        if (amount <= 0L) {
            return DurationParseResult.Invalid("Duration must be at least 1 minute.")
        }
        val unit = match.groupValues[2].lowercase(Locale.ROOT)
        val rawMs = when {
            unit.startsWith("h") -> amount * 60L * 60_000L
            else -> amount * 60_000L
        }
        return DurationParseResult.Timed(rawMs.coerceIn(MIN_PANIC_DURATION_MS, MAX_PANIC_DURATION_MS))
    }

    fun isTimedPanicExpired(armedUntilMs: Long, nowMs: Long): Boolean =
        armedUntilMs > 0L && nowMs >= armedUntilMs

    fun formatDurationLabel(durationMs: Long): String {
        if (durationMs <= 0L) return "until disarmed"
        val totalMin = (durationMs / 60_000L).coerceAtLeast(1L)
        return when {
            totalMin % 60L == 0L && totalMin >= 60L -> {
                val hrs = totalMin / 60L
                if (hrs == 1L) "1 hour" else "$hrs hours"
            }
            totalMin == 1L -> "1 minute"
            else -> "$totalMin minutes"
        }
    }

    fun isValidPinFormat(pin: String): Boolean =
        pin.length in PIN_MIN_LEN..PIN_MAX_LEN && pin.none { it.isWhitespace() || it.isISOControl() }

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

    // ---- PART D: Offline SMS Panic Password helpers

    fun normalizeSmsSecret(raw: String): String = raw.trim().lowercase(Locale.ROOT)

    fun isValidSmsPanicPasswordFormat(raw: String): Boolean {
        val clean = raw.trim()
        return clean.length in SMS_PASSWORD_MIN_LEN..SMS_PASSWORD_MAX_LEN &&
            !clean.contains('\n') &&
            !clean.contains('\r')
    }

    fun isWeakSmsPanicPassword(raw: String): Boolean {
        val norm = normalizeSmsSecret(raw)
        if (norm.length < 10) return true
        if (norm.all { it.isDigit() }) return true
        return norm in WEAK_SMS_PASSWORDS
    }

    fun hashSmsPassword(rawPassword: String, salt: String): String =
        hashPin(normalizeSmsSecret(rawPassword), salt)

    /** Constant-time verification of incoming SMS text (exact match, case-insensitive, trimmed). */
    fun verifySmsPassword(incomingBody: String, expectedHash: String, expectedSalt: String): Boolean {
        val clean = normalizeSmsSecret(incomingBody)
        if (clean.length !in SMS_PASSWORD_MIN_LEN..SMS_PASSWORD_MAX_LEN) return false
        if (expectedHash.isEmpty() || expectedSalt.isEmpty()) return false
        val actual = hashPin(clean, expectedSalt)
        return MessageDigest.isEqual(
            actual.toByteArray(Charsets.UTF_8),
            expectedHash.toByteArray(Charsets.UTF_8)
        )
    }

    fun isSmsTriggerRateLimited(
        lastTriggerAtMs: Long,
        nowMs: Long,
        windowMs: Long = SMS_TRIGGER_COOLDOWN_MS
    ): Boolean = lastTriggerAtMs > 0L && (nowMs - lastTriggerAtMs) in 0L until windowMs

    /**
     * Compact offline SMS reply sent back to the triggering phone number.
     * NEVER includes IMEI, IMSI, SIM serial, or device owner phone number.
     */
    fun formatOfflineSmsLocationReply(
        lat: Double?,
        lon: Double?,
        accuracyMeters: Float?,
        batteryPct: Int,
        timestampText: String
    ): String {
        val batt = if (batteryPct >= 0) "$batteryPct%" else "unknown"
        val locPart = if (lat != null && lon != null) {
            val latS = String.format(Locale.US, "%.6f", lat)
            val lonS = String.format(Locale.US, "%.6f", lon)
            val accS = if (accuracyMeters != null && accuracyMeters > 0f) " (+-${accuracyMeters.toInt()}m)" else ""
            "Loc: $latS,$lonS$accS\nhttps://maps.google.com/?q=$latS,$lonS"
        } else {
            "Loc: GPS fix unavailable right now (offline)"
        }
        return "ARKITAK PANIC ON\n$locPart\nBatt: $batt | $timestampText"
    }

    /**
     * Enforces a 30-minute PIN lockout every 5 failed attempts (at 5, 10, 15, ...).
     * Never permanently disables PIN disarm once the 30-minute window elapses.
     */
    fun cooldownRemainingMs(failedAttempts: Int, lastFailedAtMs: Long, nowMs: Long): Long {
        if (failedAttempts < PIN_COOLDOWN_THRESHOLD || lastFailedAtMs <= 0L) return 0L
        if (failedAttempts % PIN_COOLDOWN_THRESHOLD != 0) return 0L
        val elapsed = (nowMs - lastFailedAtMs).coerceAtLeast(0L)
        return (PIN_LOCKOUT_DURATION_MS - elapsed).coerceAtLeast(0L)
    }

    fun attemptsUntilLockout(failedAttempts: Int): Int {
        val mod = failedAttempts.coerceAtLeast(0) % PIN_COOLDOWN_THRESHOLD
        return PIN_COOLDOWN_THRESHOLD - mod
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

    fun isSystemUiPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg.isEmpty()) return false
        return pkg == "com.android.systemui" ||
            pkg.contains("systemui") ||
            pkg.contains("miui.notification") ||
            pkg.contains("controlcenter")
    }

    /**
     * Pure detector identifying OS / OEM Power Menu dialogs (GlobalActions, HyperOS/MIUI power slider,
     * Samsung shutdown UI) so Panic Mode can alert via PowerGuard and immediately dismiss the dialog.
     */
    fun isPowerMenuWindow(
        packageName: String?,
        windowTitle: String?,
        texts: List<String> = emptyList(),
        ids: List<String> = emptyList()
    ): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val titleLower = windowTitle?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val systemPkg = pkg == "android" || isSystemUiPackage(pkg)
        if (!systemPkg && titleLower.isEmpty() && ids.isEmpty()) return false

        val titleHit = titleLower.contains("globalactions") ||
            titleLower.contains("global_actions") ||
            titleLower.contains("powermenu") ||
            titleLower.contains("power_menu") ||
            titleLower.contains("power dialog") ||
            titleLower.contains("shutdown")
        if (systemPkg && titleHit) return true

        val idHit = ids.any {
            val l = it.lowercase(Locale.ROOT)
            l.contains("global_actions") ||
                l.contains("globalactions") ||
                l.contains("power_menu") ||
                l.contains("powermenu") ||
                l.contains("power_slider")
        }
        if (systemPkg && idHit) return true

        if (systemPkg && texts.isNotEmpty()) {
            return com.jarvis.assistant.powerguard.PowerMenuDetector.looksLikePowerMenu(texts, ids)
        }
        return false
    }

    /**
     * Android keycodes that Panic Mode intercepts and swallows while active so navigation gestures,
     * Quick Settings, Volume/Power menus, or Assistant triggers cannot bypass the lock overlay.
     * Text-entry keycodes (digits, letters, backspace, enter) are NOT suppressed so PIN input works.
     */
    fun isSuppressedHardwareKey(keyCode: Int): Boolean = when (keyCode) {
        4,   // KEYCODE_BACK
        3,   // KEYCODE_HOME
        187, // KEYCODE_APP_SWITCH (Recents)
        82,  // KEYCODE_MENU
        219, // KEYCODE_ASSIST
        231, // KEYCODE_VOICE_ASSIST
        84,  // KEYCODE_SEARCH
        26,  // KEYCODE_POWER
        223, // KEYCODE_SLEEP
        24,  // KEYCODE_VOLUME_UP
        25,  // KEYCODE_VOLUME_DOWN
        164, // KEYCODE_VOLUME_MUTE
        27,  // KEYCODE_CAMERA
        220, // KEYCODE_BRIGHTNESS_DOWN
        221, // KEYCODE_BRIGHTNESS_UP
        284, // KEYCODE_ALL_APPS
        83   // KEYCODE_NOTIFICATION
        -> true
        else -> false
    }

    /**
     * Pure detector identifying expanded Android / OEM SystemUI panels (Notification Shade,
     * Quick Settings, HyperOS/MIUI Control Center, Keyguard Bouncer) while ignoring the static
     * StatusBar strip, NavigationBar, display-cutout ScreenDecor, and GlobalActions power menu.
     */
    fun isSystemUiShadeWindow(
        packageName: String?,
        windowTitle: String?,
        isActive: Boolean,
        heightPx: Int,
        isSystemWindowType: Boolean = false
    ): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val title = windowTitle?.trim().orEmpty()
        val titleLower = title.lowercase(Locale.ROOT)
        val isSysUi = isSystemUiPackage(pkg) || isSystemWindowType
        if (!isSysUi) return false

        val isBarOrDecor = titleLower == "statusbar" ||
            titleLower == "navigationbar0" ||
            titleLower == "navigationbar" ||
            titleLower.contains("screendecor") ||
            titleLower.contains("globalactions") ||
            titleLower.contains("power") ||
            titleLower.contains("volume")
        if (isBarOrDecor) return false

        val looksLikeShadeTitle = titleLower.contains("notification") ||
            titleLower.contains("control center") ||
            titleLower.contains("controlcenter") ||
            titleLower.contains("quick settings") ||
            titleLower.contains("quicksettings") ||
            titleLower.contains("quickpanel") ||
            titleLower.contains("qs_frame") ||
            titleLower.contains("qsdetail") ||
            titleLower.contains("shade") ||
            titleLower.contains("status_bar_expanded") ||
            titleLower.contains("bouncer")
        if (looksLikeShadeTitle) return true

        return isSystemUiPackage(pkg) && (isActive || heightPx > 180)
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
        timestampText: String,
        durationLabel: String? = null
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
            if (!durationLabel.isNullOrBlank()) appendLine("Duration: $durationLabel")
            appendLine("Time: ${cleanMap["time"]}")
            appendLine("Battery: ${cleanMap["battery"]}")
            appendLine("Network: ${cleanMap["network"]}")
            appendLine("Screen: ${cleanMap["screen"]}")
            append(lastLocationLine)
        }
    }

    /**
     * Thread-safe Panic Mode state machine.
     * Guarantees all authorized disarm paths ([DisarmSource.PIN], [DisarmSource.STRICT_OWNER_VOICE],
     * [DisarmSource.TELEGRAM_OWNER], and [DisarmSource.TIMER_EXPIRED]) transition [PanicState.ARMED] -> [PanicState.DISARMED].
     */
    class PanicStateMachine {
        @Volatile
        private var state: PanicState = PanicState.DISARMED
        private var armedAtMs: Long = 0L
        private var armedUntilMs: Long = 0L
        private var armedDurationMs: Long = 0L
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
        fun isSettingsLaunchAllowed(): Boolean = isSettingsLaunchAllowed(state)

        @Synchronized
        fun armedUntilMs(): Long = armedUntilMs

        @Synchronized
        fun armedDurationMs(): Long = armedDurationMs

        @Synchronized
        fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
            state == PanicState.ARMED && isTimedPanicExpired(armedUntilMs, nowMs)

        @Synchronized
        fun arm(
            source: ArmSource,
            authorized: Boolean,
            nowMs: Long = System.currentTimeMillis(),
            durationMs: Long = 0L
        ): Boolean {
            if (!authorized) return false
            state = PanicState.ARMED
            if (armedAtMs == 0L) armedAtMs = nowMs
            if (durationMs > 0L) {
                armedDurationMs = durationMs
                armedUntilMs = nowMs + durationMs
            } else {
                armedDurationMs = 0L
                armedUntilMs = 0L
            }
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
            armedUntilMs = 0L
            armedDurationMs = 0L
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
            failedPinAttempts = failedPinAttempts,
            armedUntilMs = armedUntilMs,
            armedDurationMs = armedDurationMs
        )
    }
}
