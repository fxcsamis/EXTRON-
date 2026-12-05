package com.jarvis.assistant.offline

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.jarvis.assistant.chat.ChatLlm
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Text-only chat window that floats over any app (opened by voice: "open chat window", or from the offline
 * notification). Offline commands work without internet/LLM; everything else goes to Gemini as plain text.
 */
class ChatWindowActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private val history = mutableListOf<Pair<String, String>>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Normal case: show the chat as a real overlay above the current app and leave at once (no new screen).
        if (!intent.getBooleanExtra(EXTRA_NO_OVERLAY, false) && ChatOverlay.canShow(this)) {
            ChatOverlay.show(applicationContext)
            finish()
            overridePendingTransition(0, 0)
            return
        }
        window.setBackgroundDrawable(ColorDrawable(0x22000000))
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        )

        val root = FrameLayout(this)
        root.setOnClickListener { finish() }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = rounded(0xFF0F1628.toInt(), 20)
            isClickable = true
        }
        val cardH = (resources.displayMetrics.heightPixels * 0.34f).toInt()
        val cardW = minOf(resources.displayMetrics.widthPixels - dp(24), dp(340))
        root.addView(card, FrameLayout.LayoutParams(cardW, cardH, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12) })

        // header
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(this).apply {
            text = "ARKITAK"
            setTextColor(Color.WHITE); textSize = 14f; setTypeface(typeface, Typeface.BOLD)
        }
        val offline = OfflineMode.isOffline(this@ChatWindowActivity)
        val sleeping = !offline && SleepMode.isSleeping(this@ChatWindowActivity)
        val mode = TextView(this).apply {
            text = when {
                offline -> "● Offline mode"
                sleeping -> "● Sleep mode"
                else -> "● Online"
            }
            setTextColor(
                when {
                    offline -> 0xFFFFB86B.toInt()
                    sleeping -> 0xFF38BDF8.toInt()
                    else -> 0xFF6FE0B0.toInt()
                }
            )
            textSize = 11f
            setPadding(dp(10), 0, 0, 0)
        }
        val close = TextView(this).apply {
            text = "✕"; setTextColor(0xFF9BAAC4.toInt()); textSize = 20f
            setPadding(dp(14), dp(2), dp(4), dp(2))
            setOnClickListener { finish() }
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(mode)
        header.addView(close)
        card.addView(header)

        // messages
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll = ScrollView(this).apply { addView(list) }
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })

        // input row
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        input = EditText(this).apply {
            hint = "লিখুন…"
            setHintTextColor(0xFF7788A5.toInt()); setTextColor(Color.WHITE); textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = rounded(0xFF1B2540.toInt(), 18)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val sendBtn = TextView(this).apply {
            text = "➤"; setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
            background = rounded(0xFF4F6BFF.toInt(), 22)
            setOnClickListener { send() }
        }
        row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sendBtn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { leftMargin = dp(8) })
        card.addView(row)

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { send(); true } else false
        }

        setContentView(root)
        input.requestFocus()
    }

    private fun addBubble(text: String, user: Boolean): TextView {
        val tv = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE); textSize = 14f
            setTextIsSelectable(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(if (user) 0xFF1D3150.toInt() else 0xFF14233A.toInt(), 16)
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (user) Gravity.END else Gravity.START
            topMargin = dp(4); bottomMargin = dp(4)
            if (user) leftMargin = dp(40) else rightMargin = dp(40)
        }
        list.addView(tv, lp)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        return tv
    }

    private fun hasInternet(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    } catch (_: Exception) {
        false
    }

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        addBubble(text, true)

        val offlineReply = try {
            OfflineCommands.handle(this, text, this)
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
        if (offlineReply != null) {
            addBubble(offlineReply, false)
            return
        }
        if (OfflineMode.isOffline(this)) {
            addBubble("Offline mode চালু — AI উত্তর দিতে পারছে না। 'help' লিখে কমান্ড দেখুন, অথবা 'offline off' লিখুন।", false)
            return
        }
        if (!hasInternet()) {
            addBubble("ইন্টারনেট নেই। AI-এর উত্তরের জন্য ইন্টারনেট লাগে; 'help' লিখে অফলাইন কমান্ড দেখুন।", false)
            return
        }
        if (!ChatLlm.isConfigured(this)) {
            addBubble(ChatLlm.UNCONFIGURED_MESSAGE, false)
            return
        }
        val waiting = addBubble("…", false)
        history.add("user" to text)
        while (history.size > 12 || (history.isNotEmpty() && history.first().first != "user")) history.removeAt(0)
        val turns = history.toList()
        scope.launch {
            val reply = ChatLlm.chat(applicationContext, SYSTEM, turns)
            val answer = reply.text
            if (answer != null) {
                history.add("model" to answer)
                waiting.text = answer
            } else {
                if (history.isNotEmpty() && history.last().first == "user") history.removeAt(history.size - 1)
                waiting.text = reply.error ?: "উত্তর আনা গেল না: অজানা সমস্যা"
            }
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NO_OVERLAY = "no_overlay"
        private val SYSTEM =
            "You are ARKITAK, the user's smart personal assistant developed by SHANTO. The user is typing in a small text chat window, " +
                "so reply with short, clear TEXT only. Vary how you address the owner naturally with context (e.g., My King, Boss, Sir, Shanto, or direct speech without any title) and use warm close-companion 'তুমি' (Tumi) in Bengali/Banglish by default rather than formal 'আপনি'. Reply in the user's language; " +
                "if the user writes Bangla or Banglish, answer in Bengali script. Never claim to have done anything " +
                "on the phone; you can only chat here.\n\n" +
                com.jarvis.assistant.security.DeveloperInfo.ownerIdentityPromptSection(includeSensitiveDob = true)

        fun open(c: Context) {
            c.startActivity(
                Intent(c.applicationContext, ChatWindowActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    }
}
