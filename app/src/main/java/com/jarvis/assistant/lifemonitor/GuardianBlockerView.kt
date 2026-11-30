package com.jarvis.assistant.lifemonitor

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.automation.tools.ArkitakToolDispatcher
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.preferences.CommanderProfile
import com.jarvis.assistant.lifemonitor.FocusBlockerDetailsProvider.QuickQuestion
import com.jarvis.assistant.terminal.GeminiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Shared futuristic Dark-Navy / Electric-Blue frosted glassmorphic blocking interface.
 * Hosted synchronously inside [InstantBlockShieldOverlay] (0-frame lag) and backed by [FocusBlockerActivity].
 */
class GuardianBlockerView(
    context: Context,
    private val onReturnHome: () -> Unit,
    private val onEmergencyDialer: () -> Unit,
    private val onOverrideCompleted: () -> Unit
) : FrameLayout(context) {

    companion object {
        private val NAVY_TOP = Color.parseColor("#C8030A18")
        private val NAVY_MID = Color.parseColor("#E0061738")
        private val NAVY_BOT = Color.parseColor("#F4020815")

        private val CYAN_NEON = Color.parseColor("#38BDF8")
        private val CYAN_BRIGHT = Color.parseColor("#7DD3FC")
        private val CYAN_BORDER = Color.parseColor("#9938BDF8")
        private val CYAN_SELECTED_FILL = Color.parseColor("#440EA5E9")
        private val GLASS_SURFACE = Color.parseColor("#CC07152E")
        private val PILL_FILL_TOP = Color.parseColor("#B80C2B5E")
        private val PILL_FILL_BOT = Color.parseColor("#CC061634")
        private val INPUT_FILL = Color.parseColor("#B8041024")
        private val TEXT_MUTED = Color.parseColor("#B8CBE6")
    }

    private val topBar: LinearLayout
    private val mainColumn: LinearLayout
    private val heroStage: DragonGuardianStageView
    private val tvGuardBadge: TextView
    private val tvHeadline: TextView
    private val tvMicroStatus: TextView
    private val answerCard: LinearLayout
    private val tvAnswerTitle: TextView
    private val answerScroll: ScrollView
    private val tvAnswerBody: TextView
    private val chatInput: EditText
    private val btnSend: ImageButton
    private val overrideConfirmCard: FrameLayout

    private val btnQAnalyzed: LinearLayout
    private val btnQWhyBlocked: LinearLayout
    private val btnQHowLong: LinearLayout

    private var telemetrySnapshot: FocusBlockerDetailsProvider.BlockTelemetrySnapshot? = null
    private var activeQuestion: QuickQuestion? = null
    private val chatHistory = ArrayList<Pair<String, String>>()
    private var scope: CoroutineScope? = null
    private var countdownJob: Job? = null
    private var chatJob: Job? = null
    private var currentIntent: Intent? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    init {
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true

        // Translucent deep-navy frosted gradient over Android OS window FLAG_BLUR_BEHIND
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(NAVY_TOP, NAVY_MID, NAVY_BOT)
        )

        // Smooth seamless radial cyan corner glow (no hard box edges)
        val topLeftAura = View(context).apply {
            background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                setGradientCenter(0.06f, 0.04f)
                gradientRadius = dp(280).toFloat()
                colors = intArrayOf(Color.argb(85, 14, 165, 233), Color.TRANSPARENT)
            }
            isClickable = false
            isFocusable = false
        }
        addView(topLeftAura, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Main vertical layout (Top bar -> Hero Stage -> Headline & Status -> Question Pills -> Answer Card -> Chat Bar)
        mainColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(dp(16), dp(24), dp(16), dp(16))
        }

        // 1. Top Safe Strip
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        tvGuardBadge = TextView(context).apply {
            tag = "blocked_app_badge"
            text = "ARKITAK GUARD"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(GLASS_SURFACE)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), CYAN_BORDER)
            }
        }
        topBar.addView(
            tvGuardBadge,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )

        topBar.addView(
            makeTopActionPill(
                label = context.getString(R.string.blocker_return_home),
                tagName = "btn_return_home",
                contentDesc = "Return to home screen"
            ) { onReturnHome() }.also {
                it.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            }
        )

        topBar.addView(
            makeTopActionPill(
                label = context.getString(R.string.blocker_emergency_call),
                tagName = "btn_emergency_call",
                contentDesc = "Open emergency dialer"
            ) { onEmergencyDialer() }.also {
                it.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            }
        )

        topBar.addView(
            makeTopActionPill(
                label = context.getString(R.string.blocker_override),
                tagName = "btn_emergency_override",
                contentDesc = "Emergency override to unblock",
                accentStroke = true
            ) { showOverrideConfirmation() }
        )

        mainColumn.addView(
            topBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // 2. Hero Animated Guardian + Coiled Dragon Stage
        heroStage = DragonGuardianStageView(context).apply {
            tag = "dragon_guardian_stage"
            contentDescription = context.getString(R.string.blocker_artwork_desc)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        mainColumn.addView(
            heroStage,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(4)
            }
        )

        // 3. Headline + Concise 1-Line Subtitle
        tvHeadline = object : TextView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w > 0 && h > 0) {
                    paint.shader = LinearGradient(
                        0f, 0f, w.toFloat(), 0f,
                        intArrayOf(Color.WHITE, CYAN_BRIGHT, CYAN_NEON),
                        floatArrayOf(0f, 0.55f, 1f),
                        Shader.TileMode.CLAMP
                    )
                }
            }
        }.apply {
            tag = "blocker_headline"
            text = "App Blocked"
            textSize = 30f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            letterSpacing = 0.01f
            setShadowLayer(dp(12).toFloat(), 0f, dp(2).toFloat(), Color.argb(140, 14, 165, 233))
        }
        mainColumn.addView(
            tvHeadline,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        tvMicroStatus = TextView(context).apply {
            tag = "blocker_micro_status"
            text = "This app is protected by ARKITAK Guardian for your focus."
            textSize = 13f
            setTextColor(TEXT_MUTED)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(2), dp(12), dp(10))
        }
        mainColumn.addView(
            tvMicroStatus,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // 4. Expandable Frosted Telemetry / Chat Card (initially collapsed)
        answerCard = LinearLayout(context).apply {
            tag = "blocker_answer_card"
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            elevation = dp(10).toFloat()
            setPadding(dp(14), dp(8), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(GLASS_SURFACE)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), CYAN_BORDER)
            }
        }

        val cardHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvAnswerTitle = TextView(context).apply {
            text = "ARKITAK DETAILS"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(CYAN_BRIGHT)
        }
        cardHeader.addView(
            tvAnswerTitle,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val btnCloseAnswer = TextView(context).apply {
            tag = "btn_close_answer"
            text = "✕"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CYAN_BRIGHT)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            contentDescription = "Close details card"
            applyBorderlessRipple(this)
            setOnClickListener { collapseAnswerCard() }
        }
        cardHeader.addView(btnCloseAnswer)
        answerCard.addView(
            cardHeader,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val maxCardBodyPx = (resources.displayMetrics.heightPixels * 0.24f).toInt().coerceIn(dp(120), dp(220))
        answerScroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxCardBodyPx, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = true
        }
        tvAnswerBody = TextView(context).apply {
            tag = "blocker_answer_body"
            text = ""
            textSize = 13f
            setTextColor(Color.parseColor("#EEF6FF"))
            setLineSpacing(dp(2).toFloat(), 1.18f)
            setPadding(0, dp(2), dp(6), dp(4))
        }
        answerScroll.addView(
            tvAnswerBody,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        answerCard.addView(
            answerScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        mainColumn.addView(
            answerCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        // 5. Three Futuristic Dark-Blue Glass Pill Question Buttons
        btnQWhyBlocked = makeGlassQuestionPill(
            glyph = "?",
            label = context.getString(R.string.blocker_q_reason),
            tagName = "btn_question_reason",
            contentDesc = "Show why this app was blocked"
        ) { onQuestionTapped(QuickQuestion.WHY_BLOCKED) }

        btnQAnalyzed = makeGlassQuestionPill(
            glyph = "📊",
            label = context.getString(R.string.blocker_q_analyzed),
            tagName = "btn_question_analyzed",
            contentDesc = "Show what ARKITAK analyzed"
        ) { onQuestionTapped(QuickQuestion.ANALYZED) }

        btnQHowLong = makeGlassQuestionPill(
            glyph = "◷",
            label = context.getString(R.string.blocker_q_duration),
            tagName = "btn_question_duration",
            contentDesc = "Show how long this app is blocked"
        ) { onQuestionTapped(QuickQuestion.HOW_LONG) }

        val pillParams = { marginBottom: Int ->
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = marginBottom
            }
        }
        mainColumn.addView(btnQWhyBlocked, pillParams(dp(8)))
        mainColumn.addView(btnQAnalyzed, pillParams(dp(8)))
        mainColumn.addView(btnQHowLong, pillParams(dp(10)))

        // 6. Interactive "Chat with ARKITAK" Frosted Bottom Bar
        val chatPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(8), dp(7))
            elevation = dp(8).toFloat()
            background = GradientDrawable().apply {
                setColor(GLASS_SURFACE)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), CYAN_BORDER)
            }
        }

        val avatarFrame = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#041226"))
                setStroke(dp(1), CYAN_NEON)
            }
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val avatarImg = ImageView(context).apply {
            setImageResource(R.drawable.ic_arkitak_logo)
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = null
            clipToOutline = true
        }
        avatarFrame.addView(avatarImg, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        chatPill.addView(
            avatarFrame,
            LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(10)
            }
        )

        val chatCenterCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val chatHeader = TextView(context).apply {
            val ssb = SpannableStringBuilder("Chat with ARKITAK")
            val idx = ssb.indexOf("ARKITAK")
            if (idx >= 0) {
                ssb.setSpan(ForegroundColorSpan(CYAN_BRIGHT), idx, idx + 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(StyleSpan(Typeface.BOLD), idx, idx + 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            text = ssb
            textSize = 11.5f
            setTextColor(Color.parseColor("#E8F2FF"))
            setTypeface(typeface, Typeface.BOLD)
        }
        chatCenterCol.addView(
            chatHeader,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(3)
            }
        )

        chatInput = EditText(context).apply {
            tag = "blocker_chat_input"
            hint = context.getString(R.string.blocker_chat_hint)
            setHintTextColor(Color.parseColor("#8BA3C7"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            minHeight = dp(40)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            contentDescription = "Type a message to ask ARKITAK"
            background = GradientDrawable().apply {
                setColor(INPUT_FILL)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#4438BDF8"))
            }
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    sendChatMessage()
                    true
                } else {
                    false
                }
            }
        }
        chatCenterCol.addView(
            chatInput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        chatPill.addView(
            chatCenterCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
        )

        btnSend = ImageButton(context).apply {
            tag = "btn_blocker_chat_send"
            setImageResource(R.drawable.ic_blocker_send_plane)
            setColorFilter(CYAN_BRIGHT)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = context.getString(R.string.blocker_chat_send_desc)
            applyBorderlessRipple(this)
            setOnClickListener { sendChatMessage() }
        }
        chatPill.addView(btnSend, LinearLayout.LayoutParams(dp(48), dp(48)))

        mainColumn.addView(
            chatPill,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        addView(mainColumn, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 7. In-View Frosted Override Confirmation Overlay (safe inside both AccessibilityOverlay & Activity)
        overrideConfirmCard = buildOverrideConfirmOverlay().apply {
            tag = "override_confirm_card"
        }
        overrideConfirmCard.visibility = View.GONE
        addView(overrideConfirmCard, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun buildOverrideConfirmOverlay(): FrameLayout {
        val backdrop = FrameLayout(context).apply {
            setBackgroundColor(Color.argb(190, 2, 7, 18))
            isClickable = true
            isFocusable = true
            setOnClickListener { hideOverrideConfirmation() }
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            isClickable = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F006152E"))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), CYAN_NEON)
            }
        }
        card.addView(TextView(context).apply {
            text = "Emergency Override"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        card.addView(TextView(context).apply {
            text = "জরুরি ফোন কল, অসুস্থতা বা গুরুত্বপূর্ণ প্রয়োজনে সাময়িকভাবে এই App Block বন্ধ করতে চাও?"
            textSize = 14f
            setTextColor(TEXT_MUTED)
            setPadding(0, dp(8), 0, dp(16))
        })
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(TextView(context).apply {
            text = "থাক, ফোকাসে থাকবো"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(TEXT_MUTED)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { hideOverrideConfirmation() }
        })
        btnRow.addView(TextView(context).apply {
            tag = "btn_confirm_override_yes"
            text = "হ্যাঁ, Override করো"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#021024"))
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(CYAN_BRIGHT)
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { executeEmergencyOverride() }
        })
        card.addView(btnRow)
        backdrop.addView(
            card,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = dp(24)
                rightMargin = dp(24)
            }
        )
        return backdrop
    }

    private fun makeTopActionPill(
        label: String,
        tagName: String,
        contentDesc: String,
        accentStroke: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        tag = tagName
        text = label
        textSize = 11.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (accentStroke) CYAN_BRIGHT else Color.WHITE)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(48)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        contentDescription = contentDesc
        background = GradientDrawable().apply {
            setColor(if (accentStroke) Color.parseColor("#CC0A2550") else GLASS_SURFACE)
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), if (accentStroke) CYAN_NEON else Color.parseColor("#4D7DD3FC"))
        }
        setOnClickListener { onClick() }
    }

    private fun makeGlassQuestionPill(
        glyph: String,
        label: String,
        tagName: String,
        contentDesc: String,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        tag = tagName
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(50)
        setPadding(dp(14), dp(8), dp(16), dp(8))
        contentDescription = contentDesc
        background = makePillDrawable(selected = false)

        val iconCircle = TextView(context).apply {
            text = glyph
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CYAN_BRIGHT)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#3314A5E9"))
                setStroke(dp(1), Color.parseColor("#AA38BDF8"))
            }
        }
        addView(iconCircle, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })

        val tvLabel = TextView(context).apply {
            text = label
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(tvLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val chevron = TextView(context).apply {
            text = "›"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CYAN_BRIGHT)
            gravity = Gravity.CENTER
        }
        addView(chevron, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setOnClickListener { onClick() }
    }

    private fun makePillDrawable(selected: Boolean): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        if (selected) intArrayOf(Color.parseColor("#D60D4B8C"), Color.parseColor("#D60A2F63"))
        else intArrayOf(PILL_FILL_TOP, PILL_FILL_BOT)
    ).apply {
        cornerRadius = dp(26).toFloat()
        setStroke(dp(1), if (selected) CYAN_BRIGHT else CYAN_BORDER)
    }

    private fun updateQuestionChipHighlights() {
        btnQAnalyzed.background = makePillDrawable(activeQuestion == QuickQuestion.ANALYZED)
        btnQWhyBlocked.background = makePillDrawable(activeQuestion == QuickQuestion.WHY_BLOCKED)
        btnQHowLong.background = makePillDrawable(activeQuestion == QuickQuestion.HOW_LONG)
    }

    private fun applyBorderlessRipple(target: View) {
        val rippleAttr = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, rippleAttr, true) &&
            rippleAttr.resourceId != 0
        ) {
            target.setBackgroundResource(rippleAttr.resourceId)
        } else {
            target.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    fun applySafeInsets(topInset: Int, bottomInset: Int, imeBottom: Int) {
        val topPad = maxOf(dp(14), topInset + dp(8))
        val bottomPad = maxOf(bottomInset, imeBottom) + dp(12)
        mainColumn.setPadding(dp(16), topPad, dp(16), bottomPad)
        heroStage.visibility = if (imeBottom > dp(80)) View.GONE else View.VISIBLE
    }

    fun bind(intent: Intent?) {
        currentIntent = intent
        activeQuestion = null
        chatHistory.clear()
        answerCard.visibility = View.GONE
        overrideConfirmCard.visibility = View.GONE
        updateQuestionChipHighlights()

        // Immediately bind synchronous intent/label info for 0-frame first paint
        val immediateLabel = intent?.getStringExtra(FocusBlockerActivity.EXTRA_BLOCKED_APP_LABEL)
            ?.takeIf { it.isNotBlank() }
            ?: LifeMonitorPreferences.getLastBlockContext(context)?.appLabel
            ?: "App"
        val immediateMode = intent?.getStringExtra(FocusBlockerActivity.EXTRA_FOCUS_MODE)
            ?.takeIf { it.isNotBlank() }
            ?: LifeMonitorPreferences.getLastBlockContext(context)?.mode
            ?: "FOCUS"
        tvGuardBadge.text = "$immediateLabel • $immediateMode"
        tvHeadline.text = "App Blocked"
        tvMicroStatus.text = "$immediateLabel is protected by ARKITAK Guardian for your focus."

        ensureScope().launch {
            val snap = FocusBlockerDetailsProvider.loadSnapshot(context, currentIntent)
            telemetrySnapshot = snap
            bindSnapshot(snap)
            startCountdownUpdates()
        }
    }

    fun unbind() {
        countdownJob?.cancel()
        countdownJob = null
        chatJob?.cancel()
        chatJob = null
        scope?.cancel()
        scope = null
    }

    fun onBackRequested(): Boolean {
        if (overrideConfirmCard.visibility == View.VISIBLE) {
            hideOverrideConfirmation()
            return true
        }
        if (answerCard.visibility == View.VISIBLE) {
            collapseAnswerCard()
            return true
        }
        return false
    }

    private fun ensureScope(): CoroutineScope {
        val existing = scope
        if (existing != null) return existing
        return CoroutineScope(SupervisorJob() + Dispatchers.Main).also { scope = it }
    }

    private fun bindSnapshot(snap: FocusBlockerDetailsProvider.BlockTelemetrySnapshot) {
        val modeShort = when (snap.mode) {
            "APP_LOCK" -> "APP LOCK"
            "BEHAVIOR_GUARD" -> "5H+ GUARD"
            "STRIKE_LIMIT" -> "STRIKE ${snap.strikeLevel}/4"
            else -> snap.mode
        }
        val remText = formatShortRemaining(snap.endMs, snap.nowMs)
        tvGuardBadge.text = if (remText.isNotEmpty()) {
            "${snap.appLabel} • $modeShort • $remText"
        } else {
            "${snap.appLabel} • $modeShort"
        }
        val baselineDiff = snap.todayTotalScreenMinutes - snap.normalBaselineMinutes
        tvMicroStatus.text = if (snap.post5hDeepAnalysisActive) {
            "${snap.appLabel} is blocked • Screen ${snap.todayTotalScreenMinutes}m (+${baselineDiff}m over 5h)"
        } else if (snap.mode == "APP_LOCK" && snap.explicitReason.isNotBlank()) {
            "${snap.appLabel} is locked • ${snap.explicitReason}"
        } else {
            "${snap.appLabel} is temporarily blocked for your focus and digital well-being."
        }
    }

    private fun formatShortRemaining(endMs: Long, nowMs: Long): String {
        if (endMs <= nowMs) return ""
        val remSec = ((endMs - nowMs) + 999L) / 1000L
        val h = remSec / 3600L
        val m = (remSec % 3600L) / 60L
        val s = remSec % 60L
        return when {
            h >= 24L -> "${h / 24L}d ${h % 24L}h"
            h > 0L -> String.format(Locale.US, "%dh %02dm", h, m)
            else -> String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private fun startCountdownUpdates() {
        countdownJob?.cancel()
        countdownJob = ensureScope().launch {
            while (isActive) {
                telemetrySnapshot?.let { snap ->
                    val updated = snap.copy(nowMs = System.currentTimeMillis())
                    telemetrySnapshot = updated
                    bindSnapshot(updated)
                    if (activeQuestion == QuickQuestion.HOW_LONG && answerCard.visibility == View.VISIBLE) {
                        tvAnswerBody.text = FocusBlockerDetailsProvider.buildHowLongAnswer(updated)
                    }
                }
                delay(1_000L)
            }
        }
    }

    private fun onQuestionTapped(q: QuickQuestion) {
        if (activeQuestion == q && answerCard.visibility == View.VISIBLE) {
            collapseAnswerCard()
            return
        }
        activeQuestion = q
        updateQuestionChipHighlights()
        ensureScope().launch {
            val snap = telemetrySnapshot ?: FocusBlockerDetailsProvider.loadSnapshot(context, currentIntent)
            telemetrySnapshot = snap
            tvAnswerTitle.text = when (q) {
                QuickQuestion.ANALYZED -> "ARKITAK • ANALYZED DATA"
                QuickQuestion.WHY_BLOCKED -> "ARKITAK • BLOCK REASON"
                QuickQuestion.HOW_LONG -> "ARKITAK • DURATION & UNLOCK"
            }
            tvAnswerBody.text = FocusBlockerDetailsProvider.answerQuickQuestion(snap, q)
            answerCard.visibility = View.VISIBLE
            answerScroll.post { answerScroll.fullScroll(View.FOCUS_UP) }
        }
    }

    private fun collapseAnswerCard() {
        activeQuestion = null
        updateQuestionChipHighlights()
        answerCard.visibility = View.GONE
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        return true
    }

    private fun sendChatMessage() {
        val text = chatInput.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        if (chatJob?.isActive == true) return
        chatInput.setText("")
        hideKeyboard()

        activeQuestion = null
        updateQuestionChipHighlights()
        chatHistory += ("user" to text)
        tvAnswerTitle.text = "CHAT WITH ARKITAK"
        renderChatTranscript(pendingStatus = "ARKITAK is checking telemetry...")
        answerCard.visibility = View.VISIBLE

        chatJob = ensureScope().launch {
            val appCtx = context.applicationContext
            runCatching { CommanderProfile.analyzeAndRecordEmotion(appCtx, text) }
            val snap = telemetrySnapshot ?: FocusBlockerDetailsProvider.loadSnapshot(context, currentIntent)
            telemetrySnapshot = snap
            var dismissIfUnblocked = false
            val replyText = withContext(Dispatchers.IO) {
                val sysPrompt = FocusBlockerDetailsProvider.buildLlmSystemPrompt(snap, appCtx)
                val sharedPrefs = (appCtx as? com.jarvis.assistant.JarvisApp)?.preferences
                val mainKey = sharedPrefs?.apiKey?.trim()?.takeIf { it.isNotBlank() }
                    ?: runCatching { AppPreferences(appCtx).apiKey.trim() }.getOrDefault("")
                when {
                    mainKey.isNotBlank() -> {
                        val res = GeminiText.chatWithTools(
                            ctx = appCtx,
                            apiKey = mainKey,
                            system = sysPrompt,
                            turns = chatHistory.takeLast(8),
                            tools = ArkitakToolCatalog.allFunctionDeclarationsArray(),
                            onToolStep = { toolName, _ ->
                                post { renderChatTranscript(pendingStatus = "ARKITAK is executing $toolName...") }
                            }
                        ) { toolName, toolArgs ->
                            ArkitakToolDispatcher.execute(
                                ctx = appCtx,
                                name = toolName,
                                args = toolArgs,
                                origin = ArkitakToolDispatcher.Origin.BLOCKER_CHAT,
                                ownerVerified = true
                            )
                        }
                        val unblockToolsRan = res.toolCalls.any {
                            it.name in setOf("focus_discipline_mode", "unlock_app", "life_activity_monitor")
                        }
                        if (unblockToolsRan) {
                            val blockedPkg = snap.blockedPackage
                            val dismissedByTool = res.toolCalls.any {
                                it.result.optBoolean("overlayDismissed", false) ||
                                    (it.name == "focus_discipline_mode" &&
                                        it.args.optString("action").lowercase(Locale.US) in setOf("dismiss_overlay", "hide_overlay", "remove_overlay", "unblock_app", "unblock_apps", "end_panic_focus", "stop_focus", "end_focus", "grant_excuse", "emergency_override") &&
                                        it.result.optBoolean("success", false))
                            }
                            if (dismissedByTool ||
                                (blockedPkg.isNotBlank() && !FocusAndDisciplineController.isPackageBlockedNow(appCtx, blockedPkg)) ||
                                LifeMonitorPreferences.getActiveExcuse(appCtx) != null
                            ) {
                                dismissIfUnblocked = true
                            }
                        }
                        res.text?.trim()?.takeIf { it.isNotBlank() }
                            ?: if (!res.error.isNullOrBlank()) {
                                "${res.error}\n\nপ্রয়োজনে উপরে ডানদিকে 'Override' ট্যাপ করে বা Home-এ গিয়ে ভয়েস/চ্যাট দিয়ে আনব্লক করতে পারো।"
                            } else {
                                FocusBlockerDetailsProvider.buildOfflineFallbackReply(snap, text)
                            }
                    }
                    ChatLlm.isConfigured(context) -> {
                        val res = ChatLlm.chat(context, sysPrompt, chatHistory.takeLast(8))
                        res.text?.trim()?.takeIf { it.isNotBlank() }
                            ?: FocusBlockerDetailsProvider.buildOfflineFallbackReply(snap, text)
                    }
                    else -> FocusBlockerDetailsProvider.buildOfflineFallbackReply(snap, text)
                }
            }
            chatHistory += ("model" to replyText)
            renderChatTranscript(pendingStatus = null)
            if (dismissIfUnblocked) {
                InstantBlockShieldOverlay.dismiss()
                onOverrideCompleted()
            }
        }
    }

    private fun renderChatTranscript(pendingStatus: String?) {
        val sb = StringBuilder()
        chatHistory.takeLast(6).forEachIndexed { idx, (role, msg) ->
            if (idx > 0) sb.append("\n\n")
            val speaker = if (role == "user") "You" else "ARKITAK"
            sb.append("$speaker: $msg")
        }
        if (!pendingStatus.isNullOrBlank()) {
            sb.append("\n\n").append(pendingStatus)
        }
        tvAnswerBody.text = sb.toString()
        answerScroll.post { answerScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun hideKeyboard() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(chatInput.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun showOverrideConfirmation() {
        overrideConfirmCard.visibility = View.VISIBLE
    }

    private fun hideOverrideConfirmation() {
        overrideConfirmCard.visibility = View.GONE
    }

    private fun executeEmergencyOverride() {
        ensureScope().launch {
            val blockedPkg = telemetrySnapshot?.blockedPackage?.takeIf { it.isNotBlank() }
                ?: currentIntent?.getStringExtra(FocusBlockerActivity.EXTRA_BLOCKED_PKG)
                ?: LifeMonitorPreferences.getLastBlockContext(context)?.packageName.orEmpty()
            withContext(Dispatchers.IO) {
                val appCtx = context.applicationContext
                if (blockedPkg.isNotBlank()) {
                    FocusAndDisciplineController.unblockSpecificApps(
                        appCtx,
                        listOf(blockedPkg),
                        reason = "Owner Emergency Override from FocusBlocker"
                    )
                }
                val focus = LifeMonitorPreferences.getActiveFocusState(appCtx)
                if (focus.isActive) {
                    FocusAndDisciplineController.endFocusSession(
                        appCtx,
                        confirmedByUser = true,
                        isEmergencyOverride = true,
                        overrideReason = "Owner Emergency Override from FocusBlocker"
                    )
                } else {
                    FocusAndDisciplineController.grantExcuse(
                        appCtx,
                        reason = "Owner Emergency Override from FocusBlocker",
                        hours = 2
                    )
                }
            }
            overrideConfirmCard.visibility = View.GONE
            onOverrideCompleted()
        }
    }
}
