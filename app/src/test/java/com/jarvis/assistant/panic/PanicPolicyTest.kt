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

        // Cooldown bounded: 0 before 5 fails, 5s for 5-9, 15s for >=10, then expires to 0s (never permanent)
        assertEquals(0L, PanicPolicy.cooldownRemainingMs(4, 1_000L, 1_100L))
        assertEquals(4_000L, PanicPolicy.cooldownRemainingMs(5, 1_000L, 2_000L))
        assertEquals(0L, PanicPolicy.cooldownRemainingMs(5, 1_000L, 6_000L))
        assertEquals(14_000L, PanicPolicy.cooldownRemainingMs(25, 1_000L, 2_000L))
        assertEquals(0L, PanicPolicy.cooldownRemainingMs(25, 1_000L, 16_000L))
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
}
