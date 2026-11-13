package com.jarvis.assistant.background

import com.jarvis.assistant.remote.VoiceAppState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentTaskPolicyTest {

    @Test
    fun silentTaskDisablesAllAudioMicWakeAndOverlayFlags() {
        val flags = SilentTaskPolicy.flagsFor(VoiceAppState.SILENT_TASK)
        assertFalse(flags.micEnabled)
        assertFalse(flags.wakeListenerEnabled)
        assertFalse(flags.geminiAudioOutputEnabled)
        assertFalse(flags.ttsEnabled)
        assertFalse(flags.soundEffectsEnabled)
        assertFalse(flags.overlaysEnabled)
        assertFalse(flags.vibrationEnabled)
        assertFalse(flags.micForegroundServiceRequired)
    }

    @Test
    fun voiceActiveAllowsMicAudioAndOverlays() {
        val flags = SilentTaskPolicy.flagsFor(VoiceAppState.VOICE_ACTIVE)
        assertTrue(flags.micEnabled)
        assertFalse(flags.wakeListenerEnabled)
        assertTrue(flags.geminiAudioOutputEnabled)
        assertTrue(flags.ttsEnabled)
        assertTrue(flags.soundEffectsEnabled)
        assertTrue(flags.overlaysEnabled)
        assertTrue(flags.vibrationEnabled)
        assertTrue(flags.micForegroundServiceRequired)
    }

    @Test
    fun sleepAllowsWakeListenerOnly() {
        val flags = SilentTaskPolicy.flagsFor(VoiceAppState.SLEEP)
        assertFalse(flags.micEnabled)
        assertTrue(flags.wakeListenerEnabled)
        assertFalse(flags.geminiAudioOutputEnabled)
        assertFalse(flags.ttsEnabled)
        assertFalse(flags.soundEffectsEnabled)
        assertTrue(flags.overlaysEnabled)
        assertFalse(flags.vibrationEnabled)
        assertFalse(flags.micForegroundServiceRequired)
    }

    @Test
    fun suppressionAccessorsMirrorActiveFlag() {
        val prev = SilentTaskPolicy.isSilentTaskActive
        try {
            SilentTaskPolicy.isSilentTaskActive = false
            assertFalse(SilentTaskPolicy.isAudioSuppressed())
            assertFalse(SilentTaskPolicy.isOverlaySuppressed())
            assertFalse(SilentTaskPolicy.isMicSuppressed())

            SilentTaskPolicy.isSilentTaskActive = true
            assertTrue(SilentTaskPolicy.isAudioSuppressed())
            assertTrue(SilentTaskPolicy.isOverlaySuppressed())
            assertTrue(SilentTaskPolicy.isMicSuppressed())
        } finally {
            SilentTaskPolicy.isSilentTaskActive = prev
        }
    }
}
