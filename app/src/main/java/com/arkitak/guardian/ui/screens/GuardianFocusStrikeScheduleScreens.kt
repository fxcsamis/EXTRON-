/*
 * Ported from AmniShield FocusScreen.kt & UnifiedBlocksDashboardScreen.kt + Arkitak Strike Mode Engine
 * (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.SelfImprovement
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.core.TimeTools
import com.arkitak.guardian.data.FocusSessionEntity
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianSettingsSnapshot
import com.arkitak.guardian.data.ScheduleRecurrence
import com.arkitak.guardian.data.ScheduleRuleEntity
import com.arkitak.guardian.data.ScheduleRuleType
import com.arkitak.guardian.data.StrikeEventEntity
import com.arkitak.guardian.data.StrikeStage
import com.arkitak.guardian.focus.FocusEngine
import com.arkitak.guardian.ui.GuardianUiState
import com.arkitak.guardian.ui.components.GuardianSectionLabel
import com.arkitak.guardian.ui.components.GuardianStatBadge
import com.arkitak.guardian.ui.components.GuardianToggleButton
import com.arkitak.guardian.ui.components.bounceClick
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FocusModeScreen(
    settings: GuardianSettingsSnapshot,
    focusHistory: List<FocusSessionEntity>,
    onStartFocus: (profile: String, durationMin: Int, breakMin: Int, strict: Boolean) -> Unit,
    onEndFocusEarly: () -> Unit
) {
    var selectedProfile by remember { mutableStateOf(GuardianConstants.FOCUS_PROFILE_POMODORO_25) }
    var customMinutes by remember { mutableStateOf("25") }
    var strictSession by remember { mutableStateOf(false) }
    var tickMs by remember { mutableStateOf(System.currentTimeMillis()) }

    // AmniShield Mindful Breathing Card state
    var isBreathingActive by remember { mutableStateOf(false) }
    var breathingPhase by remember { mutableStateOf("Ready") }
    var breathCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(settings.focusActive) {
        while (settings.focusActive) {
            tickMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    LaunchedEffect(isBreathingActive) {
        if (isBreathingActive) {
            while (isBreathingActive) {
                breathingPhase = "Inhale"
                delay(4000)
                if (!isBreathingActive) break
                breathingPhase = "Hold"
                delay(2000)
                if (!isBreathingActive) break
                breathingPhase = "Exhale"
                delay(4000)
                if (!isBreathingActive) break
                breathCount++
            }
        } else {
            breathingPhase = "Ready"
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 1. AmniShield Hero Focus Session Card
        item {
            val isFocusActive = settings.focusActive && settings.focusEndAtMs > tickMs
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isFocusActive) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainer
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (isFocusActive) {
                        val totalMs = (settings.focusEndAtMs - settings.focusStartedAtMs).coerceAtLeast(60_000L)
                        val remainingMs = (settings.focusEndAtMs - tickMs).coerceAtLeast(0L)
                        val progress = (remainingMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
                        val mm = (remainingMs / 60_000L).toInt()
                        val ss = ((remainingMs % 60_000L) / 1000L).toInt()

                        GuardianStatBadge("Active", settings.focusProfile)
                        Box(modifier = Modifier.size(164.dp), contentAlignment = Alignment.Center) {
                            val primary = MaterialTheme.colorScheme.primary
                            val track = MaterialTheme.colorScheme.surfaceVariant
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val stroke = 14.dp.toPx()
                                val inset = stroke / 2f
                                val arcSize = Size(size.width - stroke, size.height - stroke)
                                drawArc(track, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
                                drawArc(primary, -90f, 360f * progress, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
                            }
                            Text(
                                text = String.format(java.util.Locale.US, "%02d:%02d", mm, ss),
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                        Button(
                            onClick = onEndFocusEarly,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            modifier = Modifier.fillMaxWidth().height(50.dp).testTag("focus_end_btn")
                        ) {
                            Icon(Icons.Default.Block, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                if (settings.focusStrict) "End Session (PIN Protected)" else "Stop Focus Session",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(92.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(44.dp)
                            )
                        }
                        Text(
                            text = "Ready to Focus",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Choose a Pomodoro or Deep Work preset below to lock distracting apps",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // 2. AmniShield Presets & Session Builder
        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    GuardianSectionLabel("QUICK FOCUS PRESETS")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FocusEngine.PRESETS.forEach { preset ->
                            FilterChip(
                                selected = selectedProfile == preset.id,
                                onClick = {
                                    selectedProfile = preset.id
                                    customMinutes = preset.focusMinutes.toString()
                                },
                                label = { Text(preset.label) }
                            )
                        }
                        FilterChip(
                            selected = selectedProfile == GuardianConstants.FOCUS_PROFILE_CUSTOM,
                            onClick = { selectedProfile = GuardianConstants.FOCUS_PROFILE_CUSTOM },
                            label = { Text("Custom") }
                        )
                    }
                    OutlinedTextField(
                        value = customMinutes,
                        onValueChange = { customMinutes = it.filter(Char::isDigit) },
                        label = { Text("Duration (minutes)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("focus_duration_input")
                    )
                    ToggleRow("Strict Lock (Require PIN/Delay to quit early)", strictSession) { strictSession = it }
                    Button(
                        onClick = {
                            val preset = FocusEngine.PRESETS.firstOrNull { it.id == selectedProfile }
                            val mins = customMinutes.toIntOrNull()?.coerceIn(1, 720) ?: preset?.focusMinutes ?: 25
                            onStartFocus(selectedProfile, mins, preset?.breakMinutes ?: 5, strictSession)
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp).testTag("focus_start_btn")
                    ) {
                        Icon(Icons.Outlined.Timer, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Start Focus Mode", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // 3. AmniShield Mindful Breathing Exercise Card
        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .bounceClick { isBreathingActive = !isBreathingActive }
                        .padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.SelfImprovement,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column {
                            Text("Mindful Breathing Cadence", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                if (isBreathingActive) "$breathingPhase • $breathCount cycle(s) completed"
                                else "Tap to start 4s-2s-4s calming cycle",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    GuardianStatBadge(
                        label = "Phase",
                        value = breathingPhase
                    )
                }
            }
        }

        item {
            GuardianSectionLabel(
                "RECENT FOCUS HISTORY (${focusHistory.size})",
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)
            )
        }

        items(focusHistory.take(15), key = { it.id }) { s ->
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("${s.profileName} • ${s.durationMinutes}m", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(TimeTools.formatTimestamp(s.startedAtMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    GuardianStatBadge(
                        label = "Status",
                        value = if (s.completed) "Done" else "Ended",
                        color = if (s.completed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
fun StrikeModeScreen(
    uiState: GuardianUiState,
    settings: GuardianSettingsSnapshot,
    strikeEvents: List<StrikeEventEntity>,
    onToggleStrike: (Boolean) -> Unit,
    onToggleDirectBack: (Boolean) -> Unit = {},
    onUpdateLimit: (Int) -> Unit,
    onToggleCategory: (GuardianAppCategory, Boolean) -> Unit,
    onGrantEmergency: (Int, String) -> Unit,
    onClearEmergency: () -> Unit,
    onUpdateAddictionConfig: (monitoringEnabled: Boolean?, perAppMinutes: Int?, lockHours: Int?) -> Unit = { _, _, _ -> },
    onAnalyzeAddictionNow: () -> Unit = {}
) {
    val strike = uiState.summary?.strikeStatus
    var sliderMinutes by remember(settings.strikeDailyLimitMinutes) {
        mutableFloatStateOf(settings.strikeDailyLimitMinutes.toFloat())
    }
    var perAppSliderMinutes by remember(settings.strikePerAppAddictionMinutes) {
        mutableFloatStateOf(settings.strikePerAppAddictionMinutes.toFloat())
    }
    var lockHoursSlider by remember(settings.strikePerAppLockHours) {
        mutableFloatStateOf(settings.strikePerAppLockHours.toFloat())
    }
    var showEmergencyDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            val isEnforced = strike?.stage == StrikeStage.STRIKE_ENFORCED_100
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isEnforced) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                )
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Bolt, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Adaptive Strike Mode", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                strike?.stage?.label ?: if (settings.strikeModeEnabled) "Active" else "Off",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        GuardianToggleButton(
                            checked = settings.strikeModeEnabled,
                            onCheckedChange = onToggleStrike,
                            modifier = Modifier.testTag("strike_enable_switch")
                        )
                    }
                    val pct = (strike?.usagePercent ?: 0).coerceIn(0, 100) / 100f
                    LinearProgressIndicator(
                        progress = { pct },
                        modifier = Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp))
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GuardianStatBadge("Used", "${strike?.todayScreenTimeMinutes ?: 0}m")
                        GuardianStatBadge("Limit", "${settings.strikeDailyLimitMinutes}m")
                        GuardianStatBadge("Ratio", "${strike?.usagePercent ?: 0}%")
                    }
                    Text(
                        "Warnings trigger at 80% and 90%; selected distracting categories lock at 100% until local midnight reset.",
                        style = MaterialTheme.typography.bodySmall
                    )

                    if (strike?.emergencyExceptionActive == true) {
                        OutlinedButton(onClick = onClearEmergency, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Text("Clear Active Emergency Exception (${strike.exceptionReason})")
                        }
                    } else {
                        OutlinedButton(
                            onClick = { showEmergencyDialog = true },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().testTag("strike_emergency_btn")
                        ) {
                            Text("Grant Emergency / Sick Exemption")
                        }
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GuardianSectionLabel("DAILY BUDGET: ${TimeTools.formatMinutesHuman(sliderMinutes.roundToInt())}")
                    Slider(
                        value = sliderMinutes,
                        onValueChange = { sliderMinutes = it },
                        onValueChangeFinished = { onUpdateLimit(sliderMinutes.roundToInt()) },
                        valueRange = 60f..600f,
                        steps = 17,
                        modifier = Modifier.testTag("strike_limit_slider")
                    )
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Direct Auto-Back (No Paused Overlay)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (settings.appBlockDirectBack) {
                                "Strike-locked & blocked apps step back automatically on tap without showing any Paused popup."
                            } else {
                                "Shows the Paused overlay / lock screen when a Strike-locked app is opened."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    GuardianToggleButton(
                        checked = settings.appBlockDirectBack,
                        onCheckedChange = onToggleDirectBack,
                        modifier = Modifier.testTag("strike_direct_back_switch")
                    )
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(
                    1.dp,
                    if ((strike?.activeAddictionLocksCount ?: 0) > 0) MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                )
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuardianSectionLabel("ARKITAK ADDICTION PROTECTION (HEALTH LOCK)")
                    ToggleRow(
                        label = "Auto-detect single-app addiction & lock unbypassably",
                        checked = settings.strikeAddictionMonitoringEnabled
                    ) { enabled ->
                        onUpdateAddictionConfig(enabled, null, null)
                    }
                    Text(
                        "When daily activity shows excessive single-app addiction, ARKITAK locks that app unbypassably to protect your physical & mental health — neither UI nor AI can unlock it until expiry.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Per-App Addiction Trigger: ${perAppSliderMinutes.roundToInt()}m / day",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Slider(
                        value = perAppSliderMinutes,
                        onValueChange = { perAppSliderMinutes = it },
                        onValueChangeFinished = { onUpdateAddictionConfig(null, perAppSliderMinutes.roundToInt(), null) },
                        valueRange = 30f..240f,
                        steps = 13,
                        modifier = Modifier.testTag("strike_per_app_slider")
                    )
                    Text(
                        "Unbypassable Health Lock Duration: ${lockHoursSlider.roundToInt()} hour(s)",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Slider(
                        value = lockHoursSlider,
                        onValueChange = { lockHoursSlider = it },
                        onValueChangeFinished = { onUpdateAddictionConfig(null, null, lockHoursSlider.roundToInt()) },
                        valueRange = 1f..48f,
                        steps = 46,
                        modifier = Modifier.testTag("strike_lock_hours_slider")
                    )
                    if (strike != null && strike.addictedAppsDetected.isNotEmpty()) {
                        GuardianStatBadge(
                            label = "Locked Now",
                            value = "${strike.activeAddictionLocksCount} App(s)",
                            color = MaterialTheme.colorScheme.error
                        )
                        strike.addictedAppsDetected.forEach { appLabel ->
                            Text(
                                "• $appLabel — Unbypassable Lock Active",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onAnalyzeAddictionNow,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().testTag("strike_analyze_now_btn")
                    ) {
                        Text("Analyze Daily Activity Now")
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    GuardianSectionLabel("CATEGORIES RESTRICTED AT 100% STRIKE")
                    Text(
                        "Essential apps (Dialer, Emergency, Clock, Settings) are always protected.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    GuardianAppCategory.entries.filter { it != GuardianAppCategory.ESSENTIAL }.forEach { cat ->
                        val active = cat.name in settings.strikeRestrictedCategories
                        ToggleRow(cat.displayName, active) { checked -> onToggleCategory(cat, checked) }
                    }
                }
            }
        }

        item {
            GuardianSectionLabel(
                "STRIKE EVENT LOG (${strikeEvents.size})",
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)
            )
        }

        items(strikeEvents.take(15), key = { it.id }) { e ->
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${e.actionTaken} (${e.thresholdPercent}%)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(e.reason, style = MaterialTheme.typography.bodySmall)
                    Text("${e.dateKey} • ${e.dailyUsageMinutes}m / ${e.limitMinutes}m", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    if (showEmergencyDialog) {
        var minsStr by remember { mutableStateOf("60") }
        var reasonStr by remember { mutableStateOf("Emergency / Health exception") }
        AlertDialog(
            onDismissRequest = { showEmergencyDialog = false },
            title = { Text("Emergency Exemption", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = minsStr, onValueChange = { minsStr = it.filter(Char::isDigit) }, label = { Text("Duration (minutes)") }, singleLine = true)
                    OutlinedTextField(value = reasonStr, onValueChange = { reasonStr = it }, label = { Text("Reason") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(onClick = {
                    onGrantEmergency(minsStr.toIntOrNull()?.coerceIn(5, 720) ?: 60, reasonStr)
                    showEmergencyDialog = false
                }) { Text("Grant") }
            },
            dismissButton = {
                TextButton(onClick = { showEmergencyDialog = false }) { Text("Cancel") }
            }
        )
    }
}

private enum class ScheduleFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    PAUSE("Cheat Windows"),
    PAUSED("Disabled")
}

@Composable
fun ScheduleManagerScreen(
    schedules: List<ScheduleRuleEntity>,
    onCreateSchedule: (title: String, domainType: String, targetsCsv: String, ruleType: ScheduleRuleType, recurrence: ScheduleRecurrence, startH: Int, startM: Int, endH: Int, endM: Int, daysCsv: String) -> Unit,
    onToggleSchedule: (ScheduleRuleEntity, Boolean) -> Unit,
    onDeleteSchedule: (String) -> Unit
) {
    var showCreate by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(ScheduleFilter.ALL) }

    val visibleSchedules = remember(schedules, filter) {
        when (filter) {
            ScheduleFilter.ALL -> schedules
            ScheduleFilter.ACTIVE -> schedules.filter { it.isEnabled }
            ScheduleFilter.PAUSE -> schedules.filter { it.ruleType == ScheduleRuleType.CHEAT.name }
            ScheduleFilter.PAUSED -> schedules.filter { !it.isEnabled }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ScheduleFilter.entries.forEach { f ->
                        FilterChip(
                            selected = filter == f,
                            onClick = { filter = f },
                            label = { Text(f.label) }
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = { showCreate = true },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.testTag("schedule_add_btn")
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text("New Schedule")
                }
            }
        }

        if (visibleSchedules.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text("No schedules matching this filter. Tap 'New Schedule' to add Work/Study blocks, Cheat Windows, or Auto-Focus schedules.")
                    }
                }
            }
        } else {
            items(visibleSchedules, key = { it.id }) { rule ->
                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(rule.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                "${rule.ruleType} • ${rule.domainType} • ${fmtMin(rule.startMinute)}–${fmtMin(rule.endMinute)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (rule.targetsCsv.isNotBlank()) {
                                Text("Targets: ${rule.targetsCsv}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        GuardianToggleButton(checked = rule.isEnabled, onCheckedChange = { onToggleSchedule(rule, it) })
                        IconButton(onClick = { onDeleteSchedule(rule.id) }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Delete schedule ${rule.title}")
                        }
                    }
                }
            }
        }
    }

    if (showCreate) {
        var title by remember { mutableStateOf("Deep Study Block") }
        var domainType by remember { mutableStateOf("FOCUS_MODE") }
        var targets by remember { mutableStateOf("") }
        var ruleType by remember { mutableStateOf(ScheduleRuleType.BLOCK) }
        var startH by remember { mutableStateOf("21") }
        var endH by remember { mutableStateOf("23") }

        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("Create Guardian Schedule", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Title") }, singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("FOCUS_MODE", "APP", "REELS").forEach { d ->
                            FilterChip(selected = domainType == d, onClick = { domainType = d }, label = { Text(d) })
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ScheduleRuleType.entries.forEach { rt ->
                            FilterChip(selected = ruleType == rt, onClick = { ruleType = rt }, label = { Text(rt.name) })
                        }
                    }
                    if (domainType == "APP") {
                        OutlinedTextField(value = targets, onValueChange = { targets = it }, label = { Text("Package CSV (e.g. com.google.android.youtube)") }, singleLine = true)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = startH, onValueChange = { startH = it.filter(Char::isDigit) }, label = { Text("Start Hr (0-23)") }, modifier = Modifier.weight(1f), singleLine = true)
                        OutlinedTextField(value = endH, onValueChange = { endH = it.filter(Char::isDigit) }, label = { Text("End Hr (0-23)") }, modifier = Modifier.weight(1f), singleLine = true)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    onCreateSchedule(
                        title, domainType, targets, ruleType, ScheduleRecurrence.DAILY,
                        (startH.toIntOrNull() ?: 21).coerceIn(0, 23), 0,
                        (endH.toIntOrNull() ?: 23).coerceIn(0, 23), 0,
                        "1,2,3,4,5,6,7"
                    )
                    showCreate = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showCreate = false }) { Text("Cancel") }
            }
        )
    }
}

private fun fmtMin(totalMin: Int): String = String.format(java.util.Locale.US, "%02d:%02d", (totalMin / 60).coerceIn(0, 23), (totalMin % 60).coerceIn(0, 59))
