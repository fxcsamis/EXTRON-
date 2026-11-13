package com.jarvis.assistant.ui.popup

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.res.ResourcesCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.util.ErrorLog
import com.jarvis.assistant.util.Immersive
import org.json.JSONArray
import org.json.JSONObject

/** Colour themes of the Cyber HUD popup. */
object HudMode {
    const val NOTICE = "notice"      // purple
    const val CRITICAL = "critical"  // red - warnings and errors
    const val SUCCESS = "success"    // green - success and learning
    const val WARNING = "warning"    // amber

    private val danger = Regex(
        "error|fail|denied|invalid|unable|cannot|can't|couldn't|not allowed|blocked|danger|critical|wrong|missing|not granted|no api key|not enabled|timed out",
        RegexOption.IGNORE_CASE
    )
    private val caution = Regex("delete|remove|clear|reset|erase|forget|stop |disable|warning|caution|sure|discard", RegexOption.IGNORE_CASE)
    private val good = Regex("saved|success|done|enabled|connected|updated|copied|complete|ready|granted|learning|learned|active|started|added", RegexOption.IGNORE_CASE)

    fun guess(text: String): String = when {
        danger.containsMatchIn(text) -> CRITICAL
        caution.containsMatchIn(text) -> WARNING
        good.containsMatchIn(text) -> SUCCESS
        else -> NOTICE
    }

    fun color(mode: String): Int = when (mode) {
        CRITICAL -> 0xFFFF3450.toInt()
        SUCCESS -> 0xFF24FFB0.toInt()
        WARNING -> 0xFFFFB020.toInt()
        else -> 0xFFB06CFF.toInt()
    }

    fun icon(mode: String): String = when (mode) {
        CRITICAL -> "\u26A0"
        SUCCESS -> "\u2714"
        WARNING -> "!"
        else -> "\u25C6"
    }

    fun defaultTag(mode: String): String = when (mode) {
        CRITICAL -> "DANGER"
        SUCCESS -> "SUCCESS"
        WARNING -> "WARNING"
        else -> "NOTIFICATION"
    }
}

/** Fonts, sounds and small helpers shared by the HUD windows. */
internal object HudKit {
    fun dp(c: Context, v: Float) = v * c.resources.displayMetrics.density
    fun dpi(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun orbitron(c: Context): Typeface = ResourcesCompat.getFont(c, R.font.orbitron_bold) ?: Typeface.DEFAULT_BOLD
    fun rajdhani(c: Context): Typeface = ResourcesCompat.getFont(c, R.font.rajdhani_semibold) ?: Typeface.DEFAULT
    fun mono(c: Context): Typeface = ResourcesCompat.getFont(c, R.font.share_tech_mono_regular) ?: Typeface.MONOSPACE

    private val handler = Handler(Looper.getMainLooper())

    fun play(c: Context, res: Int, volume: Float, stopAfterMs: Long = 0L) {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isAudioSuppressed()) return
        try {
            val mp = MediaPlayer.create(c.applicationContext, res) ?: return
            mp.setVolume(volume, volume)
            mp.setOnCompletionListener { it.release() }
            mp.start()
            if (stopAfterMs > 0) {
                handler.postDelayed({
                    try {
                        if (mp.isPlaying) mp.stop()
                        mp.release()
                    } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("HudPopup", e) }
                }, stopAfterMs)
            }
        } catch (e: Exception) {
            ErrorLog.record(c, "HudSound", e.message ?: "sound failed")
        }
    }

    fun playOpen(c: Context, mode: String, volume: Float = 0.6f) {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isAudioSuppressed()) return
        play(c, R.raw.popup_open, volume)
        if (mode == HudMode.CRITICAL) {
            handler.postDelayed({ play(c, R.raw.alert_alarm, 0.65f, 2600L) }, 900L)
        }
    }

    fun beep() {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isAudioSuppressed()) return
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 35)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 70)
            handler.postDelayed({ tg.release() }, 200L)
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("HudPopup", e) }
    }
}

/** The chamfered, glowing popup frame with corner brackets and a slow scan line. */
internal class HudBoxView(context: Context, private val accent: Int) : LinearLayout(context) {

    private val path = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0071019.toInt() }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = HudKit.dp(context, 7f)
        color = (accent and 0x00FFFFFF) or 0x2A000000
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = HudKit.dp(context, 1.5f)
        color = accent
    }
    private val bracket = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = HudKit.dp(context, 3.2f)
        strokeCap = Paint.Cap.SQUARE
        color = accent
    }
    private val scan = Paint(Paint.ANTI_ALIAS_FLAG)
    private var scanFraction = -1f
    private var animator: ValueAnimator? = null
    private val cut = HudKit.dp(context, 16f)

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        setPadding(HudKit.dpi(context, 18), HudKit.dpi(context, 16), HudKit.dpi(context, 18), HudKit.dpi(context, 14))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        path.reset()
        val fw = w.toFloat()
        val fh = h.toFloat()
        path.moveTo(cut, 1f)
        path.lineTo(fw - 1f, 1f)
        path.lineTo(fw - 1f, fh - cut)
        path.lineTo(fw - cut, fh - 1f)
        path.lineTo(1f, fh - 1f)
        path.lineTo(1f, cut)
        path.close()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                scanFraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawPath(path, fill)
        canvas.drawPath(path, glow)
        canvas.drawPath(path, line)
        val w = width.toFloat()
        val h = height.toFloat()
        val b = HudKit.dp(context, 22f)
        val m = HudKit.dp(context, 5f)
        // corner brackets
        canvas.drawLines(floatArrayOf(m + cut, m, m + cut + b, m, m, m + cut, m, m + cut + b), bracket)
        canvas.drawLines(floatArrayOf(w - m - b, m, w - m, m, w - m, m, w - m, m + b), bracket)
        canvas.drawLines(floatArrayOf(m, h - m - b, m, h - m, m, h - m, m + b, h - m), bracket)
        canvas.drawLines(floatArrayOf(w - m - cut - b, h - m, w - m - cut, h - m, w - m, h - m - cut - b, w - m, h - m - cut), bracket)
        // scan line
        if (scanFraction >= 0f) {
            val y = scanFraction * h
            scan.shader = LinearGradient(0f, y - 30f, 0f, y + 2f, 0x00FFFFFF, (accent and 0x00FFFFFF) or 0x33000000, Shader.TileMode.CLAMP)
            canvas.drawRect(4f, y - 30f, w - 4f, y + 2f, scan)
        }
    }
}

private class MaxHeightScroll(context: Context, private val maxH: Int) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
    }
}

/** Drop-in replacement for MaterialAlertDialogBuilder / AlertDialog.Builder that shows the HUD popup. */
class HudDialogBuilder(context: Context) {

    internal val activity: Activity? = HudPopup.findActivity(context)

    internal var title: String? = null
    internal var message: String? = null
    internal var cancelable = true
    internal var forcedMode: String? = null
    internal var positiveText: String? = null
    internal var negativeText: String? = null
    internal var neutralText: String? = null
    internal var positive: DialogInterface.OnClickListener? = null
    internal var negative: DialogInterface.OnClickListener? = null
    internal var neutral: DialogInterface.OnClickListener? = null
    internal var choiceItems: Array<out CharSequence>? = null
    internal var choiceChecked = -1
    internal var choiceListener: DialogInterface.OnClickListener? = null
    internal var customView: View? = null
    internal var stats: JSONArray? = null

    fun setTitle(t: CharSequence?): HudDialogBuilder { title = t?.toString(); return this }
    fun setMessage(m: CharSequence?): HudDialogBuilder { message = m?.toString(); return this }
    fun setCancelable(c: Boolean): HudDialogBuilder { cancelable = c; return this }

    fun setPositiveButton(text: CharSequence, l: DialogInterface.OnClickListener?): HudDialogBuilder {
        positiveText = text.toString(); positive = l; return this
    }

    fun setNegativeButton(text: CharSequence, l: DialogInterface.OnClickListener?): HudDialogBuilder {
        negativeText = text.toString(); negative = l; return this
    }

    fun setNeutralButton(text: CharSequence, l: DialogInterface.OnClickListener?): HudDialogBuilder {
        neutralText = text.toString(); neutral = l; return this
    }

    fun setSingleChoiceItems(items: Array<out CharSequence>, checked: Int, l: DialogInterface.OnClickListener?): HudDialogBuilder {
        choiceItems = items; choiceChecked = checked; choiceListener = l; return this
    }

    /** The caller's own views (text fields, spinners) are shown inside the popup, so the code reading them keeps working. */
    fun setView(view: View): HudDialogBuilder { customView = view; return this }

    fun create(): HudDialog = HudDialog(this)

    fun show(): HudDialog = create().show()
}

class HudDialog internal constructor(private val b: HudDialogBuilder) {

    private var dialog: Dialog? = null
    private var box: View? = null
    private var typingRunnable: Runnable? = null
    private val handler = Handler(Looper.getMainLooper())
    private var closing = false

    private val iface = object : DialogInterface {
        override fun cancel() { dismiss() }
        override fun dismiss() { this@HudDialog.dismiss() }
    }

    fun show(): HudDialog {
        val activity = b.activity
        if (activity == null || activity.isFinishing || activity.isDestroyed) return this
        try {
            build(activity)
        } catch (e: Exception) {
            ErrorLog.record(activity, "HudDialog", "${e.javaClass.simpleName}: ${e.message}")
        }
        return this
    }

    fun dismiss() {
        handler.removeCallbacksAndMessages(null)
        try {
            dialog?.dismiss()
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("HudPopup", e) }
        dialog = null
        box = null
    }

    private fun finishWith(action: (() -> Unit)?) {
        if (closing) return
        closing = true
        HudKit.beep()
        val v = box
        if (v == null) {
            dismiss()
            action?.invoke()
            return
        }
        v.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(170L).withEndAction {
            dismiss()
            action?.invoke()
        }.start()
    }

    private fun build(activity: Activity) {
        val mode = b.forcedMode ?: HudMode.guess("${b.title.orEmpty()} ${b.message.orEmpty()}")
        val accent = HudMode.color(mode)
        val orbitron = HudKit.orbitron(activity)
        val rajdhani = HudKit.rajdhani(activity)
        val mono = HudKit.mono(activity)
        val metrics = activity.resources.displayMetrics
        fun dp(v: Int) = HudKit.dpi(activity, v)

        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.62f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        d.setCancelable(false)
        d.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP && b.cancelable) finishWith(null)
                true
            } else false
        }

        val root = FrameLayout(activity)
        val boxView = HudBoxView(activity, accent)
        val boxWidth = minOf((metrics.widthPixels * 0.92f).toInt(), dp(520))

        // header
        val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(activity).apply {
            text = "ARKITAK // SYSTEM"
            typeface = mono
            textSize = 10f
            setTextColor(0xFF7FB6CC.toInt())
            letterSpacing = 0.08f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        boxView.addView(top)

        val tagRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        tagRow.setPadding(0, dp(6), 0, dp(8))
        tagRow.addView(TextView(activity).apply {
            text = HudMode.icon(mode)
            textSize = 20f
            setTextColor(accent)
            setPadding(0, 0, dp(10), 0)
        })
        tagRow.addView(TextView(activity).apply {
            text = b.title?.takeIf { it.isNotBlank() }?.uppercase() ?: HudMode.defaultTag(mode)
            typeface = orbitron
            textSize = 15f
            letterSpacing = 0.12f
            setTextColor(accent)
            maxLines = 2
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        boxView.addView(tagRow)

        // scrolling content
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        b.stats?.let { arr ->
            if (arr.length() > 0) {
                val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val cell = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    cell.setPadding(dp(4), 0, dp(4), 0)
                    cell.addView(TextView(activity).apply {
                        text = s.optString("label"); typeface = mono; textSize = 8.5f; setTextColor(0xFF7FB6CC.toInt())
                    })
                    cell.addView(TextView(activity).apply {
                        text = s.optString("value"); typeface = orbitron; textSize = 11f; setTextColor(0xFFEAF7FF.toInt())
                    })
                    val track = FrameLayout(activity)
                    track.setBackgroundColor(0x33FFFFFF)
                    val fillBar = View(activity)
                    fillBar.setBackgroundColor(accent)
                    track.addView(fillBar, FrameLayout.LayoutParams(0, dp(3)))
                    cell.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(3) })
                    row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    val pct = s.optInt("pct", 0).coerceIn(0, 100)
                    track.post {
                        val target = track.width * pct / 100
                        ValueAnimator.ofInt(0, target).apply {
                            duration = 650L
                            addUpdateListener { va ->
                                fillBar.layoutParams = (fillBar.layoutParams as FrameLayout.LayoutParams).apply { width = va.animatedValue as Int }
                            }
                            start()
                        }
                    }
                }
                content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
            }
        }

        val msg = b.message.orEmpty()
        val bodyView = TextView(activity).apply {
            typeface = rajdhani
            textSize = 15.5f
            setTextColor(0xFFEAF7FF.toInt())
            setLineSpacing(0f, 1.1f)
        }
        if (msg.isNotBlank()) content.addView(bodyView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // single choice list
        b.choiceItems?.let { items ->
            val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            items.forEachIndexed { i, label ->
                val row = TextView(activity).apply {
                    text = (if (i == b.choiceChecked) "\u25CF  " else "\u25CB  ") + label
                    typeface = rajdhani
                    textSize = 16f
                    setTextColor(if (i == b.choiceChecked) accent else 0xFFEAF7FF.toInt())
                    setPadding(dp(12), dp(11), dp(12), dp(11))
                    background = GradientDrawable().apply {
                        setColor(0x14FFFFFF)
                        setStroke(dp(1), 0x33FFFFFF)
                    }
                    setOnClickListener {
                        finishWith { b.choiceListener?.onClick(iface, i) }
                    }
                }
                list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            }
            content.addView(list)
        }

        // caller's own fields (text inputs, spinners)
        b.customView?.let { v ->
            (v.parent as? ViewGroup)?.removeView(v)
            styleFields(v, accent, rajdhani)
            content.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }

        val scroll = MaxHeightScroll(activity, (metrics.heightPixels * 0.62f).toInt())
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(content)
        boxView.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // buttons
        val buttons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        buttons.alpha = 0f
        fun addButton(text: String?, primary: Boolean, role: String) {
            if (text == null) return
            val tv = TextView(activity).apply {
                this.text = text.uppercase()
                typeface = orbitron
                textSize = 11.5f
                letterSpacing = 0.1f
                gravity = Gravity.CENTER
                setTextColor(if (primary) 0xFF06121B.toInt() else accent)
                setPadding(dp(16), dp(11), dp(16), dp(11))
                background = GradientDrawable().apply {
                    cornerRadius = dp(5).toFloat()
                    if (primary) setColor(accent) else { setColor(0x00000000); setStroke(dp(1), accent) }
                }
                setOnClickListener {
                    finishWith {
                        when (role) {
                            "positive" -> b.positive?.onClick(iface, DialogInterface.BUTTON_POSITIVE)
                            "negative" -> b.negative?.onClick(iface, DialogInterface.BUTTON_NEGATIVE)
                            "neutral" -> b.neutral?.onClick(iface, DialogInterface.BUTTON_NEUTRAL)
                        }
                    }
                }
            }
            buttons.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        }
        addButton(b.neutralText, false, "neutral")
        addButton(b.negativeText, false, "negative")
        addButton(b.positiveText, true, "positive")
        if (buttons.childCount == 0 && b.choiceItems == null) addButton("OK", true, "positive")
        if (buttons.childCount > 0) {
            boxView.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
        }

        root.addView(boxView, FrameLayout.LayoutParams(boxWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        d.setContentView(root)
        d.show()
        Immersive.apply(d.window)
        dialog = d
        box = boxView

        // open animation + sound
        boxView.alpha = 0f
        boxView.scaleX = 0.82f
        boxView.scaleY = 0.82f
        boxView.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(300L)
            .setInterpolator(OvershootInterpolator(1.4f)).start()
        HudKit.playOpen(activity, mode)

        // typed message, then the buttons fade in
        val showButtons = Runnable { buttons.animate().alpha(1f).setDuration(220L).start() }
        if (msg.isBlank()) {
            handler.postDelayed(showButtons, 250L)
        } else if (msg.length > 260) {
            bodyView.text = msg
            handler.postDelayed(showButtons, 250L)
        } else {
            var shown = 0
            val r = object : Runnable {
                override fun run() {
                    shown = minOf(msg.length, shown + 2)
                    bodyView.text = msg.substring(0, shown)
                    if (shown < msg.length) handler.postDelayed(this, 14L) else showButtons.run()
                }
            }
            typingRunnable = r
            handler.postDelayed(r, 320L)
        }
    }

    private fun styleFields(v: View, accent: Int, font: Typeface) {
        when (v) {
            is EditText -> {
                v.setTextColor(0xFFEAF7FF.toInt())
                v.setHintTextColor(0x88EAF7FF.toInt())
                v.typeface = font
                v.background = GradientDrawable().apply {
                    setColor(0x59000000)
                    setStroke(HudKit.dpi(v.context, 1), accent)
                }
                v.setPadding(HudKit.dpi(v.context, 12), HudKit.dpi(v.context, 10), HudKit.dpi(v.context, 12), HudKit.dpi(v.context, 10))
            }
            is Spinner -> {
                v.setPopupBackgroundDrawable(ColorDrawable(0xFF0B1622.toInt()))
            }
            is TextView -> {
                v.setTextColor(0xFFCFE7F3.toInt())
                v.typeface = font
            }
            is ViewGroup -> for (i in 0 until v.childCount) styleFields(v.getChildAt(i), accent, font)
        }
    }
}

/** Replacement for the system Toast, plus helpers shared by the HUD popups. */
object HudPopup {

    private val main = Handler(Looper.getMainLooper())
    private var currentToast: Dialog? = null

    fun findActivity(context: Context?): Activity? {
        var c = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }

    @JvmStatic
    @JvmOverloads
    fun toast(context: Context, text: CharSequence?, long: Boolean = false) {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isOverlaySuppressed()) return
        val msg = text?.toString().orEmpty()
        if (msg.isBlank()) return
        main.post {
            val activity = findActivity(context)
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                try {
                    Toast.makeText(context.applicationContext, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("HudPopup", e) }
            } else {
                try {
                    showToast(activity, msg, HudMode.guess(msg), if (long) 4400L else 2800L)
                } catch (e: Exception) {
                    ErrorLog.record(activity, "HudToast", "${e.javaClass.simpleName}: ${e.message}")
                    try {
                        Toast.makeText(activity.applicationContext, msg, Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("HudPopup", e) }
                }
            }
        }
    }

    private fun closeToast() {
        try {
            currentToast?.dismiss()
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("HudPopup", e) }
        currentToast = null
    }

    private fun showToast(activity: Activity, msg: String, mode: String, ms: Long) {
        closeToast()
        val accent = HudMode.color(mode)
        fun dp(v: Int) = HudKit.dpi(activity, v)
        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            )
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val lp = attributes
            lp.gravity = Gravity.BOTTOM
            lp.y = dp(64)
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            lp.dimAmount = 0f
            attributes = lp
        }
        d.setCancelable(false)

        val bar = HudBoxView(activity, accent)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(16), dp(12), dp(16), dp(12))
        bar.addView(TextView(activity).apply {
            text = HudMode.icon(mode)
            textSize = 18f
            setTextColor(accent)
            setPadding(0, 0, dp(10), 0)
        })
        bar.addView(TextView(activity).apply {
            text = msg
            typeface = HudKit.rajdhani(activity)
            textSize = 15f
            setTextColor(0xFFEAF7FF.toInt())
            maxLines = 4
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val holder = FrameLayout(activity)
        holder.setPadding(dp(10), 0, dp(10), 0)
        holder.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        d.setContentView(holder)
        d.show()
        currentToast = d

        bar.alpha = 0f
        bar.translationY = dp(28).toFloat()
        bar.animate().alpha(1f).translationY(0f).setDuration(300L).setInterpolator(OvershootInterpolator(1.3f)).start()
        HudKit.playOpen(activity, if (mode == HudMode.CRITICAL) HudMode.NOTICE else mode, 0.35f)
        if (mode == HudMode.CRITICAL) HudKit.beep()

        main.postDelayed({
            if (currentToast === d) {
                bar.animate().alpha(0f).translationY(dp(20).toFloat()).setDuration(260L).withEndAction { closeToast() }.start()
            }
        }, ms)
    }
}
