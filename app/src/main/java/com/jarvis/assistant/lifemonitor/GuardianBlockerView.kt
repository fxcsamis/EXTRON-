package com.jarvis.assistant.lifemonitor

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import com.jarvis.assistant.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen, 100% solid opaque blocking shield displaying only the owner's custom ARKITAK
 * artwork with live 60fps crimson aura, pulse ring, and rising ember effects.
 * Hosted synchronously inside [InstantBlockShieldOverlay] and [FocusBlockerActivity].
 */
class GuardianBlockerView(
    context: Context,
    private val onReturnHome: () -> Unit = {},
    private val onEmergencyDialer: () -> Unit = {},
    private val onOverrideCompleted: () -> Unit = {}
) : FrameLayout(context) {

    private val artworkView: ImageView
    private val effectsView: CrimsonEnergyEffectView

    init {
        tag = "guardian_blocker_root"
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true

        // Solid pitch-black opaque background so the blocked app behind is 100% hidden.
        setBackgroundColor(Color.BLACK)

        // Atmospheric crimson energy aura behind the figure.
        effectsView = CrimsonEnergyEffectView(context).apply {
            tag = "blocker_effects_layer"
            isClickable = false
            isFocusable = false
        }

        // User's custom ARKITAK blocked artwork centered cleanly edge-to-edge on solid black.
        artworkView = ImageView(context).apply {
            tag = "blocker_arkitak_artwork"
            setImageResource(R.drawable.arkitak_app_blocked_bg)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = false
            contentDescription = context.getString(R.string.blocker_artwork_desc)
            isClickable = false
            isFocusable = false
        }

        addView(
            artworkView,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        addView(
            effectsView,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        effectsView.onPulseFrame = { pulse ->
            val scale = 1.0f + (0.018f * pulse)
            artworkView.scaleX = scale
            artworkView.scaleY = scale
        }
    }

    fun applySafeInsets(@Suppress("UNUSED_PARAMETER") topInset: Int, @Suppress("UNUSED_PARAMETER") bottomInset: Int, @Suppress("UNUSED_PARAMETER") imeBottom: Int) {
        // Intentionally edge-to-edge full screen with zero outer margins or cutouts exposed.
    }

    fun bind(@Suppress("UNUSED_PARAMETER") intent: Intent?) {
        effectsView.startEffectLoop()
    }

    fun unbind() {
        effectsView.stopEffectLoop()
    }

    fun onBackRequested(): Boolean = false

    override fun onTouchEvent(event: MotionEvent?): Boolean = true

    override fun onDetachedFromWindow() {
        effectsView.stopEffectLoop()
        super.onDetachedFromWindow()
    }

    /**
     * Hardware-accelerated crimson aura, pulsing energy ring, and rising ember sparks
     * layered subtly with the ARKITAK artwork.
     */
    private class CrimsonEnergyEffectView(context: Context) : View(context) {

        private val density = resources.displayMetrics.density
        private fun dp(v: Float): Float = v * density

        private var phase = 0f
        private var animator: ValueAnimator? = null
        var onPulseFrame: ((Float) -> Unit)? = null

        private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val emberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private data class Ember(
            val xFrac: Float,
            val ySeed: Float,
            val speed: Float,
            val radiusDp: Float,
            val driftDp: Float,
            val phaseOffset: Float
        )

        private val embers = listOf(
            Ember(0.14f, 0.85f, 0.72f, 2.2f, 12f, 0.2f),
            Ember(0.24f, 0.62f, 0.96f, 1.9f, 9f, 1.1f),
            Ember(0.37f, 0.92f, 0.68f, 2.5f, 14f, 2.0f),
            Ember(0.49f, 0.48f, 0.88f, 1.8f, 10f, 3.3f),
            Ember(0.61f, 0.77f, 0.80f, 2.6f, 13f, 4.1f),
            Ember(0.73f, 0.54f, 1.05f, 1.9f, 9f, 5.0f),
            Ember(0.84f, 0.88f, 0.74f, 2.3f, 11f, 2.6f),
            Ember(0.19f, 0.30f, 0.90f, 1.7f, 8f, 4.7f),
            Ember(0.54f, 0.22f, 0.82f, 2.1f, 11f, 1.6f),
            Ember(0.79f, 0.34f, 0.98f, 2.0f, 10f, 5.6f),
            Ember(0.31f, 0.70f, 1.12f, 1.6f, 12f, 0.9f),
            Ember(0.67f, 0.16f, 0.76f, 2.2f, 10f, 3.8f)
        )

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            startEffectLoop()
        }

        override fun onDetachedFromWindow() {
            stopEffectLoop()
            super.onDetachedFromWindow()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == VISIBLE && isAttachedToWindow) {
                startEffectLoop()
            } else {
                stopEffectLoop()
            }
        }

        fun startEffectLoop() {
            if (animator?.isRunning == true) return
            animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
                duration = 5600L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    phase = anim.animatedValue as Float
                    val pulse = 0.5f + 0.5f * sin(phase)
                    onPulseFrame?.invoke(pulse)
                    invalidate()
                }
                start()
            }
        }

        fun stopEffectLoop() {
            animator?.cancel()
            animator = null
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 4f || h <= 4f) return

            val cx = w * 0.5f
            val cy = h * 0.38f
            val pulse = 0.5f + 0.5f * sin(phase)

            // 1. Subtle crimson radial aura glow pulsing over the guardian centerpiece
            val auraR = maxOf(w, h) * 0.44f
            auraPaint.shader = RadialGradient(
                cx, cy, auraR,
                intArrayOf(
                    Color.argb((42 + 28 * pulse).toInt(), 255, 28, 48),
                    Color.argb((22 + 16 * pulse).toInt(), 200, 10, 28),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, auraR, auraPaint)

            // 2. Expanding crimson shockwave pulse ring
            val waveFrac = (phase / (2.0 * PI).toFloat())
            val waveR = minOf(w, h) * (0.20f + 0.42f * waveFrac)
            val waveAlpha = ((1f - waveFrac) * 85f).toInt().coerceIn(0, 95)
            if (waveAlpha > 2) {
                ringPaint.color = Color.argb(waveAlpha, 255, 45, 65)
                ringPaint.strokeWidth = dp(2.2f)
                canvas.drawCircle(cx, cy, waveR, ringPaint)
            }

            // 3. Soft crimson border aura around screen perimeter
            val edgeAlpha = (28 + 26 * pulse).toInt().coerceIn(12, 70)
            ringPaint.color = Color.argb(edgeAlpha, 239, 35, 60)
            ringPaint.strokeWidth = dp(3.0f)
            canvas.drawRect(dp(1.5f), dp(1.5f), w - dp(1.5f), h - dp(1.5f), ringPaint)

            // 4. Rising crimson/ember particles across the screen
            val norm = waveFrac
            for (e in embers) {
                val yProg = (e.ySeed - norm * e.speed).let { v ->
                    var m = v % 1f
                    if (m < 0f) m += 1f
                    m
                }
                val py = yProg * h
                val px = e.xFrac * w + sin(phase * 1.3f + e.phaseOffset) * dp(e.driftDp)
                val fade = sin(yProg * PI).toFloat().coerceIn(0f, 1f)
                val alpha = (195f * fade * (0.65f + 0.35f * pulse)).toInt().coerceIn(10, 235)
                emberPaint.color = Color.argb(alpha, 255, (64 + 60 * fade).toInt(), 72)
                canvas.drawCircle(px, py, dp(e.radiusDp), emberPaint)
            }
        }
    }
}
