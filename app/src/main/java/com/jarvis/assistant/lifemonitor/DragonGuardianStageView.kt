package com.jarvis.assistant.lifemonitor

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import com.jarvis.assistant.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Hardware-accelerated Guardian centerpiece combining the faceless hooded ARKITAK figure
 * with a native 60fps glowing cyan dragon energy coil, flowing aura ribbons, drifting particles,
 * and a futuristic electric-blue glass lock shield.
 */
class DragonGuardianStageView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val guardianBitmap: Bitmap? by lazy {
        runCatching {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            BitmapFactory.decodeResource(resources, R.drawable.arkitak_guardian_hooded, opts)
        }.getOrNull()
    }

    private var phase = 0f
    private var animator: ValueAnimator? = null

    private val bgGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ribbonOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val ribbonMidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val ribbonCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dragonFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dragonStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shieldFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val shieldBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val lockPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val coilPath1 = Path()
    private val coilPath2 = Path()
    private val dragonHeadPath = Path()
    private val shieldPath = Path()
    private val guardianRect = RectF()
    private val lockRect = RectF()

    private data class Ember(
        val xFrac: Float,
        val ySeed: Float,
        val speed: Float,
        val radiusDp: Float,
        val driftAmp: Float,
        val phaseOffset: Float
    )

    private val embers = listOf(
        Ember(0.18f, 0.72f, 0.85f, 2.2f, 12f, 0.4f),
        Ember(0.28f, 0.45f, 1.15f, 1.8f, 9f, 1.3f),
        Ember(0.41f, 0.85f, 0.72f, 2.5f, 14f, 2.2f),
        Ember(0.57f, 0.25f, 1.05f, 1.9f, 10f, 3.1f),
        Ember(0.69f, 0.64f, 0.90f, 2.6f, 13f, 4.0f),
        Ember(0.81f, 0.50f, 1.25f, 1.7f, 8f, 5.2f),
        Ember(0.75f, 0.20f, 0.80f, 2.4f, 11f, 2.7f),
        Ember(0.33f, 0.18f, 0.95f, 1.6f, 9f, 4.8f),
        Ember(0.62f, 0.88f, 1.10f, 2.1f, 12f, 1.8f),
        Ember(0.48f, 0.56f, 0.78f, 2.0f, 10f, 5.7f)
    )

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAuraAnimation()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            startAuraAnimation()
        } else {
            animator?.cancel()
            animator = null
        }
    }

    private fun startAuraAnimation() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 6400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                phase = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val cx = w * 0.5f
        val heroCenterY = h * 0.45f
        val pulse = 0.5f + 0.5f * sin(phase)
        val floatY = sin(phase * 1.0f) * dp(4.5f)

        // 1. Deep atmospheric cyan/royal-blue radial aura behind the dragon & guardian
        val haloRadius = maxOf(w, h) * 0.56f
        bgGlowPaint.shader = RadialGradient(
            cx,
            heroCenterY * 0.92f,
            haloRadius,
            intArrayOf(
                Color.argb((125 + (30 * pulse)).toInt(), 14, 165, 233),
                Color.argb(85, 16, 78, 210),
                Color.argb(24, 5, 28, 76),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.38f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, heroCenterY * 0.92f, haloRadius, bgGlowPaint)

        // 2. Coiled Dragon Energy Ribbons sweeping behind the hooded figure
        drawDragonAuraCoils(canvas, w, h, cx, heroCenterY, pulse)

        // 3. Stylized Cyan Dragon Silhouette cresting upper-right behind guardian's shoulder
        drawDragonCrest(canvas, w, h, cx, heroCenterY, pulse)

        // 4. Floating Hooded Guardian Sprite
        val bmp = guardianBitmap
        if (bmp != null && !bmp.isRecycled) {
            val targetH = (h * 0.82f).coerceAtMost(w * 1.12f)
            val aspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
            val drawW = targetH * aspect
            val top = (h * 0.05f) + floatY
            guardianRect.set(cx - drawW * 0.5f, top, cx + drawW * 0.5f, top + targetH)
            canvas.drawBitmap(bmp, null, guardianRect, bitmapPaint)
        }

        // 5. Hand-projected pulsing shield-core halo + Glowing Cyan Lock Shield Emblem
        val shieldCx = cx
        val shieldCy = h * 0.78f
        drawGuardianShieldEmblem(canvas, shieldCx, shieldCy, minOf(w, h) * 0.145f, pulse)

        // 6. Luminous rising cyan embers in foreground
        drawParticles(canvas, w, h, pulse)
    }

    private fun drawDragonAuraCoils(
        canvas: Canvas,
        w: Float,
        h: Float,
        cx: Float,
        cy: Float,
        pulse: Float
    ) {
        val wave = sin(phase) * dp(10f)
        val wave2 = cos(phase * 1.5f) * dp(8f)

        coilPath1.reset()
        coilPath1.moveTo(w * 0.08f, cy + h * 0.18f + wave)
        coilPath1.cubicTo(
            w * 0.02f, cy - h * 0.16f,
            w * 0.34f, cy - h * 0.36f + wave2,
            w * 0.68f, cy - h * 0.25f
        )
        coilPath1.cubicTo(
            w * 0.96f, cy - h * 0.12f,
            w * 0.93f, cy + h * 0.24f - wave,
            w * 0.60f, cy + h * 0.32f
        )

        coilPath2.reset()
        coilPath2.moveTo(w * 0.14f, cy + h * 0.04f - wave2)
        coilPath2.cubicTo(
            w * 0.28f, cy + h * 0.34f,
            w * 0.76f, cy + h * 0.30f + wave,
            w * 0.89f, cy + h * 0.02f
        )

        val paths = listOf(coilPath1, coilPath2)
        for (p in paths) {
            ribbonOuterPaint.color = Color.argb((75 + (25 * pulse)).toInt(), 10, 132, 255)
            ribbonOuterPaint.strokeWidth = dp(18f)
            canvas.drawPath(p, ribbonOuterPaint)

            ribbonMidPaint.color = Color.argb((145 + (35 * pulse)).toInt(), 34, 211, 238)
            ribbonMidPaint.strokeWidth = dp(7.5f)
            canvas.drawPath(p, ribbonMidPaint)

            ribbonCorePaint.color = Color.argb(235, 196, 248, 255)
            ribbonCorePaint.strokeWidth = dp(2.4f)
            canvas.drawPath(p, ribbonCorePaint)
        }
    }

    private fun drawDragonCrest(
        canvas: Canvas,
        w: Float,
        h: Float,
        cx: Float,
        cy: Float,
        pulse: Float
    ) {
        val driftX = sin(phase * 0.8f) * dp(4f)
        val driftY = cos(phase * 0.8f) * dp(5f)
        val dx = cx + w * 0.21f + driftX
        val dy = cy - h * 0.23f + driftY
        val sc = minOf(w, h) * 0.21f

        // Stylized angular dragon profile + swept horns & jaw behind upper-right hood
        dragonHeadPath.reset()
        // Sweeping neck & upper crest
        dragonHeadPath.moveTo(dx - sc * 0.62f, dy + sc * 0.62f)
        dragonHeadPath.cubicTo(
            dx - sc * 0.30f, dy - sc * 0.05f,
            dx - sc * 0.10f, dy - sc * 0.38f,
            dx + sc * 0.34f, dy - sc * 0.56f
        )
        // Crown horn tip
        dragonHeadPath.lineTo(dx + sc * 0.16f, dy - sc * 0.18f)
        // Secondary swept horn
        dragonHeadPath.lineTo(dx + sc * 0.58f, dy - sc * 0.42f)
        dragonHeadPath.lineTo(dx + sc * 0.36f, dy - sc * 0.06f)
        // Snout ridge & upper fang
        dragonHeadPath.lineTo(dx + sc * 0.72f, dy + sc * 0.08f)
        dragonHeadPath.lineTo(dx + sc * 0.52f, dy + sc * 0.18f)
        // Open jaw interior
        dragonHeadPath.lineTo(dx + sc * 0.24f, dy + sc * 0.12f)
        dragonHeadPath.lineTo(dx + sc * 0.48f, dy + sc * 0.34f)
        dragonHeadPath.lineTo(dx + sc * 0.14f, dy + sc * 0.30f)
        dragonHeadPath.cubicTo(
            dx - sc * 0.05f, dy + sc * 0.36f,
            dx - sc * 0.28f, dy + sc * 0.62f,
            dx - sc * 0.50f, dy + sc * 0.90f
        )
        dragonHeadPath.close()

        dragonFillPaint.shader = LinearGradient(
            dx - sc * 0.5f, dy - sc * 0.5f,
            dx + sc * 0.7f, dy + sc * 0.7f,
            intArrayOf(
                Color.argb(180, 12, 74, 180),
                Color.argb(215, 6, 182, 240),
                Color.argb(120, 4, 34, 88)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(dragonHeadPath, dragonFillPaint)

        dragonStrokePaint.color = Color.argb((180 + 55 * pulse).toInt(), 125, 249, 255)
        dragonStrokePaint.strokeWidth = dp(2.1f)
        canvas.drawPath(dragonHeadPath, dragonStrokePaint)

        // Glowing dragon eye slit
        val eyeX = dx + sc * 0.28f
        val eyeY = dy - sc * 0.03f
        bgGlowPaint.shader = RadialGradient(
            eyeX, eyeY, dp(14f),
            intArrayOf(Color.argb(245, 224, 255, 255), Color.argb(130, 34, 211, 238), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(eyeX, eyeY, dp(14f), bgGlowPaint)
        particlePaint.color = Color.WHITE
        canvas.drawCircle(eyeX, eyeY, dp(2.4f), particlePaint)
    }

    private fun drawGuardianShieldEmblem(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        pulse: Float
    ) {
        // Neon energy halo behind the shield
        val outerR = radius * (1.75f + 0.14f * pulse)
        bgGlowPaint.shader = RadialGradient(
            cx, cy, outerR,
            intArrayOf(
                Color.argb((170 + 40 * pulse).toInt(), 34, 211, 238),
                Color.argb(90, 14, 116, 244),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, outerR, bgGlowPaint)

        val topY = cy - radius * 0.92f
        val bottomY = cy + radius * 0.98f
        val leftX = cx - radius * 0.84f
        val rightX = cx + radius * 0.84f

        shieldPath.reset()
        shieldPath.moveTo(cx, topY)
        shieldPath.lineTo(rightX, cy - radius * 0.56f)
        shieldPath.cubicTo(
            rightX, cy + radius * 0.24f,
            cx + radius * 0.48f, cy + radius * 0.72f,
            cx, bottomY
        )
        shieldPath.cubicTo(
            cx - radius * 0.48f, cy + radius * 0.72f,
            leftX, cy + radius * 0.24f,
            leftX, cy - radius * 0.56f
        )
        shieldPath.close()

        shieldFillPaint.shader = LinearGradient(
            cx, topY, cx, bottomY,
            intArrayOf(
                Color.argb(228, 12, 54, 124),
                Color.argb(236, 4, 24, 64),
                Color.argb(242, 7, 38, 96)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(shieldPath, shieldFillPaint)

        shieldBorderPaint.color = Color.argb(125, 34, 211, 238)
        shieldBorderPaint.strokeWidth = dp(5f)
        canvas.drawPath(shieldPath, shieldBorderPaint)

        shieldBorderPaint.color = Color.argb(245, 165, 243, 255)
        shieldBorderPaint.strokeWidth = dp(2.0f)
        canvas.drawPath(shieldPath, shieldBorderPaint)

        // Crisp padlock glyph inside the shield
        val bodyW = radius * 0.68f
        val bodyH = radius * 0.52f
        val bodyTop = cy - radius * 0.08f
        lockRect.set(cx - bodyW * 0.5f, bodyTop, cx + bodyW * 0.5f, bodyTop + bodyH)

        lockPaint.style = Paint.Style.STROKE
        lockPaint.strokeWidth = dp(3.0f)
        lockPaint.color = Color.argb(245, 196, 248, 255)
        val shackleR = bodyW * 0.30f
        canvas.drawArc(
            cx - shackleR,
            bodyTop - shackleR * 1.45f,
            cx + shackleR,
            bodyTop + shackleR * 0.55f,
            180f,
            180f,
            false,
            lockPaint
        )

        lockPaint.style = Paint.Style.FILL
        lockPaint.shader = LinearGradient(
            cx, lockRect.top, cx, lockRect.bottom,
            Color.parseColor("#E0F9FF"),
            Color.parseColor("#38BDF8"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(lockRect, dp(4f), dp(4f), lockPaint)
        lockPaint.shader = null

        lockPaint.color = Color.parseColor("#041634")
        canvas.drawCircle(cx, bodyTop + bodyH * 0.44f, dp(3.0f), lockPaint)
        canvas.drawRoundRect(
            cx - dp(1.5f),
            bodyTop + bodyH * 0.44f,
            cx + dp(1.5f),
            bodyTop + bodyH * 0.78f,
            dp(1.2f),
            dp(1.2f),
            lockPaint
        )
    }

    private fun drawParticles(canvas: Canvas, w: Float, h: Float, pulse: Float) {
        val norm = phase / (2.0 * PI).toFloat()
        for (e in embers) {
            val yProgress = (e.ySeed - norm * e.speed).let { v ->
                var mod = v % 1f
                if (mod < 0f) mod += 1f
                mod
            }
            val py = yProgress * h
            val px = e.xFrac * w + sin(phase * 1.4f + e.phaseOffset) * dp(e.driftAmp)
            val edgeFade = sin(yProgress * PI).toFloat().coerceIn(0f, 1f)
            val alpha = (180f * edgeFade * (0.7f + 0.3f * pulse)).toInt().coerceIn(15, 225)
            particlePaint.color = Color.argb(alpha, 125, 249, 255)
            canvas.drawCircle(px, py, dp(e.radiusDp), particlePaint)
        }
    }
}
