/*
 * Arkitak Guardian Main Host Activity
 * Navigation & Adaptive UI ported from AmniShield MainScreen.kt + Arkitak Strike & Agent Integration
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.ui

import android.Manifest
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.arkitak.guardian.blocker.GuardianOverlayManager
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.navigation.GuardianDestination
import com.arkitak.guardian.ui.screens.AppBlockerScreen
import com.arkitak.guardian.ui.screens.FocusModeScreen
import com.arkitak.guardian.ui.screens.GuardianHomeScreen
import com.arkitak.guardian.ui.screens.GuardianSecurityScreen
import com.arkitak.guardian.ui.screens.GuardianSettingsScreen
import com.arkitak.guardian.ui.screens.KeywordFilterScreen
import com.arkitak.guardian.ui.screens.ReelsBlockerScreen
import com.arkitak.guardian.ui.screens.ScheduleManagerScreen
import com.arkitak.guardian.ui.screens.ScreenTimeDashboardScreen
import com.arkitak.guardian.ui.screens.StrikeModeScreen
import com.arkitak.guardian.ui.screens.UsageAnalyticsScreen
import com.arkitak.guardian.ui.screens.WebsiteProtectionScreen
import com.arkitak.guardian.ui.theme.GuardianTheme

class GuardianActivity : ComponentActivity() {

    private val viewModel: GuardianViewModel by viewModels()
    private val initialDestState = mutableStateOf<GuardianDestination>(GuardianDestination.GuardianHome)
    private val navRequestNonce = mutableIntStateOf(0)

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            viewModel.startDnsVpnServiceNow()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        viewModel.refreshAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val requestedDestKey = intent?.getStringExtra(GuardianConstants.EXTRA_DESTINATION)
        initialDestState.value = GuardianDestination.fromKey(requestedDestKey)
        if (!requestedDestKey.isNullOrBlank()) {
            navRequestNonce.intValue += 1
        }

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            GuardianTheme(themeKey = settings.guardianTheme) {
                GuardianAppHost(
                    viewModel = viewModel,
                    initialDestination = initialDestState.value,
                    destNonce = navRequestNonce.intValue,
                    onExitActivity = { finish() },
                    onLaunchVpnConsent = { launchVpnConsent() },
                    onRequestNotifPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        initialDestState.value = GuardianDestination.fromKey(intent.getStringExtra(GuardianConstants.EXTRA_DESTINATION))
        navRequestNonce.intValue += 1
    }

    override fun onStart() {
        super.onStart()
        viewModel.setForegroundActive(true)
    }

    override fun onResume() {
        super.onResume()
        GuardianOverlayManager.dismiss()
        viewModel.refreshAll()
    }

    override fun onStop() {
        viewModel.setForegroundActive(false)
        super.onStop()
    }

    private fun launchVpnConsent() {
        val prep = VpnService.prepare(this)
        if (prep != null) {
            vpnConsentLauncher.launch(prep)
        } else {
            viewModel.startDnsVpnServiceNow()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GuardianAppHost(
    viewModel: GuardianViewModel,
    initialDestination: GuardianDestination,
    destNonce: Int,
    onExitActivity: () -> Unit,
    onLaunchVpnConsent: () -> Unit,
    onRequestNotifPermission: () -> Unit
) {
    val navController = rememberNavController()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    // AmniShield top-level tab layout adapted for Arkitak Guardian (Shields, Stats, Focus, Strike, Security)
    val topDestinations = remember {
        listOf(
            Triple(GuardianDestination.GuardianHome, "Shields", Icons.Filled.Shield),
            Triple(GuardianDestination.ScreenTimeDashboard, "Stats", Icons.Filled.BarChart),
            Triple(GuardianDestination.FocusModeScreen, "Focus", Icons.Filled.CenterFocusStrong),
            Triple(GuardianDestination.StrikeModeScreen, "Strike", Icons.Filled.Bolt),
            Triple(GuardianDestination.GuardianSecurityScreen, "Security", Icons.Filled.Lock)
        )
    }

    LaunchedEffect(initialDestination, destNonce) {
        if (destNonce > 0 || initialDestination != GuardianDestination.GuardianHome) {
            if (topDestinations.any { it.first == initialDestination }) {
                navigateTop(navController, initialDestination)
            } else {
                navController.navigate(initialDestination) {
                    launchSingleTop = true
                }
            }
        }
    }

    LaunchedEffect(uiState.statusBanner) {
        uiState.statusBanner?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBanner()
        }
    }

    LaunchedEffect(uiState.requestVpnConsent) {
        if (uiState.requestVpnConsent) {
            viewModel.consumeVpnConsentRequest()
            onLaunchVpnConsent()
        }
    }

    val backEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backEntry?.destination?.route.orEmpty()
    val currentTitle = remember(currentRoute) {
        when {
            currentRoute.contains("ScreenTimeDashboard") -> GuardianDestination.titleOf(GuardianDestination.ScreenTimeDashboard)
            currentRoute.contains("AppBlockerScreen") -> GuardianDestination.titleOf(GuardianDestination.AppBlockerScreen)
            currentRoute.contains("ReelsBlockerScreen") -> GuardianDestination.titleOf(GuardianDestination.ReelsBlockerScreen)
            currentRoute.contains("WebsiteProtectionScreen") -> GuardianDestination.titleOf(GuardianDestination.WebsiteProtectionScreen)
            currentRoute.contains("KeywordFilterScreen") -> GuardianDestination.titleOf(GuardianDestination.KeywordFilterScreen)
            currentRoute.contains("FocusModeScreen") -> GuardianDestination.titleOf(GuardianDestination.FocusModeScreen)
            currentRoute.contains("StrikeModeScreen") -> GuardianDestination.titleOf(GuardianDestination.StrikeModeScreen)
            currentRoute.contains("ScheduleManagerScreen") -> GuardianDestination.titleOf(GuardianDestination.ScheduleManagerScreen)
            currentRoute.contains("UsageAnalyticsScreen") -> GuardianDestination.titleOf(GuardianDestination.UsageAnalyticsScreen)
            currentRoute.contains("GuardianSecurityScreen") -> GuardianDestination.titleOf(GuardianDestination.GuardianSecurityScreen)
            currentRoute.contains("GuardianSettingsScreen") -> GuardianDestination.titleOf(GuardianDestination.GuardianSettingsScreen)
            else -> GuardianDestination.titleOf(GuardianDestination.GuardianHome)
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = { Text(currentTitle, fontWeight = FontWeight.Bold) },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                        actionIconContentColor = MaterialTheme.colorScheme.onBackground
                    ),
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                if (!navController.popBackStack()) onExitActivity()
                            },
                            modifier = Modifier.testTag("guardian_top_back_btn")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                navController.navigate(GuardianDestination.GuardianSettingsScreen) {
                                    launchSingleTop = true
                                }
                            },
                            modifier = Modifier.testTag("guardian_top_settings_btn")
                        ) {
                            Icon(Icons.Filled.Settings, contentDescription = "Guardian Settings")
                        }
                    }
                )
            },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        topDestinations.forEach { (dest, label, icon) ->
                            val selected = currentRoute.contains(dest::class.simpleName ?: "")
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTop(navController, dest) },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                if (useRail) {
                    NavigationRail(containerColor = MaterialTheme.colorScheme.surface) {
                        topDestinations.forEach { (dest, label, icon) ->
                            val selected = currentRoute.contains(dest::class.simpleName ?: "")
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTop(navController, dest) },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label) }
                            )
                        }
                    }
                }
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    NavHost(
                        navController = navController,
                        startDestination = GuardianDestination.GuardianHome
                    ) {
                        composable<GuardianDestination.GuardianHome> {
                            GuardianHomeScreen(
                                uiState = uiState,
                                onNavigate = { dest -> navController.navigate(dest) { launchSingleTop = true } },
                                onRefresh = { viewModel.refreshAll() },
                                onQuickFocus25 = { viewModel.startFocus(GuardianConstants.FOCUS_PROFILE_POMODORO_25, 25, 5, false) },
                                onGrantEmergency = { viewModel.grantEmergencyException(60, "Owner quick exception") }
                            )
                        }
                        composable<GuardianDestination.ScreenTimeDashboard> {
                            ScreenTimeDashboardScreen(
                                uiState = uiState,
                                onOpenAppBlocker = { navController.navigate(GuardianDestination.AppBlockerScreen) },
                                onOpenSecurity = { navController.navigate(GuardianDestination.GuardianSecurityScreen) }
                            )
                        }
                        composable<GuardianDestination.AppBlockerScreen> {
                            val appRules by viewModel.appRules.collectAsStateWithLifecycle()
                            val allowlist by viewModel.allowlist.collectAsStateWithLifecycle()
                            AppBlockerScreen(
                                installedApps = uiState.installedApps,
                                appRules = appRules,
                                allowlist = allowlist,
                                directBackEnabled = settings.appBlockDirectBack,
                                onToggleDirectBack = viewModel::setAppBlockDirectBack,
                                onBlockApp = viewModel::blockApp,
                                onUnblockApp = viewModel::unblockApp,
                                onSetQuota = viewModel::setAppQuota,
                                onToggleAllowlist = viewModel::toggleAllowlist
                            )
                        }
                        composable<GuardianDestination.ReelsBlockerScreen> {
                            ReelsBlockerScreen(
                                settings = settings,
                                interceptedToday = uiState.summary?.reelsBlockedToday ?: 0,
                                onUpdate = viewModel::updateReelsSetting,
                                securityStatus = uiState.securityStatus,
                                onOpenSecurity = {
                                    navController.navigate(GuardianDestination.GuardianSecurityScreen) {
                                        launchSingleTop = true
                                    }
                                }
                            )
                        }
                        composable<GuardianDestination.WebsiteProtectionScreen> {
                            val dnsVpnRunning by viewModel.dnsVpnRunning.collectAsStateWithLifecycle()
                            val websiteRules by viewModel.websiteRules.collectAsStateWithLifecycle()
                            WebsiteProtectionScreen(
                                settings = settings,
                                dnsVpnRunning = dnsVpnRunning,
                                websiteRules = websiteRules,
                                isPackActive = viewModel::isWebsitePackActive,
                                onToggleDnsVpn = viewModel::setDnsVpnDesired,
                                onToggleAdultPack = viewModel::toggleAdultPack,
                                onToggleSafeSearch = { v -> viewModel.updateReelsSetting { it[GuardianKeys.SAFE_SEARCH_ENFORCED] = v } },
                                onTogglePack = viewModel::toggleWebsitePack,
                                onAddRule = viewModel::addWebsiteRule,
                                onRemoveRule = viewModel::removeWebsiteRule
                            )
                        }
                        composable<GuardianDestination.KeywordFilterScreen> {
                            val keywordRules by viewModel.keywordRules.collectAsStateWithLifecycle()
                            KeywordFilterScreen(
                                settings = settings,
                                keywordRules = keywordRules,
                                onToggleKeywordFilter = viewModel::toggleKeywordFilter,
                                onAddKeyword = viewModel::addKeyword,
                                onRemoveKeyword = viewModel::removeKeyword
                            )
                        }
                        composable<GuardianDestination.FocusModeScreen> {
                            val focusHistory by viewModel.focusHistory.collectAsStateWithLifecycle()
                            FocusModeScreen(
                                settings = settings,
                                focusHistory = focusHistory,
                                onStartFocus = viewModel::startFocus,
                                onEndFocusEarly = viewModel::endFocusEarly
                            )
                        }
                        composable<GuardianDestination.StrikeModeScreen> {
                            val strikeEvents by viewModel.strikeEvents.collectAsStateWithLifecycle()
                            StrikeModeScreen(
                                uiState = uiState,
                                settings = settings,
                                strikeEvents = strikeEvents,
                                onToggleStrike = viewModel::setStrikeModeEnabled,
                                onToggleDirectBack = viewModel::setAppBlockDirectBack,
                                onUpdateLimit = viewModel::updateStrikeDailyLimit,
                                onToggleCategory = viewModel::toggleStrikeCategory,
                                onGrantEmergency = viewModel::grantEmergencyException,
                                onClearEmergency = viewModel::clearEmergencyException,
                                onUpdateAddictionConfig = viewModel::updateStrikeAddictionConfig,
                                onAnalyzeAddictionNow = viewModel::analyzeAddictionNow
                            )
                        }
                        composable<GuardianDestination.ScheduleManagerScreen> {
                            val schedules by viewModel.schedules.collectAsStateWithLifecycle()
                            ScheduleManagerScreen(
                                schedules = schedules,
                                onCreateSchedule = viewModel::createSchedule,
                                onToggleSchedule = viewModel::toggleSchedule,
                                onDeleteSchedule = viewModel::deleteSchedule
                            )
                        }
                        composable<GuardianDestination.UsageAnalyticsScreen> {
                            val auditLogs by viewModel.auditLogs.collectAsStateWithLifecycle()
                            UsageAnalyticsScreen(
                                uiState = uiState,
                                auditLogs = auditLogs
                            )
                        }
                        composable<GuardianDestination.GuardianSecurityScreen> {
                            GuardianSecurityScreen(
                                security = uiState.securityStatus,
                                settings = settings,
                                onRefreshPermissions = { viewModel.refreshAll() },
                                onSetPin = viewModel::configurePin,
                                onUpdateStrict = viewModel::setStrictMode,
                                onRequestNotificationsPermission = onRequestNotifPermission,
                                onRequestDnsVpn = onLaunchVpnConsent
                            )
                        }
                        composable<GuardianDestination.GuardianSettingsScreen> {
                            GuardianSettingsScreen(
                                settings = settings,
                                licenseTextProvider = viewModel::loadGplLicenseText,
                                onToggleMasterMonitoring = viewModel::setMasterMonitoring,
                                onSelectTheme = viewModel::setGuardianTheme
                            )
                        }
                    }
                }
            }
        }
    }

    uiState.pinPromptMessage?.let { msg ->
        var pinInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { viewModel.dismissPinPrompt() },
            title = { Text("Guardian PIN Verification", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { pinInput = it },
                    label = { Text(msg) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.testTag("strict_pin_verify_input")
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.verifyPinAndRunPending(pinInput) },
                    modifier = Modifier.testTag("strict_pin_verify_btn")
                ) { Text("Verify") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissPinPrompt() }) { Text("Cancel") }
            }
        )
    }
}

private fun navigateTop(navController: NavHostController, dest: GuardianDestination) {
    navController.navigate(dest) {
        popUpTo<GuardianDestination.GuardianHome> { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
