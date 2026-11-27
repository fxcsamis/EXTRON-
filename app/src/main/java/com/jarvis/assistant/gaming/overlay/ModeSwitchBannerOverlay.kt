package com.jarvis.assistant.gaming.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Displays a compact bottom-screen mini-animation HUD banner whenever Gaming Mode, Balanced Mode,
 * Smart Cooling, or RAM Clean & Boost activates/switches on display.
 */
object ModeSwitchBannerOverlay {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentBanner: View? = null
    private var dismissRunnable: Runnable? = null

    fun show(
        context: Context,
        title: String,
        subtitle: String,
        accentColorHex: String = "#38BDF8"
    ) {
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) return
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        mainHandler.post {
            dismissInternal(wm)
            try {
                val d = app.resources.displayMetrics.density
                val accent = runCatching { Color.parseColor(accentColorHex) }.getOrDefault(Color.CYAN)
                val container = LinearLayout(app).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((18 * d).toInt(), (11 * d).toInt(), (18 * d).toInt(), (11 * d).toInt())
                    background = GradientDrawable().apply {
                        setColor(Color.argb(232, 10, 14, 22))
                        cornerRadius = 26 * d
                        setStroke((1.5f * d).toInt(), accent)
                    }
                    elevation = 18 * d
                    alpha = 0f
                    translationY = 48 * d
                }

                val dot = View(app).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(accent)
                    }
                }
                container.addView(dot, LinearLayout.LayoutParams((10 * d).toInt(), (10 * d).toInt()).apply {
                    marginEnd = (10 * d).toInt()
                })

                val textCol = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
                textCol.addView(TextView(app).apply {
                    text = title
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                })
                textCol.addView(TextView(app).apply {
                    text = subtitle
                    textSize = 11f
                    setTextColor(Color.rgb(186, 200, 218))
                    maxLines = 1
                })
                container.addView(textCol)

                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = (36 * d).toInt()
                }

                wm.addView(container, lp)
                currentBanner = container

                container.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(260L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()

                val r = Runnable {
                    container.animate()
                        .alpha(0f)
                        .translationY(40 * d)
                        .setDuration(220L)
                        .withEndAction { dismissInternal(wm) }
                        .start()
                }
                dismissRunnable = r
                mainHandler.postDelayed(r, 2_500L)
            } catch (_: Exception) {
            }
        }
    }

    private fun dismissInternal(wm: WindowManager) {
        dismissRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissRunnable = null
        currentBanner?.let { v ->
            try { wm.removeView(v) } catch (_: Exception) {}
        }
        currentBanner = null
    }
}
