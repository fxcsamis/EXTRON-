package com.jarvis.assistant.lifemonitor

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.jarvis.assistant.R
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.lifemonitor.FocusBlockerDetailsProvider.QuickQuestion
import com.jarvis.assistant.ui.popup.HudDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Fullscreen Panic-Mode-styled App Blocked Notice for ARKITAK.
 *
 * Visual layout preserves the custom full-bleed crimson hooded ARKITAK figure & "app blocked By ARKITAK"
 * artwork uncluttered in the center, places subtle safe escape controls along the top edge, and keeps
 * only concise quick-question buttons + an interactive "Chat with ARKITAK" input bar along the bottom.
 * Tapping any question button reveals an expandable real-data ARKITAK analysis panel.
 */
class FocusBlockerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BLOCKED_PKG = "blocked_pkg"
        const val EXTRA_BLOCKED_APP_LABEL = "blocked_app_label"
        const val EXTRA_FOCUS_MODE = "focus_mode"
        const val EXTRA_FOCUS_TITLE = "focus_title"
        const val EXTRA_BLOCK_REASON = "block_reason"
        const val EXTRA_END_MS = "focus_end_ms"
        const val EXTRA_INTERVENTION_ID = "intervention_id"
        const val EXTRA_SUB_ACTIVITY = "sub_activity"

        private val CRIMSON = Color.parseColor("#FF2E3B")
        private val CRIMSON_DIM = Color.parseColor("#88FF2E3B")
        private val CRIMSON_SOFT_FILL = Color.parseColor("#38FF2E3B")
        private val GLASS_DARK = Color.parseColor("#EC0A0306")
        private val CHIP_DARK = Color.parseColor("#D8120408")
        private val INPUT_FILL = Color.parseColor("#CC141115")
    }

    private lateinit var topBar: LinearLayout
    private lateinit var bottomDock: LinearLayout
    private lateinit var tvGuardBadge: TextView
    private lateinit var tvMicroStatus: TextView
    private lateinit var answerCard: LinearLayout
    private lateinit var tvAnswerTitle: TextView
    private lateinit var answerScroll: ScrollView
    private lateinit var tvAnswerBody: TextView
    private lateinit var chatInput: EditText
    private lateinit var btnSend: ImageButton

    private lateinit var btnQAnalyzed: TextView
    private lateinit var btnQWhyBlocked: TextView
    private lateinit var btnQHowLong: TextView

    private var telemetrySnapshot: FocusBlockerDetailsProvider.BlockTelemetrySnapshot? = null
    private var activeQuestion: QuickQuestion? = null
    private val chatHistory = ArrayList<Pair<String, String>>()
    private var countdownJob: Job? = null
    private var chatJob: Job? = null

    private var lastSafeTop = 0
    private var lastSafeBottom = 0
    private var lastImeBottom = 0

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configurePanicStyleWindow()
        buildContentView()
        applyEdgeToEdgeAndInsets()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (answerCard.visibility == View.VISIBLE) {
                    collapseAnswerCard()
                } else {
                    navigateSafelyHome()
                }
            }
        })

        reloadTelemetryAndBind()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        activeQuestion = null
        chatHistory.clear()
        answerCard.visibility = View.GONE
        updateQuestionChipHighlights()
        reloadTelemetryAndBind()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySystemBarStyling()
    }

    override fun onDestroy() {
        countdownJob?.cancel()
        chatJob?.cancel()
        super.onDestroy()
    }

    private fun configurePanicStyleWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
    }

    private fun applySystemBarStyling() {
        try {
            val ctrl = WindowInsetsControllerCompat(window, window.decorView)
            ctrl.isAppearanceLightStatusBars = false
            ctrl.isAppearanceLightNavigationBars = false
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } catch (_: Throwable) {
        }
    }

    private fun applyEdgeToEdgeAndInsets() {
        applySystemBarStyling()
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            if (safe.top != lastSafeTop || safe.bottom != lastSafeBottom || ime.bottom != lastImeBottom) {
                lastSafeTop = safe.top
                lastSafeBottom = safe.bottom
                lastImeBottom = ime.bottom
                topBar.setPadding(
                    dp(14),
                    maxOf(dp(14), safe.top + dp(8)),
                    dp(14),
                    dp(8)
                )
                val bottomPad = maxOf(safe.bottom, ime.bottom) + dp(12)
                bottomDock.setPadding(dp(14), dp(8), dp(14), bottomPad)
            }
            insets
        }
    }

    private fun buildContentView() {
        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = true
        }

        // Layer 0: Full-bleed user-supplied ARKITAK App Blocked artwork
        val bgArtwork = ImageView(this).apply {
            setImageResource(R.drawable.arkitak_app_blocked_bg)
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = getString(R.string.blocker_artwork_desc)
            isClickable = false
            isFocusable = false
        }
        rootFrame.addView(
            bgArtwork,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // Layer 1a: Top scrim for safe action controls
        val topScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(200, 0, 0, 0), Color.argb(95, 0, 0, 0), Color.TRANSPARENT)
            )
            isClickable = false
            isFocusable = false
        }
        rootFrame.addView(
            topScrim,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120), Gravity.TOP)
        )

        // Layer 1b: Bottom scrim so the baked bottom edge fades smoothly under our live interactive Chat bar
        val bottomScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(
                    Color.argb(248, 4, 1, 3),
                    Color.argb(232, 6, 2, 4),
                    Color.argb(170, 6, 2, 4),
                    Color.TRANSPARENT
                )
            )
            isClickable = false
            isFocusable = false
        }
        rootFrame.addView(
            bottomScrim,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(250), Gravity.BOTTOM)
        )

        // Layer 2: Minimal Top Guard Strip (App Badge + Home / SOS / Override)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(28), dp(14), dp(8))
        }

        tvGuardBadge = TextView(this).apply {
            tag = "blocked_app_badge"
            text = "ARKITAK GUARD"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(CHIP_DARK)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), CRIMSON_DIM)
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
                label = getString(R.string.blocker_return_home),
                tagName = "btn_return_home",
                contentDesc = "Return to home screen"
            ) { navigateSafelyHome() }.also {
                it.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            }
        )

        topBar.addView(
            makeTopActionPill(
                label = getString(R.string.blocker_emergency_call),
                tagName = "btn_emergency_call",
                contentDesc = "Open emergency dialer"
            ) { openEmergencyDialer() }.also {
                it.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            }
        )

        topBar.addView(
            makeTopActionPill(
                label = getString(R.string.blocker_override),
                tagName = "btn_emergency_override",
                contentDesc = "Emergency override to unblock",
                accentStroke = true
            ) { showEmergencyOverrideDialog() }
        )

        rootFrame.addView(
            topBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        // Layer 3: Bottom Interactive Area (Expandable Response Card + 3 Quick-Question Buttons + Chat with ARKITAK)
        bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(14))
            clipToPadding = false
        }

        // Expandable Answer / Live Chat Panel (hidden by default so artwork stays clean)
        answerCard = LinearLayout(this).apply {
            tag = "blocker_answer_card"
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            elevation = dp(10).toFloat()
            setPadding(dp(14), dp(10), dp(10), dp(12))
            background = GradientDrawable().apply {
                setColor(GLASS_DARK)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), CRIMSON_DIM)
            }
        }

        val cardHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvAnswerTitle = TextView(this).apply {
            text = "ARKITAK DETAILS"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(Color.parseColor("#FF7A83"))
        }
        cardHeader.addView(
            tvAnswerTitle,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val btnCloseAnswer = TextView(this).apply {
            tag = "btn_close_answer"
            text = "✕"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFB3BA"))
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

        val maxCardBodyPx = (resources.displayMetrics.heightPixels * 0.28f).toInt().coerceIn(dp(140), dp(260))
        answerScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxCardBodyPx, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = true
        }
        tvAnswerBody = TextView(this).apply {
            tag = "blocker_answer_body"
            text = ""
            textSize = 13f
            setTextColor(Color.parseColor("#F1F4F8"))
            setLineSpacing(dp(2).toFloat(), 1.15f)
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

        bottomDock.addView(
            answerCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        // Subtle 1-line summary caption above quick-question chips
        tvMicroStatus = TextView(this).apply {
            tag = "blocker_micro_status"
            text = "Tap a quick question below or chat with ARKITAK"
            textSize = 11.5f
            setTextColor(Color.parseColor("#D5DBE6"))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        bottomDock.addView(
            tvMicroStatus,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        // 3 Simple Quick-Question Buttons (horizontally centered / scrollable so never clipped or stacked awkwardly)
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
        }
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        btnQAnalyzed = makeQuestionChip(
            label = getString(R.string.blocker_q_analyzed),
            tagName = "btn_question_analyzed",
            contentDesc = "Show what ARKITAK analyzed"
        ) { onQuestionTapped(QuickQuestion.ANALYZED) }

        btnQWhyBlocked = makeQuestionChip(
            label = getString(R.string.blocker_q_reason),
            tagName = "btn_question_reason",
            contentDesc = "Show why this app was blocked"
        ) { onQuestionTapped(QuickQuestion.WHY_BLOCKED) }

        btnQHowLong = makeQuestionChip(
            label = getString(R.string.blocker_q_duration),
            tagName = "btn_question_duration",
            contentDesc = "Show how long this app is blocked"
        ) { onQuestionTapped(QuickQuestion.HOW_LONG) }

        chipsRow.addView(btnQAnalyzed, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        chipsRow.addView(btnQWhyBlocked, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        chipsRow.addView(btnQHowLong, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        chipsScroll.addView(
            chipsRow,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        bottomDock.addView(
            chipsScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        // Interactive "Chat with ARKITAK" Pill Bar (matches the uploaded mockup bottom card)
        val chatPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            elevation = dp(8).toFloat()
            background = GradientDrawable().apply {
                setColor(GLASS_DARK)
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.parseColor("#B8FF2E3B"))
            }
        }

        val avatarFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.BLACK)
                setStroke(dp(1), CRIMSON)
            }
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val avatarImg = ImageView(this).apply {
            setImageResource(R.drawable.ic_arkitak_logo)
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = null
            clipToOutline = true
        }
        avatarFrame.addView(avatarImg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        chatPill.addView(
            avatarFrame,
            LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                marginEnd = dp(10)
            }
        )

        val chatCenterCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val chatHeader = TextView(this).apply {
            val ssb = SpannableStringBuilder("Chat with ARKITAK")
            val idx = ssb.indexOf("ARKITAK")
            if (idx >= 0) {
                ssb.setSpan(ForegroundColorSpan(CRIMSON), idx, idx + 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(StyleSpan(Typeface.BOLD), idx, idx + 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            text = ssb
            textSize = 12f
            setTextColor(Color.parseColor("#EEF2F8"))
            setTypeface(typeface, Typeface.BOLD)
        }
        chatCenterCol.addView(
            chatHeader,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            }
        )

        chatInput = EditText(this).apply {
            tag = "blocker_chat_input"
            hint = getString(R.string.blocker_chat_hint)
            setHintTextColor(Color.parseColor("#8B95A5"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            minHeight = dp(40)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            contentDescription = "Type a message to ask ARKITAK"
            background = GradientDrawable().apply {
                setColor(INPUT_FILL)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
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
                marginEnd = dp(6)
            }
        )

        btnSend = ImageButton(this).apply {
            tag = "btn_blocker_chat_send"
            setImageResource(R.drawable.ic_blocker_send_plane)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = getString(R.string.blocker_chat_send_desc)
            applyBorderlessRipple(this)
            setOnClickListener { sendChatMessage() }
        }
        chatPill.addView(btnSend, LinearLayout.LayoutParams(dp(48), dp(48)))

        bottomDock.addView(
            chatPill,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        rootFrame.addView(
            bottomDock,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        setContentView(rootFrame)
    }

    private fun makeTopActionPill(
        label: String,
        tagName: String,
        contentDesc: String,
        accentStroke: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        tag = tagName
        text = label
        textSize = 11.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (accentStroke) Color.parseColor("#FFB3BA") else Color.WHITE)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(48)
        setPadding(dp(11), dp(8), dp(11), dp(8))
        contentDescription = contentDesc
        background = GradientDrawable().apply {
            setColor(if (accentStroke) Color.parseColor("#CC1D060B") else CHIP_DARK)
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), if (accentStroke) CRIMSON else Color.parseColor("#55FFFFFF"))
        }
        setOnClickListener { onClick() }
    }

    private fun makeQuestionChip(
        label: String,
        tagName: String,
        contentDesc: String,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        tag = tagName
        text = label
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor("#F5DCE0"))
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        contentDescription = contentDesc
        background = makeChipDrawable(selected = false)
        setOnClickListener { onClick() }
    }

    private fun makeChipDrawable(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(if (selected) CRIMSON_SOFT_FILL else CHIP_DARK)
        cornerRadius = dp(20).toFloat()
        setStroke(dp(1), if (selected) CRIMSON else CRIMSON_DIM)
    }

    private fun updateQuestionChipHighlights() {
        btnQAnalyzed.background = makeChipDrawable(activeQuestion == QuickQuestion.ANALYZED)
        btnQWhyBlocked.background = makeChipDrawable(activeQuestion == QuickQuestion.WHY_BLOCKED)
        btnQHowLong.background = makeChipDrawable(activeQuestion == QuickQuestion.HOW_LONG)
    }

    private fun applyBorderlessRipple(target: View) {
        val rippleAttr = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, rippleAttr, true) &&
            rippleAttr.resourceId != 0
        ) {
            target.setBackgroundResource(rippleAttr.resourceId)
        } else {
            target.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun reloadTelemetryAndBind() {
        lifecycleScope.launch {
            val snap = FocusBlockerDetailsProvider.loadSnapshot(this@FocusBlockerActivity, intent)
            telemetrySnapshot = snap
            bindTopBadge(snap)
            startCountdownUpdates()
        }
    }

    private fun bindTopBadge(snap: FocusBlockerDetailsProvider.BlockTelemetrySnapshot) {
        val modeShort = when (snap.mode) {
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
            "${snap.appLabel} blocked • Screen ${snap.todayTotalScreenMinutes}m (+${baselineDiff}m over 5h) • Tap a question"
        } else {
            "${snap.appLabel} blocked • Tap a question below or chat with ARKITAK"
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
        countdownJob = lifecycleScope.launch {
            while (isActive) {
                telemetrySnapshot?.let { snap ->
                    val updated = snap.copy(nowMs = System.currentTimeMillis())
                    telemetrySnapshot = updated
                    bindTopBadge(updated)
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
        lifecycleScope.launch {
            val snap = telemetrySnapshot ?: FocusBlockerDetailsProvider.loadSnapshot(this@FocusBlockerActivity, intent)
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

        chatJob = lifecycleScope.launch {
            val snap = telemetrySnapshot ?: FocusBlockerDetailsProvider.loadSnapshot(this@FocusBlockerActivity, intent)
            telemetrySnapshot = snap
            val replyText = withContext(Dispatchers.IO) {
                if (ChatLlm.isConfigured(this@FocusBlockerActivity)) {
                    val sysPrompt = FocusBlockerDetailsProvider.buildLlmSystemPrompt(snap)
                    val res = ChatLlm.chat(this@FocusBlockerActivity, sysPrompt, chatHistory.takeLast(8))
                    res.text?.trim()?.takeIf { it.isNotBlank() }
                        ?: FocusBlockerDetailsProvider.buildOfflineFallbackReply(snap, text)
                } else {
                    FocusBlockerDetailsProvider.buildOfflineFallbackReply(snap, text)
                }
            }
            chatHistory += ("model" to replyText)
            renderChatTranscript(pendingStatus = null)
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
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(chatInput.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun navigateSafelyHome() {
        try {
            startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
        } catch (_: Throwable) {
        }
        finish()
    }

    private fun openEmergencyDialer() {
        try {
            startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }
    }

    private fun showEmergencyOverrideDialog() {
        HudDialogBuilder(this)
            .setTitle("Emergency Override")
            .setMessage("জরুরি ফোন কল, অসুস্থতা বা গুরুত্বপূর্ণ প্রয়োজনে সাময়িকভাবে এই App Block বন্ধ করতে চাও?")
            .setPositiveButton("হ্যাঁ, Override করো") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        val focus = LifeMonitorPreferences.getActiveFocusState(applicationContext)
                        if (focus.isActive) {
                            FocusAndDisciplineController.endFocusSession(
                                applicationContext,
                                confirmedByUser = true,
                                isEmergencyOverride = true,
                                overrideReason = "Owner Emergency Override from FocusBlocker"
                            )
                        } else {
                            FocusAndDisciplineController.grantExcuse(
                                applicationContext,
                                reason = "Owner Emergency Override from FocusBlocker",
                                hours = 2
                            )
                        }
                    }
                    finish()
                }
            }
            .setNegativeButton("থাক, ফোকাসে থাকবো", null)
            .show()
    }
}
