/*
 * Ported directly from AmniShield InteractiveScreenTimeDonut.kt
 * (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.atan2
import kotlin.math.hypot

data class DonutSegment(
    val id: String,
    val label: String,
    val durationFormatted: String,
    val percentage: Float,
    val color: Color
)

@Composable
fun InteractiveScreenTimeDonut(
    segments: List<DonutSegment>,
    totalTimeFormatted: String,
    selectedSegmentId: String? = null,
    onSegmentSelected: (String?) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var activeSelection by remember(selectedSegmentId) { mutableStateOf(selectedSegmentId) }
    val selectedSeg = segments.find { it.id == activeSelection }

    val displayLabel = selectedSeg?.label ?: "Total Screen Time"
    val displayTime = selectedSeg?.durationFormatted ?: totalTimeFormatted
    val displaySub = if (selectedSeg != null) {
        "${(selectedSeg.percentage * 100).toInt()}% of total"
    } else {
        "Tap chart to filter"
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(210.dp)
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(segments) {
                        detectTapGestures { offset ->
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val dx = offset.x - center.x
                            val dy = offset.y - center.y
                            val dist = hypot(dx, dy)
                            val radius = size.width / 2f
                            if (dist < radius * 0.45f) {
                                activeSelection = null
                                onSegmentSelected(null)
                                return@detectTapGestures
                            }
                            var angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                            angle = (angle + 90f + 360f) % 360f

                            var currentStart = 0f
                            var tappedSegment: String? = null
                            for (seg in segments) {
                                val sweep = seg.percentage * 360f
                                if (angle in currentStart..(currentStart + sweep)) {
                                    tappedSegment = seg.id
                                    break
                                }
                                currentStart += sweep
                            }
                            val newSel = if (activeSelection == tappedSegment) null else tappedSegment
                            activeSelection = newSel
                            onSegmentSelected(newSel)
                        }
                    }
            ) {
                val strokeWidth = 18.dp.toPx()
                val radius = (size.minDimension - strokeWidth) / 2f
                val topLeft = Offset((size.width - radius * 2) / 2f, (size.height - radius * 2) / 2f)
                val arcSize = Size(radius * 2, radius * 2)

                drawArc(
                    color = Color(0xFF1E293B).copy(alpha = 0.25f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                )

                var startAngle = -90f
                val gap = if (segments.size > 1) 4f else 0f
                segments.forEach { seg ->
                    val isSelected = seg.id == activeSelection
                    val sweepAngle = (seg.percentage * 360f - gap).coerceAtLeast(1f)
                    val arcStroke = if (isSelected) strokeWidth + 6.dp.toPx() else strokeWidth
                    drawArc(
                        color = seg.color,
                        startAngle = startAngle,
                        sweepAngle = sweepAngle,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = arcStroke, cap = StrokeCap.Round)
                    )
                    startAngle += seg.percentage * 360f
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.padding(20.dp)
            ) {
                Text(
                    text = displayLabel.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    letterSpacing = 1.sp,
                    maxLines = 1
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = displayTime,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    letterSpacing = (-0.5).sp
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = displaySub,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 11.sp
                )
            }
        }
    }
}
