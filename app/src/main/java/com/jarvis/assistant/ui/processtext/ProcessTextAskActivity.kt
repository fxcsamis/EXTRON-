package com.jarvis.assistant.ui.processtext

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.preferences.CommanderProfile
import com.jarvis.assistant.terminal.GeminiText
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.ui.popup.HudPopup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Global text-selection handler ("Ask ARKITAK") via Android's standard `ACTION_PROCESS_TEXT`.
 * Shows a frosted dark-navy/cyan floating card with instant Main-LLM assistance, quick actions,
 * follow-up chat, Copy, optional in-place Replace Text, and seamless handoff to ARKITAK Chat.
 */
class ProcessTextAskActivity : ComponentActivity() {

    companion object {
        @Volatile
        internal var llmOverrideForTest: (suspend (String, String, List<Pair<String, String>>) -> GeminiText.Reply)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var queryJob: Job? = null

    private var selectedText: String = ""
    private var isReadOnly: Boolean = true
    private var currentAnswer: String = ""
    private var lastUserPrompt: String = ""
    private val turns = mutableListOf<Pair<String, String>>()

    private lateinit var tvSelectedPreview: TextView
    private lateinit var tvAnswerStatus: TextView
    private lateinit var tvAnswerBody: TextView
    private lateinit var etFollowUp: EditText
    private lateinit var btnCopy: TextView
    private lateinit var btnReplace: TextView
    private lateinit var btnOpenChat: TextView
    private lateinit var scrollAnswer: ScrollView

    private val cardBg = Color.parseColor("#EC07152E")
    private val innerCardBg = Color.parseColor("#B80C2042")
    private val chipBg = Color.parseColor("#660E2752")
    private val cyanBorder = Color.parseColor("#8822D3EE")
    private val cyanBright = Color.parseColor("#38BDF8")
    private val textPrimary = Color.parseColor("#F1F7FF")
    private val textMuted = Color.parseColor("#94B3D8")

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            val lp = attributes
            lp.dimAmount = 0.65f
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                lp.blurBehindRadius = 48
            }
            attributes = lp
        }

        selectedText = extractSelectedText(intent)
        isReadOnly = intent?.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true) ?: true

        setContentView(buildUi())

        if (selectedText.isBlank()) {
            tvAnswerStatus.text = "NO TEXT SELECTED"
            tvAnswerBody.text = "Select some text in any app and choose \"Ask ARKITAK\" again, or type a question below."
        } else {
            runQuickAction("Ask / Explain", "Explain or answer clearly based on the selected text.")
        }
    }

    override fun onDestroy() {
        queryJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun extractSelectedText(intent: Intent?): String {
        if (intent == null) return ""
        val processText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim().orEmpty()
        if (processText.isNotEmpty()) return processText
        return intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun applyRipple(v: View) {
        val out = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)) {
            v.foreground = androidx.core.content.ContextCompat.getDrawable(this, out.resourceId)
        }
    }

    private fun buildUi(): View {
        val rootScrim = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#55020817"))
            setOnClickListener { finish() }
        }

        val maxCardWidth = dp(560)
        val dmWidth = resources.displayMetrics.widthPixels
        val cardWidth = if (dmWidth > 0) minOf((dmWidth * 0.92f).toInt(), maxCardWidth) else maxCardWidth

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            elevation = dp(16).toFloat()
            isClickable = true
            isFocusable = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(cardBg, Color.parseColor("#F2040D1F"))
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), cyanBorder)
            }
        }

        // Top Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_arkitak_logo)
            contentDescription = getString(R.string.ask_arkitak_action_label)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        header.addView(logo, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tvTitle = TextView(this).apply {
            text = getString(R.string.ask_arkitak_action_label)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textPrimary)
        }
        val tvSub = TextView(this).apply {
            text = getString(R.string.ask_arkitak_subtitle)
            textSize = 11.5f
            setTextColor(cyanBright)
        }
        titleCol.addView(tvTitle)
        titleCol.addView(tvSub)
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btnClose = ImageButton(this).apply {
            tag = "btn_ask_close"
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(textMuted)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = "Close Ask ARKITAK"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(chipBg)
            }
            applyRipple(this)
            setOnClickListener { finish() }
        }
        header.addView(btnClose, LinearLayout.LayoutParams(dp(48), dp(48)))
        card.addView(header)

        // Selected Text Preview Card
        var previewExpanded = false
        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(innerCardBg)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#4438BDF8"))
            }
            setOnClickListener {
                previewExpanded = !previewExpanded
                tvSelectedPreview.maxLines = if (previewExpanded) 20 else 4
            }
        }
        val tvSelectedLabel = TextView(this).apply {
            text = "SELECTED TEXT"
            textSize = 10f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(cyanBright)
        }
        tvSelectedPreview = TextView(this).apply {
            tag = "tv_selected_text_preview"
            text = if (selectedText.isBlank()) "(None)" else selectedText
            textSize = 13f
            setTextColor(textPrimary)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        previewBox.addView(tvSelectedLabel)
        previewBox.addView(tvSelectedPreview)
        card.addView(
            previewBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        )

        // Quick Action Pills
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipRow.addView(buildActionChip("Ask / Explain", "btn_chip_explain") {
            runQuickAction("Ask / Explain", "Explain or answer clearly based on the selected text.")
        })
        chipRow.addView(buildActionChip("Translate", "btn_chip_translate") {
            runQuickAction("Translate", "Translate this text cleanly into natural English and Bengali (whichever is more helpful based on source language).")
        })
        chipRow.addView(buildActionChip("Summarize", "btn_chip_summarize") {
            runQuickAction("Summarize", "Give a crisp, high-signal summary with key takeaways.")
        })
        chipRow.addView(buildActionChip("Rewrite", "btn_chip_rewrite") {
            runQuickAction("Rewrite", "Rewrite this text cleanly, politely, and naturally. Output the improved version ready to paste.")
        })
        val chipScroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }
        card.addView(
            chipScroller,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        // Answer Card
        val answerBox = LinearLayout(this).apply {
            tag = "ask_answer_card"
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC071733"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#5522D3EE"))
            }
        }
        tvAnswerStatus = TextView(this).apply {
            text = "ARKITAK"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(cyanBright)
        }
        scrollAnswer = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(190)
            ).apply {
                topMargin = dp(4)
            }
        }
        tvAnswerBody = TextView(this).apply {
            tag = "tv_ask_answer_body"
            text = "Thinking..."
            textSize = 14f
            setTextColor(textPrimary)
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextIsSelectable(true)
        }
        scrollAnswer.addView(tvAnswerBody)
        answerBox.addView(tvAnswerStatus)
        answerBox.addView(scrollAnswer)
        card.addView(
            answerBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        // Follow-up Input Bar
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(innerCardBg)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
        }
        etFollowUp = EditText(this).apply {
            tag = "et_ask_followup"
            hint = "Ask a follow-up..."
            setHintTextColor(textMuted)
            setTextColor(Color.WHITE)
            textSize = 13.5f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            minHeight = dp(48)
            background = null
            setPadding(dp(8), dp(6), dp(8), dp(6))
            contentDescription = "Ask a follow-up question about the selected text"
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    sendFollowUp()
                    true
                } else {
                    false
                }
            }
        }
        val btnSend = ImageButton(this).apply {
            tag = "btn_ask_send"
            setImageResource(R.drawable.ic_blocker_send_plane)
            setColorFilter(cyanBright)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = "Send follow-up question"
            background = null
            applyRipple(this)
            setOnClickListener { sendFollowUp() }
        }
        inputRow.addView(etFollowUp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(btnSend, LinearLayout.LayoutParams(dp(48), dp(48)))
        card.addView(
            inputRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        // Footer Action Buttons
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        btnCopy = buildFooterButton("Copy", "btn_ask_copy") {
            val toCopy = currentAnswer.ifBlank { selectedText }
            if (toCopy.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ARKITAK", toCopy))
                HudPopup.toast(this, "Copied to clipboard")
            }
        }
        btnReplace = buildFooterButton("Replace", "btn_ask_replace", accent = true) {
            if (!isReadOnly && currentAnswer.isNotBlank()) {
                val out = Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, currentAnswer)
                setResult(RESULT_OK, out)
                finish()
            }
        }.apply {
            visibility = View.GONE
        }
        btnOpenChat = buildFooterButton("Open in Chat", "btn_ask_open_chat") {
            openInArkitakChat()
        }

        footer.addView(btnCopy, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(8) })
        footer.addView(btnReplace, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(8) })
        footer.addView(btnOpenChat, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        card.addView(
            footer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        )

        val scrollCard = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val cardLp = FrameLayout.LayoutParams(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        rootScrim.addView(scrollCard, cardLp)

        ViewCompat.setOnApplyWindowInsetsListener(rootScrim) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(sysBars.left + dp(8), sysBars.top + dp(12), sysBars.right + dp(8), sysBars.bottom + dp(12))
            insets
        }
        return rootScrim
    }

    private fun buildActionChip(label: String, tagName: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            tag = tagName
            text = label
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textPrimary)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            contentDescription = "$label selected text"
            background = GradientDrawable().apply {
                setColor(chipBg)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#6638BDF8"))
            }
            applyRipple(this)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { onClick() }
        }

    private fun buildFooterButton(
        label: String,
        tagName: String,
        accent: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        tag = tagName
        text = label
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (accent) Color.parseColor("#041226") else textPrimary)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        contentDescription = label
        background = GradientDrawable().apply {
            setColor(if (accent) cyanBright else chipBg)
            cornerRadius = dp(18).toFloat()
            if (!accent) setStroke(dp(1), cyanBorder)
        }
        applyRipple(this)
        setOnClickListener { onClick() }
    }

    private fun runQuickAction(actionLabel: String, instruction: String) {
        val snippet = selectedText.ifBlank { return }
        val prompt = "$instruction\n\nSelected text:\n\"$snippet\""
        executePrompt(actionLabel, prompt)
    }

    private fun sendFollowUp() {
        val q = etFollowUp.text?.toString()?.trim().orEmpty()
        if (q.isBlank()) return
        etFollowUp.setText("")
        val prompt = if (turns.isEmpty() && selectedText.isNotBlank()) {
            "Selected text:\n\"$selectedText\"\n\nQuestion: $q"
        } else {
            q
        }
        executePrompt("Follow-up", prompt)
    }

    private fun executePrompt(label: String, userPrompt: String) {
        queryJob?.cancel()
        lastUserPrompt = userPrompt
        currentAnswer = ""
        btnReplace.visibility = View.GONE
        tvAnswerStatus.text = "ARKITAK • ${label.uppercase()}"
        tvAnswerBody.text = "Analyzing with ARKITAK Main LLM..."

        val prefs = (applicationContext as? JarvisApp)?.preferences ?: AppPreferences(applicationContext)
        val apiKey = prefs.apiKey.trim()
        val testOverride = llmOverrideForTest

        if (apiKey.isBlank() && testOverride == null) {
            tvAnswerStatus.text = "MAIN LLM API KEY MISSING"
            tvAnswerBody.text = "Main LLM Gemini API key is not configured. Open ARKITAK Settings -> API & Connection to set your key."
            return
        }

        turns += ("user" to userPrompt)
        queryJob = scope.launch {
            val reply = withContext(Dispatchers.IO) {
                val emotionReading = runCatching {
                    CommanderProfile.analyzeAndRecordEmotion(applicationContext, userPrompt)
                }.getOrNull()
                val emotionNote = emotionReading?.let {
                    CommanderProfile.emotionalAttunementNote(it)
                }.orEmpty()
                val commander = runCatching { CommanderProfile.promptBlock(applicationContext, prefs.userName) }.getOrDefault("")
                val sys = """
                    You are ARKITAK, intelligent companion helping the user directly from Android text selection ("Ask ARKITAK").
                    Respond concisely, accurately, and with subtle natural human warmth. Match the user's tone and language cleanly (using warm "তুমি" / Tumi in Bengali rather than formal "আপনি", unless requested otherwise).
                    You also have autonomous access to all your device, memory, web, focus, SMS, and routine tools — if the selected text or follow-up asks you to perform a real action (remember, search, message, schedule, inspect, etc.), call the tool directly and report honestly.
                    ${if (emotionNote.isNotBlank()) "$emotionNote\n" else ""}$commander
                """.trimIndent()
                val snapshotTurns = turns.takeLast(8)
                try {
                    if (testOverride != null) {
                        testOverride.invoke(apiKey, sys, snapshotTurns)
                    } else {
                        val toolReply = GeminiText.chatWithTools(
                            ctx = applicationContext,
                            apiKey = apiKey,
                            system = sys,
                            turns = snapshotTurns,
                            tools = com.jarvis.assistant.automation.tools.ArkitakToolCatalog.allFunctionDeclarationsArray(),
                            onToolStep = { toolName, _ ->
                                runOnUiThread { tvAnswerStatus.text = "ARKITAK • RUNNING $toolName" }
                            }
                        ) { toolName, toolArgs ->
                            com.jarvis.assistant.automation.tools.ArkitakToolDispatcher.execute(
                                ctx = applicationContext,
                                name = toolName,
                                args = toolArgs,
                                origin = com.jarvis.assistant.automation.tools.ArkitakToolDispatcher.Origin.PROCESS_TEXT,
                                ownerVerified = true
                            )
                        }
                        GeminiText.Reply(toolReply.text, toolReply.error)
                    }
                } catch (e: Exception) {
                    GeminiText.Reply(null, e.message ?: "Request failed")
                }
            }

            val answer = reply.text?.trim().orEmpty()
            if (answer.isNotBlank()) {
                currentAnswer = answer
                turns += ("model" to answer)
                tvAnswerStatus.text = "ARKITAK • ${label.uppercase()}"
                tvAnswerBody.text = answer
                btnReplace.visibility = if (!isReadOnly) View.VISIBLE else View.GONE
                scrollAnswer.post { scrollAnswer.fullScroll(View.FOCUS_UP) }
            } else {
                val err = reply.error?.trim().orEmpty().ifBlank { "Could not get a response from Gemini." }
                tvAnswerStatus.text = "ARKITAK • ERROR"
                tvAnswerBody.text = "Failed to get response: $err"
                btnReplace.visibility = View.GONE
            }
        }
    }

    private fun openInArkitakChat() {
        val app = applicationContext as? JarvisApp
        val promptToKeep = lastUserPrompt.ifBlank { selectedText }
        if (promptToKeep.isNotBlank()) {
            if (currentAnswer.isNotBlank()) {
                app?.chatRepository?.addTurn(promptToKeep, currentAnswer)
            } else {
                com.jarvis.assistant.background.JarvisConversationService.sendTextMessage(applicationContext, promptToKeep)
            }
        }
        val chatIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_INITIAL_TAB, MainActivity.TAB_CHAT)
        }
        startActivity(chatIntent)
        finish()
    }
}
