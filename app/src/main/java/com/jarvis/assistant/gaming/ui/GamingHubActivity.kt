package com.jarvis.assistant.gaming.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.jarvis.assistant.gaming.GamingModeEngine
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRunMode
import com.jarvis.assistant.gaming.data.MetricModuleId
import com.jarvis.assistant.gaming.data.MetricsState
import com.jarvis.assistant.gaming.data.OverlayPresentationMode
import com.jarvis.assistant.gaming.metrics.MetricsEngine
import com.jarvis.assistant.gaming.overlay.FloatingPerformanceOverlay
import com.jarvis.assistant.gaming.overlay.GameGestureLockManager
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import com.jarvis.assistant.gaming.privilege.PrivilegeMode
import com.jarvis.assistant.ui.permission.AdvancedAccessActivity
import com.jarvis.assistant.ui.popup.HudPopup
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * ARKITAK Gaming, Monitoring, Freeze, Thermal & Diagnostics Hub.
 * Reuses ARKITAK's ThemeManager & Material styling while integrating complete FrameX functionality.
 */
class GamingHubActivity : AppCompatActivity() {

    private lateinit var prefsStore: GamingPreferencesStore
    private lateinit var metricsEngine: MetricsEngine
    private lateinit var privilegeBridge: PrivilegeBridge
    private lateinit var engine: GamingModeEngine

    private lateinit var contentHost: LinearLayout
    private lateinit var tabRow: LinearLayout
    private var activeTab = 0
    private var telemetryGridView: GridLayout? = null
    private var monitorStatusView: TextView? = null

    private val tabs = listOf("Monitor", "Games & Freeze", "Cooling", "Commands", "Sessions")

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ThemeManager.applyTheme(this)
        prefsStore = GamingPreferencesStore.getInstance(this)
        metricsEngine = MetricsEngine.getInstance(this)
        privilegeBridge = PrivilegeBridge.getInstance(this)
        engine = GamingModeEngine.getInstance(this)

        intent?.getIntExtra(EXTRA_INITIAL_TAB, 0)?.let {
            if (it in tabs.indices) activeTab = it
        }

        buildScaffold()
        observeTelemetry()
        renderActiveTab()
    }

    override fun onResume() {
        super.onResume()
        privilegeBridge.refreshState()
        metricsEngine.start()
        renderActiveTab()
    }

    private fun buildScaffold() {
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(9, 13, 21))
        }
        ThemeManager.applyDynamicBackground(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sys.left + (14 * d).toInt(), sys.top + (10 * d).toInt(), sys.right + (14 * d).toInt(), sys.bottom + (10 * d).toInt())
            insets
        }

        // Top Bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, (10 * d).toInt())
        }
        top.addView(Button(this).apply {
            text = "←"
            textSize = 16f
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(30, 41, 59))
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams((48 * d).toInt(), (44 * d).toInt()))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((10 * d).toInt(), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "ARKITAK Gaming & Monitor"
            textSize = 18f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "Performance · Smart Cooling · App Freeze · Overlay"
            textSize = 11f; setTextColor(Color.rgb(148, 163, 184))
        })
        top.addView(titleCol)
        root.addView(top)

        // Navigation Tab Pills
        tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, (10 * d).toInt())
        }
        root.addView(tabRow)

        val scroll = ScrollView(this)
        contentHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(contentHost)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)
    }

    private fun renderTabPills() {
        tabRow.removeAllViews()
        val d = resources.displayMetrics.density
        tabs.forEachIndexed { idx, label ->
            val selected = idx == activeTab
            tabRow.addView(Button(this).apply {
                text = label
                textSize = 10.5f
                isAllCaps = false
                setPadding(4, 0, 4, 0)
                setTextColor(if (selected) Color.BLACK else Color.WHITE)
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    if (selected) Color.rgb(56, 189, 248) else Color.rgb(30, 41, 59)
                )
                setOnClickListener {
                    activeTab = idx
                    renderActiveTab()
                }
            }, LinearLayout.LayoutParams(0, (42 * d).toInt(), 1f).apply {
                if (idx < tabs.lastIndex) marginEnd = (4 * d).toInt()
            })
        }
    }

    private fun renderActiveTab() {
        renderTabPills()
        telemetryGridView = null
        monitorStatusView = null
        when (activeTab) {
            0 -> renderMonitorDashboardTab()
            1 -> GamingHubTabBuilders.buildGamesAndFreezeTab(this, lifecycleScope, contentHost) { renderActiveTab() }
            2 -> GamingHubTabBuilders.buildThermalTab(this, lifecycleScope, contentHost) { renderActiveTab() }
            3 -> GamingHubTabBuilders.buildCommandCenterTab(this, lifecycleScope, contentHost) { renderActiveTab() }
            4 -> GamingHubTabBuilders.buildSessionsAndLogsTab(this, lifecycleScope, contentHost) { renderActiveTab() }
        }
    }

    private fun renderMonitorDashboardTab() {
        contentHost.removeAllViews()
        val d = resources.displayMetrics.density
        val caps = privilegeBridge.refreshState()

        // 1. Privilege & Capability Card
        val privCard = GamingHubTabBuilders.card(this, Color.rgb(56, 189, 248))
        privCard.addView(TextView(this).apply {
            text = "PRIVILEGE ENGINE & DEVICE CAPABILITY PROBE"
            textSize = 12f; setTextColor(Color.rgb(56, 189, 248)); typeface = Typeface.DEFAULT_BOLD
        })
        privCard.addView(TextView(this).apply {
            text = "Backend: ${caps.mode.displayName}  |  Shizuku: ${if (caps.shizukuGranted) "Ready" else "Not Authorized"}  |  Root: ${if (caps.rootAvailable) "Yes" else "No"}  |  DeviceOwner: ${if (caps.isDeviceOwner) "Yes" else "No"}\n" +
                "SurfaceFlinger FPS: ${if (caps.canReadSurfaceFlinger) "Supported" else "Requires Shizuku/Root"}  |  Overlay: ${if (caps.canDrawOverlays) "Granted" else "Missing"}"
            textSize = 11f; setTextColor(Color.rgb(203, 213, 225)); setPadding(0, 6, 0, 8)
        })
        val privRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        PrivilegeMode.entries.forEach { pm ->
            privRow.addView(GamingHubTabBuilders.btn(this, pm.name.replace('_', ' '), if (caps.mode == pm) Color.rgb(16, 185, 129) else Color.rgb(51, 65, 85)) {
                privilegeBridge.setPreferredMode(pm)
                renderActiveTab()
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (4 * d).toInt() })
        }
        privRow.addView(GamingHubTabBuilders.btn(this, "Shizuku Setup", Color.rgb(37, 99, 235)) {
            startActivity(Intent(this, AdvancedAccessActivity::class.java))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        privCard.addView(privRow)
        contentHost.addView(privCard)

        // 2. ARKITAK Monitor & Mode Control Card
        val ctrlCard = GamingHubTabBuilders.card(this, Color.rgb(16, 185, 129))
        val statusTv = TextView(this).apply {
            textSize = 12.5f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        }
        monitorStatusView = statusTv
        ctrlCard.addView(statusTv)

        val rowMon = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 10, 0, 0) }
        rowMon.addView(GamingHubTabBuilders.btn(this, "▶ Full Monitor ON", Color.rgb(2, 132, 199)) {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            HudPopup.toast(this, engine.startMonitor(emptySet()))
            renderActiveTab()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (4 * d).toInt() })

        rowMon.addView(GamingHubTabBuilders.btn(this, "🎯 FPS Only", Color.rgb(14, 116, 144)) {
            HudPopup.toast(this, engine.startMonitor(setOf(MetricModuleId.FPS)))
            renderActiveTab()
        }, LinearLayout.LayoutParams(0, -2, 0.8f).apply { marginEnd = (4 * d).toInt() })

        rowMon.addView(GamingHubTabBuilders.btn(this, "⏹ Monitor OFF", Color.rgb(185, 28, 28)) {
            HudPopup.toast(this, engine.stopMonitor())
            renderActiveTab()
        }, LinearLayout.LayoutParams(0, -2, 0.9f))
        ctrlCard.addView(rowMon)

        // Gaming / Balanced / Cooling Mode Switcher
        val rowMode = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 8, 0, 0) }
        rowMode.addView(GamingHubTabBuilders.btn(this, "🎮 Gaming", Color.rgb(37, 99, 235)) {
            lifecycleScope.launch {
                val r = engine.switchMode(GamingRunMode.GAMING)
                withContext(Dispatchers.Main) { HudPopup.toast(this@GamingHubActivity, r.messageBn); renderActiveTab() }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (4 * d).toInt() })

        rowMode.addView(GamingHubTabBuilders.btn(this, "⚖ Balanced", Color.rgb(124, 58, 237)) {
            lifecycleScope.launch {
                val r = engine.switchMode(GamingRunMode.BALANCED)
                withContext(Dispatchers.Main) { HudPopup.toast(this@GamingHubActivity, r.messageBn); renderActiveTab() }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (4 * d).toInt() })

        rowMode.addView(GamingHubTabBuilders.btn(this, "⏹ Stop All", Color.rgb(71, 85, 105)) {
            lifecycleScope.launch {
                val r = engine.deactivateAll()
                withContext(Dispatchers.Main) { HudPopup.toast(this@GamingHubActivity, r.messageBn); renderActiveTab() }
            }
        }, LinearLayout.LayoutParams(0, -2, 0.9f))
        ctrlCard.addView(rowMode)

        // Overlay Style & Gesture Lock & Boost RAM Row
        val rowTools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 8, 0, 0) }
        rowTools.addView(GamingHubTabBuilders.btn(this, "⚡ Boost RAM", Color.rgb(22, 163, 74)) {
            lifecycleScope.launch {
                val n = engine.boostRamNow()
                withContext(Dispatchers.Main) { HudPopup.toast(this@GamingHubActivity, "Cleaned RAM across $n apps.") }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (4 * d).toInt() })

        val lockOn = prefsStore.gestureLockActive.value
        rowTools.addView(GamingHubTabBuilders.btn(this, if (lockOn) "🔓 Unlock Game" else "🔒 Game Lock", Color.rgb(180, 83, 9)) {
            val mgr = GameGestureLockManager.getInstance(this)
            val msg = if (lockOn) mgr.disableLock() else mgr.enableLock().second
            HudPopup.toast(this, msg, long = true)
            renderActiveTab()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (4 * d).toInt() })

        rowTools.addView(GamingHubTabBuilders.btn(this, "⚙ Overlay UI", Color.rgb(51, 65, 85)) {
            startActivity(Intent(this, OverlayConfigActivity::class.java))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        ctrlCard.addView(rowTools)

        // Simple vs Bubble Presentation Quick Toggle
        val presNow = prefsStore.overlayConfig.value.presentationMode
        ctrlCard.addView(GamingHubTabBuilders.btn(
            this,
            "Bubble Gaming Mode via Ghost Avatar: ${if (presNow == OverlayPresentationMode.BUBBLE) "ON (Tap to switch Simple)" else "OFF (Tap to enable Bubble)"}",
            if (presNow == OverlayPresentationMode.BUBBLE) Color.rgb(14, 165, 233) else Color.rgb(30, 41, 59)
        ) {
            val next = if (presNow == OverlayPresentationMode.BUBBLE) OverlayPresentationMode.SIMPLE else OverlayPresentationMode.BUBBLE
            prefsStore.updateOverlayConfig { it.copy(presentationMode = next) }
            HudPopup.toast(this, "Switched overlay mode to ${next.label}")
            renderActiveTab()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * d).toInt() })
        contentHost.addView(ctrlCard)

        // 3. Live 12-Metric Hardware Telemetry Grid
        val liveCard = GamingHubTabBuilders.card(this)
        liveCard.addView(TextView(this).apply {
            text = "LIVE SYSTEM TELEMETRY (NO FAKE DATA)"
            textSize = 12f; setTextColor(Color.rgb(56, 189, 248)); typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 8)
        })
        val grid = GridLayout(this).apply { columnCount = 2 }
        telemetryGridView = grid
        liveCard.addView(grid)
        contentHost.addView(liveCard)

        updateDashboardLiveViews(metricsEngine.state.value)
    }

    private fun observeTelemetry() {
        lifecycleScope.launch {
            combine(metricsEngine.state, prefsStore.overlayConfig, prefsStore.activeRunMode) { m, cfg, mode ->
                Triple(m, cfg, mode)
            }.collect { (m, _, _) ->
                if (activeTab == 0) updateDashboardLiveViews(m)
            }
        }
    }

    private fun updateDashboardLiveViews(m: MetricsState) {
        val status = monitorStatusView
        val cfg = prefsStore.overlayConfig.value
        val mode = prefsStore.activeRunMode.value
        status?.text = "Monitor: ${if (cfg.enabled) "ON" else "OFF"} (${cfg.presentationMode.label})  ·  Mode: ${mode.label}"

        val grid = telemetryGridView ?: return
        grid.removeAllViews()
        val d = resources.displayMetrics.density
        MetricModuleId.entries.forEach { mod ->
            val (_, valStr, color) = FloatingPerformanceOverlay.formatModuleReading(mod, m)
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
                setBackgroundColor(Color.argb(140, 30, 41, 59))
            }
            tile.addView(TextView(this).apply {
                text = "${mod.label} (${mod.bnLabel})"
                textSize = 10f; setTextColor(Color.rgb(148, 163, 184))
            })
            tile.addView(TextView(this).apply {
                text = valStr
                textSize = 15f; setTextColor(color); typeface = Typeface.DEFAULT_BOLD
            })
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins((3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt())
            }
            grid.addView(tile, lp)
        }
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "initial_tab"
    }
}
