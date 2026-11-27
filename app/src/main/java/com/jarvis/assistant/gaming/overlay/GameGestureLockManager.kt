package com.jarvis.assistant.gaming.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRepository
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * In-Game Gesture Lock ("game locked kora dao"):
 * Attaches non-intrusive edge touch-guard strips along left/right/bottom screen edges
 * (where Android system Back/Home swipe gestures trigger) while leaving 94%+ of the
 * gameplay area untouched, PLUS a top-corner "HOLD 2s UNLOCK" pill and voice/chat unlock
 * support so the owner is never trapped.
 */
class GameGestureLockManager(private val context: Context) {

    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefsStore = GamingPreferencesStore.getInstance(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val edgeViews = mutableListOf<View>()
    private var unlockPill: FrameLayout? = null
    private var attached = false
    private var holdTriggered = false

    fun enableLock(): Pair<Boolean, String> {
        if (!Settings.canDrawOverlays(appContext)) {
            return false to "Overlay permission ('Display over other apps') is required for In-Game Gesture Lock."
        }
        prefsStore.setGestureLockActive(true)
        mainHandler.post { attachOverlaysInternal() }
        scope.launch {
            GamingRepository.getInstance(appContext).addLog(
                category = "GAMING",
                title = "Game Gesture Lock Enabled",
                detail = "System navigation edges locked against accidental swipes (Hold corner pill 2s or say 'unlock game' to unlock).",
                success = true,
                privilegeMode = PrivilegeBridge.getInstance(appContext).currentMode.value.key
            )
        }
        return true to "Game Gesture Lock চালু হয়েছে। Back/Home দুর্ঘটনাজনিত সোয়াইপ বন্ধ। আনলক করতে কোণার 'UNLOCK' বাটনে ২ সেকেন্ড চেপে ধরুন অথবা 'unlock game' বলুন।"
    }

    fun disableLock(): String {
        prefsStore.setGestureLockActive(false)
        mainHandler.post { detachOverlaysInternal() }
        scope.launch {
            GamingRepository.getInstance(appContext).addLog(
                category = "GAMING",
                title = "Game Gesture Lock Disabled",
                detail = "System navigation gestures unlocked.",
                success = true,
                privilegeMode = PrivilegeBridge.getInstance(appContext).currentMode.value.key
            )
        }
        return "Game Gesture Lock বন্ধ হয়েছে। এখন স্বাভাবিকভাবে Back/Home ব্যবহার করতে পারবেন।"
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlaysInternal() {
        if (attached || !Settings.canDrawOverlays(appContext)) return
        try {
            val dm = appContext.resources.displayMetrics
            val stripW = (18 * dm.density).toInt()
            val bottomH = (24 * dm.density).toInt()

            // Left edge anti-back-swipe guard
            val leftGuard = createEdgeGuard()
            val leftLp = baseOverlayLp(stripW, (dm.heightPixels * 0.6f).toInt(), Gravity.START or Gravity.CENTER_VERTICAL)
            windowManager.addView(leftGuard, leftLp)
            edgeViews += leftGuard

            // Right edge anti-back-swipe guard
            val rightGuard = createEdgeGuard()
            val rightLp = baseOverlayLp(stripW, (dm.heightPixels * 0.6f).toInt(), Gravity.END or Gravity.CENTER_VERTICAL)
            windowManager.addView(rightGuard, rightLp)
            edgeViews += rightGuard

            // Bottom center anti-home-swipe guard
            val bottomGuard = createEdgeGuard()
            val bottomLp = baseOverlayLp((dm.widthPixels * 0.62f).toInt(), bottomH, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            windowManager.addView(bottomGuard, bottomLp)
            edgeViews += bottomGuard

            // Safe Hold-2s Unlock Corner Pill
            val pill = FrameLayout(appContext).apply {
                val padH = (12 * dm.density).toInt()
                val padV = (7 * dm.density).toInt()
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    setColor(Color.argb(185, 16, 20, 28))
                    cornerRadius = 20 * dm.density
                    setStroke((1 * dm.density).toInt(), Color.argb(140, 244, 63, 94))
                }
                val label = TextView(appContext).apply {
                    text = "🔒 GAME LOCKED · HOLD 2s"
                    textSize = 10f
                    setTextColor(Color.rgb(248, 113, 113))
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    contentDescription = "Hold for 2 seconds to unlock game gestures"
                }
                addView(label)
                var unlockRunnable: Runnable? = null
                setOnTouchListener { _, ev ->
                    when (ev.action) {
                        MotionEvent.ACTION_DOWN -> {
                            holdTriggered = false
                            label.text = "⏳ HOLDING TO UNLOCK..."
                            val r = Runnable {
                                holdTriggered = true
                                disableLock()
                            }
                            unlockRunnable = r
                            mainHandler.postDelayed(r, 1_800L)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            unlockRunnable?.let { mainHandler.removeCallbacks(it) }
                            if (!holdTriggered) {
                                label.text = "🔒 GAME LOCKED · HOLD 2s"
                            }
                            true
                        }
                        else -> false
                    }
                }
            }
            val pillLp = baseOverlayLp(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                x = (12 * dm.density).toInt()
                y = (34 * dm.density).toInt()
            }
            windowManager.addView(pill, pillLp)
            unlockPill = pill
            attached = true
        } catch (_: Exception) {
            detachOverlaysInternal()
        }
    }

    private fun detachOverlaysInternal() {
        edgeViews.forEach { v ->
            try { windowManager.removeView(v) } catch (_: Exception) {}
        }
        edgeViews.clear()
        unlockPill?.let { v ->
            try { windowManager.removeView(v) } catch (_: Exception) {}
        }
        unlockPill = null
        attached = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createEdgeGuard(): View = View(appContext).apply {
        setBackgroundColor(Color.argb(28, 15, 23, 42))
        setOnTouchListener { _, _ -> true } // Absorbs accidental system gesture swipes along the edge
    }

    private fun baseOverlayLp(w: Int, h: Int, grav: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = grav }

    companion object {
        @Volatile
        private var instance: GameGestureLockManager? = null

        fun getInstance(context: Context): GameGestureLockManager =
            instance ?: synchronized(this) {
                instance ?: GameGestureLockManager(context.applicationContext).also { instance = it }
            }
    }
}
