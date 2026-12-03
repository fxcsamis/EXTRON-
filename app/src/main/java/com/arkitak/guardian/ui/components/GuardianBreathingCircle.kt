/*
 * Ported directly from AmniShield AmniSpaceBreathingCircle.kt
 * (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Mindful Breathing Animation Component ported from AmniShield's AmniSpaceBreathingCircle.
 * Renders an expanding/contracting breathing circle with 3 phases: Inhale, Hold, Exhale.
 */
@Composable
fun GuardianBreathingCircle(
    modifier: Modifier = Modifier,
    size: Dp = 210.dp,
    totalDurationSeconds: Int = 5,
    onComplete: () -> Unit = {}
) {
    var secondsRemaining by remember(totalDurationSeconds) { mutableIntStateOf(totalDurationSeconds) }
    var breathingPhase by remember { mutableStateOf("Inhale deeply") }
    val animationsEnabled = remember {
        !android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true) &&
            android.animation.ValueAnimator.areAnimatorsEnabled()
    }
    val scale = if (animationsEnabled) {
        val infiniteTransition = rememberInfiniteTransition(label = "GuardianBreathing")
        val animatedScale by infiniteTransition.animateFloat(
            initialValue = 0.78f,
            targetValue = 1.15f,
            animationSpec = infiniteRepeatable(
                animation = keyframes {
                    durationMillis = 8000
                    0.78f at 0 using FastOutSlowInEasing
                    1.15f at 3500 using LinearEasing
                    1.15f at 4500 using LinearEasing
                    0.78f at 8000 using FastOutSlowInEasing
                },
                repeatMode = RepeatMode.Restart
            ),
            label = "BreathingScale"
        )
        animatedScale
    } else {
        1.0f
    }

    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary

    LaunchedEffect(totalDurationSeconds, animationsEnabled) {
        if (!animationsEnabled) return@LaunchedEffect
        while (secondsRemaining > 0) {
            delay(1000L)
            secondsRemaining--
            val elapsed = totalDurationSeconds - secondsRemaining
            val cycleTime = elapsed % 8
            breathingPhase = when {
                cycleTime < 3 -> "Inhale gently..."
                cycleTime < 4 -> "Hold..."
                else -> "Exhale slowly..."
            }
        }
        onComplete()
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(size)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .scale(scale)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            primaryColor.copy(alpha = 0.22f),
                            secondaryColor.copy(alpha = 0.08f),
                            Color.Transparent
                        )
                    )
                )
        )
        Canvas(modifier = Modifier.size(size * 0.85f)) {
            drawCircle(
                color = primaryColor.copy(alpha = 0.35f),
                style = Stroke(width = 3.dp.toPx())
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(size * 0.7f)
                .scale(scale * 0.95f)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            primaryColor.copy(alpha = 0.85f),
                            secondaryColor.copy(alpha = 0.95f)
                        )
                    )
                )
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = if (secondsRemaining > 0) "$secondsRemaining" else "✓",
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (secondsRemaining > 0) breathingPhase else "Center yourself",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.9f)
                )
            }
        }
    }
}
