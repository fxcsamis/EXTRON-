package com.jarvis.assistant.audio

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Real-time software noise cancellation & adaptive speech-band noise gate for 16 kHz 16-bit mono PCM.
 *
 * Designed specifically to stop background fan/traffic/chatter noise from triggering false VAD starts,
 * false barge-ins, or mid-sentence cutoffs while keeping spoken voice completely natural and undistorted.
 */
class AdaptiveNoiseSuppressor(
    private val sampleRate: Int = AudioRecorder.SAMPLE_RATE
) {
    data class ProcessedFrame(
        val pcm: ByteArray,
        val frequencyData: AudioFrequencyData,
        val isSpeechActive: Boolean,
        val gain: Float,
        val noiseFloorRms: Float
    )

    companion object {
        // ~95 Hz first-order high-pass filter at 16 kHz: strips wind, fan drone, table thumps, and DC offset.
        private const val HPF_ALPHA = 0.963f
        private const val INITIAL_NOISE_FLOOR_RMS = 160f
        private const val MIN_NOISE_FLOOR_RMS = 50f
        private const val MAX_NOISE_FLOOR_RMS = 620f
        private const val SUPPRESSED_GAIN = 0.04f // -28 dB background noise attenuation
        private const val HANGOVER_FRAMES = 28    // 28 * 20ms = 560ms hangover for natural inter-word gaps
    }

    @Volatile
    var enabled: Boolean = true

    private var prevInputSample = 0f
    private var prevHpfSample = 0f
    private var noiseFloorRms = INITIAL_NOISE_FLOOR_RMS
    private var currentGain = 1.0f
    private var isGateOpen = false
    private var hangoverRemaining = 0

    @Synchronized
    fun reset() {
        prevInputSample = 0f
        prevHpfSample = 0f
        noiseFloorRms = INITIAL_NOISE_FLOOR_RMS
        currentGain = 1.0f
        isGateOpen = false
        hangoverRemaining = 0
    }

    /**
     * Processes a 16-bit little-endian mono PCM buffer.
     * Always returns a clean copy safe for downstream transmission/buffering.
     */
    @Synchronized
    fun process(input: ByteArray, length: Int = input.size): ProcessedFrame {
        if (length <= 1) {
            return ProcessedFrame(
                pcm = ByteArray(0),
                frequencyData = AudioFrequencyData(),
                isSpeechActive = false,
                gain = 0f,
                noiseFloorRms = noiseFloorRms
            )
        }
        val safeLen = length.coerceAtMost(input.size) and 0x7FFFFFFE // even byte count for 16-bit PCM
        if (safeLen <= 0) {
            return ProcessedFrame(ByteArray(0), AudioFrequencyData(), false, 0f, noiseFloorRms)
        }

        if (!enabled) {
            val copy = input.copyOf(safeLen)
            val freq = AudioUtils.analyzeFrequency(copy, safeLen, sampleRate)
            return ProcessedFrame(
                pcm = copy,
                frequencyData = freq,
                isSpeechActive = freq.amplitude > 0.05f,
                gain = 1.0f,
                noiseFloorRms = noiseFloorRms
            )
        }

        val sampleCount = safeLen / 2
        val hpfSamples = FloatArray(sampleCount)
        val hpfBytes = ByteArray(safeLen)
        var sumSquares = 0.0

        var inPrev = prevInputSample
        var hpPrev = prevHpfSample

        var bi = 0
        for (idx in 0 until sampleCount) {
            val low = input[bi].toInt() and 0xFF
            val high = input[bi + 1].toInt()
            val x = ((high shl 8) or low).toFloat()

            // First-order DC + low-frequency rumble high-pass filter
            val y = HPF_ALPHA * (hpPrev + x - inPrev)
            inPrev = x
            hpPrev = y

            val clamped = y.coerceIn(-32768f, 32767f)
            hpfSamples[idx] = clamped
            sumSquares += (clamped * clamped).toDouble()

            val sInt = clamped.roundToInt()
            hpfBytes[bi] = (sInt and 0xFF).toByte()
            hpfBytes[bi + 1] = ((sInt ushr 8) and 0xFF).toByte()
            bi += 2
        }
        prevInputSample = inPrev
        prevHpfSample = hpPrev

        val frameRms = sqrt(sumSquares / sampleCount).toFloat()
        val rawFreq = AudioUtils.analyzeFrequency(hpfBytes, safeLen, sampleRate)

        // Human voice occupies 80-1600 Hz ZCR range with meaningful mid-band formant energy.
        val hasVocalFormants = (rawFreq.mid >= 0.020f && rawFreq.mid >= rawFreq.bass * 0.45f) ||
            (rawFreq.pitchHz in 115f..1500f && rawFreq.amplitude >= 0.06f && rawFreq.mid >= rawFreq.bass * 0.40f)
        val strongDirectSpeech = frameRms > maxOf(340f, noiseFloorRms * 2.8f)

        val openThreshold = maxOf(190f, noiseFloorRms * 2.25f)
        val holdThreshold = maxOf(130f, noiseFloorRms * 1.60f)

        val frameHasSpeech = if (!isGateOpen) {
            frameRms > openThreshold && (hasVocalFormants || strongDirectSpeech)
        } else {
            frameRms > holdThreshold || (hasVocalFormants && frameRms > noiseFloorRms * 1.35f)
        }

        if (frameHasSpeech) {
            isGateOpen = true
            hangoverRemaining = HANGOVER_FRAMES
        } else if (hangoverRemaining > 0) {
            hangoverRemaining--
            isGateOpen = true
        } else {
            isGateOpen = false
        }

        // Track ambient noise floor ONLY when gate is closed or clearly non-speech so voice never inflates noise floor
        if (!frameHasSpeech && (!isGateOpen || frameRms < noiseFloorRms * 1.8f)) {
            val cappedSample = frameRms.coerceAtMost(MAX_NOISE_FLOOR_RMS)
            noiseFloorRms = if (cappedSample < noiseFloorRms) {
                noiseFloorRms * 0.88f + cappedSample * 0.12f
            } else {
                noiseFloorRms * 0.988f + cappedSample * 0.012f
            }.coerceIn(MIN_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
        }

        // Smooth gain envelope: instant attack (no clipped word starts), gentle release into suppressed floor
        val targetGain = if (isGateOpen) 1.0f else SUPPRESSED_GAIN
        val coeff = if (targetGain > currentGain) 0.72f else 0.24f
        val startGain = currentGain
        currentGain = (currentGain + coeff * (targetGain - currentGain)).coerceIn(SUPPRESSED_GAIN, 1.0f)

        // If gate is fully open at unity gain, avoid an extra sample pass
        if (currentGain >= 0.995f && startGain >= 0.995f) {
            return ProcessedFrame(
                pcm = hpfBytes,
                frequencyData = rawFreq,
                isSpeechActive = isGateOpen,
                gain = 1.0f,
                noiseFloorRms = noiseFloorRms
            )
        }

        val outBytes = ByteArray(safeLen)
        val invCount = 1f / sampleCount
        var outIdx = 0
        for (idx in 0 until sampleCount) {
            // Linearly interpolate gain across the 20ms frame to eliminate step clicks
            val t = idx * invCount
            val sampleGain = startGain + (currentGain - startGain) * t
            val scaled = (hpfSamples[idx] * sampleGain).roundToInt().coerceIn(-32768, 32767)
            outBytes[outIdx] = (scaled and 0xFF).toByte()
            outBytes[outIdx + 1] = ((scaled ushr 8) and 0xFF).toByte()
            outIdx += 2
        }

        val cleanFreq = AudioUtils.analyzeFrequency(outBytes, safeLen, sampleRate)
        return ProcessedFrame(
            pcm = outBytes,
            frequencyData = cleanFreq,
            isSpeechActive = isGateOpen,
            gain = currentGain,
            noiseFloorRms = noiseFloorRms
        )
    }
}
