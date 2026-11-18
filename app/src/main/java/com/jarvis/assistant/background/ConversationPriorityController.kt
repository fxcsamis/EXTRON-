package com.jarvis.assistant.background

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Enforces ARKITAK's strict real-time priority hierarchy across live voice, typed commands,
 * context reasoning, response generation, and audio playback:
 *
 * 1. Owner live voice input
 * 2. Owner latest command / instruction
 * 3. Context understanding / processing
 * 4. Response generation
 * 5. TTS / Audio playback
 *
 * Any higher-priority event immediately preempts lower-priority playback/generation and
 * advances a monotonic [turnGeneration] so stale chunks from interrupted turns are discarded.
 */
class ConversationPriorityController {

    enum class PriorityLevel(val rank: Int) {
        OWNER_LIVE_VOICE(1),
        OWNER_LATEST_COMMAND(2),
        CONTEXT_PROCESSING(3),
        RESPONSE_GENERATION(4),
        TTS_AUDIO_PLAYBACK(5),
        IDLE(99)
    }

    enum class PlaybackKind {
        NONE,
        PCM_STREAM,
        TTS
    }

    private val lock = Any()
    private val turnGeneration = AtomicLong(1L)
    private val outputSuppressed = AtomicBoolean(false)
    private val activeLevelRef = AtomicReference(PriorityLevel.IDLE)
    private val activePlaybackRef = AtomicReference(PlaybackKind.NONE)
    private val preemptCounter = AtomicLong(0L)
    private val lastPreemptReasonRef = AtomicReference("")
    private val lastPreemptAtRef = AtomicLong(0L)

    fun currentGeneration(): Long = turnGeneration.get()

    fun isOutputSuppressed(): Boolean = outputSuppressed.get()

    fun activeLevel(): PriorityLevel = activeLevelRef.get()

    fun activePlayback(): PlaybackKind = activePlaybackRef.get()

    fun preemptCount(): Long = preemptCounter.get()

    fun lastPreemptReason(): String = lastPreemptReasonRef.get()

    fun lastPreemptAtMs(): Long = lastPreemptAtRef.get()

    /**
     * Priority 1: Owner starts speaking live voice (especially over active ARKITAK speech).
     * Immediately invalidates older generations and suppresses any stale in-flight audio/text
     * until the interrupting utterance finishes or server confirms interruption.
     */
    fun preemptByOwnerVoice(reason: String = "owner_voice_barge_in"): Long = synchronized(lock) {
        val nextGen = turnGeneration.incrementAndGet()
        outputSuppressed.set(true)
        activeLevelRef.set(PriorityLevel.OWNER_LIVE_VOICE)
        activePlaybackRef.set(PlaybackKind.NONE)
        preemptCounter.incrementAndGet()
        lastPreemptReasonRef.set(reason)
        lastPreemptAtRef.set(System.currentTimeMillis())
        nextGen
    }

    /**
     * Priority 2: Owner delivers a fresh typed command or recognized instruction that supersedes
     * previous output. Invalidates older generations and unlocks output for the new generation.
     */
    fun preemptByOwnerCommand(reason: String = "owner_latest_command"): Long = synchronized(lock) {
        val nextGen = turnGeneration.incrementAndGet()
        outputSuppressed.set(false)
        activeLevelRef.set(PriorityLevel.OWNER_LATEST_COMMAND)
        activePlaybackRef.set(PlaybackKind.NONE)
        preemptCounter.incrementAndGet()
        lastPreemptReasonRef.set(reason)
        lastPreemptAtRef.set(System.currentTimeMillis())
        nextGen
    }

    /**
     * Transitions from Priority 1 (live voice capture) into Priority 3 (context understanding)
     * once the owner finishes their complete interrupting utterance.
     */
    fun onVoiceUtteranceCompleteForResponse(): Long = synchronized(lock) {
        outputSuppressed.set(false)
        activeLevelRef.set(PriorityLevel.CONTEXT_PROCESSING)
        turnGeneration.get()
    }

    /**
     * Server confirmed interruption over the ordered WebSocket stream, meaning any trailing
     * pre-interrupt chunks are behind us. Clears local suppression for the active generation.
     */
    fun onServerInterrupted(): Long = synchronized(lock) {
        outputSuppressed.set(false)
        if (activeLevelRef.get() != PriorityLevel.OWNER_LIVE_VOICE) {
            activeLevelRef.set(PriorityLevel.IDLE)
        }
        activePlaybackRef.set(PlaybackKind.NONE)
        turnGeneration.get()
    }

    fun markContextProcessing(generation: Long = turnGeneration.get()): Boolean = synchronized(lock) {
        if (generation != turnGeneration.get() || outputSuppressed.get()) return@synchronized false
        activeLevelRef.set(PriorityLevel.CONTEXT_PROCESSING)
        true
    }

    fun markResponseGeneration(generation: Long = turnGeneration.get()): Boolean = synchronized(lock) {
        if (!shouldAcceptResponseOutputLocked(generation)) return@synchronized false
        activeLevelRef.set(PriorityLevel.RESPONSE_GENERATION)
        true
    }

    /**
     * Priority 5: Acquires the exclusive playback slot (PCM or TTS) ONLY if [generation] is still
     * current and not suppressed by higher-priority owner voice/command input.
     */
    fun beginPlayback(
        kind: PlaybackKind,
        generation: Long = turnGeneration.get()
    ): Boolean = synchronized(lock) {
        if (kind == PlaybackKind.NONE || !shouldAcceptResponseOutputLocked(generation)) {
            return@synchronized false
        }
        activePlaybackRef.set(kind)
        activeLevelRef.set(PriorityLevel.TTS_AUDIO_PLAYBACK)
        true
    }

    fun finishPlayback(generation: Long = turnGeneration.get()) = synchronized(lock) {
        if (generation == turnGeneration.get()) {
            activePlaybackRef.set(PlaybackKind.NONE)
            if (activeLevelRef.get() == PriorityLevel.TTS_AUDIO_PLAYBACK) {
                activeLevelRef.set(PriorityLevel.IDLE)
            }
        }
    }

    fun shouldAcceptResponseOutput(generation: Long): Boolean = synchronized(lock) {
        shouldAcceptResponseOutputLocked(generation)
    }

    fun shouldAcceptResponseForActiveTurn(): Boolean = synchronized(lock) {
        !outputSuppressed.get()
    }

    fun reset() = synchronized(lock) {
        turnGeneration.incrementAndGet()
        outputSuppressed.set(false)
        activeLevelRef.set(PriorityLevel.IDLE)
        activePlaybackRef.set(PlaybackKind.NONE)
    }

    private fun shouldAcceptResponseOutputLocked(generation: Long): Boolean =
        generation == turnGeneration.get() && !outputSuppressed.get()
}
