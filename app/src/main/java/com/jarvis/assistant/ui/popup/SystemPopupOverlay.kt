package com.jarvis.assistant.ui.popup

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/**
 * The shared "system window" popup (critical / warning / notice / code gen), now 100% native Kotlin views:
 * no WebView, no HTML/JS assets, no network. (The old HTML version never ran inside Android's WebView, which
 * is why only its raw test buttons were visible.)
 *
 * The popup is a centred card (chamfered HUD frame from HudPopup.kt). Only the card takes touches --
 * everything outside it passes straight through to the app below, so it can never freeze the screen.
 * Needs "Display over other apps"; without it show() logs the reason and falls back to DiagnosticsPopup's
 * notification path via [com.jarvis.assistant.util.ErrorLog] instead of failing silently.
 */
object SystemPopupOverlay {

    private const val TAG = "SystemPopupOverlay"
    private const val MAX_OPEN_MS = 5L * 60 * 1000
    private const val MAX_CODE_CHARS = 24_000
    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var root: View? = null
    private var onAckCallback: (() -> Unit)? = null
    private var onPreviewCallback: ((String) -> Unit)? = null
    private var autoCloseRunnable: Runnable? = null

    // live views of the open popup (main thread only)
    private var codeText: TextView? = null
    private var codeScroll: ScrollView? = null
    private var summaryHolder: LinearLayout? = null
    private var footer: LinearLayout? = null
    private var appCtx: Context? = null

    // Code Gen popup state. The log lives here (not in the views) so it survives the popup being swapped for a
    // warning window and re-opened in the middle of one task.
    private val codeLog = SpannableStringBuilder()
    private var statusView: TextView? = null
    private var codeTaskActive = false     // true from startCodeGen() until finishCodeGen()/close
    private var codeLive = false           // true while the task is still working (blinking cursor, running clock)
    private var codeStartedAt = 0L
    private var codeStatusLabel = ""
    private var codeStatusColor = 0
    private var cursorOn = true
    private var ticker: Runnable? = null

    /** What a line in the Code Gen window is, which decides its colour. */
    enum class Line { NOTE, CMD, OUT, ERR, OK }

    data class Stat(val label: String, val value: String, val pct: Int)

    /** An extra button in a popup, e.g. "ENABLE NOW" that jumps straight to the right Android settings screen. */
    data class Action(val label: String, val onClick: () -> Unit)

    // position/size the user chose by dragging / pressing -+ ; kept for the next popups too
    private var offsetX = 0
    private var offsetY = 0
    private val widthSteps = floatArrayOf(0.7f, 0.82f, 0.92f, 1.0f)
    private var widthStep = 2

    private const val RED = 0xFFFF3450.toInt()
    private const val AMBER = 0xFFFFB020.toInt()
    private const val VIOLET = 0xFFB388FF.toInt()
    private const val INK = 0xFFE8EDF5.toInt()

    // Code Gen palette: everything is purple-family (no green), commands brightest, errors magenta.
    private const val P_BRIGHT = 0xFFE9DBFF.toInt()
    private const val P_MAIN = 0xFFB388FF.toInt()
    private const val P_DIM = 0xFF8C70D6.toInt()
    private const val P_FRAME = 0xFF6C4BC4.toInt()
    private const val P_ERR = 0xFFFF6EE7.toInt()
    private const val P_OK = 0xFFD2B4FF.toInt()

    private fun accentFor(mode: String) = when (mode) {
        "critical" -> RED
        "warning" -> AMBER
        else -> VIOLET
    }

    // ------------------------------------------------------------------ building blocks

    private fun tv(c: Context, text: String, sp: Float, color: Int, bold: Boolean = false, mono: Boolean = false) =
        TextView(c).apply {
            this.text = text
            textSize = sp
            setTextColor(color)
            typeface = when {
                mono -> HudKit.mono(c)
                bold -> HudKit.orbitron(c)
                else -> HudKit.rajdhani(c)
            }
        }

    private fun button(c: Context, label: String, accent: Int, onClick: () -> Unit) = TextView(c).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 13f
        setTextColor(accent)
        typeface = HudKit.orbitron(c)
        setPadding(HudKit.dpi(c, 14), HudKit.dpi(c, 10), HudKit.dpi(c, 14), HudKit.dpi(c, 10))
        background = GradientDrawable().apply {
            setColor((accent and 0x00FFFFFF) or 0x22000000)
            setStroke(HudKit.dpi(c, 1), accent)
            cornerRadius = HudKit.dp(c, 6f)
        }
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun statRow(c: Context, s: Stat, accent: Int): View = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, HudKit.dpi(c, 4), 0, HudKit.dpi(c, 4))
        val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(tv(c, s.label, 12f, 0xFF9FB2C8.toInt(), mono = true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(tv(c, s.value, 12f, accent, mono = true))
        addView(head)
        addView(ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = s.pct.coerceIn(0, 100)
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x33FFFFFF)
        }, LinearLayout.LayoutParams(-1, HudKit.dpi(c, 4)))
    }

    private fun clearViews() {
        ticker?.let { main.removeCallbacks(it) }
        ticker = null
        codeText = null; codeScroll = null; summaryHolder = null; footer = null; statusView = null
    }

    /** Removes the popup (main thread). Safe to call any time. */
    private fun removeNow() {
        autoCloseRunnable?.let { main.removeCallbacks(it) }
        autoCloseRunnable = null
        val v = root
        if (v != null) try { wm?.removeView(v) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SystemPopupOverlay", e) }
        root = null
        wm = null
        onAckCallback = null
        clearViews()
    }

    private fun attach(c: Context, content: View): Boolean {
        val app = c.applicationContext
        if (!Settings.canDrawOverlays(app)) {
            Log.w(TAG, "no 'display over other apps' permission; popup skipped")
            try {
                com.jarvis.assistant.util.ErrorLog.record(
                    app, "Popup", "Popup could not be shown: 'Display over other apps' permission is off for ARKITAK.", silent = true
                )
            } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("SystemPopupOverlay", e) }
            return false
        }
        return try {
            removeNow()
            val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val d = app.resources.displayMetrics
            widthStep = 2 // every new popup starts wide; -/+ only changes the popup that is open
            val params = WindowManager.LayoutParams(
                (d.widthPixels * widthSteps[widthStep]).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER; x = offsetX; y = offsetY }
            manager.addView(content, params)
            wm = manager
            root = content
            appCtx = app
            val guard = Runnable { Log.w(TAG, "popup open for 5 minutes; removing it"); removeNow() }
            autoCloseRunnable = guard
            main.postDelayed(guard, MAX_OPEN_MS)
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not create the popup overlay: ${e.message}")
            try { com.jarvis.assistant.util.ErrorLog.record(app, "SystemPopupOverlay", "could not create the popup overlay", e) } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("SystemPopupOverlay", e) }
            false
        }
    }

    private fun layoutParamsOrNull(): WindowManager.LayoutParams? = root?.layoutParams as? WindowManager.LayoutParams

    private fun applyLayout(lp: WindowManager.LayoutParams) {
        val v = root ?: return
        try { wm?.updateViewLayout(v, lp) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SystemPopupOverlay", e) }
    }

    /** Finger-drag on [handle] moves the whole popup window. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable(handle: View) {
        var lastX = 0f
        var lastY = 0f
        handle.setOnTouchListener { _, e ->
            val lp = layoutParamsOrNull() ?: return@setOnTouchListener false
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { lastX = e.rawX; lastY = e.rawY; true }
                android.view.MotionEvent.ACTION_MOVE -> {
                    lp.x += (e.rawX - lastX).toInt()
                    lp.y += (e.rawY - lastY).toInt()
                    lastX = e.rawX; lastY = e.rawY
                    offsetX = lp.x; offsetY = lp.y
                    applyLayout(lp)
                    true
                }
                else -> true
            }
        }
    }

    private fun resize(delta: Int) {
        val lp = layoutParamsOrNull() ?: return
        val c = appCtx ?: return
        widthStep = (widthStep + delta).coerceIn(0, widthSteps.size - 1)
        lp.width = (c.resources.displayMetrics.widthPixels * widthSteps[widthStep]).toInt()
        applyLayout(lp)
    }

    private fun card(c: Context, accent: Int, id: String, tag: String): Pair<HudBoxView, LinearLayout> {
        val box = HudBoxView(c, accent)
        val header = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(tv(c, "⠿ $id", 10f, accent and 0x00FFFFFF or 0xAA000000.toInt(), mono = true), LinearLayout.LayoutParams(0, -2, 1f))
        fun ctl(label: String, onClick: () -> Unit) = tv(c, label, 16f, accent, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(HudKit.dpi(c, 12), HudKit.dpi(c, 2), HudKit.dpi(c, 12), HudKit.dpi(c, 2))
            isClickable = true
            setOnClickListener { onClick() }
        }
        header.addView(ctl("−") { resize(-1) })
        header.addView(ctl("+") { resize(+1) })
        box.addView(header, LinearLayout.LayoutParams(-1, -2))
        val title = tv(c, tag, 16f, accent, bold = true).apply { setPadding(0, HudKit.dpi(c, 4), 0, HudKit.dpi(c, 8)) }
        box.addView(title)
        makeDraggable(title)
        makeDraggable(header.getChildAt(0))
        val body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        box.addView(body, LinearLayout.LayoutParams(-1, -2))
        return box to body
    }

    private fun footerRow(c: Context, accent: Int): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        setPadding(0, HudKit.dpi(c, 12), 0, 0)
    }

    // ------------------------------------------------------------------ public API

    private fun show(
        context: Context, mode: String, tag: String, id: String,
        stats: List<Stat>, lines: List<String>, onAck: (() -> Unit)?, actions: List<Action> = emptyList(),
        ackLabel: String? = null
    ) {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isOverlaySuppressed()) return
        main.post {
            val c = context.applicationContext
            val accent = accentFor(mode)
            val (box, body) = card(c, accent, id, tag)
            stats.forEach { body.addView(statRow(c, it, accent)) }
            val scroll = ScrollView(c)
            val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
            lines.forEach { line ->
                col.addView(tv(c, line, 15f, INK).apply { setPadding(0, HudKit.dpi(c, 3), 0, HudKit.dpi(c, 3)); setTextIsSelectable(true) })
            }
            scroll.addView(col)
            body.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply {
                // cap the body height so long lists scroll instead of growing past the screen
            })
            val maxH = (c.resources.displayMetrics.heightPixels * 0.5f).toInt()
            scroll.layoutParams = LinearLayout.LayoutParams(-1, -2)
            scroll.post { if (scroll.height > maxH) scroll.layoutParams = LinearLayout.LayoutParams(-1, maxH) }
            // "ENABLE NOW"-style buttons: tap = do the action (e.g. open the exact settings screen) and close the popup
            actions.forEach { a ->
                body.addView(button(c, a.label, accent) {
                    removeNow()
                    try { a.onClick() } catch (e: Exception) { Log.w(TAG, "popup action failed: ${e.message}") }
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = HudKit.dpi(c, 8) })
            }
            val row = footerRow(c, accent)
            row.addView(button(c, ackLabel ?: if (actions.isEmpty()) "ACKNOWLEDGE" else "LATER", accent) {
                val cb = onAckCallback
                onAckCallback = null
                removeNow()
                try { cb?.invoke() } catch (e: Exception) { Log.w(TAG, "ack callback failed: ${e.message}") }
            })
            body.addView(row)
            if (attach(c, box)) {
                onAckCallback = onAck
            } else {
                // overlay not possible (permission off etc.): fall back to a notification so the alert is never lost
                try { DiagnosticsPopup.show(c, tag, lines.joinToString("\n")) } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("SystemPopupOverlay", e) }
            }
        }
    }

    /** Red alert: ARKITAK is about to take, or the phone itself hit, something serious (overheating, a risky command). */
    fun showCritical(
        context: Context, tag: String, lines: List<String>, stats: List<Stat> = emptyList(),
        id: String = "ARKITAK // ALERT", onAck: (() -> Unit)? = null,
        actions: List<Action> = emptyList(), ackLabel: String? = null
    ) = show(context, "critical", tag, id, stats, lines, onAck, actions, ackLabel)

    /** Amber warning: a moderate-risk step is about to run, or something needs a careful look. */
    fun showWarning(
        context: Context, tag: String, lines: List<String>, stats: List<Stat> = emptyList(),
        id: String = "ARKITAK // CAUTION", onAck: (() -> Unit)? = null,
        actions: List<Action> = emptyList()
    ) = show(context, "warning", tag, id, stats, lines, onAck, actions)

    /** Plain violet notification window -- the general-purpose popup (status updates, results, info). */
    fun showNotice(
        context: Context, tag: String, lines: List<String>, stats: List<Stat> = emptyList(),
        id: String = "ARKITAK // NOTICE", onAck: (() -> Unit)? = null,
        actions: List<Action> = emptyList()
    ) = show(context, "notice", tag, id, stats, lines, onAck, actions)

    // ------------------------------------------------------------------ Code Gen window (live terminal view)

    private fun fmtClock(ms: Long): String {
        val t = (ms / 1000).coerceAtLeast(0)
        return "%02d:%02d".format(t / 60, t % 60)
    }

    private fun statusText(): String =
        "● $codeStatusLabel  ·  ${fmtClock(SystemClock.elapsedRealtime() - codeStartedAt)}"

    private fun refreshStatus() {
        val v = statusView ?: return
        v.text = statusText()
        v.setTextColor(codeStatusColor)
    }

    /** Blinking cursor + running clock; only runs while the Code Gen window is on screen. */
    private fun startTicker() {
        ticker?.let { main.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (codeText == null) return
                cursorOn = !cursorOn
                if (codeLive) refreshStatus()
                // do not redraw while the person is selecting text to copy, it would drop the selection
                if (codeText?.hasSelection() != true) renderCode(scrollToEnd = false)
                main.postDelayed(this, 500L)
            }
        }
        ticker = r
        main.postDelayed(r, 500L)
    }

    private fun renderCode(scrollToEnd: Boolean) {
        val t = codeText ?: return
        val sb = SpannableStringBuilder(codeLog)
        if (codeLive && cursorOn) {
            val at = sb.length
            sb.append("▌")
            sb.setSpan(ForegroundColorSpan(P_BRIGHT), at, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        t.text = sb
        if (scrollToEnd) codeScroll?.post { codeScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun stripGlyph(s: String): String {
        var t = s
        for (g in listOf("✗ ", "✓ ", "▸ ", "… ", "! ", "→ ", "← ")) if (t.startsWith(g)) { t = t.removePrefix(g); break }
        return t
    }

    private fun looksLikeError(l: String): Boolean {
        val x = l.lowercase()
        return x.startsWith("error") || x.startsWith("e: ") || x.startsWith("fatal") || x.startsWith("npm err") ||
            "command not found" in x || "permission denied" in x || "no such file" in x || "traceback (most recent" in x ||
            "cannot find" in x || "failed" in x && ("error" in x || "fatal" in x)
    }

    private fun guessKind(t: String): Line = when {
        t.startsWith("$ ") -> Line.CMD
        t.startsWith("✗") || t.startsWith("! ") -> Line.ERR
        t.startsWith("✓") -> Line.OK
        t.startsWith("… ") || t.startsWith("→ ") || t.startsWith("← ") || t.startsWith("▸") -> Line.NOTE
        looksLikeError(t) -> Line.ERR
        else -> Line.OUT
    }

    private fun appendLog(text: String, kind: Line) {
        val start = codeLog.length
        val body = if (kind == Line.CMD) text else stripGlyph(text)
        val prefix = when (kind) {
            Line.CMD -> ""
            Line.NOTE -> "▸ "
            Line.OUT -> "│ "
            Line.ERR -> "✗ "
            Line.OK -> "✓ "
        }
        val color = when (kind) {
            Line.CMD -> P_BRIGHT
            Line.NOTE -> P_DIM
            Line.OUT -> P_MAIN
            Line.ERR -> P_ERR
            Line.OK -> P_OK
        }
        codeLog.append(prefix).append(body).append('\n')
        codeLog.setSpan(ForegroundColorSpan(color), start, codeLog.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (kind == Line.CMD || kind == Line.OK || kind == Line.ERR) {
            codeLog.setSpan(StyleSpan(Typeface.BOLD), start, codeLog.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (kind == Line.OUT && prefix.isNotEmpty()) {
            codeLog.setSpan(ForegroundColorSpan(P_FRAME), start, start + prefix.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (codeLog.length > MAX_CODE_CHARS) {
            var cut = codeLog.length - (MAX_CODE_CHARS * 3 / 4)
            val nl = codeLog.indexOf("\n", cut)
            if (nl in 0 until codeLog.length - 1) cut = nl + 1
            codeLog.delete(0, cut)
        }
    }

    /**
     * Starts (or, with [reset] = false, re-opens) the Code Gen window: a purple HUD terminal that stays open and is
     * filled live by pushCodeLine()/pushOutputLine()/setCodeStatus()/finishCodeGen(). Every line and every number in it
     * comes from the real task: nothing is pre-filled.
     */
    fun startCodeGen(context: Context, tag: String = "CODE GEN", reset: Boolean = true, onPreviewClicked: ((String) -> Unit)? = null) {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isOverlaySuppressed()) return
        main.post {
            val c = context.applicationContext
            if (reset) {
                codeLog.clear()
                codeStartedAt = SystemClock.elapsedRealtime()
                codeStatusLabel = "STARTING"
                codeStatusColor = P_BRIGHT
            }
            codeTaskActive = true
            codeLive = true
            val (box, body) = card(c, VIOLET, "ARKITAK // FORGE", tag)

            val status = tv(c, statusText(), 11f, codeStatusColor, mono = true).apply {
                setPadding(0, 0, 0, HudKit.dpi(c, 6))
                setShadowLayer(10f, 0f, 0f, 0x88B388FF.toInt())
            }
            body.addView(status)

            val scroll = ScrollView(c).apply {
                background = GradientDrawable().apply {
                    setColor(0xE6090514.toInt())
                    setStroke(HudKit.dpi(c, 1), P_FRAME)
                    cornerRadius = HudKit.dp(c, 4f)
                }
                setPadding(HudKit.dpi(c, 10), HudKit.dpi(c, 8), HudKit.dpi(c, 10), HudKit.dpi(c, 8))
            }
            val text = tv(c, "", 11.5f, P_MAIN, mono = true).apply {
                setShadowLayer(8f, 0f, 0f, 0x99B388FF.toInt())   // soft neon glow
                setLineSpacing(0f, 1.12f)
                setTextIsSelectable(true)
            }
            scroll.addView(text)
            body.addView(scroll, LinearLayout.LayoutParams(-1, (c.resources.displayMetrics.heightPixels * 0.42f).toInt()))
            val holder = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
            body.addView(holder)
            val row = footerRow(c, VIOLET)
            row.addView(button(c, "CLOSE", VIOLET) {
                codeTaskActive = false
                codeLive = false
                removeNow()
            })
            body.addView(row)
            if (attach(c, box)) {
                onPreviewCallback = onPreviewClicked
                codeText = text; codeScroll = scroll; summaryHolder = holder; footer = row; statusView = status
                renderCode(scrollToEnd = true)
                startTicker()
            }
        }
    }

    /** Appends one line to the live Code Gen window; ignored when no Code Gen task is open. */
    fun pushCodeLine(text: String, kind: Line? = null) {
        main.post {
            if (!codeTaskActive) return@post
            appendLog(text, kind ?: guessKind(text))
            renderCode(scrollToEnd = true)
        }
    }

    /** One line of real command output: shown as output, or as an error if it reads like one. Never as a command. */
    fun pushOutputLine(text: String) {
        main.post {
            if (!codeTaskActive) return@post
            appendLog(text, if (looksLikeError(text)) Line.ERR else Line.OUT)
            renderCode(scrollToEnd = true)
        }
    }

    /** Sets the status line at the top of the Code Gen window, e.g. "RUNNING · STEP 2". [kind] picks its colour. */
    fun setCodeStatus(label: String, kind: Line = Line.CMD) {
        main.post {
            if (!codeTaskActive) return@post
            codeStatusLabel = label
            codeStatusColor = when (kind) {
                Line.ERR -> P_ERR
                Line.OK -> P_OK
                Line.NOTE -> P_DIM
                else -> P_BRIGHT
            }
            refreshStatus()
        }
    }

    /** Ends the Code Gen task. [previewUrl] null means no local server was found: only the summary shows. */
    fun finishCodeGen(previewUrl: String?, summaryLines: List<String>, label: String = "DONE", success: Boolean = true) {
        main.post {
            if (!codeTaskActive) return@post
            codeTaskActive = false
            codeLive = false
            codeStatusLabel = label
            codeStatusColor = if (success) P_OK else P_ERR
            refreshStatus()
            renderCode(scrollToEnd = true)
            val holder = summaryHolder ?: return@post
            val c = appCtx ?: return@post
            holder.removeAllViews()
            summaryLines.forEach {
                holder.addView(tv(c, it, 14f, if (success) P_BRIGHT else P_ERR).apply {
                    setPadding(0, HudKit.dpi(c, 6), 0, 0)
                    setTextIsSelectable(true)
                    setShadowLayer(8f, 0f, 0f, 0x77B388FF.toInt())
                })
            }
            if (previewUrl != null) {
                footer?.addView(button(c, "PREVIEW", VIOLET) {
                    val cb = onPreviewCallback
                    try { cb?.invoke(previewUrl) } catch (e: Exception) { Log.w(TAG, "preview callback failed: ${e.message}") }
                }, 0)
            }
        }
    }

    /** Closes whatever is open right now (if anything). */
    fun close() {
        main.post {
            codeTaskActive = false
            codeLive = false
            removeNow()
        }
    }

    /** True while any popup is on screen. */
    fun isShowing(): Boolean = root != null
}
