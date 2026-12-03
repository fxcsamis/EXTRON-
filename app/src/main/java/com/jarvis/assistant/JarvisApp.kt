package com.jarvis.assistant

import android.app.Application
import android.content.Context
import com.jarvis.assistant.audio.VoskModelManager
import com.jarvis.assistant.automation.command.CommandExecutor
import com.jarvis.assistant.automation.contacts.ContactResolver
import com.jarvis.assistant.automation.phone.PhoneControlManager
import com.jarvis.assistant.automation.whatsapp.WhatsAppAssistant
import com.jarvis.assistant.automation.youtube.YouTubeAutomationManager
import com.jarvis.assistant.data.memory.MemoryDatabase
import com.jarvis.assistant.data.memory.MemoryManager
import com.jarvis.assistant.data.memory.MemoryRepository
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.preferences.YouTubePreferences
import com.jarvis.assistant.data.repository.ChatRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class JarvisApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var preferences: AppPreferences
        private set

    lateinit var chatRepository: ChatRepository
        private set

    lateinit var memoryDatabase: MemoryDatabase
        private set

    lateinit var memoryRepository: MemoryRepository
        private set

    lateinit var memoryManager: MemoryManager
        private set

    lateinit var youTubePreferences: YouTubePreferences
        private set

    lateinit var youTubeAutomationManager: YouTubeAutomationManager
        private set

    lateinit var contactResolver: ContactResolver
        private set

    lateinit var phoneControlManager: PhoneControlManager
        private set

    lateinit var whatsAppAssistant: WhatsAppAssistant
        private set

    lateinit var commandExecutor: CommandExecutor
        private set

    @Volatile private var initDone = false
    private var unlockReceiver: android.content.BroadcastReceiver? = null

    private fun userUnlocked(): Boolean = try {
        (getSystemService(Context.USER_SERVICE) as? android.os.UserManager)?.isUserUnlocked ?: true
    } catch (_: Exception) { true }

    override fun onCreate() {
        super.onCreate()
        instance = this
        if (userUnlocked()) {
            fullInit()
        } else {
            // Direct boot (phone just started, PIN not typed yet): restore Panic Mode & power guard from DE storage immediately.
            try { com.jarvis.assistant.panic.PanicController.restoreOnBoot(this, lockedBoot = true) } catch (_: Throwable) {}
            val r = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: android.content.Intent?) {
                    ensureInit()
                    try { com.jarvis.assistant.panic.PanicController.restoreOnBoot(c, lockedBoot = false) } catch (_: Throwable) {}
                    appScope.launch(Dispatchers.IO) {
                        try { com.jarvis.assistant.remote.TelegramRemoteService.ensure(c) } catch (_: Throwable) {}
                    }
                    try { unlockReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) { /* unregister cleanup */ }
                    unlockReceiver = null
                }
            }
            unlockReceiver = r
            try {
                androidx.core.content.ContextCompat.registerReceiver(
                    this,
                    r,
                    android.content.IntentFilter(android.content.Intent.ACTION_USER_UNLOCKED),
                    androidx.core.content.ContextCompat.RECEIVER_EXPORTED
                )
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("JarvisApp", e) }
        }
    }

    /** Safe to call from anywhere: runs the normal start-up once, as soon as the phone is unlocked. */
    @Synchronized
    fun ensureInit() {
        if (!initDone && userUnlocked()) fullInit()
    }

    private fun fullInit() {
        if (initDone) return
        initDone = true
        preferences = AppPreferences(this)
        appScope.launch(Dispatchers.IO) {
            try { preferences.warmUp() } catch (_: Throwable) {}
        }
        chatRepository = ChatRepository(preferences)

        // Scan this phone (hardware, Android version, apps) in the background; rescans on app installs.
        com.jarvis.assistant.util.ErrorLog.install(this)
        com.jarvis.assistant.util.ErrorLog.showPendingCrash(this)
        com.jarvis.assistant.util.DeviceProfile.init(this)
        // Overheating guard: checked by an alarm even when ARKITAK is not listening.
        com.jarvis.assistant.thermal.ThermalGuard.ensureScheduled(this)

        // Every screen except PanicLockActivity uses app-wide immersive fullscreen.
        // PanicLockActivity manages its own zero-flash LockTask + transparent status bar window state.
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                if (!shouldApplyGlobalActivityChrome(activity)) return
                com.jarvis.assistant.util.Immersive.apply(activity.window)
                activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
                    if (hasFocus && shouldApplyGlobalActivityChrome(activity)) {
                        com.jarvis.assistant.util.Immersive.apply(activity.window)
                    }
                }
            }

            override fun onActivityResumed(activity: android.app.Activity) {
                if (!shouldApplyGlobalActivityChrome(activity)) return
                activity.window.decorView.post {
                    if (!activity.isFinishing && !activity.isDestroyed && shouldApplyGlobalActivityChrome(activity)) {
                        com.jarvis.assistant.util.Immersive.apply(activity.window)
                    }
                }
            }

            override fun onActivityStarted(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })

        // Memory System
        memoryDatabase = MemoryDatabase.getInstance(this)
        memoryRepository = MemoryRepository(memoryDatabase.memoryDao())
        memoryManager = MemoryManager(memoryRepository, preferences, chatRepository, appScope)
        // Live copy of the memory on the SD card (restores it if the phone's memory is ever empty).
        com.jarvis.assistant.data.memory.SdCardMemory.attach(this, memoryRepository, appScope)
        // Song/file nickname finder: quiet background index + watcher for new songs.
        com.jarvis.assistant.automation.nickname.NicknameFinder.start(this)
        // Shizuku (optional): as soon as it is ready, ARKITAK fixes every missing permission by itself.
        // Power guard: Telegram alert + live location when the power menu opens, on shutdown, and after the phone starts again.
        com.jarvis.assistant.powerguard.PowerGuard.start(this)
        com.jarvis.assistant.automation.tools.PersistentToolRegistry.initializeAsync(this)
        com.jarvis.assistant.shizuku.ShizukuManager.init(this)
        com.jarvis.assistant.shizuku.ShizukuManager.whenReady {
            appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                com.jarvis.assistant.shizuku.ShizukuGrant.autoOnReady(this@JarvisApp)
                com.jarvis.assistant.automation.tools.PersistentToolRegistry.refreshAvailability(this@JarvisApp)
            }
        }
        appScope.launch(kotlinx.coroutines.Dispatchers.IO) { com.jarvis.assistant.longmem.LongMemory.ensureLoaded(this@JarvisApp) }
        com.jarvis.assistant.longmem.MemoryMaintenance.start(this)
        try {
            val lifeFilter = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_USER_PRESENT)
                addAction(android.content.Intent.ACTION_SCREEN_ON)
                addAction(android.content.Intent.ACTION_SCREEN_OFF)
                addAction(android.content.Intent.ACTION_POWER_CONNECTED)
                addAction(android.content.Intent.ACTION_POWER_DISCONNECTED)
            }
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                com.jarvis.assistant.lifemonitor.LifeEventReceiver(),
                lifeFilter,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try { com.jarvis.assistant.lifemonitor.SmartRoutineScheduler.rescheduleAllAlarms(this@JarvisApp) } catch (_: Throwable) {}
                try { com.jarvis.assistant.automation.scheduler.ScheduledTaskManager.rescheduleActiveOnBoot(this@JarvisApp) } catch (_: Throwable) {}
                try { com.jarvis.assistant.automation.agent.AutonomousIntelligenceWorker.schedulePeriodic(this@JarvisApp) } catch (_: Throwable) {}
                try {
                    com.arkitak.guardian.data.GuardianRepository.getInstance(this@JarvisApp).warmCaches()
                    com.arkitak.guardian.scheduler.GuardianScheduler.rescheduleAll(this@JarvisApp)
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}

        // Automation Systems
        youTubePreferences = YouTubePreferences(this)
        youTubeAutomationManager = YouTubeAutomationManager(this, youTubePreferences)
        contactResolver = ContactResolver(this)
        phoneControlManager = PhoneControlManager(this, contactResolver)
        whatsAppAssistant = WhatsAppAssistant(this, contactResolver)

        // Command Engine
        commandExecutor = CommandExecutor(
            phoneManager = phoneControlManager,
            youtubeManager = youTubeAutomationManager,
            whatsappAssistant = whatsAppAssistant,
            memoryManager = memoryManager
        )

        VoskModelManager.init(this, CoroutineScope(Dispatchers.Default))
        try {
            com.jarvis.assistant.audio.auth.VoiceCryptoStore.initializeOnStartup(this, preferences)
            com.jarvis.assistant.audio.auth.SdCardStateMonitor.registerRuntimeMonitor(this)
        } catch (_: Throwable) {}

        // Telegram remote: starts the message listener when the remote is linked and ON (no-op otherwise).
        appScope.launch(Dispatchers.IO) { com.jarvis.assistant.remote.TelegramRemoteService.ensure(this@JarvisApp) }
        appScope.launch(Dispatchers.Main) {
            try { com.jarvis.assistant.admin.DeviceOwnerManager.applyPostProvisioningProtections(this@JarvisApp) } catch (_: Throwable) {}
            try { com.jarvis.assistant.panic.PanicController.restoreIfArmed(this@JarvisApp) } catch (_: Throwable) {}
        }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var startedActivities = 0
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                if (shouldApplyGlobalActivityChrome(activity)) {
                    com.jarvis.assistant.util.ThemeManager.applyTheme(activity)
                }
            }
            override fun onActivityStarted(activity: android.app.Activity) {
                startedActivities++
                if (startedActivities == 1) _isAppForeground.value = true
            }
            override fun onActivityResumed(activity: android.app.Activity) {
                currentResumedActivity = activity
                if (shouldApplyGlobalActivityChrome(activity)) {
                    com.jarvis.assistant.util.ThemeManager.applyTheme(activity)
                }
            }
            override fun onActivityPaused(activity: android.app.Activity) {
                if (currentResumedActivity === activity) {
                    currentResumedActivity = null
                }
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) _isAppForeground.value = false
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {
                if (currentResumedActivity === activity) {
                    currentResumedActivity = null
                }
            }
        })
    }

    var currentResumedActivity: android.app.Activity? = null
        private set

    fun moveAppToBack(): Boolean {
        val act = currentResumedActivity ?: return false
        return try {
            act.moveTaskToBack(true)
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        private val _isAppForeground = MutableStateFlow(false)
        val isAppForeground: StateFlow<Boolean> = _isAppForeground.asStateFlow()

        lateinit var instance: JarvisApp
            private set

        internal fun shouldApplyGlobalActivityChrome(activity: android.app.Activity): Boolean =
            activity !is com.jarvis.assistant.panic.PanicLockActivity &&
                activity !is com.arkitak.guardian.blocker.GuardianBlockActivity &&
                activity !is com.arkitak.guardian.ui.GuardianActivity
    }
}

