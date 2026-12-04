/*
 * Ported from AmniShield BlocksScreen.kt, StatsScreen.kt & WeeklyUsageReportScreen.kt
 * (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Gamepad
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.HourglassBottom
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PublicOff
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arkitak.guardian.core.TimeTools
import com.arkitak.guardian.data.BlockingAuditEntity
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.ScreenTimeDay
import com.arkitak.guardian.data.StrikeStage
import com.arkitak.guardian.navigation.GuardianDestination
import com.arkitak.guardian.ui.GuardianUiState
import com.arkitak.guardian.ui.components.BlockItemRow
import com.arkitak.guardian.ui.components.DonutSegment
import com.arkitak.guardian.ui.components.GuardianSearchBar
import com.arkitak.guardian.ui.components.GuardianSectionLabel
import com.arkitak.guardian.ui.components.GuardianStatBadge
import com.arkitak.guardian.ui.components.InteractiveScreenTimeDonut
import com.arkitak.guardian.ui.components.QuickActionChip
import com.arkitak.guardian.ui.components.bounceClick

private enum class OverviewRange { TODAY, LAST_7_DAYS }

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
    val isServiceActive = summary?.securityStatus?.accessibilityEnabled == true ||
        summary?.securityStatus?.usageAccessGranted == true

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 1. AmniShield Hero Status Card + Shield Score & Quick Focus CTA
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (isServiceActive) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.error
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isServiceActive) Icons.Default.Shield else Icons.Default.Lock,
                                    contentDescription = "Protection Status",
                                    tint = Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column {
                                Text(
                                    text = if (isServiceActive) "Arkitak Guardian Active" else "Accessibility Required",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "${TimeTools.formatMinutesHuman(todayMin)} / ${TimeTools.formatMinutesHuman(limitMin)} budget • ${summary?.focusStreakDays ?: 0}d streak",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        GuardianStatBadge(label = "Shield", value = "$score/100")
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GuardianStatBadge(
                            label = "Apps",
                            value = "${summary?.blockedAppsCount ?: 0}",
                            color = Color(0xFF6366F1)
                        )
                        GuardianStatBadge(
                            label = "Reels",
                            value = "${summary?.reelsBlockedToday ?: 0}",
                            color = Color(0xFFF43F5E)
                        )
                        GuardianStatBadge(
                            label = "Web",
                            value = if (summary?.securityStatus?.dnsVpnRunning == true) "VPN" else "${summary?.websiteRulesCount ?: 0}",
                            color = Color(0xFF10B981)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onQuickFocus25,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("home_quick_focus_btn")
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("25m Focus", fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = onRefresh,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("home_refresh_btn")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh", modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Refresh", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        // Active Focus Banner (preserved testTag)
        if (summary?.focusStatus?.isActive == true) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 720.dp)
                        .bounceClick { onNavigate(GuardianDestination.FocusModeScreen) }
                        .testTag("home_active_focus_banner"),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primary),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Outlined.CenterFocusStrong,
                                contentDescription = "Active Focus Session",
                                tint = MaterialTheme.colorScheme.onPrimary
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Focus Active: ${summary.focusStatus.profileName}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "${summary.focusStatus.remainingMinutes()}m remaining • Tap to manage",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                }
            }
        }

        // Strike Status Banner (preserved testTag)
        if (summary != null && summary.strikeStatus.stage != StrikeStage.NORMAL) {
            item {
                val isEnforced = summary.strikeStatus.stage == StrikeStage.STRIKE_ENFORCED_100
                val container = if (isEnforced) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer
                val onContainer = if (isEnforced) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 720.dp)
                        .testTag("home_strike_banner"),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = container)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(Icons.Filled.Bolt, contentDescription = "Strike Status", tint = onContainer)
                            Text(
                                text = "${summary.strikeStatus.stage.label} (${summary.strikeStatus.usagePercent}%)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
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

        // 2. AmniShield QUICK ACTIONS Horizontal Strip
        item {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
            ) {
                GuardianSectionLabel("QUICK ACTIONS")
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    QuickActionChip(
                        icon = Icons.Outlined.Lock,
                        label = "App Blocker",
                        color = Color(0xFF6366F1),
                        onClick = { onNavigate(GuardianDestination.AppBlockerScreen) }
                    )
                    QuickActionChip(
                        icon = Icons.AutoMirrored.Outlined.Label,
                        label = "Keywords",
                        color = Color(0xFFEF4444),
                        onClick = { onNavigate(GuardianDestination.KeywordFilterScreen) }
                    )
                    QuickActionChip(
                        icon = Icons.Outlined.PublicOff,
                        label = "Websites",
                        color = Color(0xFFEC4899),
                        onClick = { onNavigate(GuardianDestination.WebsiteProtectionScreen) }
                    )
                    QuickActionChip(
                        icon = Icons.Outlined.VideoLibrary,
                        label = "Reels",
                        color = Color(0xFFF43F5E),
                        onClick = { onNavigate(GuardianDestination.ReelsBlockerScreen) }
                    )
                    QuickActionChip(
                        icon = Icons.Outlined.CenterFocusStrong,
                        label = "Focus",
                        color = Color(0xFF10B981),
                        onClick = { onNavigate(GuardianDestination.FocusModeScreen) }
                    )
                    QuickActionChip(
                        icon = Icons.Outlined.Bolt,
                        label = "Strike",
                        color = Color(0xFFF59E0B),
                        onClick = { onNavigate(GuardianDestination.StrikeModeScreen) }
                    )
                }
            }
        }

        // 3. AmniShield BLOCKERS & SHIELDS Grouped Card List (all 11 subsystems accessible with preserved testTags)
        item {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
            ) {
                GuardianSectionLabel("BLOCKERS & SHIELDS")
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column {
                        BlockItemRow(
                            icon = Icons.Outlined.Lock,
                            title = "App Blocker",
                            summary = "Instant block, quotas & launch limits",
                            statusText = "${summary?.blockedAppsCount ?: 0} rules",
                            onClick = { onNavigate(GuardianDestination.AppBlockerScreen) },
                            iconColor = Color(0xFF6366F1),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.AppBlockerScreen)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.AutoMirrored.Outlined.Label,
                            title = "Keyword Blocker",
                            summary = "Filter web searches & triggering terms",
                            statusText = if ((summary?.keywordRulesCount ?: 0) > 0) "${summary?.keywordRulesCount} rules" else "ON",
                            onClick = { onNavigate(GuardianDestination.KeywordFilterScreen) },
                            iconColor = Color(0xFFEF4444),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.KeywordFilterScreen)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.Outlined.PublicOff,
                            title = "Website & DNS Shield",
                            summary = "Local VPN sinkhole, adult & gambling lists",
                            statusText = if (summary?.securityStatus?.dnsVpnRunning == true) "VPN" else "${summary?.websiteRulesCount ?: 0} rules",
                            onClick = { onNavigate(GuardianDestination.WebsiteProtectionScreen) },
                            iconColor = Color(0xFFEC4899),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.WebsiteProtectionScreen)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.Outlined.VideoLibrary,
                            title = "Reels & Shorts Blocker",
                            summary = "YouTube, Instagram, TikTok, FB & Spotlight",
                            statusText = if (summary?.reelsConfig?.enabled == true) "ON" else "OFF",
                            onClick = { onNavigate(GuardianDestination.ReelsBlockerScreen) },
                            iconColor = Color(0xFFF43F5E),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.ReelsBlockerScreen)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.Outlined.CenterFocusStrong,
                            title = "Focus Space",
                            summary = "Pomodoro, Deep Work & mindful breathing",
                            statusText = if (summary?.focusStatus?.isActive == true) "ACTIVE" else "READY",
                            onClick = { onNavigate(GuardianDestination.FocusModeScreen) },
                            iconColor = Color(0xFF10B981),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.FocusModeScreen)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.Outlined.Bolt,
                            title = "Adaptive Strike Mode",
                            summary = "80% / 90% alerts & 100% enforcement",
                            statusText = "${summary?.strikeStatus?.usagePercent ?: 0}%",
                            onClick = { onNavigate(GuardianDestination.StrikeModeScreen) },
                            iconColor = Color(0xFFF59E0B),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.StrikeModeScreen)}")
                        )
                    }
                }
            }
        }

        // 4. WELLNESS, SCHEDULES & SYSTEM CONTROLS Group
        item {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
            ) {
                GuardianSectionLabel("ANALYTICS, SCHEDULES & SECURITY")
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column {
                        BlockItemRow(
                            icon = Icons.Outlined.HourglassBottom,
                            title = "Screen Time Dashboard",
                            summary = "Daily donut breakdown & app quotas",
                            statusText = TimeTools.formatMinutesHuman(todayMin),
                            onClick = { onNavigate(GuardianDestination.ScreenTimeDashboard) },
                            iconColor = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.ScreenTimeDashboard)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.Outlined.Schedule,
                            title = "Schedules & Cheat Windows",
                            summary = "Automated work blocks & recurring timers",
                            statusText = "AUTO",
                            onClick = { onNavigate(GuardianDestination.ScheduleManagerScreen) },
                            iconColor = Color(0xFF0EA5E9),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.ScheduleManagerScreen)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.Outlined.Analytics,
                            title = "Usage Analytics & Logs",
                            summary = "7-day / 30-day trends & audit trail",
                            statusText = "VIEW",
                            onClick = { onNavigate(GuardianDestination.UsageAnalyticsScreen) },
                            iconColor = Color(0xFF8B5CF6),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.UsageAnalyticsScreen)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.Outlined.Security,
                            title = "Security & Anti-Tamper",
                            summary = "Permissions, Strict Mode & Guardian PIN",
                            statusText = if (summary?.securityStatus?.strictModeEnabled == true) "STRICT" else "GUARD",
                            onClick = { onNavigate(GuardianDestination.GuardianSecurityScreen) },
                            iconColor = Color(0xFFF59E0B),
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.GuardianSecurityScreen)}")
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        BlockItemRow(
                            icon = Icons.Outlined.Settings,
                            title = "Theme & GPL-3.0 Settings",
                            summary = "AmniShield themes & open-source license",
                            statusText = "OPEN",
                            onClick = { onNavigate(GuardianDestination.GuardianSettingsScreen) },
                            iconColor = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.testTag("module_${GuardianDestination.keyOf(GuardianDestination.GuardianSettingsScreen)}")
                        )
                    }
                }
            }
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
    var selectedDonutSeg by remember { mutableStateOf<String?>(null) }

    val usedMinutes = summary?.todayScreenTimeMinutes ?: 0
    val limitMinutes = summary?.dailyLimitMinutes ?: 300
    val weeklyStats = summary?.weeklyTrend.orEmpty()
    val usageGranted = summary?.securityStatus?.usageAccessGranted == true

    val apps = remember(summary, query, selectedCategory) {
        summary?.topApps.orEmpty().filter { app ->
            val qMatch = query.isBlank() ||
                app.appLabel.contains(query, ignoreCase = true) ||
                app.packageName.contains(query, ignoreCase = true)
            val catMatch = selectedCategory == null || app.category == selectedCategory
            qMatch && catMatch
        }
    }

    val donutSegments = remember(summary, usedMinutes) {
        val colors = listOf(
            Color(0xFF22604E),
            Color(0xFF6366F1),
            Color(0xFFEC4899),
            Color(0xFFF59E0B),
            Color(0xFF0EA5E9),
            Color(0xFF8B5CF6)
        )
        val topList = summary?.topApps.orEmpty().take(5)
        val totalMin = topList.sumOf { it.foregroundMinutes }.coerceAtLeast(1)
        topList.mapIndexed { idx, app ->
            DonutSegment(
                id = app.packageName,
                label = app.appLabel,
                durationFormatted = TimeTools.formatMinutesHuman(app.foregroundMinutes),
                percentage = app.foregroundMinutes.toFloat() / totalMin.toFloat(),
                color = colors[idx % colors.size]
            )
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
        // AmniShield Personalized Wellness Pulse Header Card
        item {
            val remainingMin = (limitMinutes - usedMinutes).coerceAtLeast(0)
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.VerifiedUser,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Arkitak's Wellness Pulse",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (usedMinutes <= limitMinutes) "${TimeTools.formatMinutesHuman(remainingMin)} budget remaining today"
                                else "Over daily budget by ${TimeTools.formatMinutesHuman(usedMinutes - limitMinutes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (usedMinutes <= limitMinutes) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                    ) {
                        Text(
                            text = "Goal: ${TimeTools.formatMinutesHuman(limitMinutes)}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }

        // Interactive Overview Card (AmniShield StatsScreen style)
        item {
            InteractiveOverviewCard(
                usedMinutes = usedMinutes,
                dailyLimitMinutes = limitMinutes,
                weeklyStats = weeklyStats,
                usageAccessGranted = usageGranted,
                onEnableUsageAccess = onOpenSecurity,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
            )
        }

        // Interactive ScreenTime Donut Card
        if (donutSegments.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 720.dp),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        GuardianSectionLabel("TOP APP DISTRIBUTION")
                        InteractiveScreenTimeDonut(
                            segments = donutSegments,
                            totalTimeFormatted = TimeTools.formatMinutesHuman(usedMinutes),
                            selectedSegmentId = selectedDonutSeg,
                            onSegmentSelected = { selectedDonutSeg = it }
                        )
                    }
                }
            }
        }

        // Side-by-side Wellbeing Metrics Cards
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
            ) {
                GuardianSectionLabel("WELLBEING METRICS")
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Card(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Timer,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "${summary?.focusStreakDays ?: 0}d Streak",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Focus Consistency",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Card(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.VideoLibrary,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "${(summary?.blockedTodayCount ?: 0) + (summary?.reelsBlockedToday ?: 0)}",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Distractions Stopped",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Search & Category Filter
        item {
            GuardianSearchBar(
                query = query,
                onQueryChange = { query = it },
                placeholder = "Search app usage...",
                modifier = Modifier.widthIn(max = 720.dp),
                inputModifier = Modifier.testTag("screen_time_search_input")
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
                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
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
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = iconForAppLabel(app.appLabel),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.appLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${app.category.displayName} • ${app.launchCount} launches",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                TimeTools.formatMinutesHuman(app.foregroundMinutes),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            if (app.isBlockedNow) {
                                Text("BLOCKED", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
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
private fun InteractiveOverviewCard(
    usedMinutes: Int,
    dailyLimitMinutes: Int,
    weeklyStats: List<ScreenTimeDay>,
    usageAccessGranted: Boolean,
    onEnableUsageAccess: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedRange by remember { mutableStateOf(OverviewRange.TODAY) }
    var selectedDayIndex by remember(weeklyStats) {
        mutableIntStateOf((weeklyStats.lastIndex).coerceAtLeast(0))
    }

    val safeWeekly = if (weeklyStats.isNotEmpty()) weeklyStats else listOf(
        ScreenTimeDay("Mon", "Mon", 0),
        ScreenTimeDay("Tue", "Tue", 0),
        ScreenTimeDay("Wed", "Wed", 0),
        ScreenTimeDay("Thu", "Thu", 0),
        ScreenTimeDay("Fri", "Fri", 0),
        ScreenTimeDay("Sat", "Sat", 0),
        ScreenTimeDay("Sun", "Sun", usedMinutes)
    )

    val displayedMinutes = if (selectedRange == OverviewRange.LAST_7_DAYS) {
        safeWeekly.sumOf { it.minutes }
    } else {
        safeWeekly.getOrNull(selectedDayIndex)?.minutes ?: usedMinutes
    }
    val pctOfLimit = if (dailyLimitMinutes > 0) ((usedMinutes * 100f) / dailyLimitMinutes).toInt() else 0

    Box(modifier = modifier) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = if (selectedRange == OverviewRange.LAST_7_DAYS) "7-Day Screen Time" else "Today's Screen Time",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = TimeTools.formatMinutesHuman(displayedMinutes),
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Row(modifier = Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            OverviewPill("Today", selectedRange == OverviewRange.TODAY) {
                                selectedRange = OverviewRange.TODAY
                            }
                            OverviewPill("7 Days", selectedRange == OverviewRange.LAST_7_DAYS) {
                                selectedRange = OverviewRange.LAST_7_DAYS
                            }
                        }
                    }
                }

                LinearProgressIndicator(
                    progress = { (usedMinutes.toFloat() / dailyLimitMinutes.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                )

                Text(
                    text = "$pctOfLimit% of ${TimeTools.formatMinutesHuman(dailyLimitMinutes)} daily Strike limit",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                AmniWeeklyBarChart(
                    weeklyStats = safeWeekly,
                    selectedIndex = selectedDayIndex.coerceIn(0, safeWeekly.lastIndex),
                    onDayClick = { idx ->
                        selectedDayIndex = idx
                        selectedRange = OverviewRange.TODAY
                    }
                )
            }
        }

        if (!usageAccessGranted) {
            Surface(
                modifier = Modifier
                    .matchParentSize(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = "Usage Access Needed",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Grant Usage Stats Access so Arkitak Guardian can measure real Android screen time.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    FilledTonalButton(onClick = onEnableUsageAccess, shape = RoundedCornerShape(12.dp)) {
                        Text("Grant Usage Access")
                    }
                }
            }
        }
    }
}

@Composable
private fun OverviewPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        label = "pill_bg"
    )
    val fg by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        label = "pill_fg"
    )
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = bg,
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = fg,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun AmniWeeklyBarChart(
    weeklyStats: List<ScreenTimeDay>,
    selectedIndex: Int,
    onDayClick: (Int) -> Unit
) {
    val maxMins = weeklyStats.maxOfOrNull { it.minutes }?.coerceAtLeast(60) ?: 100
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(132.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom
    ) {
        weeklyStats.forEachIndexed { index, day ->
            val isSelected = selectedIndex == index
            val barRatio = (day.minutes.toFloat() / maxMins.toFloat()).coerceIn(0.08f, 1f)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .bounceClick { onDayClick(index) }
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .width(if (isSelected) 14.dp else 10.dp)
                        .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
                        ),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(barRatio)
                            .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                            )
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent
                ) {
                    Text(
                        text = day.dayOfWeek.take(3),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                    )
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
    val series = remember(show30Days, weekly, monthly) {
        if (show30Days && monthly.isNotEmpty()) monthly else weekly
    }
    val topApps = uiState.summary?.topApps.orEmpty()
    val catTotals = remember(topApps) {
        topApps.groupBy { it.category }.mapValues { (_, list) -> list.sumOf { it.foregroundMinutes } }
            .entries.sortedByDescending { it.value }
    }
    val recentLogs = remember(auditLogs) { auditLogs.take(25) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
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
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val total = remember(series) { series.sumOf { it.minutes } }
                    val avg = if (series.isNotEmpty()) total / series.size else 0
                    Text(
                        "Screen Time Trend (${series.size}d) • Avg ${TimeTools.formatMinutesHuman(avg)}/day",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (series.isNotEmpty()) {
                        val trimmed = remember(series) { series.takeLast(14) }
                        AmniWeeklyBarChart(
                            weeklyStats = trimmed,
                            selectedIndex = trimmed.lastIndex.coerceAtLeast(0),
                            onDayClick = {}
                        )
                    } else {
                        Text("No history available yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuardianSectionLabel("CATEGORY BREAKDOWN")
                    if (catTotals.isEmpty()) {
                        Text("No category data yet today.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        val maxCat = catTotals.maxOf { it.value }.coerceAtLeast(1)
                        catTotals.forEach { (cat, mins) ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(cat.displayName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(TimeTools.formatMinutesHuman(mins), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                }
                                LinearProgressIndicator(
                                    progress = { (mins.toFloat() / maxCat.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            GuardianSectionLabel(
                "RECENT INTERCEPTIONS & AUDIT LOG (${auditLogs.size})",
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)
            )
        }

        items(recentLogs, key = { it.id }) { log ->
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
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

private fun iconForAppLabel(appName: String): ImageVector {
    val nameLower = appName.lowercase()
    return when {
        nameLower.contains("game") || nameLower.contains("roblox") -> Icons.Default.Gamepad
        nameLower.contains("chrome") || nameLower.contains("browser") || nameLower.contains("search") -> Icons.Default.Search
        nameLower.contains("youtube") || nameLower.contains("video") || nameLower.contains("netflix") -> Icons.Default.PlayArrow
        nameLower.contains("instagram") || nameLower.contains("tiktok") -> Icons.Default.CameraAlt
        else -> Icons.Default.Android
    }
}
