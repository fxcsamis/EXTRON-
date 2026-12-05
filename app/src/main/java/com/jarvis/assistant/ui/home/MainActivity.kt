package com.jarvis.assistant.ui.home

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.jarvis.assistant.R
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.databinding.ActivityMainBinding
import com.jarvis.assistant.ui.chat.ChatFragment
import com.jarvis.assistant.ui.settings.SettingsFragment
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        /** Set by the screen_monitor tool; MainActivity starts screen sharing when it comes to the front. */
        @Volatile var pendingScreenShare = false
        const val TAB_HOME = 0
        const val TAB_CHAT = 1
        const val TAB_SETTINGS = 2
        const val TAB_UPDATES = 3
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
        private var lastGateAtMs = 0L
    }

    private lateinit var binding: ActivityMainBinding
    val viewModel: MainViewModel by viewModels()
    private var activeSnackbar: Snackbar? = null

    private var currentTab = TAB_HOME
    private val homeFragment by lazy { HomeFragment() }
    private val chatFragment by lazy { ChatFragment() }
    private val settingsFragment by lazy { SettingsFragment() }
    private val updatesFragment by lazy { UpdatesFragment() }

    private val requestAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            checkPermissionsAndStart()
        } else {
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Microphone permission is required for voice conversation.", long = true)
        }
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            checkPermissionsAndStart()
        } else {
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Notification permission is required to run in the background.", long = true)
        }
    }

    private val mediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
    }

    val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            try {
                if (!JarvisConversationService.isSessionOn.value || JarvisConversationService.connectionStatus.value != "LIVE") {
                    com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Start ARKITAK and wait for LIVE before sharing your screen.", long = true)
                    return@registerForActivityResult
                }
                if (!JarvisConversationService.elevateToMediaProjection()) {
                    com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Could not start Android's screen-capture service.", long = true)
                    return@registerForActivityResult
                }
                val projection = mediaProjectionManager.getMediaProjection(result.resultCode, data)
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.getRealMetrics(metrics)
                val started = JarvisConversationService.startScreenCapture(projection, metrics)
                if (!started) {
                    JarvisConversationService.demoteFromMediaProjection()
                    com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Android did not start screen capture. Please try again.", long = true)
                    return@registerForActivityResult
                }
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Checking screen capture…")
                lifecycleScope.launch {
                    delay(2500L)
                    val captureManager = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
                    if (!captureManager.isSharing.value) return@launch
                    if (captureManager.hasReceivedFrame.value) {
                        com.jarvis.assistant.ui.popup.HudPopup.toast(this@MainActivity, "Screen sharing is live. ARKITAK is receiving screen frames.", long = true)
                    } else {
                        JarvisConversationService.stopScreenCapture()
                        com.jarvis.assistant.ui.popup.HudPopup.toast(this@MainActivity, "No screen frames arrived, so sharing was stopped. Please try again.", long = true)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "Error starting MediaProjection: ${e.message}", e)
                JarvisConversationService.demoteFromMediaProjection()
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Screen capture failed: ${e.message}", long = true)
            }
        } else {
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Screen capture permission denied.")
        }
    }

    private var appliedThemeKey: String = ""
    private var appliedCustomHex: String = ""
    private var cachedInactiveColor: Int = 0
    private var cachedActiveTextColor: Int = 0
    private val tabThemeStamped = mutableMapOf<Int, String>()

    fun toggleScreenShare() {
        if (com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value) {
            JarvisConversationService.stopScreenCapture()
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Screen sharing stopped.")
        } else {
            if (!JarvisConversationService.isSessionOn.value || JarvisConversationService.connectionStatus.value != "LIVE") {
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Start ARKITAK and wait for LIVE before sharing your screen.", long = true)
                return
            }
            screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (com.jarvis.assistant.panic.PanicController.isArmed(this) &&
            !com.jarvis.assistant.panic.PanicController.isEmergencyWindowActive()
        ) {
            super.onCreate(savedInstanceState)
            com.jarvis.assistant.panic.PanicController.bringPanicUiToFront(this)
            finish()
            return
        }
        com.jarvis.assistant.util.ThemeManager.applyTheme(this)
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        appliedThemeKey = prefs.appTheme
        appliedCustomHex = prefs.customThemeColor
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.rootMainLayout)
        resolveDockThemeColors()

        val requestedTab = intent?.getIntExtra(EXTRA_INITIAL_TAB, -1) ?: -1
        currentTab = if (requestedTab in TAB_HOME..TAB_UPDATES) {
            requestedTab
        } else {
            savedInstanceState?.getInt("CURRENT_TAB", TAB_HOME) ?: TAB_HOME
        }

        // Clear any old restored fragments to prevent ghost overlapping
        val existingFragments = supportFragmentManager.fragments
        if (existingFragments.isNotEmpty()) {
            val trans = supportFragmentManager.beginTransaction()
            for (fragment in existingFragments) {
                trans.remove(fragment)
            }
            trans.commitNowAllowingStateLoss()
        }

        // Attach ONLY the active tab synchronously on cold start so hidden tabs
        // (Settings/Chat/Updates) do not block MainActivity's first SurfaceSyncGroup frame.
        val initialFrag = fragmentForTab(currentTab)
        supportFragmentManager.beginTransaction()
            .add(R.id.fragmentContainer, initialFrag, tagForTab(currentTab))
            .show(initialFrag)
            .commitNow()

        setupNavigationDock()
        selectTab(currentTab)
        observeViewModel()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab != TAB_HOME) {
                    selectTab(TAB_HOME)
                } else {
                    // Preserve Android's normal root behavior (return to launcher) only
                    // after the user is already on ARKITAK Home.
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    private fun fragmentForTab(tab: Int): Fragment = when (tab) {
        TAB_CHAT -> chatFragment
        TAB_SETTINGS -> settingsFragment
        TAB_UPDATES -> updatesFragment
        else -> homeFragment
    }

    private fun tagForTab(tab: Int): String = "TAB_$tab"

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("CURRENT_TAB", currentTab)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val requestedTab = intent.getIntExtra(EXTRA_INITIAL_TAB, -1)
        if (requestedTab in TAB_HOME..TAB_UPDATES) {
            selectTab(requestedTab)
        }
    }

    override fun onResume() {
        super.onResume()
        if (com.jarvis.assistant.panic.PanicController.isArmed(this) &&
            !com.jarvis.assistant.panic.PanicController.isEmergencyWindowActive()
        ) {
            com.jarvis.assistant.panic.PanicController.bringPanicUiToFront(this)
            finish()
            return
        }
        if (pendingScreenShare) {
            pendingScreenShare = false
            window.decorView.post {
                if (!com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value) toggleScreenShare()
            }
        }
        viewModel.refreshSettings()
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        if (appliedThemeKey != prefs.appTheme || appliedCustomHex != prefs.customThemeColor) {
            appliedThemeKey = prefs.appTheme
            appliedCustomHex = prefs.customThemeColor
            recreate()
            return
        }
        schedulePostFrameStartupChecks()
    }

    private var autoStartedThisLaunch = false
    private var startupCheckJob: kotlinx.coroutines.Job? = null

    private fun schedulePostFrameStartupChecks() {
        startupCheckJob?.cancel()
        window.decorView.post {
            if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@post
            startupCheckJob = lifecycleScope.launch {
                val needsGate = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    gateNeeded()
                }
                if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                if (needsGate) {
                    openPermissionGateNow()
                } else {
                    autoStartOnOpen()
                }
            }
        }
    }

    private fun gateNeeded(): Boolean =
        (!com.jarvis.assistant.ui.setup.SetupActivity.shownThisProcess &&
            com.jarvis.assistant.util.DeviceProfile.needsFullScan(this)) ||
            !PermissionHelper.hasCoreRuntimePermissions(this)

    /** Opening the app turns the mic on and ARKITAK says "welcome back" (unless a session is already running). */
    private fun autoStartOnOpen() {
        if (autoStartedThisLaunch) return
        autoStartedThisLaunch = true
        // Preserve intentional Sleep Mode until the user explicitly taps mic/orb or chooses Wake.
        if (com.jarvis.assistant.offline.SleepMode.isSleeping(this) || JarvisConversationService.isSleepMode.value) return
        // Opening the app yourself ends a "stay off for N hours" snooze.
        com.jarvis.assistant.background.KeepAlive.endSnooze(this)
        // First run only: offer the terminal setup (Termux connection, permissions).
        if (com.jarvis.assistant.terminal.TerminalSetup.shouldOfferSetup(this)) {
            startActivity(
                Intent(this, com.jarvis.assistant.terminal.TerminalActivity::class.java)
                    .putExtra(com.jarvis.assistant.terminal.TerminalActivity.EXTRA_AUTO_SETUP, true)
            )
        }
        if (JarvisConversationService.isSessionOn.value) return
        if (!PermissionHelper.hasAllRequiredPermissions(this)) return
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        if (prefs.apiKey.trim().isBlank()) return
        prefs.isMicMuted = false
        JarvisConversationService.setMicMuted(false)
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, JarvisConversationService::class.java).setAction(JarvisConversationService.ACTION_WELCOME_BACK)
            )
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("MainActivity", e) }
    }

    /** Opens the permission screen whenever a core permission is missing (also after "Only this time" expired). */
    private fun openPermissionGateNow() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastGateAtMs < 20_000L) return
        lastGateAtMs = now
        startActivity(Intent(this, com.jarvis.assistant.ui.setup.SetupActivity::class.java))
    }

    private fun setupNavigationDock() {
        binding.tabHome.setOnClickListener { selectTab(TAB_HOME) }
        binding.tabChat.setOnClickListener { selectTab(TAB_CHAT) }
        binding.tabSettings.setOnClickListener { selectTab(TAB_SETTINGS) }
        binding.tabUpdates.setOnClickListener { selectTab(TAB_UPDATES) }

        binding.tabMic.setOnClickListener {
            handleMicOrOrbClick()
        }

        binding.tabMic.setOnLongClickListener {
            handleHoldMicOrOrb()
            true
        }
    }

    private fun resolveDockThemeColors() {
        val tvMuted = android.util.TypedValue()
        theme.resolveAttribute(R.attr.themeTextMuted, tvMuted, true)
        cachedInactiveColor = if (tvMuted.data != 0) tvMuted.data else ContextCompat.getColor(this, R.color.text_subtle)

        val tvPrimary = android.util.TypedValue()
        theme.resolveAttribute(R.attr.themeTextPrimary, tvPrimary, true)
        cachedActiveTextColor = if (tvPrimary.data != 0) tvPrimary.data else android.graphics.Color.WHITE
    }

    fun selectTab(tab: Int) {
        val previousTab = currentTab
        if (previousTab == tab && supportFragmentManager.findFragmentByTag(tagForTab(tab))?.isAdded == true) {
            return
        }
        currentTab = tab

        val tabs = listOf(
            TAB_HOME to homeFragment,
            TAB_CHAT to chatFragment,
            TAB_SETTINGS to settingsFragment,
            TAB_UPDATES to updatesFragment
        )

        val trans = supportFragmentManager.beginTransaction()
        tabs.forEach { (tabId, frag) ->
            if (tabId == tab) {
                if (!frag.isAdded) {
                    trans.add(R.id.fragmentContainer, frag, tagForTab(tabId))
                }
                trans.show(frag)
            } else if (frag.isAdded && !frag.isHidden) {
                trans.hide(frag)
            }
        }
        trans.commitNowAllowingStateLoss()

        val themeSig = "$appliedThemeKey:$appliedCustomHex"
        tabs.forEach { (tabId, frag) ->
            val v = frag.view
            if (v != null) {
                if (tabId == tab) {
                    v.visibility = View.VISIBLE
                    if (tabThemeStamped[tabId] != themeSig) {
                        tabThemeStamped[tabId] = themeSig
                        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(v)
                    }
                    if (previousTab != tab) {
                        v.animate().cancel()
                        v.translationX = 0f
                        v.alpha = 0.85f
                        v.animate()
                            .alpha(1f)
                            .setDuration(105L)
                            .setInterpolator(android.view.animation.DecelerateInterpolator())
                            .start()
                    } else {
                        v.alpha = 1f
                        v.translationX = 0f
                    }
                } else {
                    v.animate().cancel()
                    v.visibility = View.GONE
                }
            }
        }

        updateDockUI(tab)
    }

    private fun updateDockUI(tab: Int) {
        if (cachedInactiveColor == 0) resolveDockThemeColors()
        val inactiveColor = cachedInactiveColor
        val activeTextColor = cachedActiveTextColor

        val navItems = listOf(
            Triple(TAB_HOME, binding.pillTabHome, Pair(binding.ivTabHome, binding.tvTabHome)),
            Triple(TAB_CHAT, binding.pillTabChat, Pair(binding.ivTabChat, binding.tvTabChat)),
            Triple(TAB_SETTINGS, binding.pillTabSettings, Pair(binding.ivTabSettings, binding.tvTabSettings)),
            Triple(TAB_UPDATES, binding.pillTabUpdates, Pair(binding.ivTabUpdates, binding.tvTabUpdates))
        )

        navItems.forEach { (tabId, pill, views) ->
            val isSelected = tabId == tab
            val (iv, tv) = views
            pill.animate().cancel()
            if (isSelected) {
                pill.setBackgroundResource(R.drawable.bg_dock_item_active)
                pill.alpha = 0.88f
                pill.scaleX = 0.96f
                pill.scaleY = 0.96f
                pill.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(110L)
                    .start()
                iv.imageTintList = ColorStateList.valueOf(activeTextColor)
                tv.setTextColor(activeTextColor)
                tv.alpha = 1f
            } else {
                pill.setBackgroundResource(0)
                pill.alpha = 1f
                pill.scaleX = 1f
                pill.scaleY = 1f
                iv.imageTintList = ColorStateList.valueOf(inactiveColor)
                tv.setTextColor(inactiveColor)
                tv.alpha = 0.75f
            }
        }
    }

    fun handleMicOrOrbClick() {
        if (JarvisConversationService.isSleepMode.value ||
            com.jarvis.assistant.offline.SleepMode.isSleeping(this) ||
            !JarvisConversationService.isSessionOn.value
        ) {
            checkPermissionsAndStart()
        } else if (JarvisConversationService.conversationState.value == ConversationState.SPEAKING) {
            JarvisConversationService.interruptPlayback()
        } else {
            viewModel.toggleMicMute()
        }
    }

    fun handleHoldMicOrOrb() {
        binding.tabMic.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        if (JarvisConversationService.isSessionOn.value) {
            viewModel.turnOffSession()
        } else {
            checkPermissionsAndStart()
        }
    }

    private fun checkPermissionsAndStart() {
        if (!PermissionHelper.hasRecordAudioPermission(this)) {
            requestAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        if (!PermissionHelper.hasNotificationPermission(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        if (!PermissionHelper.hasBatteryOptimizationPermission(this)) {
            showBatteryPermissionDialog()
            return
        }

        viewModel.toggleSession()
    }

    private fun showBatteryPermissionDialog() {
        com.jarvis.assistant.ui.popup.HudDialogBuilder(this)
            .setTitle("Unrestricted Battery Required")
            .setMessage("ARKITAK requires Unrestricted Battery access so it can stay active in the background and respond to wake words.\n\nPlease allow it or open Settings.")
            .setPositiveButton("ALLOW") { _, _ ->
                PermissionHelper.requestBatteryOptimization(this)
            }
            .setNeutralButton("OPEN SETTINGS") { _, _ ->
                selectTab(TAB_SETTINGS)
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        viewModel.isMicMuted,
                        viewModel.conversationState,
                        viewModel.isSessionOn,
                        viewModel.isSleepMode
                    ) { isMuted, state, isOn, isSleep ->
                        QuadDockState(isMuted, state, isOn, isSleep)
                    }.distinctUntilChanged().collect { (isMuted, state, isOn, isSleep) ->
                        if (isSleep) {
                            binding.ivTabMic.setImageResource(R.drawable.ic_mic_mute_jarvis)
                            binding.ivTabMic.imageTintList = ColorStateList.valueOf(android.graphics.Color.parseColor("#38BDF8"))
                            binding.tvTabMic.setTextColor(android.graphics.Color.parseColor("#38BDF8"))
                            binding.pillTabMic.setBackgroundResource(R.drawable.bg_dock_mic_off)
                            binding.pillTabMic.animate().cancel()
                            binding.pillTabMic.alpha = 0.9f
                            binding.pillTabMic.scaleX = 1f
                            binding.pillTabMic.scaleY = 1f
                        } else if (!isOn) {
                            binding.ivTabMic.setImageResource(R.drawable.ic_mic_jarvis)
                            binding.ivTabMic.imageTintList = ColorStateList.valueOf(android.graphics.Color.parseColor("#94A3B8"))
                            binding.tvTabMic.setTextColor(android.graphics.Color.parseColor("#94A3B8"))
                            binding.pillTabMic.setBackgroundResource(R.drawable.bg_dock_mic_off)
                            binding.pillTabMic.animate().cancel()
                            binding.pillTabMic.alpha = 0.85f
                            binding.pillTabMic.scaleX = 1f
                            binding.pillTabMic.scaleY = 1f
                        } else if (isMuted) {
                            binding.ivTabMic.setImageResource(R.drawable.ic_mic_mute_jarvis)
                            binding.ivTabMic.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
                            binding.tvTabMic.setTextColor(android.graphics.Color.WHITE)
                            binding.pillTabMic.setBackgroundResource(R.drawable.bg_dock_mic_muted)
                            binding.pillTabMic.animate().cancel()
                            binding.pillTabMic.alpha = 1f
                            binding.pillTabMic.scaleX = 1f
                            binding.pillTabMic.scaleY = 1f
                        } else {
                            binding.ivTabMic.setImageResource(R.drawable.ic_mic_jarvis)
                            binding.ivTabMic.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
                            binding.tvTabMic.setTextColor(android.graphics.Color.WHITE)
                            binding.pillTabMic.setBackgroundResource(R.drawable.bg_dock_mic_highlight)
                            binding.pillTabMic.alpha = 1f
                            if (state == ConversationState.LISTENING || state == ConversationState.SPEAKING) {
                                binding.pillTabMic.animate()
                                    .scaleX(1.06f)
                                    .scaleY(1.06f)
                                    .setDuration(140)
                                    .start()
                            } else {
                                binding.pillTabMic.animate().cancel()
                                binding.pillTabMic.scaleX = 1f
                                binding.pillTabMic.scaleY = 1f
                            }
                        }
                    }
                }

                launch {
                    viewModel.eventFlow.collect { message ->
                        activeSnackbar?.dismiss()
                        activeSnackbar = Snackbar.make(binding.rootMainLayout, message, Snackbar.LENGTH_SHORT).apply {
                            setAnchorView(binding.bottomDock)
                            show()
                        }
                    }
                }
            }
        }
    }

    private data class QuadDockState(
        val isMuted: Boolean,
        val state: ConversationState,
        val isOn: Boolean,
        val isSleep: Boolean
    )
}
