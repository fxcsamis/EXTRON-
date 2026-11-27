package com.jarvis.assistant.gaming

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.jarvis.assistant.gaming.catalog.BaselineStore
import com.jarvis.assistant.gaming.catalog.CommandExecutionCenter
import com.jarvis.assistant.gaming.catalog.CommandPlanner
import com.jarvis.assistant.gaming.catalog.ResolveContext
import com.jarvis.assistant.gaming.data.GameProfileEntity
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRepository
import com.jarvis.assistant.gaming.data.GamingRunMode
import com.jarvis.assistant.gaming.data.MetricModuleId
import com.jarvis.assistant.gaming.data.OverlayPresentationMode
import com.jarvis.assistant.gaming.freeze.AppFreezeManager
import com.jarvis.assistant.gaming.freeze.FreezePolicy
import com.jarvis.assistant.gaming.hardware.HardwareTuningController
import com.jarvis.assistant.gaming.metrics.MetricsEngine
import com.jarvis.assistant.gaming.metrics.SessionLogger
import com.jarvis.assistant.gaming.overlay.FloatingPerformanceOverlay
import com.jarvis.assistant.gaming.overlay.GameGestureLockManager
import com.jarvis.assistant.gaming.overlay.ModeSwitchBannerOverlay
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import com.jarvis.assistant.gaming.thermal.SmartCoolingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Master orchestrator for ARKITAK's FrameX-powered Gaming Mode, Balanced Mode, Monitoring,
 * RAM Boost & Game Launch, DND Control, Selective Freeze, and Crash/Reboot Baseline Restoration.
 */
class GamingModeEngine(private val context: Context) {

    private val appContext = context.applicationContext
    private val prefsStore = GamingPreferencesStore.getInstance(appContext)
    private val repository = GamingRepository.getInstance(appContext)
    private val privilegeBridge = PrivilegeBridge.getInstance(appContext)
    private val metricsEngine = MetricsEngine.getInstance(appContext)
    private val sessionLogger = SessionLogger.getInstance(appContext)
    private val freezeManager = AppFreezeManager.getInstance(appContext)
    private val commandCenter = CommandExecutionCenter.getInstance(appContext)
    private val baselineStore = BaselineStore.getInstance(appContext)
    private val hardwareTuning = HardwareTuningController(appContext)
    private val overlay = FloatingPerformanceOverlay.getInstance(appContext)
    private val gestureLock = GameGestureLockManager.getInstance(appContext)

    private val opMutex = Mutex()

    data class ModeActivationReport(
        val success: Boolean,
        val mode: GamingRunMode,
        val targetGamePackage: String?,
        val targetGameName: String,
        val actionsDone: List<String>,
        val messageBn: String
    )

    fun startMonitor(
        targetedModules: Set<MetricModuleId> = emptySet(),
        presentationMode: OverlayPresentationMode? = null
    ): String {
        prefsStore.updateOverlayConfig { cfg ->
            cfg.copy(
                enabled = true,
                targetedModules = targetedModules,
                presentationMode = presentationMode ?: cfg.presentationMode
            )
        }
        metricsEngine.start()
        val overlayOk = overlay.startIfPermitted()
        ModeSwitchBannerOverlay.show(
            appContext,
            title = if (targetedModules.isEmpty()) "ARKITAK FULL MONITOR ON" else "TARGET MONITOR: ${targetedModules.joinToString { it.shortLabel }}",
            subtitle = if (overlayOk) "Live hardware overlay active" else "Background engine active (grant overlay permission for floating HUD)"
        )
        return if (targetedModules.isEmpty()) {
            if (overlayOk) "Full system monitor ও floating overlay চালু হয়েছে।"
            else "Monitoring engine চালু হয়েছে, তবে floating overlay দেখাতে Display Over Other Apps অনুমতি দিন।"
        } else {
            val names = targetedModules.joinToString(", ") { it.label }
            if (overlayOk) "শুধু $names মনিটরিং ওভারলে চালু হয়েছে। সব দেখতে 'full system monitor koro' বলুন।"
            else "শুধু $names মনিটরিং চালু হয়েছে।"
        }
    }

    fun stopMonitor(): String {
        overlay.stop()
        if (prefsStore.activeRunMode.value == GamingRunMode.OFF) {
            metricsEngine.stop()
        }
        return "Performance Monitor ও ওভারলে বন্ধ করা হয়েছে।"
    }

    suspend fun switchMode(
        targetMode: GamingRunMode,
        gamePackageOrQuery: String? = null,
        launchGameAfterBoost: Boolean = false
    ): ModeActivationReport = opMutex.withLock {
        withContext(Dispatchers.IO) {
            if (targetMode == GamingRunMode.OFF) {
                return@withContext deactivateInternal()
            }

            if (targetMode == GamingRunMode.COOLING) {
                prefsStore.setActiveRunMode(GamingRunMode.COOLING, prefsStore.activeGamePackage.value)
                overlay.startIfPermitted()
                val report = SmartCoolingEngine.runSmartCoolingPass(appContext, aggressive = false)
                ModeSwitchBannerOverlay.show(
                    appContext,
                    title = "SMART COOLING MODE",
                    subtitle = "Background load reduced · CPU/Battery monitored",
                    accentColorHex = "#34D399"
                )
                return@withContext ModeActivationReport(
                    success = true,
                    mode = GamingRunMode.COOLING,
                    targetGamePackage = prefsStore.activeGamePackage.value,
                    targetGameName = "System Cooling",
                    actionsDone = report.actionsTaken,
                    messageBn = report.adviceBn
                )
            }

            // GAMING or BALANCED mode
            val resolvedGame = resolveGamePackage(gamePackageOrQuery)
            val gamePkg = resolvedGame?.first ?: prefsStore.activeGamePackage.value
            val gameLabel = resolvedGame?.second ?: gamePkg?.let { labelOfPackage(it) } ?: "System Gaming Profile"
            val profile = gamePkg?.let { repository.getProfile(it) }

            val actions = mutableListOf<String>()
            val caps = privilegeBridge.refreshState()
            baselineStore.recordSessionBackend(caps.mode.key)

            val modeToApply = targetMode

            prefsStore.setActiveRunMode(modeToApply, gamePkg)
            metricsEngine.start()
            overlay.startIfPermitted()

            // Presentation preference from profile if available
            profile?.overlayPresentation?.let { presKey ->
                val pres = OverlayPresentationMode.entries.firstOrNull { it.key == presKey }
                if (pres != null) prefsStore.updateOverlayConfig { it.copy(presentationMode = pres) }
            }

            val uid = gamePkg?.let { uidOfPackage(it) } ?: -1
            val hz = profile?.targetRefreshRateHz ?: prefsStore.getTargetRefreshRateHz()
            val ctx = ResolveContext(packageName = gamePkg, uid = uid, refreshRateHz = hz)

            // 1. RAM Clean & Memory Boost
            if (profile?.cleanRamOnLaunch != false) {
                val freedCount = boostRamInternal(gamePkg)
                actions += "RAM cleaned across $freedCount background apps"
            }

            // 2. Apply allowlisted optimizations (skip fixed perf & refresh lock under Balanced unless profile requests)
            val plan = CommandPlanner.buildSessionPlan(
                includeThermalOverride = false, // NEVER auto-enable thermal override
                includeExperimentalFixedPerf = (modeToApply == GamingRunMode.GAMING && profile?.performanceGovernorBoost == true)
            )
            for (entry in plan) {
                if (modeToApply == GamingRunMode.BALANCED && entry.id in setOf("system.touch_response_speed", "fixed_performance_mode")) {
                    continue
                }
                val r = commandCenter.executeCommand(entry, ctx, confirmedExperimental = (entry.id == "fixed_performance_mode"))
                if (r.executed) actions += entry.title
            }

            // 3. Hardware governor if Root/Shizuku supports it
            if (caps.shizukuGranted || caps.rootAvailable) {
                val gov = if (modeToApply == GamingRunMode.GAMING) "performance" else "schedutil"
                val tuned = hardwareTuning.setAllCpuGovernors(gov)
                if (tuned > 0) actions += "CPU governor -> $gov ($tuned cluster)"
            }

            // 4. Selective Background App Freeze if profile specifies
            val freezeEvents = mutableListOf<String>()
            if (profile != null && profile.autoFreezeEnabled && profile.freezePackageList().isNotEmpty()) {
                val fr = freezeManager.freezePackages(
                    candidates = profile.freezePackageList(),
                    includePhoneOverride = profile.includePhoneFreezeOverride,
                    activeGamePackage = gamePkg
                )
                if (fr.frozenNow.isNotEmpty()) {
                    actions += "Frozen ${fr.frozenNow.size} background apps"
                    freezeEvents += "Froze: ${fr.frozenNow.joinToString()}"
                }
            }

            // 5. DND Control
            if (profile?.autoDnd != false && modeToApply == GamingRunMode.GAMING) {
                if (enableGamingDnd()) actions += "Gaming Do-Not-Disturb enabled"
            }

            // 6. Auto Gesture Lock if profile wants it
            if (profile?.autoGestureLock == true) {
                val (ok, _) = gestureLock.enableLock()
                if (ok) actions += "In-game gesture lock armed"
            }

            // 7. Record session
            if (!sessionLogger.isRecording.value) {
                sessionLogger.startSession(
                    gamePackage = gamePkg ?: "system",
                    gameName = gameLabel,
                    modeKey = modeToApply.key,
                    initialOperations = actions,
                    initialFreezeEvents = freezeEvents
                )
            } else {
                actions.forEach { sessionLogger.recordOperation(it) }
            }

            // 8. Optional launch after boost
            if (launchGameAfterBoost && !gamePkg.isNullOrBlank()) {
                val launched = launchPackage(gamePkg)
                if (launched) actions += "Launched $gameLabel"
            }

            val bannerTitle = if (modeToApply == GamingRunMode.GAMING) "GAMING MODE ACTIVE" else "BALANCED MODE ACTIVE"
            val bannerColor = if (modeToApply == GamingRunMode.GAMING) "#38BDF8" else "#A78BFA"
            ModeSwitchBannerOverlay.show(
                appContext,
                title = bannerTitle,
                subtitle = "$gameLabel · ${actions.size} optimizations applied",
                accentColorHex = bannerColor
            )

            repository.addLog(
                category = "GAMING",
                title = "${modeToApply.label} Activated ($gameLabel)",
                detail = actions.joinToString(" • ").ifBlank { "Monitoring & overlay active" },
                success = true,
                privilegeMode = caps.mode.key
            )

            val msgBn = "${modeToApply.bnLabel} চালু হয়েছে ($gameLabel)। ${actions.size}টি অপ্টিমাইজেশন সম্পন্ন।"
            ModeActivationReport(true, modeToApply, gamePkg, gameLabel, actions, msgBn)
        }
    }

    suspend fun boostRamAndLaunch(gameNameOrPkg: String?): ModeActivationReport =
        switchMode(GamingRunMode.GAMING, gameNameOrPkg, launchGameAfterBoost = true)

    suspend fun boostRamNow(): Int = withContext(Dispatchers.IO) {
        val cleaned = boostRamInternal(prefsStore.activeGamePackage.value)
        ModeSwitchBannerOverlay.show(
            appContext,
            title = "RAM CLEAN & BOOST COMPLETE",
            subtitle = "Cleared background processes across $cleaned app(s)",
            accentColorHex = "#10B981"
        )
        repository.addLog("GAMING", "RAM Clean & Boost", "Cleared $cleaned background app processes", true, privilegeBridge.currentMode.value.key)
        cleaned
    }

    suspend fun deactivateAll(): ModeActivationReport = opMutex.withLock {
        withContext(Dispatchers.IO) {
            deactivateInternal()
        }
    }

    private suspend fun deactivateInternal(): ModeActivationReport {
        val actions = mutableListOf<String>()
        val gamePkg = prefsStore.activeGamePackage.value

        // 1. Stop session logger and save KPIs
        val savedSession = sessionLogger.stopAndSaveSession()
        if (savedSession != null) {
            actions += "Saved session (${savedSession.gameName})"
        }

        // 2. Rollback system settings & command baselines
        val uid = gamePkg?.let { uidOfPackage(it) } ?: -1
        val rollback = commandCenter.rollbackAllCaptured(ResolveContext(gamePkg, uid))
        val rolledOk = rollback.count { it.executed }
        if (rolledOk > 0) actions += "Restored $rolledOk system baseline settings"

        // 3. Reset CPU governor back to balanced schedutil/default
        if (privilegeBridge.hasPrivilegedShell()) {
            if (hardwareTuning.resetCpuToDefault()) actions += "CPU governors reset to stock"
        }

        // 4. Unfreeze any frozen apps
        val frozen = repository.getCurrentlyFrozenApps()
        if (frozen.isNotEmpty()) {
            val unfreeze = freezeManager.unfreezePackages(frozen.map { it.packageName })
            actions += "Unfroze ${unfreeze.frozenNow.size} suspended app(s)"
        }

        // 5. Restore DND & Gesture Lock
        if (restoreDnd()) actions += "Restored Notification/DND filter"
        if (prefsStore.gestureLockActive.value) {
            gestureLock.disableLock()
            actions += "Unlocked game gestures"
        }

        prefsStore.setActiveRunMode(GamingRunMode.OFF, null)
        overlay.stop()
        metricsEngine.stop()

        ModeSwitchBannerOverlay.show(
            appContext,
            title = "GAMING MODE DEACTIVATED",
            subtitle = "Baselines & apps safely restored",
            accentColorHex = "#94A3B8"
        )

        repository.addLog(
            category = "RESTORE",
            title = "Gaming Mode Stopped & Restored",
            detail = actions.joinToString(" • ").ifBlank { "Clean exit" },
            success = true,
            privilegeMode = privilegeBridge.currentMode.value.key
        )

        return ModeActivationReport(
            success = true,
            mode = GamingRunMode.OFF,
            targetGamePackage = null,
            targetGameName = "Off",
            actionsDone = actions,
            messageBn = "গেমিং মোড বন্ধ হয়েছে এবং সব সিস্টেম সেটিংস ও ফ্রিজ করা অ্যাপ আগের অবস্থায় ফিরেছে।"
        )
    }

    /**
     * Crash/Reboot recovery coordinator adapted from FrameX `GamingRecoveryCoordinator.kt`.
     */
    suspend fun recoverAfterRebootIfNeeded() = withContext(Dispatchers.IO) {
        val hadBaselines = baselineStore.capturedIds().isNotEmpty()
        val hadActiveMode = prefsStore.activeRunMode.value != GamingRunMode.OFF
        val hadFrozen = repository.getCurrentlyFrozenApps().isNotEmpty()
        val hadThermalOverride = prefsStore.thermalOverrideEnabled.value
        val hadGestureLock = prefsStore.gestureLockActive.value

        if (!hadBaselines && !hadActiveMode && !hadFrozen && !hadThermalOverride && !hadGestureLock) return@withContext

        if (hadGestureLock) gestureLock.disableLock()
        if (hadThermalOverride) {
            privilegeBridge.exec("cmd thermalservice reset", 3_000L)
            prefsStore.setThermalOverrideActive(false)
        }
        if (hadBaselines) {
            commandCenter.rollbackAllCaptured(ResolveContext(prefsStore.activeGamePackage.value))
        }
        if (hadFrozen) {
            freezeManager.emergencyUnfreezeAll()
        }
        restoreDnd()
        prefsStore.setActiveRunMode(GamingRunMode.OFF, null)
        repository.addLog(
            category = "RESTORE",
            title = "Boot/Crash Session Recovery",
            detail = "Restored interrupted gaming state (baselines=$hadBaselines, frozen=$hadFrozen, thermalOverride=$hadThermalOverride)",
            success = true,
            privilegeMode = privilegeBridge.currentMode.value.key
        )
    }

    private suspend fun boostRamInternal(activeGamePkg: String?): Int {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val pm = appContext.packageManager
        val installed = pm.getInstalledApplications(0)
        var count = 0
        for (appInfo in installed) {
            val pkg = appInfo.packageName
            if (!FreezePolicy.canFreezePackage(
                    packageName = pkg,
                    selfPackage = appContext.packageName,
                    activeGamePackage = activeGamePkg
                )
            ) continue
            try {
                am.killBackgroundProcesses(pkg)
                count++
            } catch (_: Exception) {}
        }
        if (privilegeBridge.hasPrivilegedShell()) {
            try {
                privilegeBridge.exec("am trim-memory-all RUNNING_LOW", 3_000L)
            } catch (_: Exception) {}
        }
        return count
    }

    private fun enableGamingDnd(): Boolean {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        if (!nm.isNotificationPolicyAccessGranted) return false
        return try {
            val prev = nm.currentInterruptionFilter
            if (prev != NotificationManager.INTERRUPTION_FILTER_PRIORITY) {
                prefsStore.setDndPreviousFilter(prev)
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun restoreDnd(): Boolean {
        val prev = prefsStore.getDndPreviousFilter()
        if (prev < 0) return false
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        if (!nm.isNotificationPolicyAccessGranted) return false
        return try {
            nm.setInterruptionFilter(prev)
            prefsStore.setDndPreviousFilter(-1)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveGamePackage(query: String?): Pair<String, String>? {
        if (query.isNullOrBlank()) return null
        val pm = appContext.packageManager
        val q = query.trim().lowercase()
        val apps = pm.getInstalledApplications(0).filter { pm.getLaunchIntentForPackage(it.packageName) != null }
        val exactPkg = apps.firstOrNull { it.packageName.equals(q, ignoreCase = true) }
        if (exactPkg != null) return exactPkg.packageName to pm.getApplicationLabel(exactPkg).toString()
        val exactLabel = apps.firstOrNull { pm.getApplicationLabel(it).toString().equals(q, ignoreCase = true) }
        if (exactLabel != null) return exactLabel.packageName to pm.getApplicationLabel(exactLabel).toString()
        val partial = apps.firstOrNull { pm.getApplicationLabel(it).toString().lowercase().contains(q) }
        return partial?.let { it.packageName to pm.getApplicationLabel(it).toString() }
    }

    private fun launchPackage(pkg: String): Boolean = try {
        val i = appContext.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return false
        appContext.startActivity(i)
        true
    } catch (_: Exception) { false }

    private fun labelOfPackage(pkg: String): String = try {
        val pm = appContext.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    private fun uidOfPackage(pkg: String): Int = try {
        appContext.packageManager.getApplicationInfo(pkg, 0).uid
    } catch (_: Exception) { -1 }

    companion object {
        @Volatile
        private var instance: GamingModeEngine? = null

        fun getInstance(context: Context): GamingModeEngine =
            instance ?: synchronized(this) {
                instance ?: GamingModeEngine(context.applicationContext).also { instance = it }
            }
    }
}
