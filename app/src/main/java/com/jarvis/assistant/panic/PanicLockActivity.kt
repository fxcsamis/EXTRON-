package com.jarvis.assistant.panic

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Lock-screen-capable Activity displayed when Panic Mode is ARMED.
 *
 * Uses [setShowWhenLocked], [setTurnScreenOn], edge-to-edge under system bars & display cutouts,
 * so the owner PIN / Voice Disarm / Emergency Call screen appears cleanly over Android Keyguard.
 * Never intercepts Emergency Dialer or Phone UI.
 */
class PanicLockActivity : ComponentActivity() {

    private var screenView: PanicScreenView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!PanicController.isArmed(this)) {
            finish()
            return
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
        window.addFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SECURE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val view = PanicScreenView(this) {
            finishAndRemoveTaskSafely()
        }
        screenView = view
        setContentView(view.root)
        applySystemGestureExclusion(view.root)

        if (com.jarvis.assistant.admin.DeviceOwnerManager.suppressionMode(this) ==
            com.jarvis.assistant.admin.PanicSuppressionMode.LOCK_TASK &&
            !PanicController.isEmergencyWindowActive()
        ) {
            com.jarvis.assistant.admin.DeviceOwnerManager.enterLockTaskIfDeviceOwner(this)
        }
        applyEdgeToEdgeFullscreen()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Intentionally suppressed while Panic Mode is ARMED.
            }
        })

        lifecycleScope.launch {
            PanicController.armedFlow.collectLatest { armed ->
                if (!armed) {
                    finishAndRemoveTaskSafely()
                }
            }
        }

        lifecycleScope.launch {
            PanicController.emergencyActiveFlow.collectLatest { emergency ->
                if (emergency) {
                    finishAndRemoveTaskSafely()
                }
            }
        }
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (PanicController.isArmed(this) &&
            !PanicController.isEmergencyWindowActive() &&
            PanicPolicy.isSuppressedHardwareKey(event.keyCode)
        ) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyEdgeToEdgeFullscreen()
    }

    private fun applySystemGestureExclusion(target: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val edgePx = (48f * resources.displayMetrics.density).toInt().coerceAtLeast(64)
        val updateRects = { v: View ->
            val w = v.width
            val h = v.height
            if (w > 0 && h > 0) {
                ViewCompat.setSystemGestureExclusionRects(
                    v,
                    listOf(
                        Rect(0, 0, edgePx.coerceAtMost(w), h),
                        Rect((w - edgePx).coerceAtLeast(0), 0, w, h)
                    )
                )
            }
        }
        target.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> updateRects(v) }
        updateRects(target)
    }

    private fun applyEdgeToEdgeFullscreen() {
        try {
            val doHardLocked = com.jarvis.assistant.admin.DeviceOwnerManager.isDeviceOwnerApp(this) &&
                com.jarvis.assistant.admin.DeviceOwnerManager.isStatusBarDisabled(this)
            val ctrl = WindowInsetsControllerCompat(window, window.decorView)
            ctrl.isAppearanceLightStatusBars = false
            ctrl.isAppearanceLightNavigationBars = false
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            if (doHardLocked) {
                // With Device Owner setStatusBarDisabled(true) + LOCK_TASK_FEATURE_NONE, SystemUI already clears
                // status bar icons, disables nav bar Home/Recents, and blocks shade expansion. Keeping systemBars()
                // shown with transparent bars stops DisplayPolicy from triggering transient-bar reveal swipes AND
                // avoids Android's "Viewing full screen / GOT IT" ImmersiveModeConfirmation popup.
                ctrl.show(WindowInsetsCompat.Type.systemBars())
            } else {
                ctrl.hide(WindowInsetsCompat.Type.systemBars())
            }
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { v, insets ->
                val hardLockedNow = com.jarvis.assistant.admin.DeviceOwnerManager.isDeviceOwnerApp(this) &&
                    com.jarvis.assistant.admin.DeviceOwnerManager.isStatusBarDisabled(this)
                if (PanicController.isArmed()) {
                    val winCtrl = WindowInsetsControllerCompat(window, v)
                    if (hardLockedNow) {
                        if (!insets.isVisible(WindowInsetsCompat.Type.statusBars()) ||
                            !insets.isVisible(WindowInsetsCompat.Type.navigationBars())
                        ) {
                            winCtrl.show(WindowInsetsCompat.Type.systemBars())
                        }
                    } else {
                        winCtrl.hide(WindowInsetsCompat.Type.systemBars())
                    }
                }
                val safe = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                screenView?.applySafeAreaInsets(safe.top, safe.bottom, ime.bottom)
                WindowInsetsCompat.CONSUMED
            }
        } catch (_: Throwable) {}
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!PanicController.isArmed(this)) {
            finishAndRemoveTaskSafely()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        if (com.jarvis.assistant.admin.DeviceOwnerManager.suppressionMode(this) ==
            com.jarvis.assistant.admin.PanicSuppressionMode.LOCK_TASK &&
            !PanicController.isEmergencyWindowActive()
        ) {
            com.jarvis.assistant.admin.DeviceOwnerManager.enterLockTaskIfDeviceOwner(this)
        }
        applyEdgeToEdgeFullscreen()
    }

    override fun onResume() {
        super.onResume()
        if (!PanicController.isArmed(this)) {
            isActivityForeground = false
            finishAndRemoveTaskSafely()
            return
        }
        isActivityForeground = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        if (com.jarvis.assistant.admin.DeviceOwnerManager.suppressionMode(this) ==
            com.jarvis.assistant.admin.PanicSuppressionMode.LOCK_TASK &&
            !PanicController.isEmergencyWindowActive()
        ) {
            com.jarvis.assistant.admin.DeviceOwnerManager.enterLockTaskIfDeviceOwner(this)
        }
        applyEdgeToEdgeFullscreen()
    }

    override fun onPause() {
        isActivityForeground = false
        super.onPause()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (PanicController.isArmed(this) && !PanicController.isEmergencyWindowActive()) {
            launch(this)
        }
    }

    override fun onDestroy() {
        isActivityForeground = false
        com.jarvis.assistant.admin.DeviceOwnerManager.exitLockTaskSafely(this)
        screenView?.release()
        screenView = null
        super.onDestroy()
    }

    private fun finishAndRemoveTaskSafely() {
        isActivityForeground = false
        com.jarvis.assistant.admin.DeviceOwnerManager.exitLockTaskSafely(this)
        try {
            if (!isFinishing) finish()
        } catch (_: Throwable) {}
    }

    companion object {
        @Volatile
        var isActivityForeground: Boolean = false
            private set

        fun launch(ctx: Context) {
            val app = ctx.applicationContext
            if (!PanicController.isArmed(app) || PanicController.isEmergencyWindowActive()) return
            try {
                val i = Intent(app, PanicLockActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                }
                app.startActivity(i)
            } catch (_: Throwable) {}
        }
    }
}
