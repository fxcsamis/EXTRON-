package com.jarvis.assistant.gaming.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import java.util.Locale

/**
 * Custom Canvas chart for ARKITAK Live Telemetry & Gaming Session History graphs.
 * Plots synchronized series (e.g. FPS, CPU%, Temperature °C) cleanly without external heavy webviews.
 */
class PerformanceChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Series(
        val label: String,
        val color: Int,
        val values: List<Float>,
        val maxScale: Float = 100f
    )

    private var seriesList: List<Series> = emptyList()
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 148, 163, 184)
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(203, 213, 225)
        textSize = 26f
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 15, 23, 42)
    }
    private val linePath = Path()

    fun setSeries(series: List<Series>) {
        seriesList = series
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padL = 18f
        val padR = 18f
        val padT = 44f
        val padB = 20f

        canvas.drawRoundRect(0f, 0f, w, h, 24f, 24f, bgPaint)

        val plotW = (w - padL - padR).coerceAtLeast(10f)
        val plotH = (h - padT - padB).coerceAtLeast(10f)

        // Draw 3 horizontal guide lines
        for (i in 0..2) {
            val y = padT + (plotH * i / 2f)
            canvas.drawLine(padL, y, w - padR, y, gridPaint)
        }

        if (seriesList.isEmpty() || seriesList.all { it.values.isEmpty() }) {
            canvas.drawText("Waiting for telemetry samples...", padL + 12f, h / 2f, textPaint)
            return
        }

        // Draw legend top
        var legendX = padL
        for (s in seriesList) {
            val lastVal = s.values.lastOrNull() ?: 0f
            val txt = "${s.label}: ${String.format(Locale.US, "%.1f", lastVal)}"
            textPaint.color = s.color
            canvas.drawText(txt, legendX, 30f, textPaint)
            legendX += textPaint.measureText(txt) + 28f
        }

        // Plot paths
        for (s in seriesList) {
            val pts = s.values
            if (pts.size < 2) continue
            val maxV = s.maxScale.coerceAtLeast(pts.maxOrNull() ?: 1f).coerceAtLeast(1f)
            linePaint.color = s.color
            linePath.reset()
            pts.forEachIndexed { idx, v ->
                val x = padL + (plotW * idx / (pts.size - 1).coerceAtLeast(1))
                val normY = (v / maxV).coerceIn(0f, 1f)
                val y = padT + plotH * (1f - normY)
                if (idx == 0) linePath.moveTo(x, y) else linePath.lineTo(x, y)
            }
            canvas.drawPath(linePath, linePaint)
        }
    }
}
