package com.jarvis.assistant.panic

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.roundToInt

/**
 * Full-bleed edge-to-edge black canvas with top-left & bottom-right curved neon-red light trails
 * and a soft pulsing corner/bottom radial aura matching the ARKITAK lock screen reference.
 *
 * Performance architecture:
 * - Pre-bakes the expensive radial gradients, blurred outer halos, and sharp curved Bezier paths
 *   ONCE inside [onSizeChanged] into two offscreen bitmaps (`baseLayerBitmap` & `pulseGlowBitmap`).
 * - During continuous display, the 5.2s [ValueAnimator] only updates [pulsePaint] alpha (`0.58..1.0`),
 *   performing zero per-frame Path, Shader, or BlurMaskFilter work on the UI/render thread.
 */
class PanicBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var baseLayerBitmap: Bitmap? = null
    private var pulseGlowBitmap: Bitmap? = null
    private val destRect = Rect()
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        alpha = 200
    }

    private var pulseAnimator: ValueAnimator? = null
    private var lastW = 0
    private var lastH = 0

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimation()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    fun startAnimation() {
        if (!ValueAnimator.areAnimatorsEnabled() ||
            "robolectric".equals(android.os.Build.FINGERPRINT, ignoreCase = true)
        ) {
            stopAnimation()
            pulsePaint.alpha = 215
            invalidate()
            return
        }
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ValueAnimator.ofFloat(0.58f, 1.0f).apply {
            duration = 5_200L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                pulsePaint.alpha = (f * 255f).roundToInt().coerceIn(0, 255)
                invalidate()
            }
            start()
        }
    }

    fun stopAnimation() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    fun release() {
        stopAnimation()
        recycleBitmaps()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (w != lastW || h != lastH || baseLayerBitmap == null) {
            lastW = w
            lastH = h
            destRect.set(0, 0, w, h)
            rebuildCachedBitmaps(w, h)
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val base = baseLayerBitmap
        val glow = pulseGlowBitmap
        if (base != null && !base.isRecycled) {
            canvas.drawBitmap(base, null, destRect, basePaint)
        }
        if (glow != null && !glow.isRecycled) {
            canvas.drawBitmap(glow, null, destRect, pulsePaint)
        }
    }

    /**
     * Builds pre-rendered static + pulse glow layers at half resolution (0.5x) so blurred crimson
     * ribbons and corner radial auras blend smoothly with ~75% less memory bandwidth than full-res
     * blurs and zero per-frame shader/path work.
     */
    internal fun rebuildCachedBitmaps(w: Int, h: Int) {
        recycleBitmaps()
        val bw = (w / 2).coerceIn(180, 720)
        val bh = (h / 2).coerceIn(320, 1440)
        val sx = bw.toFloat()
        val sy = bh.toFloat()

        val base = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val baseCanvas = Canvas(base)
        drawCornerTrailsAndGrid(baseCanvas, sx, sy, crispPass = true)
        baseLayerBitmap = base

        val glow = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val glowCanvas = Canvas(glow)
        drawAmbientRadialAuras(glowCanvas, sx, sy)
        drawCornerTrailsAndGrid(glowCanvas, sx, sy, crispPass = false)
        pulseGlowBitmap = glow
    }

    private fun drawAmbientRadialAuras(canvas: Canvas, w: Float, h: Float) {
        val cornerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Top-left atmospheric crimson wash
        val tlRadius = w * 0.95f
        cornerGlowPaint.shader = RadialGradient(
            w * 0.06f,
            h * 0.05f,
            tlRadius,
            intArrayOf(
                Color.argb(128, 220, 14, 24),
                Color.argb(58, 165, 8, 18),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.06f, h * 0.05f, tlRadius, cornerGlowPaint)

        // Right-middle subtle red edge reflection (visible in reference right margin)
        val mrRadius = w * 0.55f
        cornerGlowPaint.shader = RadialGradient(
            w * 1.02f,
            h * 0.52f,
            mrRadius,
            intArrayOf(
                Color.argb(80, 210, 12, 22),
                Color.argb(26, 140, 6, 12),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 1.02f, h * 0.52f, mrRadius, cornerGlowPaint)

        // Bottom-right corner crimson wash
        val brRadius = w * 0.95f
        cornerGlowPaint.shader = RadialGradient(
            w * 0.94f,
            h * 0.94f,
            brRadius,
            intArrayOf(
                Color.argb(132, 235, 18, 28),
                Color.argb(58, 155, 8, 16),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.94f, h * 0.94f, brRadius, cornerGlowPaint)

        // Soft bottom-center aura behind the hooded ARKITAK figure so red energy blends seamlessly
        val figRadius = w * 0.85f
        cornerGlowPaint.shader = RadialGradient(
            w * 0.5f,
            h * 0.82f,
            figRadius,
            intArrayOf(
                Color.argb(72, 200, 14, 24),
                Color.argb(24, 120, 6, 14),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.5f, h * 0.82f, figRadius, cornerGlowPaint)
    }

    private fun drawCornerTrailsAndGrid(canvas: Canvas, w: Float, h: Float, crispPass: Boolean) {
        val paths = buildRibbonPaths(w, h)
        val strokeScale = (w / 360f).coerceAtLeast(0.6f)

        if (!crispPass) {
            val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = 14f * strokeScale
                color = Color.argb(135, 255, 24, 34)
                maskFilter = BlurMaskFilter(12f * strokeScale, BlurMaskFilter.Blur.NORMAL)
            }
            val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = 5.5f * strokeScale
                color = Color.argb(190, 255, 58, 64)
                maskFilter = BlurMaskFilter(3.5f * strokeScale, BlurMaskFilter.Blur.NORMAL)
            }
            for (p in paths) {
                canvas.drawPath(p, haloPaint)
                canvas.drawPath(p, midGlowPaint)
            }
        } else {
            val darkRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = 5.0f * strokeScale
                color = Color.argb(110, 140, 0, 10)
            }
            val neonCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = 1.8f * strokeScale
                color = Color.argb(235, 255, 92, 92)
            }
            for (p in paths) {
                canvas.drawPath(p, darkRimPaint)
                canvas.drawPath(p, neonCorePaint)
            }
        }
    }

    private fun buildRibbonPaths(w: Float, h: Float): List<Path> {
        // Top-left sweeping arcs matching reference screenshot
        val tlOuter = Path().apply {
            moveTo(-w * 0.08f, h * 0.16f)
            cubicTo(w * 0.12f, h * 0.14f, w * 0.22f, h * 0.07f, w * 0.28f, -h * 0.02f)
        }
        val tlInner = Path().apply {
            moveTo(-w * 0.05f, h * 0.25f)
            cubicTo(w * 0.18f, h * 0.21f, w * 0.30f, h * 0.09f, w * 0.45f, -h * 0.02f)
        }

        // Bottom-right sweeping arcs matching reference screenshot
        val brOuter = Path().apply {
            moveTo(w * 0.46f, h * 1.02f)
            cubicTo(w * 0.64f, h * 0.90f, w * 0.80f, h * 0.87f, w * 1.08f, h * 0.81f)
        }
        val brInner = Path().apply {
            moveTo(w * 0.68f, h * 1.02f)
            cubicTo(w * 0.82f, h * 0.92f, w * 0.92f, h * 0.90f, w * 1.08f, h * 0.88f)
        }

        return listOf(tlOuter, tlInner, brOuter, brInner)
    }

    private fun recycleBitmaps() {
        baseLayerBitmap?.let { if (!it.isRecycled) it.recycle() }
        baseLayerBitmap = null
        pulseGlowBitmap?.let { if (!it.isRecycled) it.recycle() }
        pulseGlowBitmap = null
    }
}
