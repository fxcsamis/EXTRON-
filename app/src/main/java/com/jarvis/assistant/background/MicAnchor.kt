package com.jarvis.assistant.background

import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * A 1x1, nearly invisible overlay window kept while the listening service runs.
 *
 * Why: Android 14+ only lets an app start a microphone foreground service when the app is in an "eligible
 * state", and having a visible window is one such state. After Android kills the app and the service restarts
 * in the background, the avatar window is not there yet, so the mic start was refused. Adding this window
 * BEFORE the mic start (and retrying once after it) gives the service that visible window.
 * It does not take touches or focus. Needs "Display over other apps".
 * Not verified on a real phone: if Android does not count it, MicRecovery's notification is the fallback.
 */
object MicAnchor {
    private const val TAG = "MicAnchor"
    private var view: View? = null

    /** Main thread only. */
    fun show(c: Context) {
        if (SilentTaskPolicy.isOverlaySuppressed()) return
        if (view != null) return
        val app = c.applicationContext
        if (!Settings.canDrawOverlays(app)) return
        try {
            val v = View(app).apply { setBackgroundColor(0x01000000) } // alpha 1/255: drawn, but invisible to the eye
            val lp = WindowManager.LayoutParams(
                1, 1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            (app.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(v, lp)
            view = v
        } catch (e: Exception) {
            Log.w(TAG, "could not add anchor window: ${e.message}")
        }
    }

    fun hide(c: Context) {
        val v = view ?: return
        view = null
        try { (c.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("MicAnchor", e) }
    }
}
