package com.jarvis.assistant.gaming.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.jarvis.assistant.gaming.GamingModeEngine
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.MetricModuleId
import com.jarvis.assistant.gaming.data.OverlayConfig
import com.jarvis.assistant.gaming.data.OverlayLayoutMode
import com.jarvis.assistant.gaming.data.OverlayPresentationMode
import com.jarvis.assistant.gaming.metrics.MetricsEngine
import com.jarvis.assistant.gaming.overlay.FloatingPerformanceOverlay
import com.jarvis.assistant.ui.popup.HudPopup
import com.jarvis.assistant.util.ThemeManager
import java.util.Collections

/**
 * Full-Screen Overlay Customization & Preview Screen.
 * Opens automatically when user asks "overly degain change" or taps Configure Overlay.
 */
class OverlayConfigActivity : AppCompatActivity() {

    private lateinit var prefsStore: GamingPreferencesStore
    private lateinit var draftConfig: OverlayConfig
    private lateinit var previewContainer: LinearLayout
    private lateinit var moduleRowsContainer: LinearLayout
    private lateinit var rootLayout: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ThemeManager.applyTheme(this)
        prefsStore = GamingPreferencesStore.getInstance(this)
        draftConfig = prefsStore.overlayConfig.value

        buildUi()
        renderPreview()
        renderModuleOrderList()
    }

    private fun buildUi() {
        val d = resources.displayMetrics.density
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(9, 13, 21))
        }
        ThemeManager.applyDynamicBackground(rootLayout)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sys.left + (16 * d).toInt(), sys.top + (12 * d).toInt(), sys.right + (16 * d).toInt(), sys.bottom + (12 * d).toInt())
            insets
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, (12 * d).toInt())
        }
        topBar.addView(Button(this).apply {
            text = "← Back"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(30, 41, 59))
            setOnClickListener { finish() }
        })
        topBar.addView(TextView(this).apply {
            text = "  Overlay Customizer"
            textSize = 19f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        rootLayout.addView(topBar)

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, (24 * d).toInt())
        }

        // Live Preview Box
        content.addView(sectionLabel("LIVE OVERLAY PREVIEW"))
        previewContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            background = GradientDrawable().apply {
                setColor(Color.argb(230, 12, 18, 30))
                cornerRadius = 16 * d
                setStroke((1.5f * d).toInt(), Color.rgb(56, 189, 248))
            }
        }
        content.addView(previewContainer, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (14 * d).toInt() })

        // Layout Mode Selector
        content.addView(sectionLabel("OVERLAY LAYOUT MODE"))
        val layoutGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        OverlayLayoutMode.entries.forEach { lm ->
            val rb = RadioButton(this).apply {
                text = lm.label
                setTextColor(Color.WHITE)
                isChecked = draftConfig.layoutMode == lm
                setOnClickListener {
                    draftConfig = draftConfig.copy(layoutMode = lm)
                    renderPreview()
                }
            }
            layoutGroup.addView(rb, LinearLayout.LayoutParams(0, -2, 1f))
        }
        content.addView(layoutGroup, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (12 * d).toInt() })

        // Presentation Style: Simple vs Bubble Ghost Avatar
        content.addView(sectionLabel("GAMING OVERLAY STYLE (SIMPLE VS BUBBLE)"))
        val presGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        OverlayPresentationMode.entries.forEach { pm ->
            val rb = RadioButton(this).apply {
                text = "${pm.label} (${pm.bnLabel})"
                setTextColor(Color.WHITE)
                isChecked = draftConfig.presentationMode == pm
                setOnClickListener {
                    draftConfig = draftConfig.copy(presentationMode = pm)
                    renderPreview()
                }
            }
            presGroup.addView(rb)
        }
        content.addView(presGroup, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (12 * d).toInt() })

        // Opacity & Text Scale
        content.addView(sectionLabel("OPACITY & TEXT SCALE"))
        val opLabel = TextView(this).apply {
            text = "Opacity: ${(draftConfig.opacity * 100).toInt()}%"
            setTextColor(Color.rgb(203, 213, 225))
            textSize = 12f
        }
        content.addView(opLabel)
        content.addView(SeekBar(this).apply {
            max = 60
            progress = ((draftConfig.opacity - 0.4f) * 100).toInt().coerceIn(0, 60)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val op = (40 + p) / 100f
                    opLabel.text = "Opacity: ${(op * 100).toInt()}%"
                    draftConfig = draftConfig.copy(opacity = op)
                    renderPreview()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // Module Reordering & Enable/Disable (12 Modules)
        content.addView(sectionLabel("MODULES (ENABLE / DISABLE / REORDER · 12 MODULES)"))
        moduleRowsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(moduleRowsContainer)

        // Action Buttons Row
        val btnGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (16 * d).toInt(), 0, 0)
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(actionButton("Apply & Start Overlay", Color.rgb(2, 132, 199)) {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                HudPopup.toast(this, "Grant 'Display over other apps' first.")
            } else {
                prefsStore.updateOverlayConfig { draftConfig.copy(enabled = true, targetedModules = emptySet()) }
                GamingModeEngine.getInstance(this).startMonitor(targetedModules = emptySet(), presentationMode = draftConfig.presentationMode)
                HudPopup.toast(this, "Overlay design applied & started!")
            }
        }, LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f).apply { marginEnd = (8 * d).toInt() })

        row1.addView(actionButton("Save Settings", Color.rgb(22, 163, 74)) {
            prefsStore.updateOverlayConfig { draftConfig }
            HudPopup.toast(this, "Overlay preferences saved.")
        }, LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f))
        btnGrid.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (8 * d).toInt(), 0, 0)
        }
        row2.addView(actionButton("Stop Overlay", Color.rgb(185, 28, 28)) {
            FloatingPerformanceOverlay.getInstance(this).stop()
            draftConfig = draftConfig.copy(enabled = false)
            HudPopup.toast(this, "Overlay stopped.")
        }, LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f).apply { marginEnd = (8 * d).toInt() })

        row2.addView(actionButton("Reset Default", Color.rgb(71, 85, 105)) {
            prefsStore.resetOverlayToDefault()
            draftConfig = prefsStore.overlayConfig.value
            renderPreview()
            renderModuleOrderList()
            HudPopup.toast(this, "Overlay reset to default.")
        }, LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f))
        btnGrid.addView(row2)

        content.addView(btnGrid)
        scroll.addView(content)
        rootLayout.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(rootLayout)
    }

    private fun renderPreview() {
        previewContainer.removeAllViews()
        previewContainer.alpha = draftConfig.opacity
        val m = MetricsEngine.getInstance(this).state.value
        val active = draftConfig.enabledModules
        previewContainer.addView(TextView(this).apply {
            text = "ARKITAK HUD · ${draftConfig.layoutMode.label.uppercase()} · ${draftConfig.presentationMode.label}"
            textSize = 10f
            setTextColor(Color.rgb(56, 189, 248))
            typeface = Typeface.DEFAULT_BOLD
        })
        val summary = active.joinToString("  |  ") { mod ->
            val (lbl, v, _) = FloatingPerformanceOverlay.formatModuleReading(mod, m)
            "$lbl: $v"
        }.ifBlank { "No modules selected" }
        previewContainer.addView(TextView(this).apply {
            text = summary
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 0)
        })
    }

    private fun renderModuleOrderList() {
        moduleRowsContainer.removeAllViews()
        val d = resources.displayMetrics.density
        val enabledSet = draftConfig.enabledModules.toSet()
        val orderedAll = (draftConfig.enabledModules + MetricModuleId.entries.filter { it !in enabledSet }).toMutableList()

        orderedAll.forEachIndexed { idx, mod ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
                setBackgroundColor(Color.argb(120, 15, 23, 42))
            }
            val cb = CheckBox(this).apply {
                isChecked = mod in enabledSet
                text = "${mod.label} (${mod.bnLabel})"
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnCheckedChangeListener { _, checked ->
                    val current = orderedAll.filter {
                        if (it == mod) checked else it in draftConfig.enabledModules
                    }
                    draftConfig = draftConfig.copy(enabledModules = current)
                    renderPreview()
                }
            }
            row.addView(cb)

            row.addView(ImageButton(this).apply {
                setImageResource(android.R.drawable.arrow_up_float)
                setBackgroundColor(Color.TRANSPARENT)
                minimumWidth = (48 * d).toInt()
                minimumHeight = (48 * d).toInt()
                contentDescription = "Move ${mod.label} up"
                setOnClickListener {
                    if (idx > 0) {
                        Collections.swap(orderedAll, idx, idx - 1)
                        draftConfig = draftConfig.copy(enabledModules = orderedAll.filter { it in draftConfig.enabledModules })
                        renderModuleOrderList()
                        renderPreview()
                    }
                }
            })

            row.addView(ImageButton(this).apply {
                setImageResource(android.R.drawable.arrow_down_float)
                setBackgroundColor(Color.TRANSPARENT)
                minimumWidth = (48 * d).toInt()
                minimumHeight = (48 * d).toInt()
                contentDescription = "Move ${mod.label} down"
                setOnClickListener {
                    if (idx < orderedAll.lastIndex) {
                        Collections.swap(orderedAll, idx, idx + 1)
                        draftConfig = draftConfig.copy(enabledModules = orderedAll.filter { it in draftConfig.enabledModules })
                        renderModuleOrderList()
                        renderPreview()
                    }
                }
            })

            moduleRowsContainer.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (4 * d).toInt() })
        }
    }

    private fun sectionLabel(title: String) = TextView(this).apply {
        text = title
        textSize = 11f
        setTextColor(Color.rgb(148, 163, 184))
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.06f
        setPadding(0, 14, 0, 8)
    }

    private fun actionButton(text: String, bg: Int, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 12f
        isAllCaps = false
        setTextColor(Color.WHITE)
        backgroundTintList = android.content.res.ColorStateList.valueOf(bg)
        setOnClickListener { onClick() }
    }
}
