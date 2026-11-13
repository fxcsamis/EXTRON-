package com.jarvis.assistant.util

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Full-screen mode: status bar and navigation bar hidden (they come back briefly with an edge swipe). */
object Immersive {
    fun apply(window: Window?) {
        if (window == null) return
        try {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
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
