package com.jarvis.assistant.offline

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
 * The text chat as a REAL overlay window: it floats above whatever app you are in (YouTube keeps playing, nothing
 * switches screens) and you can type and send right there. Same commands and same answers as ChatWindowActivity,
 * which only remains as the fallback when "Display over other apps" is not allowed.
 */
object ChatOverlay {
    private const val TAG = "ChatOverlay"
    private val main = Handler(Looper.getMainLooper())
    private var panel: Panel? = null

    fun canShow(ctx: Context): Boolean = Settings.canDrawOverlays(ctx.applicationContext)

    fun isShowing(): Boolean = panel != null

    fun show(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            val existing = panel
            if (existing != null) { existing.focusInput(); return@post }
            try {
                panel = Panel(app).also { it.attach() }
            } catch (e: Exception) {
                Log.w(TAG, "overlay could not be shown: ${e.message}")
                panel = null
                // last resort: the old full window
                try {
                    app.startActivity(
                        Intent(app, ChatWindowActivity::class.java)
                            .putExtra(ChatWindowActivity.EXTRA_NO_OVERLAY, true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatOverlay", e) }
            }
        }
    }

    fun hide() {
        main.post { panel?.detach(); panel = null }
    }

    private class Panel(private val ctx: Context) {
        private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private val history = mutableListOf<Pair<String, String>>()
        private lateinit var root: FrameLayout
        private lateinit var list: LinearLayout
        private lateinit var scroll: ScrollView
        private lateinit var input: EditText

        private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()
        private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

        /** FrameLayout that closes the overlay on the Back key (an overlay has no Activity to do it). */
        private inner class Root(c: Context) : FrameLayout(c) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) hide()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }

        fun attach() {
            val dm = ctx.resources.displayMetrics
            val cardW = minOf(dm.widthPixels - dp(24), dp(340))
            val cardH = (dm.heightPixels * 0.34f).toInt()

            root = Root(ctx)
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(10))
                background = rounded(0xFF0F1628.toInt(), 20)
                elevation = dp(8).toFloat()
            }
            root.addView(card, FrameLayout.LayoutParams(cardW, cardH))

            val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val title = TextView(ctx).apply { text = "ARKITAK"; setTextColor(Color.WHITE); textSize = 14f; setTypeface(typeface, Typeface.BOLD) }
            val offline = OfflineMode.isOffline(ctx)
            val sleeping = !offline && SleepMode.isSleeping(ctx)
            val mode = TextView(ctx).apply {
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
            val close = TextView(ctx).apply {
                text = "✕"; setTextColor(0xFF9BAAC4.toInt()); textSize = 20f
                setPadding(dp(14), dp(2), dp(4), dp(2))
                setOnClickListener { hide() }
            }
            header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(mode); header.addView(close)
            card.addView(header)

            list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            scroll = ScrollView(ctx).apply { addView(list) }
            card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })

            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            input = EditText(ctx).apply {
                hint = "লিখুন…"
                setHintTextColor(0xFF7788A5.toInt()); setTextColor(Color.WHITE); textSize = 14f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                maxLines = 4
                imeOptions = EditorInfo.IME_ACTION_SEND
                background = rounded(0xFF1B2540.toInt(), 18)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnEditorActionListener { _, actionId, _ -> if (actionId == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
            }
            val sendBtn = TextView(ctx).apply {
                text = "➤"; setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
                background = rounded(0xFF4F6BFF.toInt(), 22)
                setOnClickListener { send() }
            }
            row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(sendBtn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { leftMargin = dp(8) })
            card.addView(row)

            // Focusable (no FLAG_NOT_FOCUSABLE) so the keyboard works; touches outside the card go to the app behind it.
            // Placed in the upper part of the screen so the keyboard never covers it.
            val lp = WindowManager.LayoutParams(
                cardW, cardH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (dm.heightPixels * 0.08f).toInt()
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            }
            wm.addView(root, lp)
            focusInput()
        }

        fun focusInput() {
            root.post {
                input.requestFocus()
                try {
                    (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatOverlay", e) }
            }
        }

        fun detach() {
            scope.cancel()
            try {
                (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatOverlay", e) }
            try { wm.removeView(root) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatOverlay", e) }
        }

        private fun addBubble(text: String, user: Boolean): TextView {
            val tv = TextView(ctx).apply {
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
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        } catch (_: Exception) {
            false
        }

        private fun send() {
            val text = input.text.toString().trim()
            if (text.isEmpty()) return
            input.setText("")
            addBubble(text, true)
            val offlineReply = try { OfflineCommands.handle(ctx, text, null) } catch (e: Exception) { "Error: ${e.message}" }
            if (offlineReply != null) { addBubble(offlineReply, false); return }
            if (OfflineMode.isOffline(ctx)) {
                addBubble("Offline mode চালু — AI উত্তর দিতে পারছে না। 'help' লিখে কমান্ড দেখুন, অথবা 'offline off' লিখুন।", false); return
            }
            if (!hasInternet()) { addBubble("ইন্টারনেট নেই। AI-এর উত্তরের জন্য ইন্টারনেট লাগে; 'help' লিখে অফলাইন কমান্ড দেখুন।", false); return }
            if (!ChatLlm.isConfigured(ctx)) { addBubble(ChatLlm.UNCONFIGURED_MESSAGE, false); return }
            val waiting = addBubble("…", false)
            history.add("user" to text)
            while (history.size > 12 || (history.isNotEmpty() && history.first().first != "user")) history.removeAt(0)
            val turns = history.toList()
            scope.launch {
                val reply = ChatLlm.chat(ctx, SYSTEM, turns)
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
    }

    private val SYSTEM =
        "You are ARKITAK, the user's smart personal assistant developed by SHANTO. The user is typing in a small text chat window, " +
            "so reply with short, clear TEXT only. Vary how you address the owner naturally with context (e.g., My King, Boss, Sir, Shanto, or direct speech without any title) and use warm close-companion 'তুমি' (Tumi) in Bengali/Banglish by default rather than formal 'আপনি'. Reply in the user's language; " +
            "if the user writes Bangla or Banglish, answer in Bengali script. Never claim to have done anything " +
            "on the phone; you can only chat here.\n\n" +
            com.jarvis.assistant.security.DeveloperInfo.ownerIdentityPromptSection(includeSensitiveDob = true)
}
