package com.jarvis.assistant.panic

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.VoskModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Shared native view builder for both [PanicLockActivity] and [PanicOverlayWindow].
 * Always renders three unobstructed controls:
 * 1. Owner PIN input + Disarm button (always visible, zero permanent lockout, generic "Rejected" on mismatch)
 * 2. Strict Owner Voice Disarm button (requires enrolled profile + STRICT_THRESHOLD <= 0.62f)
 * 3. Prominent red Emergency Call button that immediately yields the overlay and opens the OS dialer.
 */
class PanicScreenView(
    private val context: Context,
    private val onDisarmedUi: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var voiceJob: Job? = null

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    val root: View
    private val feedbackText: TextView
    private val voiceBtn: Button
    private val pinInput: EditText

    init {
        val outer = ScrollView(context).apply {
            setBackgroundColor(Color.parseColor("#0B0D14"))
            isFillViewport = true
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(48), dp(24), dp(32))
        }

        val badge = TextView(context).apply {
            text = "PANIC MODE ACTIVE"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFCDD2"))
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#66111B"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#FF5252"))
            }
        }
        container.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        val title = TextView(context).apply {
            text = "Device Locked by Owner"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        container.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        val subtitle = TextView(context).apply {
            text = "Enter your owner PIN, verify your enrolled voice, or send Telegram disarm."
            textSize = 14f
            setTextColor(Color.parseColor("#B0B8C8"))
            gravity = Gravity.CENTER
        }
        container.addView(subtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(24)
        })

        pinInput = EditText(context).apply {
            hint = "Enter owner PIN"
            setHintTextColor(Color.parseColor("#6E788C"))
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            isSingleLine = true
            minHeight = dp(52)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#161B28"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#394256"))
            }
            contentDescription = "Owner Panic PIN input"
        }
        container.addView(pinInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        feedbackText = TextView(context).apply {
            text = ""
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#FF8A80"))
            gravity = Gravity.CENTER
            minHeight = dp(24)
        }
        container.addView(feedbackText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        val pinDisarmBtn = Button(context).apply {
            text = "DISARM WITH PIN"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            minHeight = dp(52)
            isAllCaps = true
            contentDescription = "Disarm panic mode with PIN"
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2F6BFF"))
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                val entered = pinInput.text?.toString().orEmpty()
                pinInput.setText("")
                val (ok, msg) = PanicController.attemptPinDisarm(context, entered)
                if (ok) {
                    feedbackText.setTextColor(Color.parseColor("#69F0AE"))
                    feedbackText.text = msg
                    onDisarmedUi()
                } else {
                    feedbackText.setTextColor(Color.parseColor("#FF8A80"))
                    feedbackText.text = msg
                }
            }
        }
        container.addView(pinDisarmBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })

        voiceBtn = Button(context).apply {
            text = "VERIFY OWNER VOICE TO DISARM"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#E9DBFF"))
            minHeight = dp(52)
            contentDescription = "Verify owner voice to disarm"
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#24193E"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#7C4DFF"))
            }
            setOnClickListener { startVoiceVerification() }
        }
        container.addView(voiceBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(28)
        })

        val emergencyBtn = Button(context).apply {
            text = "EMERGENCY CALL"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            minHeight = dp(56)
            contentDescription = "Open emergency phone dialer"
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D50000"))
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                feedbackText.setTextColor(Color.parseColor("#FFD180"))
                feedbackText.text = "Opening emergency dialer..."
                PanicController.launchEmergencyDialer(context)
            }
        }
        container.addView(emergencyBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        val emergencyNote = TextView(context).apply {
            text = "Emergency calling is never blocked."
            textSize = 12f
            setTextColor(Color.parseColor("#8D96AA"))
            gravity = Gravity.CENTER
        }
        container.addView(emergencyNote, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        outer.addView(container, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root = outer
    }

    private fun startVoiceVerification() {
        if (voiceJob?.isActive == true) return
        val prefs = try {
            JarvisApp.instance.preferences
        } catch (_: Throwable) {
            null
        }
        if (prefs == null || !prefs.hasOwnerVoiceProfile()) {
            feedbackText.setTextColor(Color.parseColor("#FF8A80"))
            feedbackText.text = "Owner voice profile is not enrolled. Use PIN or Telegram disarm."
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            feedbackText.setTextColor(Color.parseColor("#FF8A80"))
            feedbackText.text = "Microphone permission missing. Use PIN or Telegram disarm."
            return
        }
        if (VoskModelManager.model == null || VoskModelManager.speakerModel == null) {
            VoskModelManager.init(context.applicationContext, scope)
            feedbackText.setTextColor(Color.parseColor("#FFD180"))
            feedbackText.text = "Voice model loading, try again in a few seconds..."
            return
        }

        voiceBtn.isEnabled = false
        voiceBtn.text = "LISTENING (SPEAK 3 SECONDS)..."
        feedbackText.setTextColor(Color.parseColor("#B388FF"))
        feedbackText.text = "Speak clearly now..."

        voiceJob = scope.launch {
            val pcm = withContext(Dispatchers.IO) { recordShortUtterance(3_000L) }
            if (pcm == null) {
                voiceBtn.isEnabled = true
                voiceBtn.text = "VERIFY OWNER VOICE TO DISARM"
                feedbackText.setTextColor(Color.parseColor("#FF8A80"))
                feedbackText.text = "Microphone busy or unavailable. Use PIN or Telegram disarm."
                return@launch
            }
            feedbackText.text = "Checking voice..."
            val (ok, msg) = withContext(Dispatchers.Default) {
                PanicController.verifyVoiceSampleAndDisarm(context, pcm)
            }
            voiceBtn.isEnabled = true
            voiceBtn.text = "VERIFY OWNER VOICE TO DISARM"
            if (ok) {
                feedbackText.setTextColor(Color.parseColor("#69F0AE"))
                feedbackText.text = msg
                onDisarmedUi()
            } else {
                feedbackText.setTextColor(Color.parseColor("#FF8A80"))
                feedbackText.text = msg
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun recordShortUtterance(durationMs: Long): ByteArray? {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf * 2, 8192)
        var recorder: AudioRecord? = null
        return try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) return null
            recorder.startRecording()
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            val endAt = System.currentTimeMillis() + durationMs
            while (System.currentTimeMillis() < endAt && PanicController.isArmed()) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read > 0) out.write(chunk, 0, read)
            }
            out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            try { recorder?.stop() } catch (_: Throwable) {}
            try { recorder?.release() } catch (_: Throwable) {}
        }
    }

    fun release() {
        voiceJob?.cancel()
        voiceJob = null
        scope.cancel()
    }
}
