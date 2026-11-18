package com.jarvis.assistant.background

import com.jarvis.assistant.background.ConversationPriorityController.PlaybackKind
import com.jarvis.assistant.background.ConversationPriorityController.PriorityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationPriorityControllerTest {

    @Test
    fun strictPriorityRanking_matchesMandatedOrder() {
        assertEquals(1, PriorityLevel.OWNER_LIVE_VOICE.rank)
        assertEquals(2, PriorityLevel.OWNER_LATEST_COMMAND.rank)
        assertEquals(3, PriorityLevel.CONTEXT_PROCESSING.rank)
        assertEquals(4, PriorityLevel.RESPONSE_GENERATION.rank)
        assertEquals(5, PriorityLevel.TTS_AUDIO_PLAYBACK.rank)

        assertTrue(PriorityLevel.OWNER_LIVE_VOICE.rank < PriorityLevel.OWNER_LATEST_COMMAND.rank)
        assertTrue(PriorityLevel.OWNER_LATEST_COMMAND.rank < PriorityLevel.CONTEXT_PROCESSING.rank)
        assertTrue(PriorityLevel.CONTEXT_PROCESSING.rank < PriorityLevel.RESPONSE_GENERATION.rank)
        assertTrue(PriorityLevel.RESPONSE_GENERATION.rank < PriorityLevel.TTS_AUDIO_PLAYBACK.rank)
    }

    @Test
    fun ownerVoiceBargeIn_preemptsActivePlaybackAndRejectsStaleChunksUntilNewUtteranceCompletes() {
        val controller = ConversationPriorityController()
        val gen1 = controller.currentGeneration()

        assertTrue(controller.markContextProcessing(gen1))
        assertTrue(controller.markResponseGeneration(gen1))
        assertTrue(controller.beginPlayback(PlaybackKind.PCM_STREAM, gen1))
        assertEquals(PriorityLevel.TTS_AUDIO_PLAYBACK, controller.activeLevel())
        assertEquals(PlaybackKind.PCM_STREAM, controller.activePlayback())

        // Owner speaks while ARKITAK is actively talking -> Priority 1 preemption
        val gen2 = controller.preemptByOwnerVoice("voice_barge_in")
        assertTrue(gen2 > gen1)
        assertEquals(PriorityLevel.OWNER_LIVE_VOICE, controller.activeLevel())
        assertEquals(PlaybackKind.NONE, controller.activePlayback())
        assertTrue(controller.isOutputSuppressed())

        // Any lingering audio/text from gen1 OR premature output while owner is still speaking must be rejected
        assertFalse(controller.shouldAcceptResponseOutput(gen1))
        assertFalse(controller.shouldAcceptResponseOutput(gen2))
        assertFalse(controller.shouldAcceptResponseForActiveTurn())
        assertFalse(controller.beginPlayback(PlaybackKind.TTS, gen1))
        assertFalse(controller.beginPlayback(PlaybackKind.PCM_STREAM, gen2))

        // Owner completes new interrupting sentence -> lifts suppression for gen2 ONLY; gen1 remains dead forever
        val readyGen = controller.onVoiceUtteranceCompleteForResponse()
        assertEquals(gen2, readyGen)
        assertFalse(controller.isOutputSuppressed())
        assertEquals(PriorityLevel.CONTEXT_PROCESSING, controller.activeLevel())

        assertFalse("Old interrupted generation must NEVER replay", controller.shouldAcceptResponseOutput(gen1))
        assertTrue(controller.shouldAcceptResponseOutput(gen2))
        assertTrue(controller.beginPlayback(PlaybackKind.PCM_STREAM, gen2))
        assertEquals(PriorityLevel.TTS_AUDIO_PLAYBACK, controller.activeLevel())
    }

    @Test
    fun rapidSequentialCommands_invalidateAllPreviousGenerationsWithoutOverlap() {
        val controller = ConversationPriorityController()
        val cmd1Gen = controller.preemptByOwnerCommand("cmd1")
        assertTrue(controller.beginPlayback(PlaybackKind.TTS, cmd1Gen))

        // Rapid second command supersedes first immediately
        val cmd2Gen = controller.preemptByOwnerCommand("cmd2")
        assertTrue(cmd2Gen > cmd1Gen)
        assertEquals(PriorityLevel.OWNER_LATEST_COMMAND, controller.activeLevel())
        assertEquals(PlaybackKind.NONE, controller.activePlayback())
        assertFalse(controller.shouldAcceptResponseOutput(cmd1Gen))
        assertFalse(controller.beginPlayback(PlaybackKind.PCM_STREAM, cmd1Gen))
        assertTrue(controller.shouldAcceptResponseOutput(cmd2Gen))

        // Voice interruption during cmd2 generation cancels cmd2 cleanly
        val voiceGen = controller.preemptByOwnerVoice("owner_interrupt")
        assertTrue(voiceGen > cmd2Gen)
        assertFalse(controller.shouldAcceptResponseOutput(cmd1Gen))
        assertFalse(controller.shouldAcceptResponseOutput(cmd2Gen))

        // Server interrupt acknowledgement unlocks voiceGen when ordered WebSocket finishes interrupt
        controller.onServerInterrupted()
        assertFalse(controller.shouldAcceptResponseOutput(cmd1Gen))
        assertFalse(controller.shouldAcceptResponseOutput(cmd2Gen))
        assertTrue(controller.shouldAcceptResponseOutput(voiceGen))
        assertEquals(3L, controller.preemptCount())
    }
}
