package com.jarvis.assistant.lifemonitor

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Fallback / Activity host for [GuardianBlockerView] with real-time blurred background (`FLAG_BLUR_BEHIND`),
 * translucent dark-navy glass overlay, animated Dragon & Hooded Guardian, and zero transition delay.
 * When AccessibilityService is active, [InstantBlockShieldOverlay] already covers the restricted app synchronously
 * before this Activity's first frame arrives.
 */
class FocusBlockerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BLOCKED_PKG = "blocked_pkg"
        const val EXTRA_BLOCKED_APP_LABEL = "blocked_app_label"
        const val EXTRA_FOCUS_MODE = "focus_mode"
        const val EXTRA_FOCUS_TITLE = "focus_title"
        const val EXTRA_BLOCK_REASON = "block_reason"
        const val EXTRA_END_MS = "focus_end_ms"
        const val EXTRA_INTERVENTION_ID = "intervention_id"
        const val EXTRA_SUB_ACTIVITY = "sub_activity"

        @Volatile
        private var currentActivity: FocusBlockerActivity? = null

        fun finishIfActiveFor(pkg: String? = null) {
            val act = currentActivity ?: return
            val target = act.intent?.getStringExtra(EXTRA_BLOCKED_PKG).orEmpty()
            if (pkg.isNullOrBlank() || target == pkg) {
                act.runOnUiThread { act.finish() }
            }
        }
    }

    private lateinit var guardianView: GuardianBlockerView
    private var lastSafeTop = 0
    private var lastSafeBottom = 0
    private var lastImeBottom = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        currentActivity = this
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        configureBlurredGlassWindow()

        guardianView = GuardianBlockerView(
            context = this,
            onReturnHome = { navigateSafelyHome() },
            onEmergencyDialer = { openEmergencyDialer() },
            onOverrideCompleted = { finish() }
        )
        setContentView(guardianView)
        applyEdgeToEdgeAndInsets()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!guardianView.onBackRequested()) {
                    navigateSafelyHome()
                }
            }
        })

        guardianView.bind(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        guardianView.bind(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySystemBarStyling()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        if (currentActivity === this) currentActivity = null
        guardianView.unbind()
        super.onDestroy()
    }

    private fun configureBlurredGlassWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.addFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        window.attributes = window.attributes.apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
                isFitInsetsIgnoringVisibility = true
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.BLACK
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.BLACK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
    }

    private fun applySystemBarStyling() {
        try {
            val ctrl = WindowInsetsControllerCompat(window, window.decorView)
            ctrl.isAppearanceLightStatusBars = false
            ctrl.isAppearanceLightNavigationBars = false
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } catch (_: Throwable) {
        }
    }

    private fun applyEdgeToEdgeAndInsets() {
        applySystemBarStyling()
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            if (safe.top != lastSafeTop || safe.bottom != lastSafeBottom || ime.bottom != lastImeBottom) {
                lastSafeTop = safe.top
                lastSafeBottom = safe.bottom
                lastImeBottom = ime.bottom
                guardianView.applySafeInsets(safe.top, safe.bottom, ime.bottom)
            }
            insets
        }
    }

    private fun navigateSafelyHome() {
        InstantBlockShieldOverlay.dismiss()
        try {
            startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
        } catch (_: Throwable) {
        }
        finish()
    }

    private fun openEmergencyDialer() {
        InstantBlockShieldOverlay.dismiss()
        try {
            startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }
    }
}
