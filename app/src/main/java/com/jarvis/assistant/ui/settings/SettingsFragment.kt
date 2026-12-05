package com.jarvis.assistant.ui.settings

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.databinding.FragmentSettingsBinding
import com.jarvis.assistant.ui.memory.MemoryActivity
import com.jarvis.assistant.ui.permission.PermissionActivity
import com.jarvis.assistant.ui.voice.VoiceEnrollmentActivity

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val preferences by lazy { JarvisApp.instance.preferences }
    private var pendingNativeAuthCallback: ((Boolean, String) -> Unit)? = null

    private val smsPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (_binding != null) loadUserData()
    }

    private val keyguardAuthLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = pendingNativeAuthCallback
        pendingNativeAuthCallback = null
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            cb?.invoke(true, "Device credential verified.")
        } else {
            cb?.invoke(false, "Authentication cancelled.")
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)

        loadUserData()
        setupClickListeners()
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
            loadUserData()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            binding.root.visibility = View.VISIBLE
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
            loadUserData()
        } else if (hidden && _binding != null) {
            binding.root.visibility = View.GONE
        }
    }

    private var loadUserDataJob: kotlinx.coroutines.Job? = null

    private fun loadUserData() {
        val b = _binding ?: return
        val ctx = context?.applicationContext ?: return

        // Fast synchronous UI updates (plain preferences only — zero disk/IPC/Keystore stalls)
        val userName = preferences.userName.ifBlank { "My King" }
        b.tvProfileName.text = userName
        b.tvProfileSubtitle.text = "ARKITAK OPERATOR • PRIMARY USER"
        b.tvCurrentLanguage.text = preferences.language

        val currentPersona = preferences.personality
        val currentVoice = preferences.voice
        b.tvCurrentPersona.text = "$currentPersona • Voice: $currentVoice"
        b.tvProfilePersonaChip.text = currentPersona.uppercase()
        b.switchSilentMode.isChecked = preferences.isSilentExecutionMode

        val modelDisplay = preferences.aiModel.removePrefix("models/")
        b.tvCurrentModel.text = "$modelDisplay • Live WebSocket"

        b.tvCurrentTheme.text = when (preferences.appTheme) {
            "dark" -> "Dark Theme"
            "red" -> "Red Theme"
            "sunset" -> "Sunset Theme"
            "custom" -> "Custom (${preferences.customThemeColor})"
            else -> "Light Theme"
        }

        // Offload Keystore, SD storage scan, Shizuku binder, and privilege checks off the UI thread.
        loadUserDataJob?.cancel()
        loadUserDataJob = viewLifecycleOwner.lifecycleScope.launch {
            val snapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val lockExpected = com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceLockExpected(ctx)
                val voiceHealth = com.jarvis.assistant.audio.auth.SdCardStateMonitor.checkStorageHealth(
                    ctx,
                    preferences,
                    triggeredByRemovalEvent = false
                )
                val hasVoiceProfile = preferences.hasOwnerVoiceProfile()
                val registeredCardCount = com.jarvis.assistant.audio.auth.VoiceCryptoStore.getRegisteredCards(ctx).size

                val pinSet = com.jarvis.assistant.panic.PanicPinStore.hasPin(ctx)
                val smsPwSet = com.jarvis.assistant.panic.PanicPinStore.hasSmsPassword(ctx)
                val isDeviceOwner = com.jarvis.assistant.admin.DeviceOwnerManager.isDeviceOwnerApp(ctx)

                com.jarvis.assistant.shizuku.ShizukuCoordinator.refreshState(ctx)
                val advSnap = com.jarvis.assistant.shizuku.ShizukuCoordinator.snapshot.value
                val pendingShizuku = com.jarvis.assistant.shizuku.ShizukuPermissionManager.getPendingRequests(ctx).size

                val lifePaused = com.jarvis.assistant.lifemonitor.LifeMonitorPreferences.isMonitoringPaused(ctx)
                val focusState = com.jarvis.assistant.lifemonitor.LifeMonitorPreferences.getActiveFocusState(ctx)
                val strikeLvl = com.jarvis.assistant.lifemonitor.LifeMonitorPreferences.getStrikeLevel(ctx)

                val sshCount = com.jarvis.assistant.terminal.ssh.SshHostStore.getInstance(ctx).listHosts().size

                val smsOn = com.jarvis.assistant.offline.OfflineMode.smsEnabled(ctx)
                val smsOwner = com.jarvis.assistant.offline.OfflineMode.ownerNumber(ctx)
                val smsPinSet = com.jarvis.assistant.offline.OfflineMode.hasPin(ctx)
                val hasSmsPerms = ctx.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED &&
                    ctx.checkSelfPermission(android.Manifest.permission.SEND_SMS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED

                val sleepOn = com.jarvis.assistant.offline.SleepMode.isSleeping(ctx)
                val sleepUntilText = if (sleepOn) com.jarvis.assistant.offline.SleepMode.untilText(ctx) else ""
                val offlineOn = com.jarvis.assistant.offline.OfflineMode.isOffline(ctx)
                val offlineUntilText = if (offlineOn) com.jarvis.assistant.offline.OfflineMode.untilText(ctx) else ""

                val gamingPrefs = com.jarvis.assistant.gaming.data.GamingPreferencesStore.getInstance(ctx)
                val gMode = gamingPrefs.activeRunMode.value
                val gOverlay = gamingPrefs.overlayConfig.value
                val privMode = com.jarvis.assistant.gaming.privilege.PrivilegeBridge.getInstance(ctx).currentMode.value

                SettingsStatusSnapshot(
                    lockExpected = lockExpected,
                    voiceHealth = voiceHealth,
                    hasVoiceProfile = hasVoiceProfile,
                    registeredCardCount = registeredCardCount,
                    pinSet = pinSet,
                    smsPwSet = smsPwSet,
                    isDeviceOwner = isDeviceOwner,
                    advSnap = advSnap,
                    pendingShizuku = pendingShizuku,
                    lifePaused = lifePaused,
                    focusState = focusState,
                    strikeLvl = strikeLvl,
                    sshCount = sshCount,
                    smsOn = smsOn,
                    smsOwner = smsOwner,
                    smsPinSet = smsPinSet,
                    hasSmsPerms = hasSmsPerms,
                    gamingModeLabel = gMode.label,
                    privModeName = privMode.displayName,
                    overlaySummary = "${gOverlay.layoutMode.label} • ${gOverlay.presentationMode.label} • ${if (gOverlay.enabled) "ON" else "OFF"}",
                    sleepOn = sleepOn,
                    sleepUntilText = sleepUntilText,
                    offlineOn = offlineOn,
                    offlineUntilText = offlineUntilText
                )
            }
            val bind = _binding ?: return@launch
            val uiCtx = context ?: return@launch

            if (snapshot.lockExpected && snapshot.voiceHealth != com.jarvis.assistant.audio.auth.VoiceStorageHealth.ACTIVE_VERIFIED) {
                bind.tvOwnerVoiceBadge.text = "INACTIVE"
                bind.tvOwnerVoiceBadge.setTextColor(Color.parseColor("#EF4444"))
                bind.tvOwnerVoiceBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                bind.tvOwnerVoiceSubtitle.text = com.jarvis.assistant.audio.auth.VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE

                bind.tvProfileVoiceStatus.text = "SD UNAVAILABLE"
                bind.tvProfileVoiceStatus.setTextColor(Color.parseColor("#EF4444"))
                bind.chipProfileVoiceStatus.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                bind.ivProfileVoiceBadgeIcon.setImageResource(R.drawable.ic_settings_owner_voice)
                bind.ivProfileVoiceBadgeIcon.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#EF4444"))
            } else if (snapshot.hasVoiceProfile) {
                bind.tvOwnerVoiceBadge.text = "ACTIVE"
                bind.tvOwnerVoiceBadge.setTextColor(Color.parseColor("#10B981"))
                bind.tvOwnerVoiceBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
                bind.tvOwnerVoiceSubtitle.text = "Voice Lock Active • ${snapshot.registeredCardCount}/3 SD backup(s) • Anti-spoof ON"

                bind.tvProfileVoiceStatus.text = "VOICE ENROLLED"
                bind.tvProfileVoiceStatus.setTextColor(Color.parseColor("#10B981"))
                bind.chipProfileVoiceStatus.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
                bind.ivProfileVoiceBadgeIcon.setImageResource(R.drawable.ic_verified_badge)
                bind.ivProfileVoiceBadgeIcon.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#10B981"))
            } else {
                bind.tvOwnerVoiceBadge.text = "SETUP"
                bind.tvOwnerVoiceBadge.setTextColor(ContextCompat.getColor(uiCtx, R.color.accent_sapphire))
                bind.tvOwnerVoiceBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                bind.tvOwnerVoiceSubtitle.text = "Not enrolled • Tap or say \"Voice training on\""

                bind.tvProfileVoiceStatus.text = "ENROLL VOICE"
                bind.tvProfileVoiceStatus.setTextColor(ContextCompat.getColor(uiCtx, R.color.accent_sapphire))
                bind.chipProfileVoiceStatus.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                bind.ivProfileVoiceBadgeIcon.setImageResource(R.drawable.ic_settings_owner_voice)
                bind.ivProfileVoiceBadgeIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(uiCtx, R.color.accent_sapphire)
                )
            }

            bind.tvResetVoiceLockSubtitle.text = if (snapshot.lockExpected || snapshot.hasVoiceProfile) {
                "Active (${snapshot.registeredCardCount}/3 SD cards) • Requires device PIN, pattern, or biometric"
            } else {
                "No active Voice Lock • Settings PIN/biometric reset only"
            }

            bind.tvPanicPinStatus.text = when {
                snapshot.pinSet && snapshot.smsPwSet -> "Disarm PIN set • Offline SMS trigger set"
                snapshot.pinSet -> "Disarm PIN set • Tap to manage or set SMS trigger"
                snapshot.smsPwSet -> "No Disarm PIN set • Offline SMS trigger set"
                else -> "No Panic PIN set yet • Tap to configure"
            }

            bind.tvDeviceOwnerStatus.text = if (snapshot.isDeviceOwner) {
                "Device Owner ACTIVE • LockTask & uninstall protection enabled"
            } else {
                "Standard Mode • Local Wi-Fi QR server for test-device reset"
            }

            bind.tvAdvancedAccessStatus.text = buildString {
                append(snapshot.advSnap.state.label)
                if (snapshot.advSnap.state == com.jarvis.assistant.shizuku.ShizukuConnectionState.CONNECTED) {
                    append(" (${snapshot.advSnap.serverMode}, UID ${snapshot.advSnap.serverUid})")
                }
                if (snapshot.pendingShizuku > 0) {
                    append(" • ${snapshot.pendingShizuku} pending request(s)")
                }
            }

            bind.tvDailyLifeStatus.text = when {
                snapshot.lifePaused -> "Monitoring Paused • Tap to resume or inspect reports"
                snapshot.focusState.isActive -> "Focus Active (${snapshot.focusState.mode}) • Strike ${snapshot.strikeLvl}/4"
                else -> "24/7 sleep, routine, 3 PM English tutor • Strike ${snapshot.strikeLvl}/4"
            }

            bind.tvRemoteSshStatus.text = if (snapshot.sshCount == 0) {
                "No remote servers added • Encrypted keys & host pinning"
            } else {
                "${snapshot.sshCount} encrypted SSH host(s) configured • Tap to manage"
            }

            bind.tvSmsRemoteStatus.text = when {
                !snapshot.hasSmsPerms -> "SMS permission missing • Tap to configure & grant"
                snapshot.smsOn && snapshot.smsOwner.isNotBlank() -> "ACTIVE • Owner: ${snapshot.smsOwner} • Direct + ARK auth"
                snapshot.smsOn && snapshot.smsPinSet -> "ACTIVE • Password-protected (`ARK <pw> cmd`)"
                else -> "Disabled • Tap to enable two-way SMS replies"
            }

            bind.tvGamingHubStatus.text = "Mode: ${snapshot.gamingModeLabel} • Backend: ${snapshot.privModeName}"
            bind.tvOverlayCustomizerStatus.text = snapshot.overlaySummary

            when {
                snapshot.offlineOn -> {
                    bind.tvSleepOfflineBadge.text = "OFFLINE"
                    bind.tvSleepOfflineBadge.setTextColor(Color.parseColor("#F59E0B"))
                    bind.tvSleepOfflineBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                    bind.tvSleepOfflineStatus.text = "Offline until ${snapshot.offlineUntilText} • Voice & LLM stopped"
                }
                snapshot.sleepOn -> {
                    bind.tvSleepOfflineBadge.text = "SLEEP"
                    bind.tvSleepOfflineBadge.setTextColor(Color.parseColor("#38BDF8"))
                    bind.tvSleepOfflineBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                    bind.tvSleepOfflineStatus.text = "Sleep (${snapshot.sleepUntilText}) • Mic/avatar off, Telegram ON"
                }
                else -> {
                    bind.tvSleepOfflineBadge.text = "ACTIVE"
                    bind.tvSleepOfflineBadge.setTextColor(Color.parseColor("#10B981"))
                    bind.tvSleepOfflineBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
                    bind.tvSleepOfflineStatus.text = "Active • Voice, avatar & Telegram ON"
                }
            }
        }
    }

    private data class SettingsStatusSnapshot(
        val lockExpected: Boolean,
        val voiceHealth: com.jarvis.assistant.audio.auth.VoiceStorageHealth,
        val hasVoiceProfile: Boolean,
        val registeredCardCount: Int,
        val pinSet: Boolean,
        val smsPwSet: Boolean,
        val isDeviceOwner: Boolean,
        val advSnap: com.jarvis.assistant.shizuku.ShizukuStatusSnapshot,
        val pendingShizuku: Int,
        val lifePaused: Boolean,
        val focusState: com.jarvis.assistant.lifemonitor.LifeMonitorPreferences.ActiveFocusState,
        val strikeLvl: Int,
        val sshCount: Int,
        val smsOn: Boolean,
        val smsOwner: String,
        val smsPinSet: Boolean,
        val hasSmsPerms: Boolean,
        val gamingModeLabel: String,
        val privModeName: String,
        val overlaySummary: String,
        val sleepOn: Boolean,
        val sleepUntilText: String,
        val offlineOn: Boolean,
        val offlineUntilText: String
    )

    private fun setupClickListeners() {
        // Profile Card -> Change Name
        binding.cardProfile.setOnClickListener {
            showEditNameDialog()
        }

        // Voice Status Chip on Profile Card -> Opens Voice Enrollment
        binding.chipProfileVoiceStatus.setOnClickListener {
            startActivity(Intent(requireContext(), VoiceEnrollmentActivity::class.java))
        }

        // Section 1: AI & Voice Intelligence
        binding.rowOwnerVoice.setOnClickListener {
            startActivity(Intent(requireContext(), VoiceEnrollmentActivity::class.java))
        }

        binding.rowResetVoiceLock.setOnClickListener {
            handleSettingsResetVoiceLock()
        }

        binding.rowLanguage.setOnClickListener {
            showLanguageDialog()
        }

        binding.rowPersonaVoice.setOnClickListener {
            startActivity(Intent(requireContext(), PersonaActivity::class.java))
        }

        binding.switchSilentMode.setOnCheckedChangeListener { _, isChecked ->
            preferences.isSilentExecutionMode = isChecked
            val msg = if (isChecked) "Silent Execution Mode Enabled" else "Silent Execution Mode Disabled"
            com.jarvis.assistant.ui.popup.HudPopup.toast(requireContext(), msg)
        }

        binding.rowSleepOfflineMode.setOnClickListener {
            showSleepOfflineModeDialog()
        }

        // Section 2: System & Intelligence Data
        binding.rowApiConnection.setOnClickListener {
            startActivity(Intent(requireContext(), ApiConnectionActivity::class.java))
        }

        binding.rowMemory.setOnClickListener {
            startActivity(Intent(requireContext(), MemoryActivity::class.java))
        }

        binding.rowArkitakGuardian.setOnClickListener {
            startActivity(Intent(requireContext(), com.arkitak.guardian.ui.GuardianActivity::class.java))
        }

        binding.rowDailyLife.setOnClickListener {
            startActivity(Intent(requireContext(), com.jarvis.assistant.lifemonitor.DailyLifeDashboardActivity::class.java))
        }

        binding.rowGamingHub.setOnClickListener {
            startActivity(Intent(requireContext(), com.jarvis.assistant.gaming.ui.GamingHubActivity::class.java))
        }

        binding.rowOverlayCustomizer.setOnClickListener {
            startActivity(Intent(requireContext(), com.jarvis.assistant.gaming.ui.OverlayConfigActivity::class.java))
        }

        binding.rowPermissions.setOnClickListener {
            startActivity(Intent(requireContext(), PermissionActivity::class.java))
        }

        binding.rowAdvancedAccess.setOnClickListener {
            startActivity(Intent(requireContext(), com.jarvis.assistant.ui.permission.AdvancedAccessActivity::class.java))
        }

        binding.rowOverlayAvatars.setOnClickListener {
            startActivity(Intent(requireContext(), OverlayAvatarActivity::class.java))
        }

        binding.rowApplications.setOnClickListener {
            startActivity(Intent(requireContext(), HandsFreeActivity::class.java))
        }

        binding.rowTerminal.setOnClickListener {
            startActivity(Intent(requireContext(), com.jarvis.assistant.terminal.TerminalActivity::class.java))
        }

        binding.rowRemoteSshHosts.setOnClickListener {
            com.jarvis.assistant.terminal.ssh.SshHostsUi.showManagerDialog(requireContext()) {
                if (_binding != null) loadUserData()
            }
        }

        binding.rowSmsRemote.setOnClickListener {
            showTwoWaySmsDialog()
        }

        // Section 3: Appearance & Security
        binding.rowAppTheme.setOnClickListener {
            ThemeSelectionBottomSheet.newInstance().show(childFragmentManager, ThemeSelectionBottomSheet.TAG)
        }

        binding.rowPrivacyPolicy.setOnClickListener {
            startActivity(Intent(requireContext(), PrivacyShieldActivity::class.java))
        }

        binding.rowAppIdentity.setOnClickListener {
            com.jarvis.assistant.ui.popup.HudDialogBuilder(requireContext())
                .setTitle("About ARKITAK")
                .setMessage(com.jarvis.assistant.security.DeveloperInfo.aboutText())
                .setPositiveButton("Close", null)
                .show()
        }

        binding.rowPanicMode.setOnClickListener {
            showPanicModeDialog()
        }

        binding.rowDeviceOwner.setOnClickListener {
            startActivity(Intent(requireContext(), com.jarvis.assistant.admin.DeviceOwnerSetupActivity::class.java))
        }
    }

    private fun handleSettingsResetVoiceLock() {
        val ctx = requireContext()
        if (!com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceLockExpected(ctx) &&
            !preferences.hasOwnerVoiceProfile()
        ) {
            com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, "Voice Lock is not currently configured.")
            return
        }
        com.jarvis.assistant.ui.voice.NativeAuthHelper.authenticateOwner(
            activity = requireActivity(),
            title = "Reset Voice Lock",
            subtitle = "Confirm device PIN, pattern, password, or biometric to reset Owner Voice Lock",
            keyguardLauncher = keyguardAuthLauncher,
            pendingCallbackSlot = { cb -> pendingNativeAuthCallback = cb }
        ) { ok, msg ->
            if (!ok) {
                com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, msg, long = true)
                return@authenticateOwner
            }
            com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
                .setTitle("Confirm Voice Lock Reset")
                .setMessage("This will clear your local Owner Voice Profile and revoke mounted SD backups until you train your voice again.")
                .setPositiveButton("RESET") { _, _ ->
                    val (_, resetMsg) = com.jarvis.assistant.audio.auth.VoiceCryptoStore.resetVoiceLockWithNativeAuth(
                        ctx = ctx,
                        prefs = preferences,
                        nativeAuthenticated = true
                    )
                    loadUserData()
                    com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, resetMsg, long = true)
                }
                .setNegativeButton("CANCEL", null)
                .show()
        }
    }

    private fun showPanicModeDialog() {
        val ctx = requireContext()
        val pinSet = com.jarvis.assistant.panic.PanicPinStore.hasPin(ctx)
        val smsPwSet = com.jarvis.assistant.panic.PanicPinStore.hasSmsPassword(ctx)
        val nm = ctx.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        val fullScreenAllowed = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nm?.canUseFullScreenIntent() == true
        } else {
            true
        }
        val dndAllowed = nm?.isNotificationPolicyAccessGranted == true
        val notifAccessGranted = com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService.isEnabled(ctx)
        val a11yGranted = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.isEnabled()
        val isDeviceOwner = com.jarvis.assistant.admin.DeviceOwnerManager.isDeviceOwnerApp(ctx)

        val statusSummary = buildString {
            append(
                if (pinSet) {
                    "Owner Disarm PIN is configured."
                } else {
                    "Configure a 4-12 digit owner Disarm PIN before activating Panic Mode locally."
                }
            )
            append("\nOffline SMS Panic Trigger: ")
            append(if (smsPwSet) "Configured (separate secret)." else "Not set.")
            append("\nSuppress alerts (DND access): ")
            append(if (dndAllowed) "Granted." else "Not granted.")
            append("\nHide message previews (Notification Access): ")
            append(if (notifAccessGranted) "Granted." else "Not granted.")
            append("\nCollapse top Control Center (Accessibility): ")
            append(if (a11yGranted) "Enabled." else "Disabled.")
            append("\nTrue OS LockTask & status-bar block (Device Owner): ")
            append(if (isDeviceOwner) "ACTIVE." else "Inactive (normal phone).")
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                append("\nFull-screen lock UI (API 34+): ")
                append(if (fullScreenAllowed) "Granted." else "Denied (overlay still works when unlocked).")
            }
            append("\n\nNote (Xiaomi/HyperOS/ColorOS): Enable 'Show on Lock screen' & 'Background pop-up windows' in App Info so ARKITAK covers the screen immediately when waking with Power button.")
        }

        val viewLayout = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            if (!fullScreenAllowed && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                addView(android.widget.Button(ctx).apply {
                    text = "Allow Full-Screen Notifications (API 34)"
                    setOnClickListener {
                        try {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                                    data = Uri.parse("package:${ctx.packageName}")
                                }
                            )
                        } catch (_: Throwable) {
                            Toast.makeText(ctx, "Open App Info > Full screen notifications to enable.", Toast.LENGTH_LONG).show()
                        }
                    }
                })
            }
            if (!dndAllowed) {
                addView(android.widget.Button(ctx).apply {
                    text = "Allow Do Not Disturb Access"
                    setOnClickListener {
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                        } catch (_: Throwable) {
                            Toast.makeText(ctx, "Open Settings > Apps > Special app access > Do Not Disturb.", Toast.LENGTH_LONG).show()
                        }
                    }
                })
            }
            if (!notifAccessGranted) {
                addView(android.widget.Button(ctx).apply {
                    text = "Allow Notification Access"
                    setOnClickListener {
                        com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService.openSettings(ctx)
                    }
                })
            }
            if (!a11yGranted) {
                addView(android.widget.Button(ctx).apply {
                    text = "Enable Accessibility (Auto-Close Control Center)"
                    setOnClickListener {
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        } catch (_: Throwable) {
                            Toast.makeText(ctx, "Open Settings > Accessibility > Installed apps > ARKITAK.", Toast.LENGTH_LONG).show()
                        }
                    }
                })
            }
            addView(android.widget.Button(ctx).apply {
                text = "App Info (Allow Show on Lock Screen / Pop-ups)"
                setOnClickListener {
                    try {
                        startActivity(
                            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.parse("package:${ctx.packageName}")
                            }
                        )
                    } catch (_: Throwable) {
                        Toast.makeText(ctx, "Open App Info > Other permissions > Show on Lock screen.", Toast.LENGTH_LONG).show()
                    }
                }
            })
            addView(android.widget.Button(ctx).apply {
                text = if (smsPwSet) "Manage Offline SMS Panic Password" else "Set Offline SMS Panic Password"
                setOnClickListener {
                    showSmsPanicPasswordDialog()
                }
            })
        }

        val builder = com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
            .setTitle("Panic & Anti-Theft Mode")
            .setMessage(statusSummary)
            .setView(viewLayout)
            .setPositiveButton(if (pinSet) "Change PIN" else "Set PIN") { _, _ ->
                showSetPanicPinDialog()
            }
            .setNegativeButton("Close", null)

        if (pinSet) {
            builder.setNeutralButton("Activate Panic") { _, _ ->
                val labels = arrayOf("Until Disarmed (Indefinite)", "10 Minutes", "30 Minutes", "1 Hour")
                val durations = longArrayOf(0L, 10L * 60_000L, 30L * 60_000L, 60L * 60_000L)
                var selectedIdx = 0
                com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
                    .setTitle("Activate Panic Mode")
                    .setSingleChoiceItems(labels, 0) { _, which -> selectedIdx = which }
                    .setPositiveButton("Activate") { _, _ ->
                        val (_, msg) = com.jarvis.assistant.panic.PanicController.armLocally(ctx, durations[selectedIdx])
                        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        builder.show()
    }

    private fun showSetPanicPinDialog() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            hint = "4-32 chars (PIN or password)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
            .setTitle("Set Owner Panic PIN / Password")
            .setMessage("Enter a 4 to 32 character PIN or password (no spaces). Stored salted & encrypted locally. Must differ from your Offline SMS Panic password.")
            .setView(input)
            .setPositiveButton("Save Secret") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                when (com.jarvis.assistant.panic.PanicPinStore.savePinCheckingCollision(ctx, raw)) {
                    com.jarvis.assistant.panic.SecretSaveResult.SAVED -> {
                        Toast.makeText(ctx, "Owner Panic PIN/password saved.", Toast.LENGTH_SHORT).show()
                        loadUserData()
                    }
                    com.jarvis.assistant.panic.SecretSaveResult.COLLIDES_WITH_OTHER_SECRET -> {
                        Toast.makeText(
                            ctx,
                            "Disarm PIN/password cannot match your Offline SMS Panic password. Choose a different secret.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    com.jarvis.assistant.panic.SecretSaveResult.INVALID_FORMAT -> {
                        Toast.makeText(ctx, "Enter 4 to 32 non-space characters.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSmsPanicPasswordDialog() {
        val ctx = requireContext()
        val hasExisting = com.jarvis.assistant.panic.PanicPinStore.hasSmsPassword(ctx)
        val input = EditText(ctx).apply {
            hint = "Secret phrase (6-64 chars, min 10 recommended)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val dialogBuilder = com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
            .setTitle("Offline SMS Panic Password")
            .setMessage(
                "SECURITY WARNING: Any phone number that texts this exact secret to your device while offline will trigger Panic Mode and receive your GPS location + battery by SMS (60s rate limit).\n\n" +
                    "• Must be DIFFERENT from your Disarm PIN.\n" +
                    "• Editable ONLY here in Settings (never via Telegram).\n" +
                    "• Note: Because ARKITAK is not the default SMS app, the triggering SMS remains in the carrier SMS inbox; ARKITAK hides notifications when Notification Access is granted."
            )
            .setView(input)
            .setPositiveButton("Save Password") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                if (!com.jarvis.assistant.panic.PanicPolicy.isValidSmsPanicPasswordFormat(raw)) {
                    Toast.makeText(ctx, "Enter 6 to 64 single-line characters.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (com.jarvis.assistant.panic.PanicPinStore.verifyPin(ctx, raw)) {
                    Toast.makeText(
                        ctx,
                        "SMS Panic Password cannot match your Disarm PIN. Choose a different secret.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                if (com.jarvis.assistant.panic.PanicPolicy.isWeakSmsPanicPassword(raw)) {
                    com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
                        .setTitle("Weak Passphrase Warning")
                        .setMessage("This secret is short, numeric-only, or common. Anyone who guesses it can trigger Panic Mode remotely by SMS. Use 10+ mixed characters instead, or confirm to save anyway.")
                        .setPositiveButton("Save Anyway") { _, _ ->
                            persistSmsPanicPassword(ctx, raw)
                        }
                        .setNegativeButton("Choose Stronger", null)
                        .show()
                } else {
                    persistSmsPanicPassword(ctx, raw)
                }
            }
            .setNegativeButton("Cancel", null)

        if (hasExisting) {
            dialogBuilder.setNeutralButton("Clear") { _, _ ->
                com.jarvis.assistant.panic.PanicPinStore.clearSmsPassword(ctx)
                Toast.makeText(ctx, "Offline SMS Panic Password cleared.", Toast.LENGTH_SHORT).show()
                loadUserData()
            }
        }
        dialogBuilder.show()
    }

    private fun persistSmsPanicPassword(ctx: android.content.Context, raw: String) {
        when (com.jarvis.assistant.panic.PanicPinStore.saveSmsPassword(ctx, raw)) {
            com.jarvis.assistant.panic.SecretSaveResult.SAVED -> {
                Toast.makeText(ctx, "Offline SMS Panic Password saved.", Toast.LENGTH_SHORT).show()
                loadUserData()
            }
            com.jarvis.assistant.panic.SecretSaveResult.COLLIDES_WITH_OTHER_SECRET -> {
                Toast.makeText(ctx, "SMS Panic Password cannot match your Disarm PIN.", Toast.LENGTH_LONG).show()
            }
            com.jarvis.assistant.panic.SecretSaveResult.INVALID_FORMAT -> {
                Toast.makeText(ctx, "Invalid password format.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showLanguageDialog() {
        val languages = GeminiConstants.SUPPORTED_LANGUAGES.toTypedArray()
        val currentIndex = languages.indexOfFirst { it.equals(preferences.language, ignoreCase = true) }.let { if (it >= 0) it else 0 }

        com.jarvis.assistant.ui.popup.HudDialogBuilder(requireContext())
            .setTitle("Select Conversation Language")
            .setSingleChoiceItems(languages, currentIndex) { dialog, which ->
                val chosen = languages[which]
                preferences.language = chosen
                binding.tvCurrentLanguage.text = chosen
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSleepOfflineModeDialog() {
        val ctx = requireContext()
        val offlineOn = com.jarvis.assistant.offline.OfflineMode.isOffline(ctx)
        val sleepOn = !offlineOn && com.jarvis.assistant.offline.SleepMode.isSleeping(ctx)
        val currentIdx = when {
            offlineOn -> 3
            sleepOn -> 1
            else -> 0
        }
        val items = arrayOf(
            "Active Voice Mode (Mic, Avatar & Telegram ON)",
            "Sleep Mode — Until Woken (Mic & Avatar OFF, Fast Telegram ON)",
            "Sleep Mode — 1 Hour (Mic & Avatar OFF, Fast Telegram ON)",
            "Offline Mode — 30 Minutes (Full Voice & AI OFF)",
            "Offline Mode — 2 Hours (Full Voice & AI OFF)"
        )
        com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
            .setTitle("Power & Sleep Mode")
            .setSingleChoiceItems(items, currentIdx) { dialog, which ->
                when (which) {
                    0 -> {
                        if (offlineOn) com.jarvis.assistant.offline.OfflineMode.end(ctx)
                        else com.jarvis.assistant.offline.SleepMode.wake(ctx, startVoice = true)
                        com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, "ARKITAK Active Mode enabled")
                    }
                    1 -> {
                        com.jarvis.assistant.offline.SleepMode.enter(ctx, 0L)
                        com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, "Sleep Mode ON (Mic & avatar off, Telegram active)")
                    }
                    2 -> {
                        com.jarvis.assistant.offline.SleepMode.enter(ctx, 60 * 60_000L)
                        com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, "Sleep Mode ON for 1 hour")
                    }
                    3 -> {
                        com.jarvis.assistant.offline.OfflineMode.start(ctx, 30 * 60_000L)
                        com.jarvis.assistant.offline.OfflineMode.stopVoice(ctx)
                        com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, "Offline Mode ON for 30 minutes")
                    }
                    4 -> {
                        com.jarvis.assistant.offline.OfflineMode.start(ctx, 120 * 60_000L)
                        com.jarvis.assistant.offline.OfflineMode.stopVoice(ctx)
                        com.jarvis.assistant.ui.popup.HudPopup.toast(ctx, "Offline Mode ON for 2 hours")
                    }
                }
                loadUserData()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showEditNameDialog() {
        val input = EditText(requireContext()).apply {
            setText(preferences.userName.ifBlank { "My King" })
            setSelection(text.length)
        }
        com.jarvis.assistant.ui.popup.HudDialogBuilder(requireContext())
            .setTitle("Operator Name")
            .setMessage("Enter the name ARKITAK should use to address you:")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotBlank()) {
                    preferences.userName = newName
                    loadUserData()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTwoWaySmsDialog() {
        val ctx = requireContext()
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val toggle = androidx.appcompat.widget.SwitchCompat(ctx).apply {
            text = "Enable Two-Way SMS AI & Remote Control"
            isChecked = com.jarvis.assistant.offline.OfflineMode.smsEnabled(ctx)
        }
        val ownerInput = EditText(ctx).apply {
            hint = "Owner phone number (e.g. +88017...)"
            setText(com.jarvis.assistant.offline.OfflineMode.ownerNumber(ctx))
            inputType = android.text.InputType.TYPE_CLASS_PHONE
        }
        val pinInput = EditText(ctx).apply {
            hint = if (com.jarvis.assistant.offline.OfflineMode.hasPin(ctx)) {
                "Command password set (enter new 6-32 alphanumeric to change)"
            } else {
                "Command password (6-32 letters/digits for ARK <pw>)"
            }
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val needPerms = listOf(
            android.Manifest.permission.RECEIVE_SMS,
            android.Manifest.permission.SEND_SMS
        ).filter { ctx.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }

        container.addView(toggle)
        container.addView(ownerInput)
        container.addView(pinInput)

        if (needPerms.isNotEmpty()) {
            container.addView(android.widget.Button(ctx).apply {
                text = "Grant RECEIVE_SMS & SEND_SMS Permissions"
                setOnClickListener {
                    smsPermissionLauncher.launch(needPerms.toTypedArray())
                }
            })
        }

        com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
            .setTitle("Two-Way SMS AI & Remote Control")
            .setMessage(
                "Reply to incoming SMS even when voice Live WebSocket is offline/reconnecting.\n" +
                    "• Owner Number: lets you text ARKITAK directly without prefix (destructive actions still require ARK <pw>).\n" +
                    "• Command Password: send 'ARK <password> <command>' from any allowed number."
            )
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val rawOwner = ownerInput.text?.toString().orEmpty().trim()
                val rawPin = pinInput.text?.toString().orEmpty().trim()
                if (rawOwner.isNotBlank() && rawOwner.count { it.isDigit() } < 7) {
                    Toast.makeText(ctx, "Enter a valid owner phone number (at least 7 digits).", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (rawPin.isNotBlank() && !com.jarvis.assistant.offline.OfflineMode.isValidPassword(rawPin)) {
                    Toast.makeText(ctx, "Password must be 6-32 English letters/digits (no spaces).", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (toggle.isChecked && rawOwner.isBlank() && rawPin.isBlank() && !com.jarvis.assistant.offline.OfflineMode.hasPin(ctx)) {
                    Toast.makeText(ctx, "Set an Owner Number or Command Password to enable Two-Way SMS.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }

                com.jarvis.assistant.offline.OfflineMode.setOwnerNumber(ctx, rawOwner.ifBlank { null })
                if (rawPin.isNotBlank()) {
                    com.jarvis.assistant.offline.OfflineMode.setPin(ctx, rawPin)
                }
                com.jarvis.assistant.offline.OfflineMode.setSmsEnabled(ctx, toggle.isChecked)

                if (toggle.isChecked && needPerms.isNotEmpty()) {
                    smsPermissionLauncher.launch(needPerms.toTypedArray())
                }
                loadUserData()
                Toast.makeText(
                    ctx,
                    if (toggle.isChecked) "Two-Way SMS Control enabled." else "Two-Way SMS Control disabled.",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNeutralButton("Clear Owner Chat") { _, _ ->
                val curOwner = com.jarvis.assistant.offline.OfflineMode.ownerNumber(ctx)
                if (curOwner.isNotBlank()) {
                    com.jarvis.assistant.offline.OfflineMode.clearSmsThread(ctx, curOwner)
                }
                Toast.makeText(ctx, "Cleared stored SMS conversation history.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }


    override fun onDestroyView() {
        loadUserDataJob?.cancel()
        loadUserDataJob = null
        super.onDestroyView()
        _binding = null
    }
}
