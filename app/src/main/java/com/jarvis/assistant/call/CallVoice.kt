package com.jarvis.assistant.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioTrack
import com.jarvis.assistant.chat.ChatLlm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID

/**
 * The voice of ARKITAK on a phone call. There is no app-level way to inject audio straight into a real phone call's
 * uplink (that needs system/carrier access this app does not have), so ARKITAK's speech is played out of the phone's own
 * LOUDSPEAKER (forced on for the call) and the call's own microphone, which is open and picks the room sound up,
 * carries it to the caller - the same trick any hands-free speakerphone call uses.
 *
 * IMPORTANT: the audio MUST be tagged USAGE_MEDIA, not USAGE_VOICE_COMMUNICATION. USAGE_VOICE_COMMUNICATION audio is
 * treated by Android as in-call audio: on many phones it is sent to the EARPIECE only (regardless of the speakerphone
 * flag) and/or is removed from the microphone by the system's own echo canceller (which exists exactly to cancel
 * audio tagged this way) - so with that tag the caller hears nothing and only the owner hears ARKITAK on the earpiece,
 * which is exactly the bug this fixes. USAGE_MEDIA plays on the loudspeaker, is not echo-cancelled, and reaches the mic.
 *
 * Half duplex: while it speaks, [speaking] is true and the listener ignores the microphone.
 */
class CallVoice(context: Context) {
    private val app = context.applicationContext
    private val ready = CompletableDeferred<Boolean>()
    private val mutex = Mutex()
    @Volatile var speaking = false
        private set
    @Volatile private var bengali = false
    private var tts: TextToSpeech? = null
    private val pending = HashMap<String, CompletableDeferred<Unit>>()

    init {
        tts = TextToSpeech(app) { status ->
            val t = tts
            if (status == TextToSpeech.SUCCESS && t != null) {
                try {
                    t.setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                    )
                    bengali = t.isLanguageAvailable(Locale("bn", "BD")) >= TextToSpeech.LANG_AVAILABLE
                    t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) { finish(utteranceId) }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { finish(utteranceId) }
                        override fun onError(utteranceId: String?, errorCode: Int) { finish(utteranceId) }
                    })
                    ready.complete(true)
                } catch (e: Exception) {
                    ready.complete(false)
                }
            } else {
                ready.complete(false)
            }
        }
    }

    private fun finish(id: String?) {
        if (id == null) return
        synchronized(pending) { pending.remove(id) }?.complete(Unit)
    }

    /** The call can be answered if EITHER the natural Gemini voice or the phone's own text-to-speech works. */
    suspend fun isReady(): Boolean {
        if (naturalVoiceOk()) return true
        return withTimeoutOrNull(5_000L) { ready.await() } == true
    }

    @Volatile private var naturalFailures = 0
    private fun naturalVoiceOk() = naturalFailures < 2 && ChatLlm.hasGeminiKey(app)

    /** Languages ARKITAK can really speak on this phone (the natural Gemini voice speaks Bangla and Hindi even without a phone voice pack). */
    fun languages(): String = if (bengali || naturalVoiceOk()) "English, Bangla (Bengali) or Hindi" else "English"

    fun supportsBengali() = bengali || naturalVoiceOk()

    /** Text that is easy for a voice: no markdown, emoji or links, plain spaces. */
    internal fun cleanForSpeech(text: String): String =
        text.replace(Regex("https?://\\S+"), " link ")
            .replace(Regex("[*_#`~>|]+"), " ")
            .replace(Regex("[\\p{So}\\p{Cs}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** Finds the phone's own built-in loudspeaker, so we can force audio out of it explicitly (see below). */
    private fun builtinSpeaker(ctx: Context): AudioDeviceInfo? = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    } catch (_: Exception) { null }

    private fun playPcm(pcm: ByteArray) {
        val rate = 24_000
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min, rate)).setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            // During a real call, Android's own call-audio routing can quietly override a stream's usage tag and
            // send it to the earpiece anyway. Forcing the exact output device is the only way to be sure it is the
            // phone's own loudspeaker (and therefore reachable by the call's microphone) on every phone.
            builtinSpeaker(app)?.let { try { track.preferredDevice = it } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CallVoice", e) } }
            track.play()
            var off = 0
            while (off < pcm.size) {
                val n = track.write(pcm, off, minOf(4096, pcm.size - off))
                if (n <= 0) break
                off += n
            }
            val frames = pcm.size / 2
            val deadline = System.currentTimeMillis() + frames * 1000L / rate + 1_500L
            while (track.playbackHeadPosition < frames && System.currentTimeMillis() < deadline) Thread.sleep(40)
        } finally {
            try { track.stop() } catch (_: Exception) { /* stop cleanup */ }
            track.release()
        }
    }

    /** Speaks [text] and returns when it is finished (or after a safe timeout). */
    suspend fun speak(rawText: String, lang: String = "en") {
        val text = cleanForSpeech(rawText)
        if (text.isBlank() || !isReady()) return
        mutex.withLock {
            // On a call, ARKITAK's own AudioTrack (above) is the only voice path whose output device can be forced
            // to the loudspeaker; the phone's built-in TextToSpeech engine owns its own AudioTrack, which cannot be
            // steered the same way and was the reason the caller heard nothing. So prefer the natural voice for
            // EVERY language during a call, and only fall back to the phone's TTS if it is genuinely unavailable.
            if (naturalVoiceOk()) {
                speaking = true
                try {
                    val pcm = ChatLlm.speechPcm(app, text)
                    if (pcm != null) {
                        withContext(Dispatchers.IO) { playPcm(pcm) }
                        kotlinx.coroutines.delay(450L)
                        naturalFailures = 0
                        return
                    }
                    naturalFailures++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    naturalFailures++
                } finally {
                    speaking = false
                }
            }
            val t = tts ?: return
            val locale = when {
                lang.startsWith("bn") && bengali -> Locale("bn", "BD")
                lang.startsWith("hi") -> Locale("hi", "IN")
                else -> Locale.US
            }
            try {
                if (t.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) t.language = locale else t.language = Locale.US
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CallVoice", e) }
            val id = UUID.randomUUID().toString()
            val done = CompletableDeferred<Unit>()
            synchronized(pending) { pending[id] = done }
            speaking = true
            try {
                try { t.setSpeechRate(0.95f) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CallVoice", e) }
                t.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
                withTimeoutOrNull(8_000L + text.length * 120L) { done.await() }
                kotlinx.coroutines.delay(450L) // let the room echo die before the microphone listens again
            } finally {
                synchronized(pending) { pending.remove(id) }
                speaking = false
            }
        }
    }

    fun shutdown() {
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) { /* shutdown cleanup */ }
        tts = null
    }
}
