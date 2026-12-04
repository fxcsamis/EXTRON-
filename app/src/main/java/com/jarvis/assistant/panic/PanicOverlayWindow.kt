package com.jarvis.assistant.panic

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.view.ViewCompat

/**
 * Full-screen `TYPE_APPLICATION_OVERLAY` barrier shown over unlocked apps while Panic Mode is ARMED
 * (when SYSTEM_ALERT_WINDOW is granted).
 *
 * CRITICAL SAFETY GUARANTEE & HONEST LIMITS:
 * - Covers full screen edge-to-edge including display cutouts and system bars (`LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES`,
 *   `FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS`), though Android `com.android.systemui` renders at higher Z-order
 *   so SystemUI status-bar/QS swipe touches still require Device Owner `setStatusBarDisabled` or Accessibility dismissal.
 * - Immediately suspends/removes itself via [suspendForEmergency] whenever the user taps Emergency Call
 *   or an OS dialer/telecom screen enters the foreground, so emergency calling is NEVER obscured or blocked.
 * - Keeps Back button suppressed inside the focusable container; never claims to suppress hardware power key.
 */
object PanicOverlayWindow {

    private const val TAG = "PanicOverlayWindow"
    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var rootFrame: FrameLayout? = null
    private var screenView: PanicScreenView? = null
    @Volatile
    private var suspendedForEmergency = false

    fun isShowing(): Boolean = rootFrame != null

    fun show(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            if (!PanicController.isArmed(app) || PanicController.isEmergencyWindowActive() || suspendedForEmergency) {
                return@post
            }
            if (!Settings.canDrawOverlays(app)) {
                return@post
            }
            if (rootFrame != null) return@post

            try {
                val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val content = PanicScreenView(app) { dismiss() }
                val wrapper = object : FrameLayout(app) {
                    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                        if (PanicController.isArmed(app) &&
                            !PanicController.isEmergencyWindowActive() &&
                            PanicPolicy.isSuppressedHardwareKey(event.keyCode)
                        ) {
                            return true
                        }
                        return super.dispatchKeyEvent(event)
                    }
                }.apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                }
                wrapper.addView(
                    content.root,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_SECURE or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.FILL
                    x = 0
                    y = 0
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fitInsetsTypes = 0
                        isFitInsetsIgnoringVisibility = true
                    }
                    softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                }

                manager.addView(wrapper, params)
                wrapper.requestFocus()
                applySystemGestureExclusion(wrapper)
                hideOverlaySystemBars(wrapper, content)
                wm = manager
                rootFrame = wrapper
                screenView = content
            } catch (e: Throwable) {
                Log.w(TAG, "Failed attaching panic overlay: ${e.message}")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun hideOverlaySystemBars(view: View, content: PanicScreenView) {
        try {
            val ctx = view.context
            val doHardLocked = com.jarvis.assistant.admin.DeviceOwnerManager.isDeviceOwnerApp(ctx) &&
                com.jarvis.assistant.admin.DeviceOwnerManager.isStatusBarDisabled(ctx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                view.windowInsetsController?.apply {
                    systemBarsBehavior = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        WindowInsetsController.BEHAVIOR_DEFAULT
                    } else {
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    }
                    setSystemBarsAppearance(
                        0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    )
                    if (doHardLocked) {
                        show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    } else {
                        hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    }
                }
                view.setOnApplyWindowInsetsListener { v, insets ->
                    val hardLockedNow = com.jarvis.assistant.admin.DeviceOwnerManager.isDeviceOwnerApp(v.context) &&
                        com.jarvis.assistant.admin.DeviceOwnerManager.isStatusBarDisabled(v.context)
                    if (PanicController.isArmed(v.context)) {
                        if (hardLockedNow) {
                            if (!insets.isVisible(WindowInsets.Type.statusBars()) ||
                                !insets.isVisible(WindowInsets.Type.navigationBars())
                            ) {
                                v.windowInsetsController?.show(
                                    WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
                                )
                            }
                        } else {
                            v.windowInsetsController?.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                        }
                    }
                    val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    val ime = insets.getInsets(WindowInsets.Type.ime())
                    content.applySafeAreaInsets(safe.top, safe.bottom, ime.bottom)
                    WindowInsets.CONSUMED
                }
            } else if (!doHardLocked) {
                view.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_FULLSCREEN
                    )
            }
        } catch (_: Throwable) {}
    }

    private fun applySystemGestureExclusion(view: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val edgePx = (48f * view.resources.displayMetrics.density).toInt().coerceAtLeast(64)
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
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> updateRects(v) }
        updateRects(view)
    }

    fun suspendForEmergency() {
        suspendedForEmergency = true
        removeViewNow()
    }

    fun resumeAfterEmergency(ctx: Context) {
        suspendedForEmergency = false
        if (PanicController.isArmed(ctx) && !PanicController.isEmergencyWindowActive()) {
            show(ctx)
        }
    }

    fun dismiss() {
        suspendedForEmergency = false
        removeViewNow()
    }

    private fun removeViewNow() {
        main.post {
            val view = rootFrame ?: return@post
            rootFrame = null
            try {
                wm?.removeViewImmediate(view)
            } catch (_: Throwable) {
                try { wm?.removeView(view) } catch (_: Throwable) {}
            }
            screenView?.release()
            screenView = null
        }
    }
}
