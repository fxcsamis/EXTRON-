package com.jarvis.assistant.terminal

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.jarvis.assistant.util.ActivityLauncherHelper

/**
 * A small floating window that shows what the terminal is doing (command, status, last output lines) while
 * the terminal screen is not open, for example when ARKITAK runs commands by voice. Drag it by its title bar.
 * Needs "Display over other apps", which ARKITAK already uses; without it nothing is shown.
 */
object TerminalStatusOverlay {

    private const val TAG = "TerminalStatusOverlay"
    private const val MAX_LINES = 8
    private const val HIDE_AFTER_MS = 8_000L

    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private val hideRunnable = Runnable { remove() }

    private var wm: WindowManager? = null
    private var root: View? = null
    private var statusView: TextView? = null
    private var commandView: TextView? = null
    private var bodyView: TextView? = null

    fun onStart(ctx: Context, source: String, command: String) {
        if (TerminalActivity.visible) return
        val app = ctx.applicationContext
        main.post {
            main.removeCallbacks(hideRunnable)
            synchronized(lines) { lines.clear() }
            if (!ensure(app)) return@post
            statusView?.text = "running"
            statusView?.setTextColor(0xFFFFC857.toInt())
            commandView?.text = "[$source] $ $command"
            bodyView?.text = ""
        }
    }

    fun onLine(line: String) {
        if (root == null && TerminalActivity.visible) return
        val text = synchronized(lines) {
            lines.addLast(line.take(160))
            while (lines.size > MAX_LINES) lines.removeFirst()
            lines.joinToString("\n")
        }
        main.post { bodyView?.text = text }
    }

    fun onFinish(exitCode: Int, needsConfirmation: Boolean) {
        main.post {
            if (root == null) return@post
            when {
                needsConfirmation -> { statusView?.text = "needs your confirmation"; statusView?.setTextColor(0xFFFF9800.toInt()) }
                exitCode == 0 -> { statusView?.text = "done"; statusView?.setTextColor(0xFF66BB6A.toInt()) }
                else -> { statusView?.text = "failed (exit $exitCode)"; statusView?.setTextColor(0xFFEF5350.toInt()) }
            }
            main.removeCallbacks(hideRunnable)
            main.postDelayed(hideRunnable, HIDE_AFTER_MS)
        }
    }

    fun hide() {
        main.post { remove() }
    }

    private fun remove() {
        main.removeCallbacks(hideRunnable)
        val v = root ?: return
        try { wm?.removeView(v) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TerminalStatusOverlay", e) }
        root = null
        wm = null
        statusView = null
        commandView = null
        bodyView = null
    }

    /** Builds the window if it is not there yet. Returns false when Android does not allow overlays. */
    private fun ensure(app: Context): Boolean {
        if (root != null) return true
        if (!Settings.canDrawOverlays(app)) return false
        return try {
            val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val d = app.resources.displayMetrics.density
            fun dp(v: Int) = (v * d).toInt()

            val card = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(0xF2111820.toInt())
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), 0xFF2D3A4A.toInt())
                }
            }

            val title = LinearLayout(app).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(8), dp(8))
                background = GradientDrawable().apply {
                    setColor(0xFF1B2532.toInt())
                    cornerRadii = floatArrayOf(dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), 0f, 0f, 0f, 0f)
                }
            }
            title.addView(TextView(app).apply {
                text = "ARKITAK Terminal"
                setTextColor(0xFF7FDBFF.toInt())
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
            })
            val status = TextView(app).apply {
                setTextColor(0xFFFFC857.toInt())
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setPadding(dp(10), 0, 0, 0)
            }
            title.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            title.addView(TextView(app).apply {
                text = "Open"
                setTextColor(0xFF90CAF9.toInt())
                textSize = 12f
                setPadding(dp(8), dp(2), dp(8), dp(2))
                setOnClickListener {
                    ActivityLauncherHelper.startActivitySafely(
                        app, Intent(app, TerminalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            })
            title.addView(TextView(app).apply {
                text = "X"
                setTextColor(0xFFB0BEC5.toInt())
                textSize = 13f
                setPadding(dp(10), dp(2), dp(8), dp(2))
                setOnClickListener { remove() }
            })
            card.addView(title)

            val command = TextView(app).apply {
                setTextColor(0xFFE8EAED.toInt())
                textSize = 11f
                typeface = Typeface.MONOSPACE
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(12), dp(8), dp(12), dp(2))
            }
            card.addView(command)
            val body = TextView(app).apply {
                setTextColor(0xFFB8C7D9.toInt())
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setPadding(dp(12), dp(2), dp(12), dp(10))
            }
            card.addView(body)

            val width = minOf(dp(340), app.resources.displayMetrics.widthPixels - dp(24))
            val params = WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(12)
                y = dp(90)
            }

            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            title.setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = e.rawX
                        touchY = e.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = startX + (e.rawX - touchX).toInt()
                        params.y = startY + (e.rawY - touchY).toInt()
                        try { manager.updateViewLayout(card, params) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TerminalStatusOverlay", e) }
                        true
                    }
                    else -> false
                }
            }

            manager.addView(card, params)
            wm = manager
            root = card
            statusView = status
            commandView = command
            bodyView = body
            true
        } catch (e: Exception) {
            Log.w(TAG, "overlay failed: ${e.message}")
            false
        }
    }
}
