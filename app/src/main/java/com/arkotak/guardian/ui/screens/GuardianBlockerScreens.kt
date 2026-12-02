package com.arkotak.guardian.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arkotak.guardian.core.GuardianConstants
import com.arkotak.guardian.data.AppAllowlistEntity
import com.arkotak.guardian.data.AppBlockRuleEntity
import com.arkotak.guardian.data.GuardianKeys
import com.arkotak.guardian.data.GuardianSettingsSnapshot
import com.arkotak.guardian.data.KeywordRuleEntity
import com.arkotak.guardian.data.PreloadedPacks
import com.arkotak.guardian.data.WebsiteRuleEntity
import com.arkotak.guardian.ui.InstalledAppItem

@Composable
fun AppBlockerScreen(
    installedApps: List<InstalledAppItem>,
    appRules: List<AppBlockRuleEntity>,
    allowlist: List<AppAllowlistEntity>,
    onBlockApp: (packageName: String, label: String, durationMin: Int, strict: Boolean) -> Unit,
    onUnblockApp: (packageName: String, strictLocked: Boolean) -> Unit,
    onSetQuota: (packageName: String, dailyMinutes: Int, launchLimit: Int, cooldownSec: Int) -> Unit,
    onToggleAllowlist: (packageName: String, allow: Boolean) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var editingApp by remember { mutableStateOf<InstalledAppItem?>(null) }

    val ruleMap = remember(appRules) { appRules.associateBy { it.packageName } }
    val allowSet = remember(allowlist) { allowlist.map { it.packageName }.toSet() }
    val filteredApps = remember(installedApps, searchQuery, ruleMap) {
        installedApps.filter {
            searchQuery.isBlank() ||
                it.label.contains(searchQuery, ignoreCase = true) ||
                it.packageName.contains(searchQuery, ignoreCase = true)
        }.sortedByDescending { ruleMap[it.packageName]?.isBlocked == true }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = "Search installed apps") },
                label = { Text("Search apps to block or set quotas") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp).testTag("app_blocker_search")
            )
        }

        items(filteredApps, key = { it.packageName }) { app ->
            val rule = ruleMap[app.packageName]
            val isBlocked = rule?.isBlocked == true && (rule.blockedUntilMs == 0L || rule.blockedUntilMs > System.currentTimeMillis())
            val isAllowlisted = app.packageName in allowSet
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${app.category.displayName} • ${app.packageName}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (rule != null && (rule.dailyLimitMinutes > 0 || rule.launchLimitPerDay > 0 || rule.cooldownSeconds > 0)) {
                                Text(
                                    "Quota=${rule.dailyLimitMinutes}m • LaunchCap=${rule.launchLimitPerDay}/d • Cooldown=${rule.cooldownSeconds}s",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        Switch(
                            checked = isBlocked,
                            onCheckedChange = { checked ->
                                if (checked) onBlockApp(app.packageName, app.label, 0, false)
                                else onUnblockApp(app.packageName, rule?.strictLocked == true)
                            },
                            modifier = Modifier.testTag("toggle_block_${app.packageName}")
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { editingApp = app }) {
                            Text("Quota & Timer")
                        }
                        FilterChip(
                            selected = isAllowlisted,
                            onClick = { onToggleAllowlist(app.packageName, !isAllowlisted) },
                            label = { Text(if (isAllowlisted) "Allowlisted" else "Allowlist") }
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
            title = { Text("Rules for ${app.label}") },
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

@Composable
fun ReelsBlockerScreen(
    settings: GuardianSettingsSnapshot,
    interceptedToday: Int,
    onUpdate: ((androidx.datastore.preferences.core.MutablePreferences) -> Unit) -> Unit
) {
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
                Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Master Reels & Shorts Shield", style = MaterialTheme.typography.titleMedium)
                        Text("Intercepted today: $interceptedToday short-form feed event(s)", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = settings.reelsBlockerEnabled,
                        onCheckedChange = { enabled -> onUpdate { it[GuardianKeys.REELS_BLOCKER_ENABLED] = enabled } },
                        modifier = Modifier.testTag("reels_master_switch")
                    )
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Response Action", style = MaterialTheme.typography.titleSmall)
                    val modes = listOf(
                        GuardianConstants.RESPONSE_HOME_FEED_REDIRECT to "Home Feed",
                        GuardianConstants.RESPONSE_BACK to "Navigate Back",
                        GuardianConstants.RESPONSE_PAUSE_MINDFUL to "Mindful Pause"
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        modes.forEach { (mode, label) ->
                            FilterChip(
                                selected = settings.reelsResponseMode == mode,
                                onClick = { onUpdate { it[GuardianKeys.REELS_RESPONSE_MODE] = mode } },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Platform Guards", style = MaterialTheme.typography.titleSmall)
                    ToggleRow("YouTube Shorts", settings.reelsYoutubeEnabled) { v -> onUpdate { it[GuardianKeys.REELS_YOUTUBE_ENABLED] = v } }
                    ToggleRow("Instagram Reels", settings.reelsInstagramEnabled) { v -> onUpdate { it[GuardianKeys.REELS_INSTAGRAM_ENABLED] = v } }
                    ToggleRow("Preserve Instagram DM Inbox", settings.reelsAllowIgInbox) { v -> onUpdate { it[GuardianKeys.REELS_ALLOW_IG_INBOX] = v } }
                    ToggleRow("TikTok Feed", settings.reelsTiktokEnabled) { v -> onUpdate { it[GuardianKeys.REELS_TIKTOK_ENABLED] = v } }
                    ToggleRow("Facebook Reels", settings.reelsFacebookEnabled) { v -> onUpdate { it[GuardianKeys.REELS_FACEBOOK_ENABLED] = v } }
                    ToggleRow("Snapchat Spotlight", settings.reelsSnapchatEnabled) { v -> onUpdate { it[GuardianKeys.REELS_SNAPCHAT_ENABLED] = v } }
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
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Local DNS VPN Shield", style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (dnsVpnRunning) "Active locally (sinkholes blocked domains with NXDOMAIN)"
                                else "Off (Accessibility browser URL filter remains active)",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = dnsVpnRunning || settings.dnsVpnEnabled,
                            onCheckedChange = onToggleDnsVpn,
                            modifier = Modifier.testTag("website_dns_vpn_switch")
                        )
                    }
                    ToggleRow("Bundled Adult & Haram Blocklists", settings.adultPackEnabled, onToggleAdultPack)
                    ToggleRow("Family-Safe Upstream DNS (1.1.1.3)", settings.safeSearchEnforced, onToggleSafeSearch)
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Preloaded Protection Packs", style = MaterialTheme.typography.titleSmall)
                    PreloadedPacks.websitePacks.forEach { pack ->
                        ToggleRow(pack.title, isPackActive(pack.id)) { enabled ->
                            onTogglePack(pack.id, enabled)
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Add Custom Domain Rule", style = MaterialTheme.typography.titleSmall)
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
                            modifier = Modifier.testTag("website_add_btn")
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null)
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
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(rule.domain, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Text(if (rule.isAllowlist) "Allowlisted" else "Blocked (${rule.category})", style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = { onRemoveRule(rule.domain) }) {
                        Icon(Icons.Filled.Close, contentDescription = "Remove domain ${rule.domain}")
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
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Search Keyword Shield", style = MaterialTheme.typography.titleMedium)
                        Text("Blocks explicit or triggering terms in browsers and search bars", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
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
                    modifier = Modifier.testTag("keyword_add_btn")
                ) {
                    Text("Add")
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Custom Blocked Keywords (${keywordRules.size})", style = MaterialTheme.typography.titleSmall)
                    if (keywordRules.isEmpty()) {
                        Text("No custom keywords yet. Built-in adult keyword pack follows Adult Pack toggle.", style = MaterialTheme.typography.bodySmall)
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
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
