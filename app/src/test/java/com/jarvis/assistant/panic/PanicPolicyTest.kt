package com.jarvis.assistant.panic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PanicPolicyTest {

    @Test
    fun allowlistRequiresExactNonBlankMatch() {
        assertTrue(PanicPolicy.isSenderAllowed("123456789", "123456789"))
        assertTrue(PanicPolicy.isSenderAllowed(" 123456789 ", "123456789"))
        assertFalse(PanicPolicy.isSenderAllowed("999999999", "123456789"))
        assertFalse(PanicPolicy.isSenderAllowed("", "123456789"))
        assertFalse(PanicPolicy.isSenderAllowed("123456789", ""))
        assertFalse(PanicPolicy.isSenderAllowed(null, "123456789"))
    }

    @Test
    fun commandMatchingNormalizesSlashesAndMentions() {
        assertTrue(PanicPolicy.isPanicArmCommand("/panic@ArkitakBot"))
        assertTrue(PanicPolicy.isPanicArmCommand("panic on"))
        assertTrue(PanicPolicy.isPanicDisarmCommand("/disarm@ArkitakBot"))
        assertTrue(PanicPolicy.isPanicDisarmCommand("panic off"))
        assertFalse(PanicPolicy.isPanicArmCommand("hello panic"))
        assertFalse(PanicPolicy.isPanicDisarmCommand("disable something"))
    }

    @Test
    fun stateMachineSupportsAllThreeDisarmPathsAndRejectsUnauthorized() {
        val sm = PanicPolicy.PanicStateMachine()
        assertEquals(PanicState.DISARMED, sm.currentState())

        // Unauthorized arm rejected
        assertFalse(sm.arm(ArmSource.TELEGRAM_OWNER, authorized = false, nowMs = 100L))
        assertEquals(PanicState.DISARMED, sm.currentState())

        // Authorized arm succeeds
        assertTrue(sm.arm(ArmSource.TELEGRAM_OWNER, authorized = true, nowMs = 200L))
        assertTrue(sm.isArmed())

        // Unauthorized disarm rejected
        assertFalse(sm.disarm(DisarmSource.TELEGRAM_OWNER, authorized = false, nowMs = 300L))
        assertTrue(sm.isArmed())

        // Path 1: PIN disarm
        sm.recordFailedPin(250L)
        assertTrue(sm.disarm(DisarmSource.PIN, authorized = true, nowMs = 300L))
        assertEquals(PanicState.DISARMED, sm.currentState())
        assertEquals(0, sm.snapshot().failedPinAttempts)
        assertEquals(DisarmSource.PIN, sm.snapshot().lastDisarmSource)

        // Path 2: STRICT_OWNER_VOICE disarm
        assertTrue(sm.arm(ArmSource.LOCAL_OWNER, authorized = true, nowMs = 400L))
        assertTrue(sm.disarm(DisarmSource.STRICT_OWNER_VOICE, authorized = true, nowMs = 500L))
        assertEquals(PanicState.DISARMED, sm.currentState())
        assertEquals(DisarmSource.STRICT_OWNER_VOICE, sm.snapshot().lastDisarmSource)

        // Path 3: TELEGRAM_OWNER disarm
        assertTrue(sm.arm(ArmSource.TELEGRAM_OWNER, authorized = true, nowMs = 600L))
        assertTrue(sm.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true, nowMs = 700L))
        assertEquals(PanicState.DISARMED, sm.currentState())
        assertEquals(DisarmSource.TELEGRAM_OWNER, sm.snapshot().lastDisarmSource)
    }

    @Test
    fun pinHashingAndVerificationWorkAndCooldownNeverPermanentlyLocksOut() {
        val salt = PanicPolicy.generateSalt()
        val hash = PanicPolicy.hashPin("7391", salt)

        assertTrue(PanicPolicy.verifyPin("7391", hash, salt))
        assertFalse(PanicPolicy.verifyPin("7392", hash, salt))
        assertFalse(PanicPolicy.verifyPin("", hash, salt))
        assertFalse(PanicPolicy.verifyPin("12", hash, salt))
        assertNotEquals(hash, PanicPolicy.hashPin("7391", PanicPolicy.generateSalt()))

        // Mixed character passwords (4-32 non-space chars) are also supported alongside numeric PINs
        val pwSalt = PanicPolicy.generateSalt()
        val pwHash = PanicPolicy.hashPin("Arkitak@2026", pwSalt)
        assertTrue(PanicPolicy.verifyPin("Arkitak@2026", pwHash, pwSalt))
        assertFalse(PanicPolicy.isValidPinFormat("ab cd"))
        assertFalse(PanicPolicy.isValidPinFormat("12"))

        // Every 5 failed attempts locks PIN option for 30 minutes (then resets cleanly after 30 minutes)
        val lockoutMs = PanicPolicy.PIN_LOCKOUT_DURATION_MS
        assertEquals(30L * 60_000L, lockoutMs)
        assertEquals(0L, PanicPolicy.cooldownRemainingMs(4, 1_000L, 1_100L))
        assertEquals(lockoutMs - 1_000L, PanicPolicy.cooldownRemainingMs(5, 1_000L, 2_000L))
        assertEquals(0L, PanicPolicy.cooldownRemainingMs(5, 1_000L, 1_000L + lockoutMs))
        assertEquals(0L, PanicPolicy.cooldownRemainingMs(6, 1_000L, 2_000L))
        assertEquals(lockoutMs - 1_000L, PanicPolicy.cooldownRemainingMs(10, 1_000L, 2_000L))
        assertEquals(0L, PanicPolicy.cooldownRemainingMs(10, 1_000L, 1_000L + lockoutMs))
    }

    @Test
    fun strictVoiceDisarmEnforcesStrictThresholdAndEnrolledProfile() {
        assertTrue(
            PanicPolicy.isStrictVoiceMatch(
                hasProfile = true,
                hasExtractedVector = true,
                distance = 0.58f,
                effectiveThreshold = 0.70f,
                ageMs = 1_000L
            )
        )
        // Borderline default-pass (0.66f > 0.62f) must FAIL strict voice disarm
        assertFalse(
            PanicPolicy.isStrictVoiceMatch(
                hasProfile = true,
                hasExtractedVector = true,
                distance = 0.66f,
                effectiveThreshold = 0.70f,
                ageMs = 1_000L
            )
        )
        // Missing profile must NEVER unlock panic mode via voice
        assertFalse(
            PanicPolicy.isStrictVoiceMatch(
                hasProfile = false,
                hasExtractedVector = true,
                distance = 0.10f,
                effectiveThreshold = 0.70f,
                ageMs = 0L
            )
        )
        // Expired sample rejected
        assertFalse(
            PanicPolicy.isStrictVoiceMatch(
                hasProfile = true,
                hasExtractedVector = true,
                distance = 0.45f,
                effectiveThreshold = 0.70f,
                ageMs = 16_000L
            )
        )
    }

    @Test
    fun emergencyDialerAllowedAndNonEmergencyBlocked() {
        assertTrue(PanicPolicy.isEmergencyPackageOrAction("com.android.phone"))
        assertTrue(PanicPolicy.isEmergencyPackageOrAction("com.android.server.telecom"))
        assertTrue(PanicPolicy.isEmergencyPackageOrAction("com.google.android.dialer"))
        assertTrue(PanicPolicy.isEmergencyPackageOrAction("com.android.emergency"))
        assertTrue(PanicPolicy.isEmergencyPackageOrAction("com.oem.phone", "com.oem.EmergencyDialerActivity"))
        assertTrue(PanicPolicy.isEmergencyPackageOrAction(null, null, "android.intent.action.DIAL"))

        assertFalse(PanicPolicy.isEmergencyPackageOrAction("com.android.settings"))
        assertFalse(PanicPolicy.isEmergencyPackageOrAction("com.android.systemui"))
        assertFalse(PanicPolicy.isEmergencyPackageOrAction("com.google.android.apps.nexuslauncher"))

        val sm = PanicPolicy.PanicStateMachine()
        sm.arm(ArmSource.TELEGRAM_OWNER, authorized = true, nowMs = 100L)
        sm.allowEmergencyWindow(nowMs = 1_000L, durationMs = 10_000L)
        assertTrue(sm.isEmergencyWindowActive(nowMs = 1_500L))
        assertFalse(sm.clearEmergencyWindowIfSettled(nowMs = 1_500L))
        assertTrue(sm.isEmergencyWindowActive(nowMs = 1_500L))
        assertTrue(sm.clearEmergencyWindowIfSettled(nowMs = 3_500L))
        assertFalse(sm.isEmergencyWindowActive(nowMs = 3_500L))
    }

    @Test
    fun panicTelemetryStripsHardwareAndSimIdentifiers() {
        val raw = mapOf(
            "battery" to "78%",
            "network" to "Wi-Fi",
            "imei" to "123456789012345",
            "imsi" to "999999",
            "sim_serial" to "8901234",
            "phone_number" to "+8801700000000",
            "android_id" to "abcd1234"
        )
        val clean = PanicPolicy.sanitizeTelemetryMap(raw)
        assertEquals(setOf("battery", "network"), clean.keys)

        val formatted = PanicPolicy.formatPanicStatusText(
            batteryPct = 78,
            charging = false,
            networkStatus = "Wi-Fi",
            screenLocked = true,
            lastLocationLine = "Last known location: https://maps.google.com/?q=23.81,90.41",
            timestampText = "2026-11-14 10:00:00"
        )
        assertTrue(formatted.contains("PANIC MODE ACTIVATED"))
        assertTrue(formatted.contains("Battery: 78%"))
        assertTrue(formatted.contains("Network: Wi-Fi"))
        assertFalse(formatted.lowercase().contains("imei"))
        assertFalse(formatted.lowercase().contains("imsi"))
    }

    @Test
    fun telegramPanicSession_confirmsExistingPinOrSetsTempPinWithoutEchoing() {
        val t0 = 1_000_000L
        // 1. Existing PIN -> asks yes/no, "yes" arms with existing PIN
        val (s1, d1) = PanicPolicy.stepTelegramPanicCommand(
            session = TelegramPanicSession(),
            hasExistingPin = true,
            rawInput = "panic",
            nowMs = t0
        )
        assertEquals(TelegramPanicPromptStage.AWAITING_USE_EXISTING_YN, s1.stage)
        assertTrue(d1 is TelegramPanicDecision.AskUseExistingPin)

        val (s2, d2) = PanicPolicy.stepTelegramPanicCommand(s1, hasExistingPin = true, rawInput = "yes", nowMs = t0 + 1_000L)
        assertEquals(TelegramPanicPromptStage.IDLE, s2.stage)
        assertTrue(d2 is TelegramPanicDecision.ArmWithExistingPin)

        // 2. Existing PIN -> "no" prompts for temp PIN, "set pin 4821" saves temp PIN
        val (s3, d3) = PanicPolicy.stepTelegramPanicCommand(s1, hasExistingPin = true, rawInput = "no", nowMs = t0 + 2_000L)
        assertEquals(TelegramPanicPromptStage.AWAITING_NEW_PIN, s3.stage)
        assertTrue(d3 is TelegramPanicDecision.PromptForTempPin)
        assertFalse((d3 as TelegramPanicDecision.PromptForTempPin).noExistingPin)

        val (s4, d4) = PanicPolicy.stepTelegramPanicCommand(s3, hasExistingPin = true, rawInput = "set pin 4821", nowMs = t0 + 3_000L)
        assertEquals(TelegramPanicPromptStage.IDLE, s4.stage)
        assertTrue(d4 is TelegramPanicDecision.SaveTempPinAndArm)
        assertEquals("4821", (d4 as TelegramPanicDecision.SaveTempPinAndArm).newPin)

        // 3. No existing PIN -> prompts immediately for temporary session PIN, rejects non-digit format
        val (s5, d5) = PanicPolicy.stepTelegramPanicCommand(
            session = TelegramPanicSession(),
            hasExistingPin = false,
            rawInput = "panic 10",
            nowMs = t0
        )
        assertEquals(TelegramPanicPromptStage.AWAITING_NEW_PIN, s5.stage)
        assertEquals(10L * 60_000L, s5.requestedDurationMs)
        assertTrue(d5 is TelegramPanicDecision.PromptForTempPin)
        assertTrue((d5 as TelegramPanicDecision.PromptForTempPin).noExistingPin)

        val (s6, d6) = PanicPolicy.stepTelegramPanicCommand(s5, hasExistingPin = false, rawInput = "12", nowMs = t0 + 1_000L)
        assertEquals(TelegramPanicPromptStage.AWAITING_NEW_PIN, s6.stage)
        assertEquals(TelegramPanicDecision.InvalidPinFormat, d6)
    }

    @Test
    fun timedPanicParsing_andExpiryWorkAccurately() {
        assertEquals(DurationParseResult.Indefinite, PanicPolicy.parsePanicDurationResult("panic"))
        assertEquals(DurationParseResult.Timed(10L * 60_000L), PanicPolicy.parsePanicDurationResult("panic 10"))
        assertEquals(DurationParseResult.Timed(10L * 60_000L), PanicPolicy.parsePanicDurationResult("panic mode on for 10 minutes"))
        assertEquals(DurationParseResult.Timed(2L * 3600_000L), PanicPolicy.parsePanicDurationResult("panic for 2 hours"))
        assertTrue(PanicPolicy.isPanicArmCommand("panic mode on for 10 minutes"))
        assertTrue(PanicPolicy.isPanicArmCommand("panic 15m"))
        assertTrue(PanicPolicy.parsePanicDurationResult("panic 0") is DurationParseResult.Invalid)

        assertFalse(PanicPolicy.isTimedPanicExpired(0L, 9_999_999L))
        assertFalse(PanicPolicy.isTimedPanicExpired(20_000L, 19_999L))
        assertTrue(PanicPolicy.isTimedPanicExpired(20_000L, 20_000L))
        assertEquals("10 minutes", PanicPolicy.formatDurationLabel(10L * 60_000L))
        assertEquals("2 hours", PanicPolicy.formatDurationLabel(2L * 3600_000L))

        val sm = PanicPolicy.PanicStateMachine()
        assertTrue(sm.arm(ArmSource.LOCAL_OWNER, authorized = true, nowMs = 1_000L, durationMs = 60_000L))
        assertFalse(sm.isExpired(60_999L))
        assertTrue(sm.isExpired(61_000L))
        assertTrue(sm.disarm(DisarmSource.TIMER_EXPIRED, authorized = true, nowMs = 61_000L))
        assertEquals(DisarmSource.TIMER_EXPIRED, sm.snapshot().lastDisarmSource)
    }

    @Test
    fun smsPanicPassword_verifiesRateLimitsAndFormatsCompactReply() {
        val salt = PanicPolicy.generateSalt()
        val hash = PanicPolicy.hashSmsPassword("Falcon#9921", salt)

        assertTrue(PanicPolicy.verifySmsPassword("  falcon#9921  ", hash, salt))
        assertFalse(PanicPolicy.verifySmsPassword("Falcon#9922", hash, salt))
        assertTrue(PanicPolicy.isWeakSmsPanicPassword("123456"))
        assertTrue(PanicPolicy.isWeakSmsPanicPassword("short"))
        assertFalse(PanicPolicy.isWeakSmsPanicPassword("Falcon#9921"))

        assertTrue(PanicPolicy.isSmsTriggerRateLimited(lastTriggerAtMs = 10_000L, nowMs = 69_999L))
        assertFalse(PanicPolicy.isSmsTriggerRateLimited(lastTriggerAtMs = 10_000L, nowMs = 70_000L))
        assertFalse(PanicPolicy.isSmsTriggerRateLimited(lastTriggerAtMs = 0L, nowMs = 70_000L))

        val reply = PanicPolicy.formatOfflineSmsLocationReply(
            lat = 23.810331,
            lon = 90.412521,
            accuracyMeters = 12.4f,
            batteryPct = 54,
            timestampText = "2026-11-14 21:00"
        )
        assertTrue(reply.contains("ARKITAK PANIC ON"))
        assertTrue(reply.contains("23.810331,90.412521"))
        assertTrue(reply.contains("Batt: 54%"))
        assertFalse(reply.lowercase().contains("imei"))
        assertFalse(reply.lowercase().contains("imsi"))
    }

    @Test
    fun settingsLaunchAllowed_isFalseWhileArmedAndTrueWhenDisarmed() {
        assertTrue(PanicPolicy.isSettingsLaunchAllowed(PanicState.DISARMED))
        assertFalse(PanicPolicy.isSettingsLaunchAllowed(PanicState.ARMED))

        val sm = PanicPolicy.PanicStateMachine()
        assertTrue(sm.isSettingsLaunchAllowed())

        for (source in ArmSource.values()) {
            assertTrue(sm.arm(source, authorized = true, nowMs = 1_000L))
            assertFalse("Settings must be blocked when ARMED via $source", sm.isSettingsLaunchAllowed())
            assertTrue(sm.disarm(DisarmSource.PIN, authorized = true, nowMs = 2_000L))
            assertTrue("Settings must be allowed after DISARM", sm.isSettingsLaunchAllowed())
        }
    }
}
