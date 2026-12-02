package com.arkotak.guardian.ui.screens

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.arkotak.guardian.data.GuardianSecurityStatus
import com.arkotak.guardian.data.GuardianSettingsSnapshot
import com.arkotak.guardian.security.PermissionHelper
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
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Required System Permissions", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = onRefreshPermissions) { Text("Re-check") }
                    }

                    PermissionRow("Accessibility Service", security?.accessibilityEnabled == true) {
                        runCatching { ctx.startActivity(PermissionHelper.accessibilitySettingsIntent()) }
                    }
                    PermissionRow("Usage Stats Access", security?.usageAccessGranted == true) {
                        runCatching { ctx.startActivity(PermissionHelper.usageAccessSettingsIntent(ctx)) }
                    }
                    PermissionRow("Draw Over Apps", security?.overlayGranted == true) {
                        runCatching { ctx.startActivity(PermissionHelper.overlaySettingsIntent(ctx)) }
                    }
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
                    PermissionRow("Local DNS VPN Consent", security?.vpnConsentGranted == true) {
                        onRequestDnsVpn()
                    }
                    PermissionRow("Device Admin (Anti-Uninstall)", security?.deviceAdminEnabled == true) {
                        runCatching { ctx.startActivity(PermissionHelper.deviceAdminIntent(ctx)) }
                    }
                    PermissionRow("Battery Optimization Ignored", security?.batteryOptimizationIgnored == true) {
                        runCatching { ctx.startActivity(PermissionHelper.batteryOptimizationIntent(ctx)) }
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Strict Mode & Anti-Tamper", style = MaterialTheme.typography.titleMedium)
                    ToggleRow("Strict Mode (PIN + Cooldown on rule removal)", settings.strictModeEnabled) { enabled ->
                        onUpdateStrict(enabled, null, null)
                    }
                    ToggleRow("Anti-Uninstall & Settings Tamper Guard", settings.antiUninstallEnabled) { enabled ->
                        onUpdateStrict(settings.strictModeEnabled, enabled, null)
                    }
                    Text("Unlock Friction Delay: ${delaySec.roundToInt()}s", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = delaySec,
                        onValueChange = { delaySec = it },
                        onValueChangeFinished = { onUpdateStrict(settings.strictModeEnabled, null, delaySec.roundToInt()) },
                        valueRange = 5f..120f,
                        steps = 22
                    )
                    Button(
                        onClick = { showPinDialog = true },
                        modifier = Modifier.fillMaxWidth().testTag("security_set_pin_btn")
                    ) {
                        Text(if (security?.pinConfigured == true) "Change Guardian PIN" else "Set Guardian PIN")
                    }
                }
            }
        }
    }

    if (showPinDialog) {
        var pinInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPinDialog = false },
            title = { Text("Configure Guardian PIN") },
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
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                if (granted) "Granted" else "Action needed",
                style = MaterialTheme.typography.labelSmall,
                color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
        }
        if (!granted) {
            OutlinedButton(onClick = onFix) { Text("Enable") }
        } else {
            Text("✓", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun GuardianSettingsScreen(
    settings: GuardianSettingsSnapshot,
    licenseTextProvider: () -> String,
    onToggleMasterMonitoring: (Boolean) -> Unit
) {
    var showLicenseDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Arkotak Guardian Engine", style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Master Guardian Monitoring", style = MaterialTheme.typography.bodyLarge)
                            Text("Controls Accessibility interception & Strike evaluation", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = settings.monitoringEnabled,
                            onCheckedChange = onToggleMasterMonitoring,
                            modifier = Modifier.testTag("settings_master_monitoring_switch")
                        )
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Open-Source Attribution & GPL-3.0 License", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Arkotak Guardian integrates open-source Digital Wellness, Blocker, Screen Time, Focus, and Local DNS filtering components adapted from AmniShield (https://github.com/alhaq-studio/amnishield-android) by Alhaq Studio / AmniShield Contributors, licensed under the GNU General Public License v3.0 (GPL-3.0).",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    OutlinedButton(
                        onClick = { showLicenseDialog = true },
                        modifier = Modifier.testTag("settings_view_license_btn")
                    ) {
                        Text("View GPL-3.0 License Notice")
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
