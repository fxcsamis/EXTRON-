/*
 * Ported from AmniShield AppBlockerConfigScreen, ReelBlockerConfigScreen,
 * WebsiteBlockerConfigScreen & KeywordBlockerConfigScreen
 * (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.AppAllowlistEntity
import com.arkitak.guardian.data.AppBlockRuleEntity
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianSecurityStatus
import com.arkitak.guardian.data.GuardianSettingsSnapshot
import com.arkitak.guardian.data.KeywordRuleEntity
import com.arkitak.guardian.data.PreloadedPacks
import com.arkitak.guardian.data.WebsiteRuleEntity
import com.arkitak.guardian.security.PermissionHelper
import com.arkitak.guardian.ui.InstalledAppItem
import com.arkitak.guardian.ui.components.GuardianSearchBar
import com.arkitak.guardian.ui.components.GuardianSectionLabel
import com.arkitak.guardian.ui.components.GuardianStatBadge
import com.arkitak.guardian.ui.components.GuardianToggleButton

@Composable
fun AppBlockerScreen(
    installedApps: List<InstalledAppItem>,
    appRules: List<AppBlockRuleEntity>,
    allowlist: List<AppAllowlistEntity>,
    directBackEnabled: Boolean = true,
    onToggleDirectBack: (Boolean) -> Unit = {},
    onBlockApp: (packageName: String, label: String, durationMin: Int, strict: Boolean) -> Unit,
    onUnblockApp: (packageName: String, strictLocked: Boolean) -> Unit,
    onSetQuota: (packageName: String, dailyMinutes: Int, launchLimit: Int, cooldownSec: Int) -> Unit,
    onToggleAllowlist: (packageName: String, allow: Boolean) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var editingApp by remember { mutableStateOf<InstalledAppItem?>(null) }

    val ruleMap = remember(appRules) { appRules.associateBy { it.packageName } }
    val allowSet = remember(allowlist) { allowlist.map { it.packageName }.toSet() }
    val evalNowMs = remember(appRules) { System.currentTimeMillis() }
    val blockedCount = remember(ruleMap, evalNowMs) {
        ruleMap.values.count { it.isBlocked && (it.blockedUntilMs == 0L || it.blockedUntilMs > evalNowMs) }
    }
    val filteredApps = remember(installedApps, searchQuery, ruleMap) {
        installedApps.filter {
            searchQuery.isBlank() ||
                it.label.contains(searchQuery, ignoreCase = true) ||
                it.packageName.contains(searchQuery, ignoreCase = true)
        }.sortedByDescending { ruleMap[it.packageName]?.isBlocked == true }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Engine Banner (AmniShield config style)
        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                )
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = if (blockedCount > 0) Icons.Default.CheckCircle else Icons.Default.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "App Blocking Engine",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "$blockedCount blocked app rule(s) • ${allowSet.size} essential allowlisted",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                        )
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
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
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
                            text = if (directBackEnabled) {
                                "Blocked & Strike-locked apps step back automatically on tap without showing any Paused overlay."
                            } else {
                                "Shows the Paused overlay / block screen whenever you open a blocked app."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    GuardianToggleButton(
                        checked = directBackEnabled,
                        onCheckedChange = onToggleDirectBack,
                        modifier = Modifier.testTag("app_block_direct_back_switch")
                    )
                }
            }
        }

        item {
            GuardianSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "Search apps to block or set quotas...",
                modifier = Modifier.widthIn(max = 720.dp),
                inputModifier = Modifier.testTag("app_blocker_search")
            )
        }

        items(filteredApps, key = { it.packageName }) { app ->
            val rule = ruleMap[app.packageName]
            val isBlocked = rule?.isBlocked == true &&
                (rule.blockedUntilMs == 0L || rule.blockedUntilMs > evalNowMs)
            val isAllowlisted = app.packageName in allowSet
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(
                    1.dp,
                    if (isBlocked) MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (isBlocked) MaterialTheme.colorScheme.errorContainer
                                    else MaterialTheme.colorScheme.primaryContainer
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isBlocked) Icons.Default.Lock else Icons.Default.Shield,
                                contentDescription = null,
                                tint = if (isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                "${app.category.displayName} • ${app.packageName}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        GuardianToggleButton(
                            checked = isBlocked,
                            onCheckedChange = { checked ->
                                if (checked) onBlockApp(app.packageName, app.label, 0, false)
                                else onUnblockApp(app.packageName, rule?.strictLocked == true)
                            },
                            modifier = Modifier.testTag("toggle_block_${app.packageName}")
                        )
                    }
                    if (rule != null && (
                        rule.dailyLimitMinutes > 0 ||
                            rule.launchLimitPerDay > 0 ||
                            rule.cooldownSeconds > 0 ||
                            (rule.addictionLocked && rule.unbypassableUntilMs > evalNowMs)
                        )
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (rule.addictionLocked && rule.unbypassableUntilMs > evalNowMs) {
                                val remMin = ((rule.unbypassableUntilMs - evalNowMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                                val hrs = remMin / 60
                                val mins = remMin % 60
                                val remStr = if (hrs > 0) "${hrs}h ${mins}m" else "${mins}m"
                                GuardianStatBadge(
                                    label = "Health Lock",
                                    value = "$remStr (Unbypassable)",
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            if (rule.dailyLimitMinutes > 0) {
                                GuardianStatBadge("Quota", "${rule.dailyLimitMinutes}m")
                            }
                            if (rule.launchLimitPerDay > 0) {
                                GuardianStatBadge("Launches", "${rule.launchLimitPerDay}/d", color = Color(0xFF6366F1))
                            }
                            if (rule.cooldownSeconds > 0) {
                                GuardianStatBadge("Cooldown", "${rule.cooldownSeconds}s", color = Color(0xFFF59E0B))
                            }
                        }
                    }
                    val isUnbypassable = rule?.addictionLocked == true && rule.unbypassableUntilMs > evalNowMs
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { editingApp = app },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Quota & Timer")
                        }
                        FilterChip(
                            selected = isAllowlisted,
                            enabled = !isUnbypassable,
                            onClick = { onToggleAllowlist(app.packageName, !isAllowlisted) },
                            label = { Text(if (isUnbypassable) "Locked (Health)" else if (isAllowlisted) "Allowlisted" else "Allowlist") }
                        )
                    }
                }
            }
        }
    }

    editingApp?.let { app ->
        val existing = ruleMap[app.packageName]
        var quotaStr by remember(app) { mutableStateOf((existing?.dailyLimitMinutes ?: 30).toString()) }
        var launchStr by remember(app) { mutableStateOf((existing?.launchLimitPerDay ?: 5).toString()) }
        var cooldownStr by remember(app) { mutableStateOf((existing?.cooldownSeconds ?: 0).toString()) }
        var timedMinStr by remember(app) { mutableStateOf("60") }

        AlertDialog(
            onDismissRequest = { editingApp = null },
            title = { Text("Rules for ${app.label}", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = quotaStr, onValueChange = { quotaStr = it.filter(Char::isDigit) }, label = { Text("Daily Quota (minutes, 0 = off)") }, singleLine = true)
                    OutlinedTextField(value = launchStr, onValueChange = { launchStr = it.filter(Char::isDigit) }, label = { Text("Max Launches / Day (0 = off)") }, singleLine = true)
                    OutlinedTextField(value = cooldownStr, onValueChange = { cooldownStr = it.filter(Char::isDigit) }, label = { Text("Cooldown (seconds, 0 = off)") }, singleLine = true)
                    OutlinedTextField(value = timedMinStr, onValueChange = { timedMinStr = it.filter(Char::isDigit) }, label = { Text("Quick Timed Block (minutes)") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(onClick = {
                    onSetQuota(
                        app.packageName,
                        quotaStr.toIntOrNull() ?: 0,
                        launchStr.toIntOrNull() ?: 0,
                        cooldownStr.toIntOrNull() ?: 0
                    )
                    editingApp = null
                }) { Text("Save Quotas") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        onBlockApp(app.packageName, app.label, timedMinStr.toIntOrNull() ?: 60, false)
                        editingApp = null
                    }) { Text("Block Timed") }
                    TextButton(onClick = { editingApp = null }) { Text("Cancel") }
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReelsBlockerScreen(
    settings: GuardianSettingsSnapshot,
    interceptedToday: Int,
    onUpdate: ((androidx.datastore.preferences.core.MutablePreferences) -> Unit) -> Unit,
    securityStatus: GuardianSecurityStatus? = null,
    onOpenSecurity: () -> Unit = {}
) {
    val ctx = LocalContext.current
    val accessibilityOk = securityStatus?.accessibilityEnabled ?: PermissionHelper.isAccessibilityServiceEnabled(ctx)
    val overlayOk = securityStatus?.overlayGranted ?: PermissionHelper.hasOverlayPermission(ctx)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (!accessibilityOk) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            Text(
                                text = "Accessibility Service Disabled",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                        Text(
                            text = "Accessibility Service must be enabled in Android Settings to detect Shorts, Reels & TikTok and automatically perform a clean 1-step back (no overlay popup).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { runCatching { ctx.startActivity(PermissionHelper.accessibilitySettingsIntent()) } },
                                shape = RoundedCornerShape(12.dp)
                            ) { Text("Enable Accessibility") }
                            TextButton(onClick = onOpenSecurity) { Text("All Permissions") }
                        }
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                )
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFF43F5E).copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VideoLibrary,
                            contentDescription = null,
                            tint = Color(0xFFF43F5E),
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Master Reels & Shorts Shield", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Intercepted today: $interceptedToday short-form feed event(s)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                        )
                    }
                    GuardianToggleButton(
                        checked = settings.reelsBlockerEnabled,
                        onCheckedChange = { enabled -> onUpdate { it[GuardianKeys.REELS_BLOCKER_ENABLED] = enabled } },
                        modifier = Modifier.testTag("reels_master_switch")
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
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuardianSectionLabel("INTERCEPTION RESPONSE")
                    val modes = listOf(
                        GuardianConstants.RESPONSE_BACK to "1-Step Back (No Overlay)",
                        GuardianConstants.RESPONSE_HOME_FEED_REDIRECT to "Home Feed",
                        GuardianConstants.RESPONSE_HARD_BLOCK to "Hard Block"
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        modes.forEach { (mode, label) ->
                            val isSelected = settings.reelsResponseMode == mode ||
                                (mode == GuardianConstants.RESPONSE_BACK &&
                                    settings.reelsResponseMode == GuardianConstants.RESPONSE_PAUSE_MINDFUL)
                            FilterChip(
                                selected = isSelected,
                                onClick = { onUpdate { it[GuardianKeys.REELS_RESPONSE_MODE] = mode } },
                                label = { Text(label) },
                                modifier = Modifier.testTag("reels_mode_chip_$mode")
                            )
                        }
                    }
                    Text(
                        text = "Reels Blocker never shows a Paused overlay — it steps back once cleanly without exiting the app.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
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
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    GuardianSectionLabel("PLATFORM GUARDS")
                    Spacer(modifier = Modifier.height(4.dp))
                    ToggleRow("YouTube Shorts", settings.reelsYoutubeEnabled) { v -> onUpdate { it[GuardianKeys.REELS_YOUTUBE_ENABLED] = v } }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                    ToggleRow("Instagram Reels", settings.reelsInstagramEnabled) { v -> onUpdate { it[GuardianKeys.REELS_INSTAGRAM_ENABLED] = v } }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                    ToggleRow("Preserve Instagram DM Inbox", settings.reelsAllowIgInbox) { v -> onUpdate { it[GuardianKeys.REELS_ALLOW_IG_INBOX] = v } }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                    ToggleRow("TikTok Feed", settings.reelsTiktokEnabled) { v -> onUpdate { it[GuardianKeys.REELS_TIKTOK_ENABLED] = v } }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                    ToggleRow("Facebook Reels", settings.reelsFacebookEnabled) { v -> onUpdate { it[GuardianKeys.REELS_FACEBOOK_ENABLED] = v } }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                    ToggleRow("Snapchat Spotlight", settings.reelsSnapchatEnabled) { v -> onUpdate { it[GuardianKeys.REELS_SNAPCHAT_ENABLED] = v } }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                    ToggleRow("Mobile Browser Shorts / Reels", settings.reelsBrowserShortsEnabled) { v -> onUpdate { it[GuardianKeys.REELS_BROWSER_SHORTS_ENABLED] = v } }
                }
            }
        }
    }
}

@Composable
fun WebsiteProtectionScreen(
    settings: GuardianSettingsSnapshot,
    dnsVpnRunning: Boolean,
    websiteRules: List<WebsiteRuleEntity>,
    isPackActive: (String) -> Boolean,
    onToggleDnsVpn: (Boolean) -> Unit,
    onToggleAdultPack: (Boolean) -> Unit,
    onToggleSafeSearch: (Boolean) -> Unit,
    onTogglePack: (String, Boolean) -> Unit,
    onAddRule: (domain: String, isAllowlist: Boolean) -> Unit,
    onRemoveRule: (domain: String) -> Unit
) {
    var domainInput by remember { mutableStateOf("") }
    var addAsAllowlist by remember { mutableStateOf(false) }

    val supportedBrowsers = remember {
        listOf(
            "Google Chrome" to "com.android.chrome",
            "Brave Browser" to "com.brave.browser",
            "Mozilla Firefox" to "org.mozilla.firefox",
            "Microsoft Edge" to "com.microsoft.emmx",
            "Samsung Internet" to "com.sec.android.app.sbrowser",
            "DuckDuckGo" to "com.duckduckgo.mobile.android",
            "Opera / Vivaldi" to "com.opera.browser"
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                )
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.VpnLock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Local DNS VPN Shield", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                if (dnsVpnRunning) "Active locally (sinkholes adult & gambling DNS queries with NXDOMAIN)"
                                else "Off (Accessibility browser URL filter remains active)",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        GuardianToggleButton(
                            checked = dnsVpnRunning || settings.dnsVpnEnabled,
                            onCheckedChange = onToggleDnsVpn,
                            modifier = Modifier.testTag("website_dns_vpn_switch")
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    ToggleRow("Bundled Adult & Haram Blocklists (adult_domains.gz)", settings.adultPackEnabled, onToggleAdultPack)
                    ToggleRow("Family-Safe Upstream DNS (1.1.1.3)", settings.safeSearchEnforced, onToggleSafeSearch)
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
                    GuardianSectionLabel("PRELOADED PROTECTION PACKS")
                    PreloadedPacks.websitePacks.forEach { pack ->
                        ToggleRow(pack.title, isPackActive(pack.id)) { enabled ->
                            onTogglePack(pack.id, enabled)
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
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuardianSectionLabel("ADD CUSTOM DOMAIN RULE")
                    OutlinedTextField(
                        value = domainInput,
                        onValueChange = { domainInput = it },
                        label = { Text("Domain (e.g., example.com)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("website_domain_input")
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !addAsAllowlist, onClick = { addAsAllowlist = false }, label = { Text("Block") })
                        FilterChip(selected = addAsAllowlist, onClick = { addAsAllowlist = true }, label = { Text("Allowlist") })
                        Spacer(modifier = Modifier.weight(1f))
                        Button(
                            onClick = {
                                if (domainInput.isNotBlank()) {
                                    onAddRule(domainInput, addAsAllowlist)
                                    domainInput = ""
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("website_add_btn")
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Save")
                        }
                    }
                }
            }
        }

        val customRules = websiteRules.filter { it.packId == "custom" || it.isAllowlist }
        items(customRules, key = { it.domain }) { rule ->
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Language, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(rule.domain, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                        Text(if (rule.isAllowlist) "Allowlisted" else "Blocked (${rule.category})", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { onRemoveRule(rule.domain) }) {
                        Icon(Icons.Filled.Close, contentDescription = "Remove domain ${rule.domain}")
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
                    GuardianSectionLabel("MONITORED BROWSERS")
                    supportedBrowsers.forEach { (name, pkg) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(pkg, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KeywordFilterScreen(
    settings: GuardianSettingsSnapshot,
    keywordRules: List<KeywordRuleEntity>,
    onToggleKeywordFilter: (Boolean) -> Unit,
    onAddKeyword: (String) -> Unit,
    onRemoveKeyword: (String) -> Unit
) {
    var input by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                )
            ) {
                Row(modifier = Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFEF4444).copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.Label,
                            contentDescription = null,
                            tint = Color(0xFFEF4444)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Search Keyword Shield", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Blocks explicit or triggering terms in browsers & search bars (skips password fields)", style = MaterialTheme.typography.bodySmall)
                    }
                    GuardianToggleButton(
                        checked = settings.keywordFilterEnabled,
                        onCheckedChange = onToggleKeywordFilter,
                        modifier = Modifier.testTag("keyword_filter_switch")
                    )
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("Add blocked keyword") },
                    singleLine = true,
                    modifier = Modifier.weight(1f).testTag("keyword_input")
                )
                Button(
                    onClick = {
                        if (input.isNotBlank()) {
                            onAddKeyword(input)
                            input = ""
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.height(54.dp).testTag("keyword_add_btn")
                ) {
                    Text("Add", fontWeight = FontWeight.Bold)
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuardianSectionLabel("CUSTOM BLOCKED KEYWORDS (${keywordRules.size})")
                    if (keywordRules.isEmpty()) {
                        Text(
                            "No custom keywords yet. Built-in adult keyword pack follows Adult Pack toggle.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            keywordRules.forEach { kw ->
                                AssistChip(
                                    onClick = { onRemoveKeyword(kw.keyword) },
                                    label = { Text("${kw.keyword} ✕") }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        GuardianToggleButton(checked = checked, onCheckedChange = onCheckedChange)
    }
}
