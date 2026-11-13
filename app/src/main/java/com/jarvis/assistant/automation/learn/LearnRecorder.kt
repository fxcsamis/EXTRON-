package com.jarvis.assistant.automation.learn

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.util.DebugLog
import com.jarvis.assistant.util.LearnedTasks
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Learn mode. While active:
 *  - a red frame is drawn around the whole screen,
 *  - a red marker shows where the user tapped,
 *  - a small log window lists every tap / typed text / scroll / opened app, and whether the screen
 *    reacted ("changed" or "no visible change"),
 *  - the same actions are collected as plain-language steps that ARKITAK can repeat later.
 * Passwords are never recorded (only "password field (hidden)").
 */
object LearnRecorder {

    private val GREEN = Color.parseColor("#24FFB0")

    @Volatile
    var active = false
        private set

    @Volatile
    var taskName = ""
        private set

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val steps = ArrayList<String>()
    private val logs = ArrayList<String>()
    private var startedAt = 0L
    private var lastPackage = ""
    private var lastChangeAt = 0L

    private var pendingText: String? = null
    private var pendingField = ""
    private var pendingPassword = false
    private val flushRunnable = Runnable { flushTypedText() }

    private var service: JarvisAccessibilityService? = null
    private var windowManager: WindowManager? = null
    private var markerView: MarkerView? = null
    private var panelView: LinearLayout? = null
    private var logView: TextView? = null

    // ------------------------------------------------------------------ public api

    fun start(svc: JarvisAccessibilityService, name: String) {
        synchronized(lock) {
            steps.clear()
            logs.clear()
            pendingText = null
            lastPackage = ""
            startedAt = SystemClock.elapsedRealtime()
            taskName = name.trim()
            service = svc
            active = true
        }
        main.post { showOverlays(svc) }
        playOpenSound(svc)
        log("Learning started" + if (taskName.isNotEmpty()) ": $taskName" else "")
    }

    /** Stops recording and returns the recorded steps. */
    fun stop(): List<String> {
        flushTypedText()
        val result: List<String>
        synchronized(lock) {
            active = false
            result = ArrayList(steps)
        }
        main.removeCallbacks(flushRunnable)
        log("Learning stopped: ${result.size} steps")
        main.post { removeOverlays() }
        return result
    }

    fun onEvent(svc: JarvisAccessibilityService, e: AccessibilityEvent) {
        if (!active) return
        val pkg = e.packageName?.toString().orEmpty()
        if (pkg == svc.packageName) return // our own overlay

        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> onClick(svc, e, pkg, longPress = false)
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> onClick(svc, e, pkg, longPress = true)
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> onText(e)
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> onScroll(e)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> onWindow(svc, e, pkg)
        }
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            e.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            lastChangeAt = SystemClock.elapsedRealtime()
        }
    }

    // ------------------------------------------------------------------ event handlers

    private fun onClick(svc: JarvisAccessibilityService, e: AccessibilityEvent, pkg: String, longPress: Boolean) {
        flushTypedText()
        val node: AccessibilityNodeInfo? = try { e.source } catch (_: Exception) { null }
        val bounds = Rect()
        var label = ""
        var idName = ""
        var isPassword = false
        if (node != null) {
            try {
                node.getBoundsInScreen(bounds)
                isPassword = node.isPassword
                label = firstNonBlank(
                    node.text?.toString(),
                    node.contentDescription?.toString(),
                    e.text.joinToString(" "),
                    childLabel(node, 0)
                )
                idName = node.viewIdResourceName?.substringAfter(":id/").orEmpty()
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LearnRecorder", e) }
        }
        if (label.isBlank()) label = firstNonBlank(e.text.joinToString(" "), e.contentDescription?.toString())
        if (isPassword) label = "password field (hidden)"

        val verb = if (longPress) "Long-press" else "Tap"
        val what = when {
            label.isNotBlank() -> "$verb \"${label.take(60)}\""
            idName.isNotBlank() -> "$verb the element with id '$idName'"
            !bounds.isEmpty -> "$verb the screen at (${bounds.centerX()}, ${bounds.centerY()})"
            else -> "$verb an unnamed element"
        }
        addStep("$what in ${appLabel(svc, pkg)}")
        if (!bounds.isEmpty) main.post { markerView?.showAt(Rect(bounds)) }

        val clickAt = SystemClock.elapsedRealtime()
        main.postDelayed({
            if (!active) return@postDelayed
            if (lastChangeAt >= clickAt) log("   -> screen changed") else log("   -> NO visible change")
        }, 900L)
    }

    private fun onText(e: AccessibilityEvent) {
        val node: AccessibilityNodeInfo? = try { e.source } catch (_: Exception) { null }
        val pass = try { node?.isPassword == true } catch (_: Exception) { false }
        synchronized(lock) {
            pendingText = if (pass) "" else e.text.joinToString("")
            pendingPassword = pass
            pendingField = firstNonBlank(
                try { node?.hintText?.toString() } catch (_: Exception) { null },
                try { node?.contentDescription?.toString() } catch (_: Exception) { null },
                try { node?.viewIdResourceName?.substringAfter(":id/") } catch (_: Exception) { null },
                "text field"
            )
        }
        main.removeCallbacks(flushRunnable)
        main.postDelayed(flushRunnable, 1500L)
    }

    private fun flushTypedText() {
        val text: String?
        val field: String
        val pass: Boolean
        synchronized(lock) {
            text = pendingText
            field = pendingField
            pass = pendingPassword
            pendingText = null
        }
        if (text == null) return
        when {
            pass -> addStep("Type the password (hidden, ask the user) into \"$field\"")
            text.isNotBlank() -> addStep("Type \"${text.take(80)}\" into \"$field\"")
        }
    }

    private fun onScroll(e: AccessibilityEvent) {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            when {
                e.scrollDeltaY > 0 -> "down"
                e.scrollDeltaY < 0 -> "up"
                e.scrollDeltaX != 0 -> "sideways"
                else -> ""
            }
        } else ""
        val step = "Scroll $dir".trim()
        val last = synchronized(lock) { steps.lastOrNull() }
        if (last != null && last.startsWith("Scroll")) return
        addStep(step)
    }

    private fun onWindow(svc: JarvisAccessibilityService, e: AccessibilityEvent, pkg: String) {
        if (pkg.isBlank()) return
        if (pkg != lastPackage) {
            lastPackage = pkg
            if (pkg == "com.android.systemui") {
                log("   (system panel)")
            } else {
                addStep("Open the app \"${appLabel(svc, pkg)}\"")
            }
        } else {
            val cls = e.className?.toString()?.substringAfterLast('.').orEmpty()
            if (cls.isNotBlank()) log("   screen: $cls")
        }
    }

    // ------------------------------------------------------------------ steps and log

    private fun addStep(step: String) {
        val n: Int
        synchronized(lock) {
            if (steps.lastOrNull() == step) return
            steps.add(step)
            n = steps.size
        }
        log("STEP $n: $step")
    }

    private fun log(line: String) {
        val sec = (SystemClock.elapsedRealtime() - startedAt) / 1000
        val full = "+${sec}s $line"
        synchronized(lock) {
            logs.add(full)
            if (logs.size > 60) logs.removeAt(0)
        }
        DebugLog.add("learn", line)
        main.post {
            val shown = synchronized(lock) { logs.takeLast(9).joinToString("\n") }
            logView?.text = shown
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun firstNonBlank(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

    private fun childLabel(node: AccessibilityNodeInfo, depth: Int): String {
        if (depth > 2) return ""
        for (i in 0 until minOf(node.childCount, 6)) {
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            val t = firstNonBlank(child.text?.toString(), child.contentDescription?.toString())
            if (t.isNotBlank()) return t
            val deeper = childLabel(child, depth + 1)
            if (deeper.isNotBlank()) return deeper
        }
        return ""
    }

    private fun appLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) {
        pkg
    }

    private fun playOpenSound(ctx: Context) {
        try {
            val afd = ctx.assets.openFd("popup/popup-open.mp3")
            val mp = android.media.MediaPlayer()
            mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            mp.setVolume(0.6f, 0.6f)
            mp.setOnCompletionListener { it.release() }
            mp.prepare()
            mp.start()
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LearnRecorder", e) }
    }

    private fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ overlays

    private fun showOverlays(svc: JarvisAccessibilityService) {
        removeOverlays()
        try {
            val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager = wm

            val marker = MarkerView(svc)
            val markerParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            wm.addView(marker, markerParams)
            markerView = marker

            val box = LinearLayout(svc).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(svc, 8), dp(svc, 6), dp(svc, 8), dp(svc, 8))
                background = GradientDrawable().apply {
                    setColor(0xDD000000.toInt())
                    cornerRadius = dp(svc, 10).toFloat()
                    setStroke(dp(svc, 2), GREEN)
                }
            }
            val header = LinearLayout(svc).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(
                TextView(svc).apply {
                    text = "LEARNING  " + taskName.ifBlank { "new task" }
                    setTextColor(GREEN)
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            header.addView(
                TextView(svc).apply {
                    text = "STOP"
                    setTextColor(Color.parseColor("#02261A"))
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(svc, 12), dp(svc, 6), dp(svc, 12), dp(svc, 6))
                    background = GradientDrawable().apply {
                        setColor(GREEN)
                        cornerRadius = dp(svc, 8).toFloat()
                    }
                    setOnClickListener { onStopPressed() }
                }
            )
            val logs = TextView(svc).apply {
                setTextColor(Color.WHITE)
                textSize = 10f
                typeface = Typeface.MONOSPACE
                text = "Now do the task yourself. Every tap is recorded..."
                setPadding(0, dp(svc, 4), 0, 0)
            }
            box.addView(header)
            box.addView(logs)
            logView = logs
            panelView = box

            val panelParams = WindowManager.LayoutParams(
                dp(svc, 270),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(svc, 6)
                y = dp(svc, 70)
            }
            wm.addView(box, panelParams)
        } catch (e: Exception) {
            DebugLog.add("learn", "Could not show learning window: ${e.message}", ok = false)
        }
    }

    private fun removeOverlays() {
        val wm = windowManager
        try {
            markerView?.let { wm?.removeView(it) }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LearnRecorder", e) }
        try {
            panelView?.let { wm?.removeView(it) }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LearnRecorder", e) }
        markerView = null
        panelView = null
        logView = null
    }

    /** The user tapped STOP in the log window. */
    private fun onStopPressed() {
        val name = taskName.ifBlank { "Learned task " + SimpleDateFormat("MMdd-HHmm", Locale.US).format(Date()) }
        val recorded = stop()
        val ctx = service?.applicationContext
        if (ctx != null && recorded.isNotEmpty()) LearnedTasks.save(ctx, name, recorded)
        if (JarvisConversationService.isServiceRunning()) {
            JarvisConversationService.sendTextMessage(
                "[SYSTEM] The user pressed STOP in the learning window. The task \"$name\" was saved with ${recorded.size} recorded steps:\n" +
                    recorded.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n") +
                    "\nAsk the user (in Bengali) which short SHORTCUT NAME they want for this task. Then rewrite the steps clearly, " +
                    "use {placeholders} for values that will change (like a repository name), call save_learned_task with the shortcut name, " +
                    "and call forget_learned_task for \"$name\" if the shortcut name is different."
            )
        }
    }

    // ------------------------------------------------------------------ red frame + tap marker

    /** Draws only a small tap symbol (ring + dot) where the user tapped. No frame, no boxes. */
    private class MarkerView(context: Context) : View(context) {
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xAA24FFB0.toInt()
            style = Paint.Style.FILL
        }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF24FFB0.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private var cx = -1f
        private var cy = -1f
        private var visible = false
        private val clear = Runnable {
            visible = false
            invalidate()
        }

        fun showAt(r: Rect) {
            cx = r.exactCenterX()
            cy = r.exactCenterY()
            visible = true
            invalidate()
            removeCallbacks(clear)
            postDelayed(clear, 1100L)
        }

        override fun onDraw(canvas: Canvas) {
            if (!visible) return
            canvas.drawCircle(cx, cy, 34f, ring)
            canvas.drawCircle(cx, cy, 12f, dot)
        }
    }
}
