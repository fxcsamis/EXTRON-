/*
 * Ported from AmniShield PermissionsScreen.kt, AdvancedScreen.kt & SettingsScreen.kt
 * (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.ui.screens

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.arkitak.guardian.data.GuardianSecurityStatus
import com.arkitak.guardian.data.GuardianSettingsSnapshot
import com.arkitak.guardian.security.PermissionHelper
import com.arkitak.guardian.ui.components.GuardianSectionLabel
import com.arkitak.guardian.ui.components.GuardianStatBadge
import com.arkitak.guardian.ui.components.bounceClick
import com.arkitak.guardian.ui.theme.GuardianAppTheme
import kotlin.math.roundToInt

@Composable
fun GuardianSecurityScreen(
    security: GuardianSecurityStatus?,
    settings: GuardianSettingsSnapshot,
    onRefreshPermissions: () -> Unit,
    onSetPin: (String) -> Unit,
    onUpdateStrict: (enabled: Boolean, antiUninstall: Boolean?, delaySeconds: Int?) -> Unit,
    onRequestNotificationsPermission: () -> Unit,
    onRequestDnsVpn: () -> Unit
) {
    val ctx = LocalContext.current
    var showPinDialog by remember { mutableStateOf(false) }
    var delaySec by remember(settings.unlockDelaySeconds) {
        mutableFloatStateOf(settings.unlockDelaySeconds.toFloat())
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GuardianSectionLabel("REQUIRED SYSTEM PERMISSIONS")
                        TextButton(onClick = onRefreshPermissions) { Text("Re-check") }
                    }

                    PermissionRow("Accessibility Service", security?.accessibilityEnabled == true) {
                        runCatching { ctx.startActivity(PermissionHelper.accessibilitySettingsIntent()) }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    PermissionRow("Usage Stats Access", security?.usageAccessGranted == true) {
                        runCatching { ctx.startActivity(PermissionHelper.usageAccessSettingsIntent(ctx)) }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    PermissionRow("Draw Over Apps", security?.overlayGranted == true) {
                        runCatching { ctx.startActivity(PermissionHelper.overlaySettingsIntent(ctx)) }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    PermissionRow("Notifications", security?.notificationsGranted == true) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            onRequestNotificationsPermission()
                        } else {
                            runCatching {
                                ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                    putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                })
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    PermissionRow("Local DNS VPN Consent", security?.vpnConsentGranted == true) {
                        onRequestDnsVpn()
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    PermissionRow("Device Admin (Anti-Uninstall)", security?.deviceAdminEnabled == true) {
                        runCatching { ctx.startActivity(PermissionHelper.deviceAdminIntent(ctx)) }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    PermissionRow("Battery Optimization Ignored", security?.batteryOptimizationIgnored == true) {
                        runCatching { ctx.startActivity(PermissionHelper.batteryOptimizationIntent(ctx)) }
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        }
                        GuardianSectionLabel("STRICT MODE & ANTI-TAMPER")
                    }
                    ToggleRow("Strict Mode (PIN + Cooldown on rule removal)", settings.strictModeEnabled) { enabled ->
                        onUpdateStrict(enabled, null, null)
                    }
                    ToggleRow("Anti-Uninstall & Settings Tamper Guard", settings.antiUninstallEnabled) { enabled ->
                        onUpdateStrict(settings.strictModeEnabled, enabled, null)
                    }
                    Text("Unlock Friction Delay: ${delaySec.roundToInt()}s", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Slider(
                        value = delaySec,
                        onValueChange = { delaySec = it },
                        onValueChangeFinished = { onUpdateStrict(settings.strictModeEnabled, null, delaySec.roundToInt()) },
                        valueRange = 5f..120f,
                        steps = 22
                    )
                    Button(
                        onClick = { showPinDialog = true },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(50.dp).testTag("security_set_pin_btn")
                    ) {
                        Text(
                            if (security?.pinConfigured == true) "Change Guardian PIN" else "Set Guardian PIN",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }

    if (showPinDialog) {
        var pinInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPinDialog = false },
            title = { Text("Configure Guardian PIN", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { pinInput = it },
                    label = { Text("Enter 4+ digit/char PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.testTag("security_pin_input")
                )
            },
            confirmButton = {
                Button(onClick = {
                    onSetPin(pinInput)
                    showPinDialog = false
                }) { Text("Save PIN") }
            },
            dismissButton = {
                TextButton(onClick = { showPinDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun PermissionRow(title: String, granted: Boolean, onFix: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(
                if (granted) "Granted & Protected" else "Action needed to enforce reliably",
                style = MaterialTheme.typography.labelSmall,
                color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
        }
        if (!granted) {
            OutlinedButton(onClick = onFix, shape = RoundedCornerShape(12.dp)) { Text("Enable") }
        } else {
            GuardianStatBadge("Status", "ON")
        }
    }
}

@Composable
fun GuardianSettingsScreen(
    settings: GuardianSettingsSnapshot,
    licenseTextProvider: () -> String,
    onToggleMasterMonitoring: (Boolean) -> Unit,
    onSelectTheme: (String) -> Unit
) {
    var showLicenseDialog by remember { mutableStateOf(false) }
    var expandedThemeMenu by remember { mutableStateOf(false) }
    val activeTheme = GuardianAppTheme.fromKey(settings.guardianTheme)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // AmniShield APPEARANCE Card (4 Themes + System Default)
        item {
            Column(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GuardianSectionLabel("APPEARANCE (AMNISHIELD THEMES)")
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .bounceClick { expandedThemeMenu = true }
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Palette,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column {
                                Text("Guardian Theme", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                Text(
                                    "${activeTheme.displayName} (${activeTheme.subtitle})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Box {
                            Icon(Icons.Default.ChevronRight, contentDescription = "Select Theme", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            DropdownMenu(
                                expanded = expandedThemeMenu,
                                onDismissRequest = { expandedThemeMenu = false }
                            ) {
                                GuardianAppTheme.entries.forEach { theme ->
                                    DropdownMenuItem(
                                        text = { Text("${theme.displayName} — ${theme.subtitle}") },
                                        onClick = {
                                            onSelectTheme(theme.key)
                                            expandedThemeMenu = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Engine Toggle
        item {
            Column(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GuardianSectionLabel("ARKITAK GUARDIAN ENGINE")
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Master Guardian Monitoring", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text("Controls Accessibility interception & Strike evaluation", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        com.arkitak.guardian.ui.components.GuardianToggleButton(
                            checked = settings.monitoringEnabled,
                            onCheckedChange = onToggleMasterMonitoring,
                            modifier = Modifier.testTag("settings_master_monitoring_switch")
                        )
                    }
                }
            }
        }

        // Open Source Attribution & GPL-3.0
        item {
            Column(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GuardianSectionLabel("OPEN-SOURCE ATTRIBUTION")
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(Icons.Outlined.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("AmniShield GPL-3.0 License", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            "Arkitak Guardian integrates open-source Digital Wellness, Blocker, Screen Time Donut, Mindful Breathing, Focus Space, and Local DNS filtering components ported from AmniShield (https://github.com/alhaq-studio/amnishield-android) by Alhaq Studio / AmniShield Contributors, licensed under GNU General Public License v3.0 (GPL-3.0).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = { showLicenseDialog = true },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("settings_view_license_btn")
                        ) {
                            Text("View GPL-3.0 License Notice")
                        }
                    }
                }
            }
        }
    }

    if (showLicenseDialog) {
        val text = remember { licenseTextProvider() }
        AlertDialog(
            onDismissRequest = { showLicenseDialog = false },
            title = { Text("AmniShield GPL-3.0 Attribution") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(onClick = { showLicenseDialog = false }) { Text("Close") }
            }
        )
    }
}
