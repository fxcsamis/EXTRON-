package com.jarvis.assistant.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class AdaptiveNoiseSuppressorTest {

    private fun generateFrame(
        freqHz: Double,
        amplitude: Double,
        harmonicFreqHz: Double = 0.0,
        harmonicAmp: Double = 0.0,
        sampleRate: Int = AudioRecorder.SAMPLE_RATE,
        samples: Int = 320,
        frameIndex: Int = 0
    ): ByteArray {
        val out = ByteArray(samples * 2)
        val offset = frameIndex * samples
        for (i in 0 until samples) {
            val t = (offset + i).toDouble() / sampleRate
            val v = amplitude * sin(2.0 * PI * freqHz * t) +
                if (harmonicFreqHz > 0.0) harmonicAmp * sin(2.0 * PI * harmonicFreqHz * t) else 0.0
            val s = v.roundToInt().coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun rms(pcm: ByteArray): Float {
        if (pcm.size < 2) return 0f
        var sum = 0.0
        val count = pcm.size / 2
        for (i in 0 until count) {
            val low = pcm[i * 2].toInt() and 0xFF
            val high = pcm[i * 2 + 1].toInt()
            val sample = ((high shl 8) or low).toDouble()
            sum += sample * sample
        }
        return sqrt(sum / count).toFloat()
    }

    @Test
    fun suppressesLowFrequencyFanNoiseAndCapsAdaptiveNoiseFloor() {
        val suppressor = AdaptiveNoiseSuppressor()
        lateinit var lastResult: AdaptiveNoiseSuppressor.ProcessedFrame
        // Feed 40 frames (800ms) of steady 70 Hz fan hum + moderate amplitude
        for (f in 0 until 40) {
            val frame = generateFrame(freqHz = 70.0, amplitude = 240.0, frameIndex = f)
            lastResult = suppressor.process(frame)
        }
        assertFalse("Fan rumble should keep speech gate closed", lastResult.isSpeechActive)
        assertTrue("Gain should attenuate background noise, was=${lastResult.gain}", lastResult.gain <= 0.12f)
        assertTrue("Noise floor must stay safely bounded, was=${lastResult.noiseFloorRms}", lastResult.noiseFloorRms <= 620f)
        assertTrue("Output RMS should be strongly suppressed, was=${rms(lastResult.pcm)}", rms(lastResult.pcm) < 25f)
    }

    @Test
    fun passesSpeechCleanlyAndPreservesShortInterWordPausesWithoutCuttingOff() {
        val suppressor = AdaptiveNoiseSuppressor()
        // Settle initial noise floor on quiet room frames
        for (f in 0 until 15) {
            suppressor.process(generateFrame(freqHz = 70.0, amplitude = 110.0, frameIndex = f))
        }

        // Speak a vowel-rich voice signal (340 Hz fundamental + 680 Hz formant)
        val speechFrame = generateFrame(
            freqHz = 340.0,
            amplitude = 1400.0,
            harmonicFreqHz = 680.0,
            harmonicAmp = 700.0,
            frameIndex = 20
        )
        var speechOut = suppressor.process(speechFrame)
        for (f in 21..24) {
            speechOut = suppressor.process(
                generateFrame(
                    freqHz = 340.0,
                    amplitude = 1400.0,
                    harmonicFreqHz = 680.0,
                    harmonicAmp = 700.0,
                    frameIndex = f
                )
            )
        }
        assertTrue("Speech must open gate immediately", speechOut.isSpeechActive)
        assertTrue("Active speech must pass near unity gain, was=${speechOut.gain}", speechOut.gain >= 0.90f)
        assertTrue("Active speech RMS should stay strong", rms(speechOut.pcm) > 850f)

        // Simulate a 240ms natural breath/pause between words (12 frames < 28 hangover frames)
        var pauseOut = speechOut
        for (f in 25 until 37) {
            pauseOut = suppressor.process(generateFrame(freqHz = 70.0, amplitude = 90.0, frameIndex = f))
        }
        assertTrue("Short inter-word pause must stay open via hangover so ARKITAK doesn't cut off", pauseOut.isSpeechActive)
        assertEquals(1.0f, pauseOut.gain, 0.05f)
    }

    @Test
    fun disabledBypassReturnsOriginalAudioWithoutAttenuation() {
        val suppressor = AdaptiveNoiseSuppressor().apply { enabled = false }
        val input = generateFrame(freqHz = 70.0, amplitude = 240.0, frameIndex = 0)
        val out = suppressor.process(input)
        assertEquals(1.0f, out.gain, 0.001f)
        assertEquals(rms(input), rms(out.pcm), 1.0f)
    }

    @Test
    fun softConversationalSpeechOpensGateAfterQuietNoiseFloor() {
        val suppressor = AdaptiveNoiseSuppressor()
        for (f in 0 until 20) {
            suppressor.process(generateFrame(freqHz = 70.0, amplitude = 110.0, frameIndex = f))
        }
        lateinit var out: AdaptiveNoiseSuppressor.ProcessedFrame
        for (f in 20..26) {
            out = suppressor.process(
                generateFrame(
                    freqHz = 320.0,
                    amplitude = 340.0,
                    harmonicFreqHz = 640.0,
                    harmonicAmp = 180.0,
                    frameIndex = f
                )
            )
        }
        assertTrue("Soft speech should open adaptive gate", out.isSpeechActive)
        assertTrue("Soft speech gain should stay clear, was=${out.gain}", out.gain >= 0.75f)
    }
}
