package com.jarvis.assistant.panic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Full-bleed edge-to-edge pure black canvas with subtle corner crimson atmospheric sheen,
 * baked ONCE inside [onSizeChanged] into a half-resolution offscreen bitmap (`baseLayerBitmap`).
 *
 * Crisp neon top-left ribbons and bottom hooded figure + glowing red ring artwork are rendered
 * statically from the dedicated cropped drawables in [PanicScreenView] so steady-state CPU/GPU
 * animation load stays zero.
 */
class PanicBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var baseLayerBitmap: Bitmap? = null
    private val destRect = Rect()
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var lastW = 0
    private var lastH = 0

    fun startAnimation() {
        // Deliberately static (zero continuous ValueAnimator invalidations).
    }

    fun stopAnimation() {
        // Nothing running.
    }

    fun release() {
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
        if (base != null && !base.isRecycled) {
            canvas.drawBitmap(base, null, destRect, basePaint)
        }
    }

    /**
     * Pre-renders subtle crimson ambient washes once per view size at 0.5x resolution so edges
     * blend smoothly with pitch-black center contrast and near-0ms steady draw cost.
     */
    internal fun rebuildCachedBitmaps(w: Int, h: Int) {
        recycleBitmaps()
        val bw = (w / 2).coerceIn(180, 720)
        val bh = (h / 2).coerceIn(320, 1440)
        val sx = bw.toFloat()
        val sy = bh.toFloat()

        val base = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val baseCanvas = Canvas(base)
        drawAmbientRadialAuras(baseCanvas, sx, sy)
        baseLayerBitmap = base
    }

    private fun drawAmbientRadialAuras(canvas: Canvas, w: Float, h: Float) {
        val cornerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Subtle top-left corner atmospheric crimson wash behind the top-left ribbon artwork
        val tlRadius = w * 0.72f
        cornerGlowPaint.shader = RadialGradient(
            w * 0.04f,
            h * 0.04f,
            tlRadius,
            intArrayOf(
                Color.argb(85, 200, 12, 22),
                Color.argb(28, 130, 4, 14),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.04f, h * 0.04f, tlRadius, cornerGlowPaint)

        // Subtle bottom-right atmospheric crimson wash blending into the bottom artwork
        val brRadius = w * 0.65f
        cornerGlowPaint.shader = RadialGradient(
            w * 0.96f,
            h * 0.96f,
            brRadius,
            intArrayOf(
                Color.argb(72, 210, 14, 24),
                Color.argb(20, 120, 6, 12),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.96f, h * 0.96f, brRadius, cornerGlowPaint)
    }

    private fun recycleBitmaps() {
        baseLayerBitmap?.let { if (!it.isRecycled) it.recycle() }
        baseLayerBitmap = null
    }
}
