package com.jarvis.assistant.lifemonitor

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * Synchronous, zero-latency WindowManager shield anchored strictly over a restricted app
 * inside [AccessibilityService] (`TYPE_ACCESSIBILITY_OVERLAY`) or `TYPE_APPLICATION_OVERLAY`.
 *
 * Scoped purely to the blocked app:
 * - Race-free [attachGeneration] prevents queued attaches from resurrecting the overlay after [dismiss].
 * - Tracks every attached view and removes it unconditionally on detach so no orphan window can get stuck.
 * - Live foreground watchdog + Accessibility exit detection auto-dismisses immediately on Home/Launcher,
 *   Recents, Lock Screen, Screen-Off, ARKITAK, or any non-blocked app switch.
 */
object InstantBlockShieldOverlay {

    private const val TAG = "InstantBlockShield"
    private const val WATCHDOG_INTERVAL_MS = 200L
    private const val RETURN_HOME_SUPPRESS_MS = 1800L

    data class ForegroundSnapshot(
        val topAppPackage: String = "",
        val activeRootPackage: String = "",
        val isScreenLockedOrOff: Boolean = false,
        val isHomeOrLauncher: Boolean = false,
        val isSystemUiOrRecents: Boolean = false
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val attachGeneration = AtomicLong(0L)
    private val trackedViews = Collections.synchronizedSet(LinkedHashSet<GuardianBlockerView>())

    @Volatile
    private var attachedView: GuardianBlockerView? = null

    @Volatile
    private var attachedWindowManager: WindowManager? = null

    @Volatile
    private var attachedAppContext: Context? = null

    @Volatile
    private var activeBlockedPackage: String = ""

    @Volatile
    private var goHomeAction: (() -> Unit)? = null

    @Volatile
    private var returningHomeFromPkg: String = ""

    @Volatile
    private var returningHomeUntilElapsedMs: Long = 0L

    /** Test/Service hook that supplies the active non-overlay foreground window state. */
    @Volatile
    var foregroundSnapshotProvider: ((Context) -> ForegroundSnapshot?)? = null

    /** Optional hook invoked when blocking overlay attaches while media is playing (testable in Robolectric). */
    @Volatile
    var mediaPauseHookForTest: ((Context) -> Unit)? = null

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            val v = attachedView ?: return
            val pkg = activeBlockedPackage
            val ctx = attachedAppContext ?: v.context.applicationContext
            if (pkg.isBlank()) {
                detachAllOnMain()
                return
            }
            if (isDeviceLockedOrScreenOff(ctx)) {
                detachAllOnMain()
                return
            }
            if (!FocusAndDisciplineController.isPackageBlockedNow(ctx, pkg)) {
                detachAllOnMain()
                return
            }
            val snap = runCatching { foregroundSnapshotProvider?.invoke(ctx) }.getOrNull()
            if (snap != null && shouldDismissForForegroundSnapshot(ctx, pkg, snap)) {
                detachAllOnMain()
                return
            }
            if (attachedView != null) {
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    fun shouldDismissForForegroundSnapshot(
        ctx: Context,
        activeShieldPkg: String,
        snap: ForegroundSnapshot
    ): Boolean {
        if (snap.isScreenLockedOrOff || snap.isHomeOrLauncher || snap.isSystemUiOrRecents) {
            return true
        }
        val topApp = snap.topAppPackage.trim()
        if (topApp.isNotBlank() && topApp != activeShieldPkg) {
            // Left the blocked app (e.g. returned to ARKITAK or another non-blocked app)
            if (!FocusAndDisciplineController.isPackageBlockedNow(ctx, topApp)) {
                return true
            }
        }
        return false
    }

    fun isDeviceLockedOrScreenOff(ctx: Context): Boolean {
        val pm = runCatching { ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
        if (pm != null && !pm.isInteractive) return true
        val km = runCatching { ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager }.getOrNull()
        if (km != null && km.isKeyguardLocked) return true
        return false
    }

    fun suppressTransientEventsForPackage(pkg: String, durationMs: Long = RETURN_HOME_SUPPRESS_MS) {
        if (pkg.isBlank()) return
        returningHomeFromPkg = pkg
        returningHomeUntilElapsedMs = SystemClock.elapsedRealtime() + durationMs.coerceAtLeast(250L)
    }

    fun shouldIgnoreTransientEvent(pkg: String, isContentOrScroll: Boolean): Boolean {
        if (!isContentOrScroll || returningHomeFromPkg.isBlank()) return false
        val now = SystemClock.elapsedRealtime()
        if (now > returningHomeUntilElapsedMs) {
            returningHomeFromPkg = ""
            returningHomeUntilElapsedMs = 0L
            return false
        }
        return pkg == returningHomeFromPkg
    }

    fun clearReturningHomeSuppressIfLeft(pkg: String) {
        if (returningHomeFromPkg.isNotBlank() && pkg.isNotBlank() && pkg != returningHomeFromPkg) {
            returningHomeFromPkg = ""
            returningHomeUntilElapsedMs = 0L
        }
    }

    fun isShowing(pkg: String? = null): Boolean {
        val v = attachedView ?: return false
        if (activeBlockedPackage.isBlank()) return false
        if (!v.isAttachedToWindow && trackedViews.isEmpty()) return false
        return pkg.isNullOrBlank() || activeBlockedPackage == pkg
    }

    fun currentBlockedPackage(): String = if (isShowing()) activeBlockedPackage else ""

    fun showOrUpdateSynchronously(
        ctx: Context,
        pkg: String,
        appLabel: String,
        mode: String,
        title: String,
        reason: String,
        endMs: Long,
        interventionId: String,
        subActivity: String,
        onPerformHome: (() -> Unit)? = null
    ): Boolean {
        if (pkg.isBlank()) return false
        if (isDeviceLockedOrScreenOff(ctx)) return false

        if (onPerformHome != null) {
            goHomeAction = onPerformHome
        }
        val intent = Intent().apply {
            putExtra(FocusBlockerActivity.EXTRA_BLOCKED_PKG, pkg)
            putExtra(FocusBlockerActivity.EXTRA_BLOCKED_APP_LABEL, appLabel)
            putExtra(FocusBlockerActivity.EXTRA_FOCUS_MODE, mode)
            putExtra(FocusBlockerActivity.EXTRA_FOCUS_TITLE, title)
            putExtra(FocusBlockerActivity.EXTRA_BLOCK_REASON, reason)
            putExtra(FocusBlockerActivity.EXTRA_END_MS, endMs)
            putExtra(FocusBlockerActivity.EXTRA_INTERVENTION_ID, interventionId)
            putExtra(FocusBlockerActivity.EXTRA_SUB_ACTIVITY, subActivity)
        }

        val gen = attachGeneration.get()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return attachOrUpdateOnMain(ctx, pkg, intent, gen)
        }
        mainHandler.post { attachOrUpdateOnMain(ctx, pkg, intent, gen) }
        return true
    }

    fun dismiss(onlyIfPackageMatches: String? = null) {
        val cur = activeBlockedPackage
        if (!onlyIfPackageMatches.isNullOrBlank() && cur.isNotBlank() && cur != onlyIfPackageMatches) {
            return
        }
        attachGeneration.incrementAndGet()
        activeBlockedPackage = ""
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachAllOnMain()
        } else {
            mainHandler.postAtFrontOfQueue { detachAllOnMain() }
        }
    }

    private fun attachOrUpdateOnMain(
        ctx: Context,
        pkg: String,
        intent: Intent,
        expectedGen: Long
    ): Boolean {
        if (expectedGen != attachGeneration.get()) {
            return false
        }
        if (isDeviceLockedOrScreenOff(ctx)) {
            return false
        }
        if (!FocusAndDisciplineController.isPackageBlockedNow(ctx.applicationContext, pkg)) {
            return false
        }
        val currentSnap = runCatching { foregroundSnapshotProvider?.invoke(ctx.applicationContext) }.getOrNull()
        if (currentSnap != null && shouldDismissForForegroundSnapshot(ctx.applicationContext, pkg, currentSnap)) {
            return false
        }

        val existing = attachedView
        if (existing != null) {
            if (activeBlockedPackage != pkg) {
                activeBlockedPackage = pkg
                existing.bind(intent)
                pauseBackgroundMediaIfPlaying(ctx)
            }
            scheduleWatchdogOnMain()
            return true
        }

        val isAccessibilityCtx = ctx is AccessibilityService
        val canUseAppOverlay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(ctx)
        } else {
            true
        }
        if (!isAccessibilityCtx && !canUseAppOverlay) {
            return false
        }

        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val windowType = when {
            isAccessibilityCtx -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }

        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            flags,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.FILL
            x = 0
            y = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
                isFitInsetsIgnoringVisibility = true
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val shieldView = GuardianBlockerView(
            context = ctx,
            onReturnHome = { navigateHomeAndHide(ctx) },
            onEmergencyDialer = { openDialerAndHide(ctx) },
            onOverrideCompleted = { dismiss() }
        ).apply {
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    if (!onBackRequested()) {
                        navigateHomeAndHide(ctx)
                    }
                    true
                } else {
                    false
                }
            }
        }

        return try {
            wm.addView(shieldView, lp)
            attachedView = shieldView
            trackedViews.add(shieldView)
            attachedWindowManager = wm
            attachedAppContext = ctx.applicationContext
            activeBlockedPackage = pkg
            shieldView.bind(intent)
            shieldView.requestFocus()
            pauseBackgroundMediaIfPlaying(ctx)
            scheduleWatchdogOnMain()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "InstantBlockShield attach failed ($windowType): ${t.message}")
            detachAllOnMain()
            false
        }
    }

    private fun scheduleWatchdogOnMain() {
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    @Volatile
    private var activeAudioFocusRequest: android.media.AudioFocusRequest? = null

    private fun pauseBackgroundMediaIfPlaying(ctx: Context) {
        mediaPauseHookForTest?.let { hook ->
            runCatching { hook(ctx) }
            return
        }
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (activeAudioFocusRequest == null) {
                    val attrs = android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    val req = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener { }
                        .build()
                    if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        activeAudioFocusRequest = req
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
            if (am.isMusicActive) {
                val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)
                val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)
                am.dispatchMediaKeyEvent(down)
                am.dispatchMediaKeyEvent(up)
            }
        }
    }

    private fun releaseAudioFocus(ctx: Context?) {
        val req = activeAudioFocusRequest
        activeAudioFocusRequest = null
        val c = ctx ?: return
        runCatching {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req != null) {
                am.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    private fun navigateHomeAndHide(ctx: Context) {
        val exitingPkg = activeBlockedPackage
        attachGeneration.incrementAndGet()
        if (exitingPkg.isNotBlank()) {
            suppressTransientEventsForPackage(exitingPkg, RETURN_HOME_SUPPRESS_MS)
        }
        detachAllOnMain()
        val homeCb = goHomeAction
        if (homeCb != null) {
            runCatching { homeCb() }
        } else {
            runCatching {
                ctx.startActivity(
                    Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                )
            }
        }
    }

    private fun openDialerAndHide(ctx: Context) {
        val exitingPkg = activeBlockedPackage
        attachGeneration.incrementAndGet()
        if (exitingPkg.isNotBlank()) {
            suppressTransientEventsForPackage(exitingPkg, RETURN_HOME_SUPPRESS_MS)
        }
        detachAllOnMain()
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun detachAllOnMain() {
        mainHandler.removeCallbacks(watchdogRunnable)
        val primaryView = attachedView
        val wm = attachedWindowManager
        val ctx = attachedAppContext
        attachedView = null
        attachedWindowManager = null
        attachedAppContext = null
        activeBlockedPackage = ""
        releaseAudioFocus(ctx)

        val toRemove = LinkedHashSet<GuardianBlockerView>()
        synchronized(trackedViews) {
            toRemove.addAll(trackedViews)
            trackedViews.clear()
        }
        if (primaryView != null) {
            toRemove.add(primaryView)
        }

        for (view in toRemove) {
            runCatching { view.unbind() }
            if (wm != null) {
                val removedImmediate = runCatching { wm.removeViewImmediate(view) }.isSuccess
                if (!removedImmediate) {
                    runCatching { wm.removeView(view) }
                }
            }
        }
    }
}
