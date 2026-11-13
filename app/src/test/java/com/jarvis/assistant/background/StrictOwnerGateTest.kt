package com.jarvis.assistant.background

import com.jarvis.assistant.audio.OwnerVoiceManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictOwnerGateTest {

    private val strict = OwnerVoiceManager.STRICT_THRESHOLD // 0.62f

    @Test
    fun expiresAfterThirtySeconds() {
        assertFalse(
            JarvisConversationService.strictOwnerAllowed(
                distance = 0.40f,
                threshold = 0.70f,
                strictConstant = strict,
                ageMs = 30_001L,
                unlocked = true,
                voiceOnly = false
            )
        )
    }

    @Test
    fun allowsWhenWithinMinOfThresholdAndStrictConstant() {
        assertTrue(
            JarvisConversationService.strictOwnerAllowed(
                distance = 0.58f,
                threshold = 0.70f,
                strictConstant = strict,
                ageMs = 1_000L,
                unlocked = false,
                voiceOnly = true
            )
        )
        // Honors tighter user/calibrated threshold when smaller than STRICT_THRESHOLD
        assertFalse(
            JarvisConversationService.strictOwnerAllowed(
                distance = 0.60f,
                threshold = 0.58f,
                strictConstant = strict,
                ageMs = 1_000L,
                unlocked = false,
                voiceOnly = true
            )
        )
    }

    @Test
    fun voiceOnlyToolsFailAboveStrictLimitEvenWhenUnlocked() {
        assertFalse(
            JarvisConversationService.strictOwnerAllowed(
                distance = 0.66f,
                threshold = 0.70f,
                strictConstant = strict,
                ageMs = 1_000L,
                unlocked = true,
                voiceOnly = true
            )
        )
    }

    @Test
    fun nonVoiceOnlyStrictToolsAllowUnlockedFallback() {
        assertTrue(
            JarvisConversationService.strictOwnerAllowed(
                distance = 0.66f,
                threshold = 0.70f,
                strictConstant = strict,
                ageMs = 1_000L,
                unlocked = true,
                voiceOnly = false
            )
        )
        assertFalse(
            JarvisConversationService.strictOwnerAllowed(
                distance = 0.66f,
                threshold = 0.70f,
                strictConstant = strict,
                ageMs = 1_000L,
                unlocked = false,
                voiceOnly = false
            )
        )
    }
}
