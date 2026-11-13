package com.jarvis.assistant.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerVoiceManagerTest {

    private fun vec(vararg v: Float) = floatArrayOf(*v)

    @Test fun identicalVectorsHaveZeroDistance() =
        assertEquals(0f, OwnerVoiceManager.calculateCosineDistance(vec(1f, 2f, 3f), vec(1f, 2f, 3f)), 1e-5f)

    @Test fun oppositeVectorsAreFarApart() =
        assertEquals(2f, OwnerVoiceManager.calculateCosineDistance(vec(1f, 0f), vec(-1f, 0f)), 1e-5f)

    @Test fun closeDistanceIsOwner() =
        assertEquals(VoiceVerdict.OWNER, OwnerVoiceManager.decide(0.60f, 0.70f, wake = false))

    @Test fun borderlineDistanceIsUnsure() =
        assertEquals(VoiceVerdict.UNSURE, OwnerVoiceManager.decide(0.75f, 0.70f, wake = false))

    @Test fun farDistanceIsStranger() =
        assertEquals(VoiceVerdict.UNKNOWN, OwnerVoiceManager.decide(0.90f, 0.70f, wake = false))

    @Test fun oldBugDistanceNowRejected() {
        // The old code accepted anything below threshold * 1.35 (= 0.945 at the default 0.70): such a voice is a stranger now.
        assertEquals(VoiceVerdict.UNKNOWN, OwnerVoiceManager.decide(0.93f, 0.70f, wake = false))
    }

    @Test fun wakeWordIsMoreTolerant() {
        assertEquals(VoiceVerdict.UNSURE, OwnerVoiceManager.decide(0.75f, 0.70f, wake = false))
        assertEquals(VoiceVerdict.OWNER, OwnerVoiceManager.decide(0.75f, 0.70f, wake = true))
    }

    @Test fun confidentStrangerNeedsClearDistance() {
        val borderline = VoiceMatchResult(false, 0.75f, 0, 0.70f, verdict = VoiceVerdict.UNSURE)
        val far = VoiceMatchResult(false, 0.95f, 0, 0.70f, verdict = VoiceVerdict.UNKNOWN)
        val noVector = VoiceMatchResult(false, 1.0f, 0, 0.70f, hasExtractedVector = false, verdict = VoiceVerdict.UNSURE)
        assertFalse(OwnerVoiceManager.isConfidentStranger(borderline))
        assertTrue(OwnerVoiceManager.isConfidentStranger(far))
        assertFalse(OwnerVoiceManager.isConfidentStranger(noVector))
    }

    @Test fun calibrationNeedsThreeSamples() =
        assertNull(OwnerVoiceManager.calibrate(listOf(vec(1f, 0f), vec(0.9f, 0.1f))))

    @Test fun calibrationStaysInSaneRange() {
        val samples = listOf(vec(1f, 0.1f, 0f), vec(0.9f, 0.2f, 0.1f), vec(1f, 0f, 0.1f), vec(0.95f, 0.15f, 0f))
        val t = OwnerVoiceManager.calibrate(samples)
        assertNotNull(t)
        assertTrue(t!! >= 0.55f && t <= 0.78f)
    }

    @Test fun userChoiceMovesCalibratedThreshold() {
        assertEquals(0.62f, OwnerVoiceManager.combineThreshold(0.62f, 0f), 1e-5f)          // not calibrated: user choice
        assertEquals(0.60f, OwnerVoiceManager.combineThreshold(0.70f, 0.60f), 1e-5f)       // balanced: calibrated as is
        assertEquals(0.68f, OwnerVoiceManager.combineThreshold(0.78f, 0.60f), 1e-5f)       // relaxed: +0.08
    }

    @Test fun thresholdIsClamped() {
        assertEquals(0.85f, OwnerVoiceManager.combineThreshold(0.99f, 0.80f), 1e-5f)
        assertEquals(0.50f, OwnerVoiceManager.combineThreshold(0.40f, 0f), 1e-5f)
    }
}
