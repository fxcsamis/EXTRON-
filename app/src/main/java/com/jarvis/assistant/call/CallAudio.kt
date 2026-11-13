package com.jarvis.assistant.call

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Listens to the caller through the phone's microphone (the call is on the loudspeaker) and cuts the audio into
 * utterances. 16 kHz, mono, 16 bit: the format the speaker model of the owner-voice lock expects.
 *
 * Android may give silence to apps during a phone call on some phones. That is detected (peak level stays 0), the next
 * audio source is tried, and if everything stays silent the call assistant says so honestly instead of pretending.
 */
class CallAudio {
    companion object {
        private const val TAG = "CallAudio"
        const val RATE = 16_000
        private const val FRAME = 320 // 20 ms
        private val SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )

        /** Wraps raw PCM in a WAV header so a speech model can read it. */
        fun pcmToWav(pcm: ByteArray, sampleRate: Int = RATE): ByteArray {
            val total = pcm.size + 36
            val h = ByteArray(44)
            fun put4(o: Int, v: Int) { h[o] = v.toByte(); h[o + 1] = (v shr 8).toByte(); h[o + 2] = (v shr 16).toByte(); h[o + 3] = (v shr 24).toByte() }
            fun put2(o: Int, v: Int) { h[o] = v.toByte(); h[o + 1] = (v shr 8).toByte() }
            "RIFF".toByteArray().copyInto(h, 0); put4(4, total); "WAVE".toByteArray().copyInto(h, 8)
            "fmt ".toByteArray().copyInto(h, 12); put4(16, 16); put2(20, 1); put2(22, 1)
            put4(24, sampleRate); put4(28, sampleRate * 2); put2(32, 2); put2(34, 16)
            "data".toByteArray().copyInto(h, 36); put4(40, pcm.size)
            return h + pcm
        }
    }

    private var rec: AudioRecord? = null
    private var sourceIndex = 0
    private var openedAt = 0L
    @Volatile var peak = 0
        private set
    @Volatile var sourceName = "none"
        private set
    private var noise = 200.0

    @SuppressLint("MissingPermission")
    fun open(): Boolean {
        close()
        while (sourceIndex < SOURCES.size) {
            try {
                val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val r = AudioRecord(SOURCES[sourceIndex], RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min * 4, 16_000))
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    r.startRecording()
                    rec = r
                    openedAt = System.currentTimeMillis()
                    sourceName = when (SOURCES[sourceIndex]) {
                        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "voice_recognition"
                        MediaRecorder.AudioSource.MIC -> "mic"
                        else -> "voice_communication"
                    }
                    return true
                }
                r.release()
            } catch (e: Exception) {
                Log.w(TAG, "source ${SOURCES[sourceIndex]} failed: ${e.message}")
            }
            sourceIndex++
        }
        return false
    }

    fun close() {
        try { rec?.stop() } catch (_: Exception) { /* audio stop cleanup */ }
        try { rec?.release() } catch (_: Exception) { /* audio release cleanup */ }
        rec = null
    }

    /**
     * Waits up to [maxWaitMs] for somebody to speak and returns that utterance as PCM, or null if nobody did.
     * While [isSpeaking] is true (ARKITAK's own voice) everything that is heard is thrown away.
     */
    fun listen(maxWaitMs: Long, isSpeaking: () -> Boolean, cancelled: () -> Boolean): ByteArray? {
        val r = rec ?: return null
        val frame = ShortArray(FRAME)
        val preRoll = ArrayDeque<ShortArray>()
        val out = ByteArrayOutputStream()
        var inSpeech = false
        var voiced = 0
        var quietMs = 0
        var waited = 0L
        while (!cancelled()) {
            val n = r.read(frame, 0, FRAME)
            if (n <= 0) { Thread.sleep(10); continue }
            var sum = 0.0
            for (i in 0 until n) sum += frame[i].toDouble() * frame[i]
            val rms = sqrt(sum / n)
            if (rms.toInt() > peak) peak = rms.toInt()

            if (isSpeaking()) { preRoll.clear(); out.reset(); inSpeech = false; voiced = 0; quietMs = 0; continue }

            // Silent microphone: Android may mute apps during a call. Try the next audio source.
            if (peak == 0 && System.currentTimeMillis() - openedAt > 3_000L && sourceIndex < SOURCES.size - 1) {
                sourceIndex++
                if (open()) return listen(maxWaitMs, isSpeaking, cancelled) else return null
            }

            if (!inSpeech) noise = noise * 0.97 + rms * 0.03
            val speech = rms > max(450.0, noise * 3.0)
            val copy = frame.copyOf(n)
            if (!inSpeech) {
                preRoll.addLast(copy)
                if (preRoll.size > 12) preRoll.removeFirst()
                if (speech) voiced++ else voiced = 0
                if (voiced >= 3) {
                    inSpeech = true
                    for (f in preRoll) writeFrame(out, f)
                    preRoll.clear()
                    quietMs = 0
                } else {
                    waited += 20
                    if (waited >= maxWaitMs) return null
                }
            } else {
                writeFrame(out, copy)
                if (speech) quietMs = 0 else quietMs += 20
                if (quietMs >= 700 || out.size() > RATE * 2 * 14) break
            }
        }
        val pcm = out.toByteArray()
        return if (pcm.size >= RATE * 2 * 4 / 10) pcm else null // under 0.4 s is a click, not speech
    }

    private fun writeFrame(out: ByteArrayOutputStream, f: ShortArray) {
        for (s in f) { out.write(s.toInt() and 0xFF); out.write((s.toInt() shr 8) and 0xFF) }
    }
}
