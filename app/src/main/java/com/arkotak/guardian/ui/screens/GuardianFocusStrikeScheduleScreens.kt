package com.arkotak.guardian.ui.screens

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arkotak.guardian.core.GuardianConstants
import com.arkotak.guardian.core.TimeTools
import com.arkotak.guardian.data.FocusSessionEntity
import com.arkotak.guardian.data.GuardianAppCategory
import com.arkotak.guardian.data.GuardianSettingsSnapshot
import com.arkotak.guardian.data.ScheduleRecurrence
import com.arkotak.guardian.data.ScheduleRuleEntity
import com.arkotak.guardian.data.ScheduleRuleType
import com.arkotak.guardian.data.StrikeEventEntity
import com.arkotak.guardian.data.StrikeStage
import com.arkotak.guardian.focus.FocusEngine
import com.arkotak.guardian.ui.GuardianUiState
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

    LaunchedEffect(settings.focusActive) {
        while (settings.focusActive) {
            tickMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (settings.focusActive && settings.focusEndAtMs > tickMs) {
            item {
                val totalMs = (settings.focusEndAtMs - settings.focusStartedAtMs).coerceAtLeast(60_000L)
                val remainingMs = (settings.focusEndAtMs - tickMs).coerceAtLeast(0L)
                val progress = (remainingMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
                val mm = (remainingMs / 60_000L).toInt()
                val ss = ((remainingMs % 60_000L) / 1000L).toInt()

                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Active: ${settings.focusProfile}", style = MaterialTheme.typography.titleMedium)
                        Box(modifier = Modifier.size(160.dp), contentAlignment = Alignment.Center) {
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
                                text = String.format("%02d:%02d", mm, ss),
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Button(
                            onClick = onEndFocusEarly,
                            modifier = Modifier.testTag("focus_end_btn")
                        ) {
                            Text(if (settings.focusStrict) "End Session (PIN Protected)" else "End Focus Early")
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Start Focus Session", style = MaterialTheme.typography.titleMedium)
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
                        modifier = Modifier.fillMaxWidth().testTag("focus_start_btn")
                    ) {
                        Text("Start Focus Mode")
                    }
                }
            }
        }

        item {
            Text("Recent Focus History (${focusHistory.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp))
        }

        items(focusHistory.take(15), key = { it.id }) { s ->
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("${s.profileName} • ${s.durationMinutes}m", style = MaterialTheme.typography.titleSmall)
                        Text(TimeTools.formatTimestamp(s.startedAtMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        if (s.completed) "Completed" else "Ended Early",
                        color = if (s.completed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelMedium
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
    onUpdateLimit: (Int) -> Unit,
    onToggleCategory: (GuardianAppCategory, Boolean) -> Unit,
    onGrantEmergency: (Int, String) -> Unit,
    onClearEmergency: () -> Unit
) {
    val strike = uiState.summary?.strikeStatus
    var sliderMinutes by remember(settings.strikeDailyLimitMinutes) {
        mutableFloatStateOf(settings.strikeDailyLimitMinutes.toFloat())
    }
    var showEmergencyDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Adaptive Strike Mode", style = MaterialTheme.typography.titleMedium)
                            Text(
                                strike?.stage?.label ?: if (settings.strikeModeEnabled) "Active" else "Off",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Switch(
                            checked = settings.strikeModeEnabled,
                            onCheckedChange = onToggleStrike,
                            modifier = Modifier.testTag("strike_enable_switch")
                        )
                    }
                    val pct = (strike?.usagePercent ?: 0).coerceIn(0, 100) / 100f
                    LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth().height(10.dp))
                    Text(
                        "Today: ${strike?.todayScreenTimeMinutes ?: 0}m / ${settings.strikeDailyLimitMinutes}m (${strike?.usagePercent ?: 0}%) • Warnings at 80% & 90%, Enforcement at 100%",
                        style = MaterialTheme.typography.bodySmall
                    )

                    if (strike?.emergencyExceptionActive == true) {
                        OutlinedButton(onClick = onClearEmergency, modifier = Modifier.fillMaxWidth()) {
                            Text("Clear Active Emergency Exception (${strike.exceptionReason})")
                        }
                    } else {
                        OutlinedButton(
                            onClick = { showEmergencyDialog = true },
                            modifier = Modifier.fillMaxWidth().testTag("strike_emergency_btn")
                        ) {
                            Text("Grant Emergency / Sick Exemption")
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Daily Screen Time Budget: ${TimeTools.formatMinutesHuman(sliderMinutes.roundToInt())}", style = MaterialTheme.typography.titleSmall)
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
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Categories Restricted at 100% Strike", style = MaterialTheme.typography.titleSmall)
                    Text("Essential apps (Dialer, Emergency, Clock, Settings) are always protected.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    GuardianAppCategory.entries.filter { it != GuardianAppCategory.ESSENTIAL }.forEach { cat ->
                        val active = cat.name in settings.strikeRestrictedCategories
                        ToggleRow(cat.displayName, active) { checked -> onToggleCategory(cat, checked) }
                    }
                }
            }
        }

        item {
            Text("Strike Event Log (${strikeEvents.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp))
        }

        items(strikeEvents.take(15), key = { it.id }) { e ->
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("${e.actionTaken} (${e.thresholdPercent}%)", style = MaterialTheme.typography.titleSmall)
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
            title = { Text("Emergency Exemption") },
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

@Composable
fun ScheduleManagerScreen(
    schedules: List<ScheduleRuleEntity>,
    onCreateSchedule: (title: String, domainType: String, targetsCsv: String, ruleType: ScheduleRuleType, recurrence: ScheduleRecurrence, startH: Int, startM: Int, endH: Int, endM: Int, daysCsv: String) -> Unit,
    onToggleSchedule: (ScheduleRuleEntity, Boolean) -> Unit,
    onDeleteSchedule: (String) -> Unit
) {
    var showCreate by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp), horizontalArrangement = Arrangement.End) {
                Button(onClick = { showCreate = true }, modifier = Modifier.testTag("schedule_add_btn")) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text("New Schedule")
                }
            }
        }

        if (schedules.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text("No automated schedules configured yet. Tap 'New Schedule' to create Work/Study Block, Cheat Window, or Auto-Focus schedules.")
                    }
                }
            }
        } else {
            items(schedules, key = { it.id }) { rule ->
                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rule.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${rule.ruleType} • ${rule.domainType} • ${fmtMin(rule.startMinute)}–${fmtMin(rule.endMinute)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (rule.targetsCsv.isNotBlank()) {
                                Text("Targets: ${rule.targetsCsv}", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Switch(checked = rule.isEnabled, onCheckedChange = { onToggleSchedule(rule, it) })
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
            title = { Text("Create Guardian Schedule") },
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

private fun fmtMin(totalMin: Int): String = String.format("%02d:%02d", (totalMin / 60).coerceIn(0, 23), (totalMin % 60).coerceIn(0, 59))
