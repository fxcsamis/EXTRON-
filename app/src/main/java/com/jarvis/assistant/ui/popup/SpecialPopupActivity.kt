package com.jarvis.assistant.ui.popup

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/**
 * Activity fallback host for [SpecialPopupEngine] when system overlay permission is unavailable.
 * Shares the exact same Cyber-Glass HUD [SpecialPopupCanvasView] as [SpecialPopupOverlay].
 */
class SpecialPopupActivity : ComponentActivity() {

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context.applicationContext, SpecialPopupActivity::class.java)
    }

    private lateinit var canvasView: SpecialPopupCanvasView
    private var hasRenderedHtml = false

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val lp = attributes
            lp.dimAmount = 0.64f
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                lp.blurBehindRadius = 48
            }
            attributes = lp
        }

        setContentView(buildUi())
        observeEngineState()
    }

    override fun onResume() {
        super.onResume()
        SpecialPopupEngine.setVisibleOnScreen(true)
    }

    override fun onPause() {
        super.onPause()
        SpecialPopupEngine.setVisibleOnScreen(false)
    }

    override fun onDestroy() {
        SpecialPopupEngine.setVisibleOnScreen(false)
        if (isFinishing) {
            SpecialPopupEngine.closePopup()
        }
        if (::canvasView.isInitialized) {
            canvasView.destroyView()
        }
        super.onDestroy()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi(): View {
        val rootScrim = FrameLayout(this).apply {
            tag = "special_popup_scrim"
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#66020817"))
            setOnClickListener {
                SpecialPopupEngine.closePopup()
                finish()
            }
        }

        val dm = resources.displayMetrics
        val cardWidth = if (dm.widthPixels > 0) {
            minOf((dm.widthPixels * 0.93f).toInt(), dp(600))
        } else {
            dp(540)
        }
        val maxCardHeight = if (dm.heightPixels > 0) {
            (dm.heightPixels * 0.85f).toInt()
        } else {
            dp(680)
        }

        canvasView = SpecialPopupCanvasView(
            context = this,
            onRequestClose = { finish() },
            onDragBy = null
        )

        rootScrim.addView(
            canvasView,
            FrameLayout.LayoutParams(cardWidth, maxCardHeight, Gravity.CENTER)
        )

        ViewCompat.setOnApplyWindowInsetsListener(rootScrim) { v, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        return rootScrim
    }

    private fun observeEngineState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SpecialPopupEngine.state.collect { state ->
                    if (!state.isOpen && hasRenderedHtml) {
                        finish()
                        return@collect
                    }
                    if (state.rawHtml.isNotBlank()) {
                        hasRenderedHtml = true
                    }
                    canvasView.renderState(state)
                }
            }
        }
    }
}
