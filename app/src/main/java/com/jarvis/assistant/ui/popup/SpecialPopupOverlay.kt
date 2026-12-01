package com.jarvis.assistant.ui.popup

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import com.jarvis.assistant.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Floating [WindowManager] `TYPE_APPLICATION_OVERLAY` window for ARKITAK's self-designed
 * [SpecialPopupEngine] canvases. Floats cleanly over ANY app, Home screen, or ARKITAK itself
 * — just like the floating avatar overlay — without pulling the user out of their current screen.
 */
object SpecialPopupOverlay {

    private const val TAG = "SpecialPopupOverlay"
    private val mainHandler = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var rootWrapper: FrameLayout? = null
    private var canvasView: SpecialPopupCanvasView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var collectJob: Job? = null
    private var overlayScope: CoroutineScope? = null

    private var offsetX = 0
    private var offsetY = 0

    fun isShowing(): Boolean = rootWrapper != null

    fun showOrUpdate(ctx: Context): Boolean {
        val app = ctx.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(app)) {
            return false
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return attachOrUpdateOnMain(app)
        }
        mainHandler.post { attachOrUpdateOnMain(app) }
        return true
    }

    fun dismiss() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachOnMain()
        } else {
            mainHandler.post { detachOnMain() }
        }
    }

    private fun attachOrUpdateOnMain(app: Context): Boolean {
        val existingCanvas = canvasView
        if (existingCanvas != null && rootWrapper != null) {
            existingCanvas.renderState(SpecialPopupEngine.state.value)
            SpecialPopupEngine.setVisibleOnScreen(true)
            return true
        }

        val manager = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val dm = app.resources.displayMetrics
        val dp = { v: Int ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), dm).toInt()
        }

        val cardW = if (dm.widthPixels > 0) minOf((dm.widthPixels * 0.93f).toInt(), dp(600)) else dp(540)
        val cardH = if (dm.heightPixels > 0) minOf((dm.heightPixels * 0.80f).toInt(), dp(720)) else dp(620)

        val themedCtx = ContextThemeWrapper(app, R.style.Theme_Arkitak_Floating)
        val canvas = SpecialPopupCanvasView(
            context = themedCtx,
            onRequestClose = { dismiss() },
            onDragBy = { dx, dy -> dragOverlayBy(dx, dy, dm.widthPixels, dm.heightPixels) }
        )

        val wrapper = object : FrameLayout(themedCtx) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    SpecialPopupEngine.closePopup()
                    dismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            tag = "special_popup_overlay_root"
            addView(
                canvas,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        }

        val lp = WindowManager.LayoutParams(
            cardW,
            cardH,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            x = offsetX
            y = offsetY
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurBehindRadius = 42
            }
        }

        return try {
            manager.addView(wrapper, lp)
            wm = manager
            rootWrapper = wrapper
            canvasView = canvas
            layoutParams = lp
            SpecialPopupEngine.setVisibleOnScreen(true)
            canvas.renderState(SpecialPopupEngine.state.value)
            startCollectingState()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed attaching SpecialPopupOverlay: ${t.message}")
            detachOnMain()
            false
        }
    }

    private fun startCollectingState() {
        collectJob?.cancel()
        overlayScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        overlayScope = scope
        collectJob = scope.launch {
            SpecialPopupEngine.state.collect { state ->
                if (!state.isOpen && rootWrapper != null) {
                    detachOnMain()
                } else {
                    canvasView?.renderState(state)
                }
            }
        }
    }

    private fun dragOverlayBy(dx: Int, dy: Int, screenW: Int, screenH: Int) {
        val lp = layoutParams ?: return
        val v = rootWrapper ?: return
        val maxX = ((screenW - lp.width) / 2).coerceAtLeast(0) + (lp.width / 3)
        val maxY = ((screenH - lp.height) / 2).coerceAtLeast(0) + (lp.height / 3)
        lp.x = (lp.x + dx).coerceIn(-maxX, maxX)
        lp.y = (lp.y + dy).coerceIn(-maxY, maxY)
        offsetX = lp.x
        offsetY = lp.y
        runCatching { wm?.updateViewLayout(v, lp) }
    }

    private fun detachOnMain() {
        collectJob?.cancel()
        collectJob = null
        overlayScope?.cancel()
        overlayScope = null
        SpecialPopupEngine.setVisibleOnScreen(false)

        val canvas = canvasView
        val wrapper = rootWrapper
        val manager = wm
        canvasView = null
        rootWrapper = null
        layoutParams = null
        wm = null

        canvas?.destroyView()
        if (wrapper != null && manager != null) {
            val removed = runCatching { manager.removeViewImmediate(wrapper) }.isSuccess
            if (!removed) {
                runCatching { manager.removeView(wrapper) }
            }
        }
    }
}
