package com.jarvis.assistant.util

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Full-screen mode: status bar and navigation bar hidden (they come back briefly with an edge swipe). */
object Immersive {
    fun apply(window: Window?) {
        if (window == null) return
        try {
            val decor = window.decorView
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val targetMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                val lp = window.attributes
                if (lp.layoutInDisplayCutoutMode != targetMode) {
                    lp.layoutInDisplayCutoutMode = targetMode
                    window.attributes = lp
                }
            }
            if (!decor.isAttachedToWindow) {
                decor.post { applyInsetsOnly(window) }
                return
            }
            applyInsetsOnly(window)
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("Immersive", e) }
    }

    private fun applyInsetsOnly(window: Window) {
        try {
            val decor = window.decorView
            if (!decor.isAttachedToWindow) return
            val controller = WindowInsetsControllerCompat(window, decor)
            if (controller.systemBarsBehavior != WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE) {
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            val rootInsets = ViewCompat.getRootWindowInsets(decor)
            val barsVisible = rootInsets == null || rootInsets.isVisible(WindowInsetsCompat.Type.systemBars())
            if (barsVisible) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("Immersive", e) }
    }

    /**
     * Real edge-to-edge: the content is drawn behind the (hidden) status bar and the camera cut-out, so no coloured
     * strip is left at the top. [backgroundColor] is also the window colour, so even a 1-pixel gap blends in.
     */
    fun fullBleed(window: Window?, backgroundColor: Int) {
        if (window == null) return
        try {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.setBackgroundDrawable(ColorDrawable(backgroundColor))
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("Immersive", e) }
        apply(window)
    }
}
