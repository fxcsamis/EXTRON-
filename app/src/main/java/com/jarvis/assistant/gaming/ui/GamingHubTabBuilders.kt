package com.jarvis.assistant.gaming.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.jarvis.assistant.gaming.FrameXAttribution
import com.jarvis.assistant.gaming.GamingModeEngine
import com.jarvis.assistant.gaming.catalog.BaselineStore
import com.jarvis.assistant.gaming.catalog.CommandExecutionCenter
import com.jarvis.assistant.gaming.catalog.CommandRisk
import com.jarvis.assistant.gaming.catalog.CommandSection
import com.jarvis.assistant.gaming.catalog.GamingCommandCatalog
import com.jarvis.assistant.gaming.catalog.ResolveContext
import com.jarvis.assistant.gaming.data.GameProfileEntity
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRepository
import com.jarvis.assistant.gaming.data.GamingRunMode
import com.jarvis.assistant.gaming.data.GamingSessionEntity
import com.jarvis.assistant.gaming.freeze.AppFreezeManager
import com.jarvis.assistant.gaming.freeze.FreezePolicy
import com.jarvis.assistant.gaming.metrics.MetricsEngine
import com.jarvis.assistant.gaming.metrics.SessionLogger
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import com.jarvis.assistant.gaming.thermal.SmartCoolingEngine
import com.jarvis.assistant.ui.popup.HudDialogBuilder
import com.jarvis.assistant.ui.popup.HudPopup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modular tab builders for [GamingHubActivity] keeping UI code well-structured and under 500 lines/file.
 */
internal object GamingHubTabBuilders {

    fun card(ctx: Context, strokeColor: Int = Color.argb(80, 148, 163, 184)): LinearLayout {
        val d = ctx.resources.displayMetrics.density
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            background = GradientDrawable().apply {
                setColor(Color.argb(205, 15, 23, 42))
                cornerRadius = 16 * d
                setStroke((1 * d).toInt(), strokeColor)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (12 * d).toInt() }
        }
    }

    fun btn(ctx: Context, label: String, color: Int, onClick: () -> Unit): Button {
        val d = ctx.resources.displayMetrics.density
        return Button(ctx).apply {
            text = label
            textSize = 11.5f
            isAllCaps = false
            minimumHeight = (46 * d).toInt()
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(color)
            setOnClickListener { onClick() }
        }
    }

    fun buildGamesAndFreezeTab(
        ctx: Context,
        scope: CoroutineScope,
        container: LinearLayout,
        onRefresh: () -> Unit
    ) {
        container.removeAllViews()
        val d = ctx.resources.displayMetrics.density
        val repo = GamingRepository.getInstance(ctx)
        val freezeMgr = AppFreezeManager.getInstance(ctx)
        val engine = GamingModeEngine.getInstance(ctx)
        val selectedForFreeze = LinkedHashSet<String>()
        var includePhoneOverride = false

        // 1. Emergency UNFREEZE ALL Card
        val emergencyCard = card(ctx, Color.rgb(239, 68, 68))
        emergencyCard.addView(TextView(ctx).apply {
            text = "ADVANCED APPLICATION FREEZE MANAGER"
            textSize = 13f; setTextColor(Color.rgb(248, 113, 113)); typeface = Typeface.DEFAULT_BOLD
        })
        emergencyCard.addView(TextView(ctx).apply {
            text = "ARKITAK ও গুরুত্বপূর্ণ সিস্টেম অ্যাপ সর্বদা সুরক্ষিত। ডিফল্টভাবে Phone/Dialer-ও আনফ্রিজ থাকে যাতে কল আসে; শুধু আপনি অনুমতি দিলেই Phone অ্যাপ ফ্রিজ হবে।"
            textSize = 11f; setTextColor(Color.rgb(203, 213, 225)); setPadding(0, 6, 0, 10)
        })
        val topBtnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        topBtnRow.addView(btn(ctx, "🚨 EMERGENCY UNFREEZE ALL", Color.rgb(185, 28, 28)) {
            scope.launch {
                val report = freezeMgr.emergencyUnfreezeAll()
                withContext(Dispatchers.Main) {
                    HudPopup.toast(ctx, report.message, long = true)
                    onRefresh()
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (6 * d).toInt() })

        topBtnRow.addView(btn(ctx, "❄ Freeze Selected", Color.rgb(2, 132, 199)) {
            scope.launch {
                val report = freezeMgr.freezePackages(selectedForFreeze, includePhoneOverride = includePhoneOverride)
                withContext(Dispatchers.Main) {
                    HudPopup.toast(ctx, report.message, long = true)
                    onRefresh()
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        emergencyCard.addView(topBtnRow)

        val cbPhone = CheckBox(ctx).apply {
            text = "Allow freezing Phone/Dialer apps when selected (Owner Override)"
            textSize = 11f
            setTextColor(Color.rgb(251, 191, 36))
            setOnCheckedChangeListener { _, isChecked -> includePhoneOverride = isChecked }
        }
        emergencyCard.addView(cbPhone)
        container.addView(emergencyCard)

        // 2. Per-Game Profile & App Selection List
        val profileCard = card(ctx, Color.rgb(56, 189, 248))
        profileCard.addView(TextView(ctx).apply {
            text = "GAME PROFILES & INSTALLED APPS"
            textSize = 13f; setTextColor(Color.rgb(56, 189, 248)); typeface = Typeface.DEFAULT_BOLD
        })
        val statusTxt = TextView(ctx).apply {
            text = "Loading installed apps & profiles..."
            textSize = 11.5f; setTextColor(Color.rgb(148, 163, 184))
            setPadding(0, 6, 0, 8)
        }
        profileCard.addView(statusTxt)
        val listHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        profileCard.addView(listHost)
        container.addView(profileCard)

        scope.launch {
            val profiles = repo.getProfiles().associateBy { it.packageName }
            val apps = freezeMgr.loadInstalledApps(includeSystemLaunchable = true)
            withContext(Dispatchers.Main) {
                statusTxt.text = "Found ${apps.size} apps (${apps.count { it.isSuspendedNow }} frozen, ${profiles.size} game profile(s))"
                listHost.removeAllViews()
                apps.take(80).forEach { item ->
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
                    }
                    if (item.icon != null) {
                        row.addView(ImageView(ctx).apply {
                            setImageDrawable(item.icon)
                            layoutParams = LinearLayout.LayoutParams((32 * d).toInt(), (32 * d).toInt()).apply {
                                marginEnd = (8 * d).toInt()
                            }
                        })
                    }
                    val col = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    }
                    val badge = when {
                        item.isSuspendedNow -> " [FROZEN]"
                        item.isUnsupportedByOs -> " [UNSUPPORTED]"
                        item.protectionReason == FreezePolicy.ProtectionReason.SELF_ARKITAK -> " [ARKITAK PROTECTED]"
                        item.protectionReason == FreezePolicy.ProtectionReason.PHONE_DIALER_DEFAULT_SAFE -> " [PHONE SAFE]"
                        item.protectionReason != FreezePolicy.ProtectionReason.NONE -> " [SYSTEM SAFE]"
                        profiles.containsKey(item.packageName) -> " [GAME PROFILE]"
                        else -> ""
                    }
                    col.addView(TextView(ctx).apply {
                        text = item.appName + badge
                        textSize = 12f
                        setTextColor(if (item.isSuspendedNow) Color.rgb(248, 113, 113) else Color.WHITE)
                        typeface = Typeface.DEFAULT_BOLD
                    })
                    col.addView(TextView(ctx).apply {
                        text = item.packageName
                        textSize = 10f
                        setTextColor(Color.rgb(148, 163, 184))
                    })
                    row.addView(col)

                    if (item.protectionReason != FreezePolicy.ProtectionReason.SELF_ARKITAK && !item.isUnsupportedByOs) {
                        if (item.isSuspendedNow) {
                            row.addView(btn(ctx, "Unfreeze", Color.rgb(22, 163, 74)) {
                                scope.launch {
                                    val r = freezeMgr.unfreezePackages(listOf(item.packageName))
                                    withContext(Dispatchers.Main) {
                                        HudPopup.toast(ctx, r.message)
                                        onRefresh()
                                    }
                                }
                            }, LinearLayout.LayoutParams(-2, (40 * d).toInt()).apply { marginEnd = (4 * d).toInt() })
                        } else {
                            row.addView(CheckBox(ctx).apply {
                                setOnCheckedChangeListener { _, checked ->
                                    if (checked) selectedForFreeze.add(item.packageName)
                                    else selectedForFreeze.remove(item.packageName)
                                }
                            })
                        }
                    }

                    row.addView(btn(ctx, "⚡Play", Color.rgb(59, 130, 246)) {
                        scope.launch {
                            repo.saveProfile(
                                profiles[item.packageName] ?: GameProfileEntity(
                                    packageName = item.packageName,
                                    displayName = item.appName,
                                    preferredMode = GamingRunMode.GAMING.key
                                )
                            )
                            val rep = engine.boostRamAndLaunch(item.packageName)
                            withContext(Dispatchers.Main) {
                                HudPopup.toast(ctx, rep.messageBn)
                            }
                        }
                    }, LinearLayout.LayoutParams(-2, (40 * d).toInt()))

                    listHost.addView(row)
                }
            }
        }
    }

    fun buildThermalTab(
        ctx: Context,
        scope: CoroutineScope,
        container: LinearLayout,
        onRefresh: () -> Unit
    ) {
        container.removeAllViews()
        val d = ctx.resources.displayMetrics.density
        val metrics = MetricsEngine.getInstance(ctx).state.value
        val prefsStore = GamingPreferencesStore.getInstance(ctx)
        val repo = GamingRepository.getInstance(ctx)

        val diagCard = card(ctx, Color.rgb(245, 158, 11))
        diagCard.addView(TextView(ctx).apply {
            text = "MULTI-SENSOR THERMAL DIAGNOSTICS"
            textSize = 13f; setTextColor(Color.rgb(251, 191, 36)); typeface = Typeface.DEFAULT_BOLD
        })
        val readingsText = buildString {
            append("Status: ${metrics.thermalStatusLabel} (Code ${metrics.thermalStatusCode})")
            if (metrics.isThrottling) append(" • CPU THROTTLING ACTIVE")
            append("\nCPU Sensor: ").append(if (metrics.thermalCpuC > 0f) String.format(Locale.US, "%.1f°C", metrics.thermalCpuC) else metrics.thermalReadStatus.shortBadge)
            append("  |  GPU: ").append(if (metrics.thermalGpuC > 0f) String.format(Locale.US, "%.1f°C", metrics.thermalGpuC) else "--")
            append("\nBattery: ").append(String.format(Locale.US, "%.1f°C", metrics.batteryTempC))
            append(" (${metrics.batteryLevelPct}%, ${if (metrics.isCharging) "Charging ${metrics.plugType}" else "Discharging"})")
            if (metrics.thermalSkinC > 0f) append("\nSkin: ").append(String.format(Locale.US, "%.1f°C", metrics.thermalSkinC))
            if (metrics.thermalNpuC > 0f) append("  |  NPU: ").append(String.format(Locale.US, "%.1f°C", metrics.thermalNpuC))
        }
        diagCard.addView(TextView(ctx).apply {
            text = readingsText
            textSize = 12f; setTextColor(Color.WHITE); setPadding(0, 8, 0, 10)
        })

        val coolBtnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        coolBtnRow.addView(btn(ctx, "❄ Smart Cooling", Color.rgb(16, 185, 129)) {
            scope.launch {
                val rep = SmartCoolingEngine.runSmartCoolingPass(ctx, aggressive = false)
                withContext(Dispatchers.Main) {
                    HudDialogBuilder(ctx)
                        .setTitle("Smart Cooling Complete")
                        .setMessage(rep.adviceBn + "\n\nActions:\n• " + rep.actionsTaken.joinToString("\n• "))
                        .setPositiveButton("OK", null)
                        .show()
                    onRefresh()
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (6 * d).toInt() })

        coolBtnRow.addView(btn(ctx, "🧊 Aggressive Cool", Color.rgb(220, 38, 38)) {
            scope.launch {
                val rep = SmartCoolingEngine.runSmartCoolingPass(ctx, aggressive = true)
                withContext(Dispatchers.Main) {
                    HudPopup.toast(ctx, rep.adviceBn, long = true)
                    onRefresh()
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        diagCard.addView(coolBtnRow)

        val coolerToggle = CheckBox(ctx).apply {
            isChecked = prefsStore.manualCoolerAttached.value
            text = "External Phone Cooler Attached (${metrics.coolerState.thermalNote})"
            textSize = 11f
            setTextColor(Color.rgb(186, 230, 253))
            setOnCheckedChangeListener { _, checked -> prefsStore.setManualCoolerAttached(checked) }
        }
        diagCard.addView(coolerToggle)
        container.addView(diagCard)

        // Temperature History Canvas Graph
        val chartCard = card(ctx, Color.rgb(56, 189, 248))
        chartCard.addView(TextView(ctx).apply {
            text = "LIVE TEMPERATURE & CPU TIMELINE"
            textSize = 12f; setTextColor(Color.rgb(56, 189, 248)); typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 8)
        })
        val chart = PerformanceChartView(ctx)
        val hist = MetricsEngine.getInstance(ctx).history.value.takeLast(60)
        chart.setSeries(
            listOf(
                PerformanceChartView.Series("CPU°C", Color.rgb(248, 113, 113), hist.map { it.thermalCpuC }, 100f),
                PerformanceChartView.Series("BAT°C", Color.rgb(251, 191, 36), hist.map { it.batteryTempC }, 60f),
                PerformanceChartView.Series("CPU%", Color.rgb(56, 189, 248), hist.map { (it.cpuPercentage ?: 0).toFloat() }, 100f)
            )
        )
        chartCard.addView(chart, LinearLayout.LayoutParams(-1, (180 * d).toInt()))
        container.addView(chartCard)

        // Thermal Event History List
        val eventsCard = card(ctx)
        eventsCard.addView(TextView(ctx).apply {
            text = "THERMAL DIAGNOSTICS & COOLING LOGS"
            textSize = 12f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        })
        val listHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        eventsCard.addView(listHost)
        container.addView(eventsCard)

        scope.launch {
            val evs = repo.getThermalEvents(30)
            val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.getDefault())
            withContext(Dispatchers.Main) {
                if (evs.isEmpty()) {
                    listHost.addView(TextView(ctx).apply {
                        text = "No thermal alerts or cooling interventions recorded yet."
                        textSize = 11.5f; setTextColor(Color.rgb(148, 163, 184)); setPadding(0, 8, 0, 0)
                    })
                } else {
                    evs.forEach { ev ->
                        listHost.addView(TextView(ctx).apply {
                            text = "${fmt.format(Date(ev.timestampMs))} · ${ev.level} | Bat ${String.format(Locale.US, "%.1f°C", ev.batteryTempC)} | CPU ${String.format(Locale.US, "%.1f°C", ev.cpuTempC)}\n${ev.actionTaken}"
                            textSize = 11f
                            setTextColor(Color.rgb(203, 213, 225))
                            setPadding(0, 8, 0, 6)
                        })
                    }
                }
            }
        }
    }

    fun buildCommandCenterTab(
        ctx: Context,
        scope: CoroutineScope,
        container: LinearLayout,
        onRefresh: () -> Unit
    ) {
        container.removeAllViews()
        val d = ctx.resources.displayMetrics.density
        val cmdCenter = CommandExecutionCenter.getInstance(ctx)
        val baselines = BaselineStore.getInstance(ctx).loadAll()

        val headerCard = card(ctx, Color.rgb(168, 85, 247))
        headerCard.addView(TextView(ctx).apply {
            text = "COMMAND EXECUTION CENTER"
            textSize = 13f; setTextColor(Color.rgb(192, 132, 252)); typeface = Typeface.DEFAULT_BOLD
        })
        headerCard.addView(TextView(ctx).apply {
            text = "প্রতিটি কমান্ড কী কাজ করে তা বাংলায় দেওয়া আছে। ঝুঁকিপূর্ণ Experimental কমান্ডে আলাদা অনুমতি নেবে এবং প্রয়োজনে Rollback করতে পারবেন। Active baselines captured: ${baselines.size}"
            textSize = 11f; setTextColor(Color.rgb(203, 213, 225)); setPadding(0, 6, 0, 8)
        })
        if (baselines.isNotEmpty()) {
            headerCard.addView(btn(ctx, "↩ Rollback All Captured Baselines (${baselines.size})", Color.rgb(180, 83, 9)) {
                scope.launch {
                    val res = cmdCenter.rollbackAllCaptured(ResolveContext())
                    withContext(Dispatchers.Main) {
                        HudPopup.toast(ctx, "Rolled back ${res.count { it.executed }}/${res.size} commands.")
                        onRefresh()
                    }
                }
            })
        }
        container.addView(headerCard)

        CommandSection.entries.forEach { sec ->
            val secCard = card(ctx)
            secCard.addView(TextView(ctx).apply {
                text = "${sec.title} (${sec.bnTitle})"
                textSize = 12.5f
                setTextColor(if (sec == CommandSection.EXPERIMENTAL) Color.rgb(248, 113, 113) else Color.rgb(56, 189, 248))
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, 0, 6)
            })
            val entries = GamingCommandCatalog.entries.filter { it.section == sec }
            entries.forEach { entry ->
                val (compatOk, compatMsg) = cmdCenter.checkCompatibility(entry)
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
                }
                row.addView(TextView(ctx).apply {
                    text = "${entry.title}  ·  [${entry.requiredPermissionLabel}]"
                    textSize = 12f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
                })
                row.addView(TextView(ctx).apply {
                    text = entry.bnDescription
                    textSize = 11f; setTextColor(Color.rgb(203, 213, 225)); setPadding(0, 3, 0, 3)
                })
                row.addView(TextView(ctx).apply {
                    text = "Compatibility: $compatMsg"
                    textSize = 10f
                    setTextColor(if (compatOk) Color.rgb(52, 211, 153) else Color.rgb(251, 191, 36))
                })
                val actRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 6, 0, 0) }
                actRow.addView(btn(ctx, "Execute", if (entry.risk == CommandRisk.EXPERIMENTAL_CONFIRM) Color.rgb(185, 28, 28) else Color.rgb(2, 132, 199)) {
                    if (entry.risk == CommandRisk.EXPERIMENTAL_CONFIRM) {
                        HudDialogBuilder(ctx)
                            .setTitle("Confirm Experimental Command")
                            .setMessage("${entry.title}\n\n${entry.bnDescription}\n\nPermission: ${entry.requiredPermissionLabel}\nProceed?")
                            .setPositiveButton("Execute") { _, _ ->
                                scope.launch {
                                    val r = cmdCenter.executeCommand(entry, ResolveContext(), confirmedExperimental = true)
                                    withContext(Dispatchers.Main) { HudPopup.toast(ctx, r.message, long = true); onRefresh() }
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    } else {
                        scope.launch {
                            val r = cmdCenter.executeCommand(entry, ResolveContext(), confirmedExperimental = false)
                            withContext(Dispatchers.Main) { HudPopup.toast(ctx, r.message, long = true); onRefresh() }
                        }
                    }
                }, LinearLayout.LayoutParams(0, (40 * d).toInt(), 1f).apply { marginEnd = (6 * d).toInt() })

                if (baselines.containsKey(entry.id)) {
                    actRow.addView(btn(ctx, "Rollback", Color.rgb(71, 85, 105)) {
                        scope.launch {
                            val r = cmdCenter.rollbackCommand(entry, ResolveContext())
                            withContext(Dispatchers.Main) { HudPopup.toast(ctx, r.message, long = true); onRefresh() }
                        }
                    }, LinearLayout.LayoutParams(0, (40 * d).toInt(), 1f))
                }
                row.addView(actRow)
                secCard.addView(row)
            }
            container.addView(secCard)
        }
    }

    fun buildSessionsAndLogsTab(
        ctx: Context,
        scope: CoroutineScope,
        container: LinearLayout,
        onRefresh: () -> Unit
    ) {
        container.removeAllViews()
        val d = ctx.resources.displayMetrics.density
        val repo = GamingRepository.getInstance(ctx)
        val logger = SessionLogger.getInstance(ctx)

        val exportCard = card(ctx, Color.rgb(56, 189, 248))
        exportCard.addView(TextView(ctx).apply {
            text = "SESSION LOGS, PERFORMANCE HISTORY & LEGAL NOTICE"
            textSize = 13f; setTextColor(Color.rgb(56, 189, 248)); typeface = Typeface.DEFAULT_BOLD
        })
        val rowBtns = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 10, 0, 0) }
        rowBtns.addView(btn(ctx, "📤 Export CSV", Color.rgb(2, 132, 199)) {
            scope.launch {
                val file = logger.exportSessionsCsv()
                withContext(Dispatchers.Main) { shareOrToastExport(ctx, file, "text/csv") }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (6 * d).toInt() })

        rowBtns.addView(btn(ctx, "📤 Export JSON", Color.rgb(22, 163, 74)) {
            scope.launch {
                val file = logger.exportSessionsJson()
                withContext(Dispatchers.Main) { shareOrToastExport(ctx, file, "application/json") }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (6 * d).toInt() })

        rowBtns.addView(btn(ctx, "⚖ MIT Notice", Color.rgb(71, 85, 105)) {
            HudDialogBuilder(ctx)
                .setTitle("FrameX MIT License & Attribution")
                .setMessage(FrameXAttribution.FULL_MIT_NOTICE)
                .setPositiveButton("Close", null)
                .show()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        exportCard.addView(rowBtns)
        container.addView(exportCard)

        val sessionsCard = card(ctx)
        sessionsCard.addView(TextView(ctx).apply {
            text = "GAMING SESSION HISTORY"
            textSize = 12f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        })
        val sessionList = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        sessionsCard.addView(sessionList)
        container.addView(sessionsCard)

        val activityCard = card(ctx)
        activityCard.addView(TextView(ctx).apply {
            text = "ACTIVITY TIMELINE (FREEZE / COMMANDS / COOLING)"
            textSize = 12f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        })
        val activityList = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        activityCard.addView(activityList)
        container.addView(activityCard)

        scope.launch {
            val sessions = repo.getAllSessions()
            val logs = repo.getRecentLogs(60)
            val fmt = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault())
            withContext(Dispatchers.Main) {
                sessionList.removeAllViews()
                if (sessions.isEmpty()) {
                    sessionList.addView(TextView(ctx).apply {
                        text = "No completed gaming sessions yet. Start Gaming Mode to record KPIs."
                        textSize = 11.5f; setTextColor(Color.rgb(148, 163, 184)); setPadding(0, 8, 0, 0)
                    })
                } else {
                    sessions.forEach { s ->
                        val durMin = ((s.endTimeMs - s.startTimeMs) / 60_000L).coerceAtLeast(1L)
                        val row = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
                            setBackgroundColor(Color.argb(120, 30, 41, 59))
                            isClickable = true
                            setOnClickListener { showSessionDetailsDialog(ctx, s) }
                        }
                        row.addView(TextView(ctx).apply {
                            text = "${s.gameName} (${s.modeKey.uppercase()}) · $durMin min · ${fmt.format(Date(s.startTimeMs))}"
                            textSize = 12f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
                        })
                        row.addView(TextView(ctx).apply {
                            text = "Avg FPS: ${String.format(Locale.US, "%.1f", s.avgFps)} (${String.format(Locale.US, "%.0f", s.fpsStabilityPct)}% stable) | Peak Temp: ${String.format(Locale.US, "%.1f°C", s.peakTempC)} | Bat: ${s.batteryStartPct}%→${s.batteryEndPct}%"
                            textSize = 11f; setTextColor(Color.rgb(56, 189, 248))
                        })
                        sessionList.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
                    }
                }

                activityList.removeAllViews()
                if (logs.isEmpty()) {
                    activityList.addView(TextView(ctx).apply {
                        text = "Activity log is currently empty."
                        textSize = 11.5f; setTextColor(Color.rgb(148, 163, 184)); setPadding(0, 8, 0, 0)
                    })
                } else {
                    logs.forEach { l ->
                        activityList.addView(TextView(ctx).apply {
                            text = "[${l.category}] ${l.title} (${fmt.format(Date(l.timestampMs))})\n${l.detail}"
                            textSize = 11f
                            setTextColor(if (l.success) Color.rgb(203, 213, 225) else Color.rgb(248, 113, 113))
                            setPadding(0, 8, 0, 4)
                        })
                    }
                }
            }
        }
    }

    private fun showSessionDetailsDialog(ctx: Context, s: GamingSessionEntity) {
        val d = ctx.resources.displayMetrics.density
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (8 * d).toInt())
        }
        val chart = PerformanceChartView(ctx)
        val fpsPts = mutableListOf<Float>()
        val tempPts = mutableListOf<Float>()
        val cpuPts = mutableListOf<Float>()
        try {
            val arr = JSONArray(s.samplesJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                fpsPts += o.optDouble("fps", 0.0).toFloat()
                tempPts += maxOf(o.optDouble("cpuT", 0.0), o.optDouble("batT", 0.0)).toFloat()
                cpuPts += o.optDouble("cpu", 0.0).toFloat()
            }
        } catch (_: Exception) {}
        chart.setSeries(
            listOf(
                PerformanceChartView.Series("FPS", Color.rgb(52, 211, 153), fpsPts, 120f),
                PerformanceChartView.Series("TEMP°C", Color.rgb(248, 113, 113), tempPts, 95f),
                PerformanceChartView.Series("CPU%", Color.rgb(56, 189, 248), cpuPts, 100f)
            )
        )
        wrap.addView(chart, LinearLayout.LayoutParams(-1, (165 * d).toInt()))
        wrap.addView(TextView(ctx).apply {
            text = buildString {
                append("Package: ${s.gamePackage} | Mode: ${s.modeKey}\n")
                append("FPS Avg/Min/Max: ${String.format(Locale.US, "%.1f", s.avgFps)} / ${s.minFps} / ${s.maxFps} (${String.format(Locale.US, "%.0f", s.fpsStabilityPct)}% stability)\n")
                append("Avg Frame Time: ${String.format(Locale.US, "%.1f", s.avgFrameTimeMs)}ms | Avg CPU: ${String.format(Locale.US, "%.1f", s.avgCpuPct)}%\n")
                append("Peak RAM: ${String.format(Locale.US, "%.2f", s.peakRamUsedGb)} / ${String.format(Locale.US, "%.2f", s.totalRamGb)} GB\n")
                append("Avg/Peak Temp: ${String.format(Locale.US, "%.1f", s.avgTempC)}°C / ${String.format(Locale.US, "%.1f", s.peakTempC)}°C (Warnings: ${s.thermalWarningsCount})\n")
                append("Battery: ${s.batteryStartPct}% -> ${s.batteryEndPct}% | Avg Ping: ${s.avgPingMs}ms\n")
                append("Operations: ${s.operationsSummaryJson}\n")
                append("Freeze Events: ${s.freezeEventsJson}")
            }
            textSize = 11.5f
            setTextColor(Color.rgb(226, 232, 240))
            setPadding(0, 10, 0, 0)
        })

        HudDialogBuilder(ctx)
            .setTitle("${s.gameName} Session Report")
            .setView(ScrollView(ctx).apply { addView(wrap) })
            .setPositiveButton("Close", null)
            .show()
    }

    private fun shareOrToastExport(ctx: Context, file: java.io.File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.nickfiles", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(share, "Export ARKITAK Telemetry Report"))
        } catch (_: Exception) {
            HudPopup.toast(ctx, "Saved export to: ${file.absolutePath}", long = true)
        }
    }
}
