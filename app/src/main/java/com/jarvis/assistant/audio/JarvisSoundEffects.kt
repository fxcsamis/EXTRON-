package com.jarvis.assistant.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Procedural, ultra-low latency sound effect generator for ARKITAK.
 * Synthesizes smooth, clean, phone-charging-style crystalline chimes directly into 16-bit PCM,
 * completely eliminating external audio file dependencies and load latency.
 */
object JarvisSoundEffects {
    private const val TAG = "JarvisSoundEffects"
    private const val SAMPLE_RATE = 44100

    private val wakeSoundPcm: ByteArray by lazy { generateWakeSound() }
    private val standbySoundPcm: ByteArray by lazy { generateStandbySound() }

    /**
     * Smooth, crystalline phone-charging-style ascending chime played when ARKITAK's microphone turns on.
     */
    fun playWakeSound() {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isAudioSuppressed()) return
        playPcm(wakeSoundPcm)
    }

    /**
     * Gentle descending glass-chime earcon when ARKITAK enters standby / goes to background.
     */
    fun playStandbySound() {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isAudioSuppressed()) return
        playPcm(standbySoundPcm)
    }

    internal fun wakeSoundSamplesSnapshot(): ShortArray {
        val pcm = wakeSoundPcm
        return ShortArray(pcm.size / 2) { i ->
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt() shl 8
            (lo or hi).toShort()
        }
    }

    private fun playPcm(pcmData: ByteArray) {
        Thread {
            var track: AudioTrack? = null
            try {
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()

                val format = AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()

                track = AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(pcmData.size)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcmData, 0, pcmData.size)
                track.play()

                val durationMs = (pcmData.size / 2 * 1000L) / SAMPLE_RATE
                Thread.sleep(durationMs + 70L)
            } catch (e: Exception) {
                Log.e(TAG, "Error playing sound effect: ${e.message}")
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (e: Exception) {
                    com.jarvis.assistant.util.Swallow.log("JarvisSoundEffects", e)
                }
            }
        }.start()
    }

    /**
     * Synthesizes a clean, silky 520ms smartphone-charging-style two-note legato chime:
     * - Note 1: Warm soft bell F5 (698.46 Hz) + pure octave shimmer (0ms..260ms, overlaps cleanly into Note 2)
     * - Note 2: Bright crystalline C6 (1046.50 Hz) + gentle fifth G5 (783.99 Hz) & C7 air shimmer (92ms..520ms)
     * Uses raised-cosine (Hann) clickless attacks, smooth exponential ring-out, and end fade-out.
     */
    private fun generateWakeSound(): ByteArray {
        val totalDurationMs = 520
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val buffer = ByteArray(totalSamples * 2)

        val note2StartSec = 0.092
        val endFadeSamples = (SAMPLE_RATE * 45) / 1000

        var idx = 0
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE

            // Note 1: F5 (698.46 Hz) soft rounded chime with natural decay
            val n1Attack = raisedCosineAttack(t, 0.012)
            val n1Env = n1Attack * exp(-t * 10.5)
            val n1Wave = sin(2.0 * PI * 698.46 * t) +
                0.22 * sin(2.0 * PI * 1396.91 * t) * exp(-t * 14.0)

            // Note 2: C6 (1046.50 Hz) + subtle warm G5 fifth + airy C7 harmonic starting smoothly at 92ms
            val n2Sample = if (t >= note2StartSec) {
                val dt = t - note2StartSec
                val n2Attack = raisedCosineAttack(dt, 0.014)
                val n2Env = n2Attack * exp(-dt * 6.8)
                val n2Wave = sin(2.0 * PI * 1046.50 * dt) +
                    0.26 * sin(2.0 * PI * 783.99 * dt) * exp(-dt * 5.0) +
                    0.18 * sin(2.0 * PI * 2093.00 * dt) * exp(-dt * 12.0)
                0.78 * n2Env * n2Wave
            } else {
                0.0
            }

            // Soft global tail fade so final samples settle smoothly at 0 (zero pop/click)
            val tailFactor = if (i >= totalSamples - endFadeSamples) {
                val rem = (totalSamples - 1 - i).toDouble() / endFadeSamples.toDouble()
                0.5 * (1.0 - cos(PI * rem.coerceIn(0.0, 1.0)))
            } else {
                1.0
            }

            val mixed = (0.52 * n1Env * n1Wave + n2Sample) * tailFactor
            val sampleVal = (mixed * 21000.0).toInt().coerceIn(-32767, 32767).toShort()
            buffer[idx++] = (sampleVal.toInt() and 0xFF).toByte()
            buffer[idx++] = ((sampleVal.toInt() shr 8) and 0xFF).toByte()
        }

        return buffer
    }

    /**
     * Smooth descending 380ms glass chime when entering standby / background.
     */
    private fun generateStandbySound(): ByteArray {
        val totalDurationMs = 380
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val buffer = ByteArray(totalSamples * 2)

        val note2StartSec = 0.085
        val endFadeSamples = (SAMPLE_RATE * 40) / 1000

        var idx = 0
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE

            val n1Attack = raisedCosineAttack(t, 0.010)
            val n1Env = n1Attack * exp(-t * 11.5)
            val n1Wave = sin(2.0 * PI * 880.0 * t) + 0.16 * sin(2.0 * PI * 1760.0 * t) * exp(-t * 16.0)

            val n2Sample = if (t >= note2StartSec) {
                val dt = t - note2StartSec
                val n2Attack = raisedCosineAttack(dt, 0.012)
                val n2Env = n2Attack * exp(-dt * 7.8)
                val n2Wave = sin(2.0 * PI * 587.33 * dt) + 0.15 * sin(2.0 * PI * 1174.66 * dt) * exp(-dt * 12.0)
                0.68 * n2Env * n2Wave
            } else {
                0.0
            }

            val tailFactor = if (i >= totalSamples - endFadeSamples) {
                val rem = (totalSamples - 1 - i).toDouble() / endFadeSamples.toDouble()
                0.5 * (1.0 - cos(PI * rem.coerceIn(0.0, 1.0)))
            } else {
                1.0
            }

            val mixed = (0.48 * n1Env * n1Wave + n2Sample) * tailFactor
            val sampleVal = (mixed * 19500.0).toInt().coerceIn(-32767, 32767).toShort()
            buffer[idx++] = (sampleVal.toInt() and 0xFF).toByte()
            buffer[idx++] = ((sampleVal.toInt() shr 8) and 0xFF).toByte()
        }

        return buffer
    }

    private fun raisedCosineAttack(elapsedSec: Double, attackSec: Double): Double {
        if (elapsedSec <= 0.0) return 0.0
        if (elapsedSec >= attackSec) return 1.0
        return 0.5 * (1.0 - cos(PI * elapsedSec / attackSec))
    }
}
