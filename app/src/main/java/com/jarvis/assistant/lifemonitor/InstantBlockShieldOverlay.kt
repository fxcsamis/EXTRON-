package com.jarvis.assistant.lifemonitor

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Synchronous, zero-latency WindowManager shield anchored directly over any restricted app
 * inside [AccessibilityService] (`TYPE_ACCESSIBILITY_OVERLAY`) or `TYPE_APPLICATION_OVERLAY`.
 *
 * Eliminates the 150-450ms Activity transition gap where a blocked app's UI used to remain briefly visible
 * and clickable after launch or Recent Apps switching.
 */
object InstantBlockShieldOverlay {

    private const val TAG = "InstantBlockShield"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var attachedView: GuardianBlockerView? = null

    @Volatile
    private var attachedWindowManager: WindowManager? = null

    @Volatile
    private var activeBlockedPackage: String = ""

    @Volatile
    private var goHomeAction: (() -> Unit)? = null

    @Volatile
    private var returningHomeFromPkg: String = ""

    @Volatile
    private var returningHomeUntilElapsedMs: Long = 0L

    fun shouldIgnoreTransientEvent(pkg: String, isContentOrScroll: Boolean): Boolean {
        if (!isContentOrScroll || returningHomeFromPkg.isBlank()) return false
        val now = android.os.SystemClock.elapsedRealtime()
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
        if (!v.isAttachedToWindow) return false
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

        if (Looper.myLooper() == Looper.getMainLooper()) {
            return attachOrUpdateOnMain(ctx, pkg, intent)
        }
        mainHandler.post { attachOrUpdateOnMain(ctx, pkg, intent) }
        return true
    }

    fun dismiss(onlyIfPackageMatches: String? = null) {
        if (!onlyIfPackageMatches.isNullOrBlank() && activeBlockedPackage != onlyIfPackageMatches) {
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachOnMain()
        } else {
            mainHandler.post { detachOnMain() }
        }
    }

    private fun attachOrUpdateOnMain(ctx: Context, pkg: String, intent: Intent): Boolean {
        val existing = attachedView
        if (existing != null && existing.isAttachedToWindow) {
            if (activeBlockedPackage != pkg) {
                activeBlockedPackage = pkg
                existing.bind(intent)
            }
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

        @Suppress("DEPRECATION")
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_DIM_BEHIND or
            WindowManager.LayoutParams.FLAG_BLUR_BEHIND or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            dimAmount = 0.70f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurBehindRadius = 96
            }
        }

        val shieldView = GuardianBlockerView(
            context = ctx,
            onReturnHome = { navigateHomeAndHide(ctx) },
            onEmergencyDialer = { openDialerAndHide(ctx) },
            onOverrideCompleted = { detachOnMain() }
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
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                val safe = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                applySafeInsets(safe.top, safe.bottom, ime.bottom)
                insets
            }
        }

        return try {
            wm.addView(shieldView, lp)
            attachedView = shieldView
            attachedWindowManager = wm
            activeBlockedPackage = pkg
            shieldView.bind(intent)
            shieldView.requestFocus()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "InstantBlockShield attach failed ($windowType): ${t.message}")
            detachOnMain()
            false
        }
    }

    private fun navigateHomeAndHide(ctx: Context) {
        val exitingPkg = activeBlockedPackage
        if (exitingPkg.isNotBlank()) {
            returningHomeFromPkg = exitingPkg
            returningHomeUntilElapsedMs = android.os.SystemClock.elapsedRealtime() + 450L
        }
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
        mainHandler.postDelayed({ detachOnMain() }, 180L)
    }

    private fun openDialerAndHide(ctx: Context) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        detachOnMain()
    }

    private fun detachOnMain() {
        val view = attachedView
        val wm = attachedWindowManager
        attachedView = null
        attachedWindowManager = null
        activeBlockedPackage = ""
        if (view != null) {
            runCatching { view.unbind() }
            if (wm != null && view.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(view) }
            }
        }
    }
}
