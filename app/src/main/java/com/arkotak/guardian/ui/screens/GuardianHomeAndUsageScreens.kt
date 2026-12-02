package com.arkotak.guardian.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.HourglassBottom
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.arkotak.guardian.core.TimeTools
import com.arkotak.guardian.data.BlockingAuditEntity
import com.arkotak.guardian.data.GuardianAppCategory
import com.arkotak.guardian.data.ScreenTimeDay
import com.arkotak.guardian.data.StrikeStage
import com.arkotak.guardian.navigation.GuardianDestination
import com.arkotak.guardian.ui.GuardianUiState

@Composable
fun GuardianHomeScreen(
    uiState: GuardianUiState,
    onNavigate: (GuardianDestination) -> Unit,
    onRefresh: () -> Unit,
    onQuickFocus25: () -> Unit,
    onGrantEmergency: () -> Unit
) {
    val summary = uiState.summary
    val score = summary?.shieldScore ?: 50
    val todayMin = summary?.todayScreenTimeMinutes ?: 0
    val limitMin = summary?.dailyLimitMinutes ?: 300

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    ShieldScoreGauge(score = score, modifier = Modifier.size(116.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "Shield Score",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "${TimeTools.formatMinutesHuman(todayMin)} used today",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Daily budget: ${TimeTools.formatMinutesHuman(limitMin)} • Streak: ${summary?.focusStreakDays ?: 0}d",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onQuickFocus25,
                                modifier = Modifier.testTag("home_quick_focus_btn")
                            ) {
                                Text("25m Focus")
                            }
                            OutlinedButton(
                                onClick = onRefresh,
                                modifier = Modifier.testTag("home_refresh_btn")
                            ) {
                                Text("Refresh")
                            }
                        }
                    }
                }
            }
        }

        if (summary?.focusStatus?.isActive == true) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 720.dp)
                        .clickable { onNavigate(GuardianDestination.FocusModeScreen) }
                        .testTag("home_active_focus_banner"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            Icons.Filled.CenterFocusStrong,
                            contentDescription = "Active Focus Session",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Focus Active: ${summary.focusStatus.profileName}",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "${summary.focusStatus.remainingMinutes()}m remaining • Tap to manage",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }
        }

        if (summary != null && summary.strikeStatus.stage != StrikeStage.NORMAL) {
            item {
                val container = if (summary.strikeStatus.stage == StrikeStage.STRIKE_ENFORCED_100)
                    MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer
                val onContainer = if (summary.strikeStatus.stage == StrikeStage.STRIKE_ENFORCED_100)
                    MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 720.dp)
                        .testTag("home_strike_banner"),
                    colors = CardDefaults.cardColors(containerColor = container)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(Icons.Filled.Bolt, contentDescription = "Strike Status", tint = onContainer)
                            Text(
                                text = "${summary.strikeStatus.stage.label} (${summary.strikeStatus.usagePercent}%)",
                                style = MaterialTheme.typography.titleMedium,
                                color = onContainer
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = { onNavigate(GuardianDestination.StrikeModeScreen) }) {
                                Text("Strike Controls")
                            }
                            if (summary.strikeStatus.enforcedNow) {
                                Button(onClick = onGrantEmergency) {
                                    Text("60m Emergency")
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                MetricTile(
                    title = "Blocked Apps",
                    value = "${summary?.blockedAppsCount ?: 0}",
                    subtitle = "${summary?.blockedTodayCount ?: 0} blocks today",
                    modifier = Modifier.weight(1f),
                    onClick = { onNavigate(GuardianDestination.AppBlockerScreen) }
                )
                MetricTile(
                    title = "Reels Stopped",
                    value = "${summary?.reelsBlockedToday ?: 0}",
                    subtitle = if (summary?.reelsConfig?.enabled == true) "Guard active" else "Paused",
                    modifier = Modifier.weight(1f),
                    onClick = { onNavigate(GuardianDestination.ReelsBlockerScreen) }
                )
                MetricTile(
                    title = "Web & DNS",
                    value = "${summary?.websiteRulesCount ?: 0}",
                    subtitle = if (summary?.securityStatus?.dnsVpnRunning == true) "VPN Live" else "A11y Active",
                    modifier = Modifier.weight(1f),
                    onClick = { onNavigate(GuardianDestination.WebsiteProtectionScreen) }
                )
            }
        }

        item {
            Text(
                text = "Protection & Wellness Modules",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
            )
        }

        val modules = listOf(
            ModuleItem("Screen Time", "Daily usage & quotas", Icons.Filled.HourglassBottom, GuardianDestination.ScreenTimeDashboard),
            ModuleItem("App Blocker", "Instant block & launch caps", Icons.Filled.Block, GuardianDestination.AppBlockerScreen),
            ModuleItem("Reels & Shorts", "YouTube, IG, TikTok, FB", Icons.Filled.VideoLibrary, GuardianDestination.ReelsBlockerScreen),
            ModuleItem("Website & DNS", "Local VPN + SafeSearch", Icons.Filled.Public, GuardianDestination.WebsiteProtectionScreen),
            ModuleItem("Keyword Filter", "Search term protection", Icons.Filled.FilterAlt, GuardianDestination.KeywordFilterScreen),
            ModuleItem("Focus Mode", "Pomodoro, Deep Work, Class", Icons.Filled.CenterFocusStrong, GuardianDestination.FocusModeScreen),
            ModuleItem("Strike Mode", "80/90/100% usage guard", Icons.Filled.Bolt, GuardianDestination.StrikeModeScreen),
            ModuleItem("Schedules", "Block & cheat windows", Icons.Filled.Schedule, GuardianDestination.ScheduleManagerScreen),
            ModuleItem("Analytics", "7d / 30d trends & logs", Icons.Filled.Analytics, GuardianDestination.UsageAnalyticsScreen),
            ModuleItem("Security", "Permissions, PIN, Strict Mode", Icons.Filled.Lock, GuardianDestination.GuardianSecurityScreen),
            ModuleItem("Settings", "Master guard & GPL-3.0", Icons.Filled.Settings, GuardianDestination.GuardianSettingsScreen)
        )

        items(modules.chunked(2)) { pair ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                pair.forEach { mod ->
                    ModuleCard(
                        item = mod,
                        modifier = Modifier.weight(1f),
                        onClick = { onNavigate(mod.dest) }
                    )
                }
                if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

private data class ModuleItem(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val dest: GuardianDestination
)

@Composable
private fun ModuleCard(item: ModuleItem, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Card(
        modifier = modifier
            .clickable(onClick = onClick)
            .testTag("module_${GuardianDestination.keyOf(item.dest)}"),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(item.icon, contentDescription = item.title, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun MetricTile(
    title: String,
    value: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier.clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun ShieldScoreGauge(score: Int, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceVariant
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = 12.dp.toPx()
            val inset = stroke / 2f
            val arcSize = Size(size.width - stroke, size.height - stroke)
            drawArc(
                color = track,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
            drawArc(
                color = primary,
                startAngle = 135f,
                sweepAngle = 270f * (score.coerceIn(0, 100) / 100f),
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = "$score", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(text = "/100", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun ScreenTimeDashboardScreen(
    uiState: GuardianUiState,
    onOpenAppBlocker: () -> Unit,
    onOpenSecurity: () -> Unit
) {
    val summary = uiState.summary
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<GuardianAppCategory?>(null) }

    val apps = remember(summary, query, selectedCategory) {
        summary?.topApps.orEmpty().filter { app ->
            val qMatch = query.isBlank() ||
                app.appLabel.contains(query, ignoreCase = true) ||
                app.packageName.contains(query, ignoreCase = true)
            val catMatch = selectedCategory == null || app.category == selectedCategory
            qMatch && catMatch
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (summary?.securityStatus?.usageAccessGranted == false) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            "Usage Access permission is not granted yet. Enable it to view accurate OS screen time.",
                            modifier = Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Button(onClick = onOpenSecurity) { Text("Grant") }
                    }
                }
            }
        }

        item {
            val used = summary?.todayScreenTimeMinutes ?: 0
            val limit = summary?.dailyLimitMinutes ?: 300
            val progress = (used.toFloat() / limit.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Today's Screen Time", style = MaterialTheme.typography.titleMedium)
                        Text("${TimeTools.formatMinutesHuman(used)} / ${TimeTools.formatMinutesHuman(limit)}", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    }
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(10.dp))
                    Text("Remaining allowance: ${TimeTools.formatMinutesHuman((limit - used).coerceAtLeast(0))}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = "Search apps") },
                label = { Text("Search app usage") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp).testTag("screen_time_search_input")
            )
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedCategory == null,
                    onClick = { selectedCategory = null },
                    label = { Text("All") }
                )
                GuardianAppCategory.entries.forEach { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                        label = { Text(cat.displayName.substringBefore(" ")) }
                    )
                }
            }
        }

        if (apps.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                    Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("No app usage data recorded yet for this filter.")
                        OutlinedButton(onClick = onOpenAppBlocker) { Text("Manage App Rules") }
                    }
                }
            }
        } else {
            items(apps, key = { it.packageName }) { app ->
                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.appLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${app.category.displayName} • ${app.launchCount} launches",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(TimeTools.formatMinutesHuman(app.foregroundMinutes), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                            if (app.isBlockedNow) {
                                Text("BLOCKED", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            } else if (app.dailyQuotaMinutes > 0) {
                                Text("Quota ${app.dailyQuotaMinutes}m", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun UsageAnalyticsScreen(
    uiState: GuardianUiState,
    auditLogs: List<BlockingAuditEntity>
) {
    var show30Days by remember { mutableStateOf(false) }
    val weekly = uiState.summary?.weeklyTrend.orEmpty()
    val monthly = uiState.monthlyTrend
    val series = if (show30Days && monthly.isNotEmpty()) monthly else weekly

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !show30Days,
                    onClick = { show30Days = false },
                    label = { Text("Last 7 Days") },
                    modifier = Modifier.testTag("analytics_7d_chip")
                )
                FilterChip(
                    selected = show30Days,
                    onClick = { show30Days = true },
                    label = { Text("Last 30 Days") },
                    modifier = Modifier.testTag("analytics_30d_chip")
                )
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val total = series.sumOf { it.minutes }
                    val avg = if (series.isNotEmpty()) total / series.size else 0
                    Text(
                        "Screen Time Trend (${series.size} days) • Avg ${TimeTools.formatMinutesHuman(avg)}/day",
                        style = MaterialTheme.typography.titleMedium
                    )
                    ScreenTimeBarChart(days = series, modifier = Modifier.fillMaxWidth().height(170.dp))
                }
            }
        }

        item {
            val topApps = uiState.summary?.topApps.orEmpty()
            val catTotals = topApps.groupBy { it.category }.mapValues { (_, list) -> list.sumOf { it.foregroundMinutes } }
                .entries.sortedByDescending { it.value }
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Today's Category Breakdown", style = MaterialTheme.typography.titleMedium)
                    if (catTotals.isEmpty()) {
                        Text("No category data yet today.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        val maxCat = catTotals.maxOf { it.value }.coerceAtLeast(1)
                        catTotals.forEach { (cat, mins) ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(cat.displayName, style = MaterialTheme.typography.bodyMedium)
                                    Text(TimeTools.formatMinutesHuman(mins), fontWeight = FontWeight.SemiBold)
                                }
                                LinearProgressIndicator(
                                    progress = { (mins.toFloat() / maxCat.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(6.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "Recent Interceptions & Audit Log (${auditLogs.size})",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)
            )
        }

        items(auditLogs.take(25), key = { it.id }) { log ->
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Row(modifier = Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    AssistChip(onClick = {}, label = { Text(log.domainType) })
                    Column(modifier = Modifier.weight(1f)) {
                        Text("${log.action} • ${log.target}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        if (log.details.isNotBlank()) {
                            Text(log.details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Text(log.source, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ScreenTimeBarChart(days: List<ScreenTimeDay>, modifier: Modifier = Modifier) {
    val barColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(modifier = Modifier.fillMaxWidth().weight(1f)) {
            if (days.isEmpty()) return@Canvas
            val maxMin = days.maxOf { it.minutes }.coerceAtLeast(30)
            val count = days.size
            val slotW = size.width / count.toFloat()
            val barW = (slotW * 0.58f).coerceAtLeast(4f)
            drawLine(gridColor, Offset(0f, size.height - 2f), Offset(size.width, size.height - 2f), strokeWidth = 2f)
            days.forEachIndexed { idx, day ->
                val ratio = (day.minutes.toFloat() / maxMin.toFloat()).coerceIn(0.03f, 1f)
                val barH = ratio * (size.height - 12f)
                val left = idx * slotW + (slotW - barW) / 2f
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(left, size.height - barH),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(6f, 6f)
                )
            }
        }
        if (days.size <= 10) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                days.forEach { d ->
                    Text(d.dayOfWeek.take(3), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
