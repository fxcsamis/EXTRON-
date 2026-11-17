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
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.audio.VoskModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Shared native UI view builder for both [PanicLockActivity] and [PanicOverlayWindow].
 *
 * Visual layout matches the user's ARKITAK lock screen reference:
 * full-bleed #000000 black background, top-left crimson neon ribbons, centered padlock + LOCKED BY +
 * A ARKITAK branding + compact 4-item action/status strip, and a static bottom crimson-cloaked figure
 * on a glowing arcane ring with the bottom-right red curve (zero character pose or float animation).
 * Preserves ALL existing security, touch-capture, LockTask, Emergency Dialer, PIN, Strict Owner Voice,
 * and timed-panic countdown logic intact.
 */
class PanicScreenView(
    private val context: Context,
    private val onDisarmedUi: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var voiceJob: Job? = null
    private var timerJob: Job? = null

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    val root: View
    internal val backgroundView: PanicBackgroundView
    internal val topLeftArtView: ImageView
    internal val foregroundScroll: ScrollView
    internal val foregroundContainer: LinearLayout
    internal val timerText: TextView
    internal val emergencyActionBtn: LinearLayout
    internal val pinActionBtn: LinearLayout
    internal val voiceStatusIndicator: LinearLayout
    internal val secureStatusIndicator: LinearLayout
    internal val disarmPanel: LinearLayout
    internal val pinInput: EditText
    internal val pinDisarmBtn: Button
    internal val voiceBtn: Button
    internal val feedbackText: TextView
    internal val figureStage: FrameLayout
    internal val bottomArtView: ImageView

    private var safeTopPx = 0
    private var safeBottomPx = 0

    init {
        val outerFrame = object : FrameLayout(context) {
            override fun onDetachedFromWindow() {
                backgroundView.stopAnimation()
                super.onDetachedFromWindow()
            }
        }.apply {
            setBackgroundColor(Color.BLACK)
            // Full-screen touch capture so underlying apps/windows never receive stray taps.
            isClickable = true
            isFocusable = true
        }

        // Layer 0: Pitch-black canvas with subtle edge crimson wash
        backgroundView = PanicBackgroundView(context)
        outerFrame.addView(
            backgroundView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // Layer 0.5: Top-left sweeping neon crimson ribbons from reference design
        topLeftArtView = ImageView(context).apply {
            setImageResource(R.drawable.arkitak_panic_top_left_art)
            scaleType = ImageView.ScaleType.FIT_START
            adjustViewBounds = true
            contentDescription = null
            isClickable = false
            isFocusable = false
        }
        val topLeftWidthPx = (context.resources.displayMetrics.widthPixels * 0.68f)
            .toInt()
            .coerceAtLeast(dp(220))
        outerFrame.addView(
            topLeftArtView,
            FrameLayout.LayoutParams(
                topLeftWidthPx,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )

        // Layer 1: Static bottom cloaked ARKITAK figure + red arcane floor ring + bottom-right red curve
        figureStage = FrameLayout(context).apply {
            clipChildren = true
            isClickable = false
            isFocusable = false
        }
        bottomArtView = ImageView(context).apply {
            setImageResource(R.drawable.arkitak_panic_bottom_art)
            scaleType = ImageView.ScaleType.CENTER_CROP
            adjustViewBounds = true
            contentDescription = null
        }
        figureStage.addView(
            bottomArtView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )

        val figureHeightPx = (context.resources.displayMetrics.heightPixels * 0.43f)
            .toInt()
            .coerceAtLeast(dp(250))
        outerFrame.addView(
            figureStage,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                figureHeightPx,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )

        // Top subtle fade veil only over upper half so figure never steals contrast from branding
        val topReadabilityScrim = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(150, 0, 0, 0), Color.TRANSPARENT)
            )
            isClickable = false
            isFocusable = false
        }
        outerFrame.addView(
            topReadabilityScrim,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220), Gravity.TOP)
        )

        // Layer 2: Branding, timed countdown badge, compact 4-item action/status strip, and revealable Disarm panel
        foregroundScroll = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        foregroundContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(42), dp(20), dp(24))
        }

        // Unobtrusive timed-panic countdown badge at top center (VISIBLE only when timed session is active)
        timerText = TextView(context).apply {
            text = ""
            textSize = 11.5f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFD180"))
            gravity = Gravity.CENTER
            letterSpacing = 0.04f
            setPadding(dp(14), dp(5), dp(14), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#99180407"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#66FF2E3B"))
            }
            visibility = View.GONE
            contentDescription = "Panic mode auto-disarm countdown"
        }
        foregroundContainer.addView(
            timerText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(18)
            }
        )

        // Flexible spacer positions branding cleanly ~27-32% down the screen, matching reference composition
        val topSpacer = View(context)
        val topSpacerRatio = (context.resources.displayMetrics.heightPixels * 0.14f)
            .toInt()
            .coerceIn(dp(48), dp(136))
        foregroundContainer.addView(
            topSpacer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, topSpacerRatio)
        )

        // Centered padlock + red orbit ring
        val padlockView = ImageView(context).apply {
            setImageResource(R.drawable.ic_panic_padlock)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Locked by ARKITAK padlock"
        }
        foregroundContainer.addView(
            padlockView,
            LinearLayout.LayoutParams(dp(64), dp(64)).apply {
                bottomMargin = dp(14)
            }
        )

        // Small letter-spaced "LOCKED BY" eyebrow
        val lockedByText = TextView(context).apply {
            text = "LOCKED BY"
            textSize = 11.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL)
            letterSpacing = 0.28f
            setTextColor(Color.parseColor("#D0D5DF"))
            gravity = Gravity.CENTER
        }
        foregroundContainer.addView(
            lockedByText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        // Wordmark row: Triangle A mark + bold geometric "ARKITAK"
        val brandRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandLogo = ImageView(context).apply {
            setImageResource(R.drawable.ic_panic_arkitak_mark)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "ARKITAK emblem"
        }
        brandRow.addView(
            brandLogo,
            LinearLayout.LayoutParams(dp(42), dp(34)).apply {
                marginEnd = dp(12)
            }
        )

        val orbitron = try {
            ResourcesCompat.getFont(context, R.font.orbitron_bold)
        } catch (_: Throwable) {
            null
        }
        val brandWordmark = TextView(context).apply {
            text = "ARKITAK"
            textSize = 27f
            typeface = orbitron ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.WHITE)
            letterSpacing = 0.08f
            maxLines = 1
        }
        brandRow.addView(brandWordmark)
        foregroundContainer.addView(
            brandRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(24)
            }
        )

        // Compact 4-item action & status strip: Emergency Calls | Pin | Voice Authorized | Secure
        val actionStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        val rippleAttr = TypedValue()
        val hasRipple = context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, rippleAttr, true)

        fun applyRipple(target: View) {
            if (hasRipple && rippleAttr.resourceId != 0) {
                target.setBackgroundResource(rippleAttr.resourceId)
            } else {
                target.setBackgroundColor(Color.TRANSPARENT)
            }
        }

        fun makeVerticalDivider(): View = View(context).apply {
            setBackgroundColor(Color.parseColor("#38FFFFFF"))
        }

        fun makeStripItem(
            iconRes: Int,
            label: String,
            interactive: Boolean,
            minW: Int,
            itemAlpha: Float = 1f,
            contentDesc: String
        ): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumWidth = dp(minW)
            minimumHeight = if (interactive) dp(52) else dp(44)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = interactive
            isFocusable = interactive
            alpha = itemAlpha
            contentDescription = contentDesc
            if (interactive) {
                applyRipple(this)
            } else {
                background = null
            }

            val icon = ImageView(context).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = null
            }
            addView(
                icon,
                LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                    bottomMargin = dp(6)
                }
            )

            val tv = TextView(context).apply {
                text = label
                textSize = 10.5f
                setTextColor(Color.parseColor("#F1F4F8"))
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.05f)
            }
            addView(
                tv,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }

        emergencyActionBtn = makeStripItem(
            iconRes = R.drawable.ic_panic_emergency,
            label = "Emergency\nCalls",
            interactive = true,
            minW = 74,
            contentDesc = "Open emergency phone dialer"
        ).apply {
            setOnClickListener { triggerEmergencyDialer() }
        }

        pinActionBtn = makeStripItem(
            iconRes = R.drawable.ic_panic_pin,
            label = "Pin",
            interactive = true,
            minW = 60,
            contentDesc = "Pin"
        ).apply {
            setOnClickListener { revealAndFocusPinEntry() }
        }

        val voiceAvailable = isVoiceAuthStatusActive()
        voiceStatusIndicator = makeStripItem(
            iconRes = R.drawable.ic_panic_voice,
            label = "Voice\nAuthorized",
            interactive = false,
            minW = 74,
            itemAlpha = if (voiceAvailable) 1.0f else 0.45f,
            contentDesc = if (voiceAvailable) "Voice Authorized status active" else "Voice Authorized status inactive"
        )

        secureStatusIndicator = makeStripItem(
            iconRes = R.drawable.ic_panic_secure,
            label = "Secure",
            interactive = false,
            minW = 64,
            itemAlpha = 1.0f,
            contentDesc = "Secure status active"
        )

        val divLp = LinearLayout.LayoutParams(dp(1), dp(36)).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
        actionStrip.addView(emergencyActionBtn)
        actionStrip.addView(makeVerticalDivider(), divLp)
        actionStrip.addView(pinActionBtn)
        actionStrip.addView(makeVerticalDivider(), LinearLayout.LayoutParams(dp(1), dp(36)).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })
        actionStrip.addView(voiceStatusIndicator)
        actionStrip.addView(makeVerticalDivider(), LinearLayout.LayoutParams(dp(1), dp(36)).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })
        actionStrip.addView(secureStatusIndicator)

        foregroundContainer.addView(
            actionStrip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(18)
            }
        )

        // Revealable Owner Disarm Panel (contains exact existing PIN + Voice Disarm flow; hidden until Pin tapped)
        disarmPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60B0C11"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#66FF2E3B"))
            }
        }

        val panelHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val panelTitle = TextView(context).apply {
            text = "OWNER DISARM"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.16f
            setTextColor(Color.parseColor("#D6DCE5"))
        }
        panelHeader.addView(
            panelTitle,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val closePanelBtn = TextView(context).apply {
            text = "HIDE"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#FF7A83"))
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            contentDescription = "Hide PIN entry panel"
            applyRipple(this)
            setOnClickListener { collapsePinEntry() }
        }
        panelHeader.addView(closePanelBtn)
        disarmPanel.addView(
            panelHeader,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        pinInput = EditText(context).apply {
            hint = "Enter owner PIN"
            setHintTextColor(Color.parseColor("#6E7788"))
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
            minHeight = dp(50)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#141720"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#44FF2E3B"))
            }
            contentDescription = "Owner Panic PIN input"
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_DONE ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    submitPinDisarm()
                    true
                } else {
                    false
                }
            }
        }
        disarmPanel.addView(
            pinInput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        feedbackText = TextView(context).apply {
            text = ""
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#FF8A80"))
            gravity = Gravity.CENTER
            minHeight = dp(20)
        }
        disarmPanel.addView(
            feedbackText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        pinDisarmBtn = Button(context).apply {
            text = "DISARM WITH PIN"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            minHeight = dp(50)
            isAllCaps = true
            contentDescription = "Disarm panic mode with PIN"
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D5001C"))
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener { submitPinDisarm() }
        }
        disarmPanel.addView(
            pinDisarmBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        voiceBtn = Button(context).apply {
            text = "VERIFY OWNER VOICE TO DISARM"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F5DCE0"))
            minHeight = dp(48)
            contentDescription = "Verify owner voice to disarm"
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#221016"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#88FF2E3B"))
            }
            setOnClickListener { startVoiceVerification() }
        }
        disarmPanel.addView(
            voiceBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        foregroundContainer.addView(
            disarmPanel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        )

        foregroundScroll.addView(
            foregroundContainer,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        outerFrame.addView(
            foregroundScroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        root = outerFrame
        startCountdownUpdates()
    }

    /**
     * Adjusts only the interactive foreground scroll padding for display cutout / status bar / IME,
     * keeping [backgroundView] and [figureStage] strictly full-bleed edge-to-edge (zero black bars).
     */
    fun applySafeAreaInsets(topInsetPx: Int, bottomInsetPx: Int) {
        if (topInsetPx == safeTopPx && bottomInsetPx == safeBottomPx) return
        safeTopPx = topInsetPx
        safeBottomPx = bottomInsetPx
        foregroundContainer.setPadding(
            dp(20),
            maxOf(dp(36), topInsetPx + dp(16)),
            dp(20),
            maxOf(dp(24), bottomInsetPx + dp(16))
        )
    }

    internal fun triggerEmergencyDialer() {
        feedbackText.setTextColor(Color.parseColor("#FFD180"))
        feedbackText.text = "Opening emergency dialer..."
        PanicController.launchEmergencyDialer(context)
    }

    internal fun revealAndFocusPinEntry() {
        disarmPanel.visibility = View.VISIBLE
        pinInput.isFocusableInTouchMode = true
        pinInput.requestFocus()
        foregroundScroll.post {
            foregroundScroll.smoothScrollTo(0, disarmPanel.bottom)
            try {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(pinInput, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Throwable) {}
        }
    }

    internal fun collapsePinEntry() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(pinInput.windowToken, 0)
        } catch (_: Throwable) {}
        pinInput.clearFocus()
        disarmPanel.visibility = View.GONE
    }

    internal fun submitPinDisarm() {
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

    private fun isVoiceAuthStatusActive(): Boolean {
        val hasProfile = try {
            JarvisApp.instance.preferences.hasOwnerVoiceProfile()
        } catch (_: Throwable) {
            false
        }
        val hasMic = try {
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        return hasProfile && hasMic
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
        feedbackText.setTextColor(Color.parseColor("#FFB3BA"))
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

    private fun startCountdownUpdates() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive) {
                val until = PanicPinStore.armedUntilMs(context)
                if (until > 0L) {
                    val remainingMs = (until - System.currentTimeMillis()).coerceAtLeast(0L)
                    if (remainingMs == 0L) {
                        timerText.visibility = View.VISIBLE
                        timerText.text = "Timed panic expired — disarming..."
                        PanicController.disarmOnTimerExpiry(context)
                        onDisarmedUi()
                        break
                    }
                    val totalSecs = (remainingMs + 999L) / 1000L
                    val hrs = totalSecs / 3600L
                    val mins = (totalSecs % 3600L) / 60L
                    val secs = totalSecs % 60L
                    timerText.visibility = View.VISIBLE
                    timerText.text = if (hrs > 0L) {
                        String.format(Locale.US, "Auto-disarms in %d:%02d:%02d", hrs, mins, secs)
                    } else {
                        String.format(Locale.US, "Auto-disarms in %02d:%02d", mins, secs)
                    }
                } else {
                    timerText.visibility = View.GONE
                }
                delay(1_000L)
            }
        }
    }

    fun release() {
        backgroundView.release()
        timerJob?.cancel()
        timerJob = null
        voiceJob?.cancel()
        voiceJob = null
        scope.cancel()
    }
}
