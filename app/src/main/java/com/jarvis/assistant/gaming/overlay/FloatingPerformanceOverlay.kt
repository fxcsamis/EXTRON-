package com.jarvis.assistant.gaming.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.jarvis.assistant.gaming.GamingModeEngine
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRunMode
import com.jarvis.assistant.gaming.data.MetricModuleId
import com.jarvis.assistant.gaming.data.MetricReadStatus
import com.jarvis.assistant.gaming.data.MetricsState
import com.jarvis.assistant.gaming.data.OverlayConfig
import com.jarvis.assistant.gaming.data.OverlayLayoutMode
import com.jarvis.assistant.gaming.metrics.MetricsEngine
import com.jarvis.assistant.gaming.ui.OverlayConfigActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * Floating Performance Telemetry Overlay & Ghost-Avatar Bubble Gaming Control Panel.
 * Supports:
 * - Minimal / Compact / Expanded layouts
 * - Targeted single/subset module focus ("fps monitoring kore dakhao") vs Full Monitor ("full system monitor koro")
 * - Drag & Drop persistent screen placement
 * - Quick Gaming Control Popup triggered from Ghost Avatar (or Bubble mode) with Mode switching,
 *   RAM Clean + Boost, Gesture Lock, and Monitor Stop.
 */
class FloatingPerformanceOverlay(private val context: Context) {

    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefsStore = GamingPreferencesStore.getInstance(appContext)
    private val metricsEngine = MetricsEngine.getInstance(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var hudView: LinearLayout? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var bubblePanelView: LinearLayout? = null
    private var bubblePanelShown = false
    private var collectJob: Job? = null
    private var lastConfig: OverlayConfig? = null

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop

    fun startIfPermitted(): Boolean {
        if (!Settings.canDrawOverlays(appContext)) return false
        prefsStore.setMonitorEnabled(true)
        metricsEngine.start()
        mainHandler.post { ensureAttachedAndObserving() }
        return true
    }

    fun stop() {
        prefsStore.setMonitorEnabled(false)
        collectJob?.cancel()
        collectJob = null
        mainHandler.post {
            hideBubbleControlPanel()
            detachHudInternal()
        }
    }

    fun isOverlayShowing(): Boolean = hudView != null

    fun toggleBubbleControlPanel() {
        mainHandler.post {
            if (bubblePanelShown) hideBubbleControlPanel()
            else showBubbleControlPanel()
        }
    }

    fun hideBubbleControlPanel() {
        bubblePanelView?.let { v ->
            try { windowManager.removeView(v) } catch (_: Exception) {}
        }
        bubblePanelView = null
        bubblePanelShown = false
    }

    private fun ensureAttachedAndObserving() {
        if (hudView == null) attachHudInternal()
        if (collectJob == null) {
            collectJob = scope.launch {
                combine(metricsEngine.state, prefsStore.overlayConfig, prefsStore.activeRunMode) { m, cfg, mode ->
                    Triple(m, cfg, mode)
                }.collect { (metrics, cfg, mode) ->
                    if (!cfg.enabled || !Settings.canDrawOverlays(appContext)) {
                        detachHudInternal()
                    } else {
                        if (hudView == null) attachHudInternal()
                        renderMetrics(metrics, cfg, mode)
                    }
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachHudInternal() {
        if (hudView != null || !Settings.canDrawOverlays(appContext)) return
        val cfg = prefsStore.overlayConfig.value
        val d = appContext.resources.displayMetrics.density

        val container = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((10 * d).toInt(), (7 * d).toInt(), (10 * d).toInt(), (7 * d).toInt())
            background = GradientDrawable().apply {
                setColor(Color.argb((cfg.opacity * 235).toInt().coerceIn(90, 245), 9, 13, 21))
                cornerRadius = 14 * d
                setStroke((1 * d).toInt(), Color.argb(120, 56, 189, 248))
            }
            elevation = 14 * d
            setOnTouchListener { _, event -> handleHudTouch(event) }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cfg.posX
            y = cfg.posY
        }

        try {
            windowManager.addView(container, lp)
            hudView = container
            hudParams = lp
            lastConfig = cfg
        } catch (_: Exception) {
            hudView = null
            hudParams = null
        }
    }

    private fun detachHudInternal() {
        hudView?.let { v ->
            try { windowManager.removeView(v) } catch (_: Exception) {}
        }
        hudView = null
        hudParams = null
    }

    private fun handleHudTouch(event: MotionEvent): Boolean {
        val lp = hudParams ?: return false
        val root = hudView ?: return false
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX; downRawY = event.rawY
                startX = lp.x; startY = lp.y
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (dragging || abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    dragging = true
                    val dm = appContext.resources.displayMetrics
                    lp.x = (startX + dx.toInt()).coerceIn(0, (dm.widthPixels - root.width).coerceAtLeast(0))
                    lp.y = (startY + dy.toInt()).coerceIn(24, (dm.heightPixels - root.height).coerceAtLeast(24))
                    try { windowManager.updateViewLayout(root, lp) } catch (_: Exception) {}
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    prefsStore.updateOverlayConfig { it.copy(posX = lp.x, posY = lp.y) }
                } else {
                    toggleBubbleControlPanel()
                }
                return true
            }
        }
        return false
    }

    private fun renderMetrics(metrics: MetricsState, cfg: OverlayConfig, mode: GamingRunMode) {
        val root = hudView ?: return
        val lp = hudParams ?: return
        val d = appContext.resources.displayMetrics.density

        if (lastConfig != cfg) {
            root.background = GradientDrawable().apply {
                setColor(Color.argb((cfg.opacity * 235).toInt().coerceIn(90, 245), 9, 13, 21))
                cornerRadius = 14 * d
                setStroke((1 * d).toInt(), Color.argb(120, 56, 189, 248))
            }
            lastConfig = cfg
        }

        root.removeAllViews()
        val modules = cfg.effectiveModules()
        val scale = cfg.textScale

        // Header line (skipped when only 1 targeted module in Minimal focus pill!)
        val isSingleFocus = cfg.targetedModules.size == 1
        if (!isSingleFocus) {
            val header = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, (4 * d).toInt())
            }
            header.addView(TextView(appContext).apply {
                val modeTag = if (mode == GamingRunMode.OFF) "MONITOR" else mode.label.uppercase()
                text = "ARKITAK · $modeTag"
                textSize = 9.5f * scale
                setTextColor(Color.rgb(56, 189, 248))
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
            root.addView(header)
        }

        when {
            isSingleFocus || cfg.layoutMode == OverlayLayoutMode.MINIMAL -> {
                val row = LinearLayout(appContext).apply { orientation = LinearLayout.HORIZONTAL }
                modules.take(if (isSingleFocus) 1 else 4).forEachIndexed { idx, mod ->
                    val (label, value, color) = formatModuleReading(mod, metrics)
                    row.addView(TextView(appContext).apply {
                        text = if (idx == 0) "$label $value" else "  |  $label $value"
                        textSize = 11.5f * scale
                        setTextColor(color)
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                    })
                }
                root.addView(row)
            }
            cfg.layoutMode == OverlayLayoutMode.COMPACT -> {
                val grid = GridLayout(appContext).apply { columnCount = 2 }
                modules.forEach { mod ->
                    val (label, value, color) = formatModuleReading(mod, metrics)
                    grid.addView(TextView(appContext).apply {
                        text = "$label: $value"
                        textSize = 10.5f * scale
                        setTextColor(color)
                        setPadding(0, (1 * d).toInt(), (10 * d).toInt(), (1 * d).toInt())
                    })
                }
                root.addView(grid)
            }
            else -> {
                modules.forEach { mod ->
                    val (label, value, color) = formatModuleReading(mod, metrics)
                    val row = LinearLayout(appContext).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, (1.5f * d).toInt(), 0, (1.5f * d).toInt())
                    }
                    row.addView(TextView(appContext).apply {
                        text = mod.label
                        textSize = 10.5f * scale
                        setTextColor(Color.rgb(168, 178, 194))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = (12 * d).toInt()
                        }
                    })
                    row.addView(TextView(appContext).apply {
                        text = value
                        textSize = 10.5f * scale
                        setTextColor(color)
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                    })
                    root.addView(row)
                }
            }
        }
        try { windowManager.updateViewLayout(root, lp) } catch (_: Exception) {}
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showBubbleControlPanel() {
        if (bubblePanelShown || !Settings.canDrawOverlays(appContext)) return
        val d = appContext.resources.displayMetrics.density
        val m = metricsEngine.state.value
        val currentMode = prefsStore.activeRunMode.value

        val panel = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 12, 17, 26))
                cornerRadius = 18 * d
                setStroke((1.5f * d).toInt(), Color.rgb(56, 189, 248))
            }
            elevation = 20 * d
        }

        panel.addView(TextView(appContext).apply {
            text = "ARKITAK GAMING & MONITOR PANEL"
            textSize = 12f
            setTextColor(Color.rgb(56, 189, 248))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })

        val telemetryLine = buildString {
            append("FPS: ").append(if (m.fps > 0) m.fps else m.fpsStatus.shortBadge)
            append("  ·  CPU: ").append(m.cpuPercentage?.let { "$it%" } ?: "${m.cpuPeakMhz}MHz")
            append("  ·  GPU: ").append(m.gpu.usagePercent?.let { "$it%" } ?: m.gpu.status.shortBadge)
            append("\nTemp: ").append(String.format(Locale.US, "%.1f°C", maxOf(m.thermalCpuC, m.batteryTempC)))
            append("  ·  RAM: ").append(String.format(Locale.US, "%.1f/%.1fGB", m.ramUsedGb, m.ramTotalGb))
            append("  ·  Ping: ").append(if (m.pingMs >= 0) "${m.pingMs}ms" else "--")
        }
        panel.addView(TextView(appContext).apply {
            text = telemetryLine
            textSize = 11f
            setTextColor(Color.rgb(226, 232, 240))
            setPadding(0, (6 * d).toInt(), 0, (10 * d).toInt())
        })

        // Mode Switcher Row
        val modeRow = LinearLayout(appContext).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(GamingRunMode.GAMING, GamingRunMode.BALANCED, GamingRunMode.COOLING).forEach { targetMode ->
            val btn = Button(appContext).apply {
                text = targetMode.label.substringBefore(" ")
                textSize = 10f
                setAllCaps(false)
                setTextColor(if (currentMode == targetMode) Color.BLACK else Color.WHITE)
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    if (currentMode == targetMode) Color.rgb(56, 189, 248) else Color.rgb(30, 41, 59)
                )
                setOnClickListener {
                    CoroutineScope(Dispatchers.IO).launch {
                        GamingModeEngine.getInstance(appContext).switchMode(targetMode, prefsStore.activeGamePackage.value)
                    }
                    hideBubbleControlPanel()
                }
            }
            modeRow.addView(btn, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply {
                marginEnd = (4 * d).toInt()
            })
        }
        panel.addView(modeRow)

        // Action Row 1: RAM Clean + Boost & Gesture Lock
        val actRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * d).toInt(), 0, 0)
        }
        actRow.addView(Button(appContext).apply {
            text = "⚡ Boost RAM"
            textSize = 10f
            setAllCaps(false)
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(22, 163, 74))
            setOnClickListener {
                CoroutineScope(Dispatchers.IO).launch {
                    GamingModeEngine.getInstance(appContext).boostRamNow()
                }
                hideBubbleControlPanel()
            }
        }, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply { marginEnd = (4 * d).toInt() })

        val lockActive = prefsStore.gestureLockActive.value
        actRow.addView(Button(appContext).apply {
            text = if (lockActive) "🔓 Unlock" else "🔒 Lock Game"
            textSize = 10f
            setAllCaps(false)
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(180, 83, 9))
            setOnClickListener {
                val mgr = GameGestureLockManager.getInstance(appContext)
                if (lockActive) mgr.disableLock() else mgr.enableLock()
                hideBubbleControlPanel()
            }
        }, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f))
        panel.addView(actRow)

        // Action Row 2: Customize Overlay, Stop All, Close Panel
        val actRow2 = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * d).toInt(), 0, 0)
        }
        actRow2.addView(Button(appContext).apply {
            text = "⚙ Overlay"
            textSize = 10f
            setAllCaps(false)
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(51, 65, 85))
            setOnClickListener {
                hideBubbleControlPanel()
                appContext.startActivity(
                    Intent(appContext, OverlayConfigActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply { marginEnd = (4 * d).toInt() })

        actRow2.addView(Button(appContext).apply {
            text = "⏹ Stop All"
            textSize = 10f
            setAllCaps(false)
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(185, 28, 28))
            setOnClickListener {
                CoroutineScope(Dispatchers.IO).launch {
                    GamingModeEngine.getInstance(appContext).deactivateAll()
                }
                hideBubbleControlPanel()
            }
        }, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply { marginEnd = (4 * d).toInt() })

        actRow2.addView(Button(appContext).apply {
            text = "Close"
            textSize = 10f
            setAllCaps(false)
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(30, 41, 59))
            setOnClickListener { hideBubbleControlPanel() }
        }, LinearLayout.LayoutParams(0, (38 * d).toInt(), 0.8f))
        panel.addView(actRow2)

        val lp = WindowManager.LayoutParams(
            (286 * d).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        panel.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE) {
                hideBubbleControlPanel()
                true
            } else false
        }

        try {
            windowManager.addView(panel, lp)
            bubblePanelView = panel
            bubblePanelShown = true
        } catch (_: Exception) {
        }
    }

    companion object {
        fun formatModuleReading(mod: MetricModuleId, m: MetricsState): Triple<String, String, Int> {
            val white = Color.rgb(226, 232, 240)
            val green = Color.rgb(52, 211, 153)
            val amber = Color.rgb(251, 191, 36)
            val red = Color.rgb(248, 113, 113)
            val cyan = Color.rgb(56, 189, 248)

            return when (mod) {
                MetricModuleId.FPS -> {
                    val v = when {
                        m.fps > 0 -> "${m.fps}"
                        m.fpsStatus == MetricReadStatus.OK -> "--"
                        else -> m.fpsStatus.shortBadge
                    }
                    val c = if (m.fps >= 55) green else if (m.fps >= 30) amber else if (m.fps > 0) red else amber
                    Triple(mod.shortLabel, v, c)
                }
                MetricModuleId.FRAME_TIME -> Triple(mod.shortLabel, if (m.frameTimeMs > 0) "${m.frameTimeMs}ms" else "--", cyan)
                MetricModuleId.CPU_USAGE -> {
                    val v = m.cpuPercentage?.let { "$it%" } ?: m.cpuStatus.shortBadge
                    Triple(mod.shortLabel, v, if ((m.cpuPercentage ?: 0) > 85) red else white)
                }
                MetricModuleId.CPU_FREQ -> Triple(mod.shortLabel, if (m.cpuPeakMhz > 0) "${m.cpuPeakMhz}MHz" else "--", cyan)
                MetricModuleId.GPU_USAGE -> {
                    val v = m.gpu.usagePercent?.let { "$it%" }
                        ?: if (m.gpu.currentMhz > 0) "${m.gpu.currentMhz}MHz" else m.gpu.status.shortBadge
                    Triple(mod.shortLabel, v, green)
                }
                MetricModuleId.RAM_USAGE -> Triple(
                    mod.shortLabel,
                    String.format(Locale.US, "%.1f/%.1fG", m.ramUsedGb, m.ramTotalGb),
                    white
                )
                MetricModuleId.TEMPERATURE -> {
                    val mainT = if (m.thermalCpuC > 0f) m.thermalCpuC else m.batteryTempC
                    val c = if (mainT >= 75f || m.batteryTempC >= 43f) red else if (mainT >= 55f || m.batteryTempC >= 39f) amber else green
                    val txt = if (m.thermalCpuC > 0f) {
                        String.format(Locale.US, "%.0f°/%.1f°B", m.thermalCpuC, m.batteryTempC)
                    } else {
                        String.format(Locale.US, "%.1f°C", m.batteryTempC)
                    }
                    Triple(mod.shortLabel, txt, c)
                }
                MetricModuleId.THERMAL_STATUS -> {
                    val c = if (m.thermalStatusLabel in setOf("HOT", "CRIT", "EMERG", "THROT")) red else if (m.thermalStatusLabel in setOf("WARM", "LGT")) amber else green
                    Triple(mod.shortLabel, m.thermalStatusLabel, c)
                }
                MetricModuleId.BATTERY_LEVEL -> Triple(
                    mod.shortLabel,
                    "${if (m.batteryLevelPct >= 0) m.batteryLevelPct else 0}%${if (m.isCharging) "+" else ""}",
                    if (m.batteryLevelPct in 0..15) red else green
                )
                MetricModuleId.NETWORK_SPEED -> Triple(
                    mod.shortLabel,
                    if (m.networkRxKbps >= 1024f) String.format(Locale.US, "%.1fM", m.networkRxKbps / 1024f)
                    else String.format(Locale.US, "%.0fK", m.networkRxKbps),
                    cyan
                )
                MetricModuleId.PING -> Triple(
                    mod.shortLabel,
                    if (m.pingMs >= 0) "${m.pingMs}ms" else "--",
                    if (m.pingMs in 0..60) green else if (m.pingMs <= 120) amber else red
                )
                MetricModuleId.SESSION_TIMER -> {
                    val min = m.sessionDurationSec / 60
                    val sec = m.sessionDurationSec % 60
                    Triple(mod.shortLabel, String.format(Locale.US, "%02d:%02d", min, sec), white)
                }
            }
        }

        @Volatile
        private var instance: FloatingPerformanceOverlay? = null

        fun getInstance(context: Context): FloatingPerformanceOverlay =
            instance ?: synchronized(this) {
                instance ?: FloatingPerformanceOverlay(context.applicationContext).also { instance = it }
            }
    }
}
