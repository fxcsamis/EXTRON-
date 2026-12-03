/*
 * Ported from AmniShield Theme.kt (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

enum class GuardianAppTheme(val key: String, val displayName: String, val subtitle: String) {
    SYSTEM_DEFAULT("system", "System Default", "Auto: Emerald Calm / Cosmic Night"),
    EMERALD_CALM("emerald", "Emerald Calm", "Pearl Teal & Sage • Light"),
    SUNSET_GLOW("sunset", "Sunset Glow", "Warm Sand & Terracotta • Light"),
    COSMIC_NIGHT("cosmic", "Cosmic Night", "Deep Violet Tech • Dark"),
    FOUNDER_OBSIDIAN("founder", "Founder Obsidian", "Champagne Gold • Prestige Dark");

    companion object {
        fun fromKey(key: String?): GuardianAppTheme = when (key?.trim()?.lowercase()) {
            "system", "default" -> SYSTEM_DEFAULT
            "sunset", "sunset_glow" -> SUNSET_GLOW
            "cosmic", "cosmic_night", "dark", "purple" -> COSMIC_NIGHT
            "founder", "founder_obsidian" -> FOUNDER_OBSIDIAN
            else -> EMERALD_CALM
        }
    }
}

private val EmeraldColorScheme = lightColorScheme(
    primary = EmeraldPrimary,
    onPrimary = EmeraldOnPrimary,
    primaryContainer = EmeraldPrimaryContainer,
    onPrimaryContainer = EmeraldOnPrimaryContainer,
    secondary = EmeraldSecondary,
    onSecondary = EmeraldOnSecondary,
    secondaryContainer = EmeraldSecondaryContainer,
    onSecondaryContainer = EmeraldOnSecondaryContainer,
    tertiary = EmeraldTertiary,
    onTertiary = EmeraldOnTertiary,
    tertiaryContainer = EmeraldTertiaryContainer,
    onTertiaryContainer = EmeraldOnTertiaryContainer,
    background = EmeraldBg,
    onBackground = EmeraldOnSurface,
    surface = EmeraldSurface,
    onSurface = EmeraldOnSurface,
    surfaceVariant = EmeraldSurfaceVariant,
    onSurfaceVariant = EmeraldTextMuted,
    surfaceContainerLowest = EmeraldSurfaceContainerLowest,
    surfaceContainerLow = EmeraldSurfaceContainerLow,
    surfaceContainer = EmeraldSurfaceContainer,
    surfaceContainerHigh = EmeraldSurfaceContainerHigh,
    surfaceContainerHighest = EmeraldSurfaceContainerHighest,
    outline = EmeraldOutline,
    outlineVariant = EmeraldOutlineVariant
)

private val SunsetColorScheme = lightColorScheme(
    primary = SunsetPrimary,
    onPrimary = SunsetOnPrimary,
    primaryContainer = SunsetPrimaryContainer,
    onPrimaryContainer = SunsetOnPrimaryContainer,
    secondary = SunsetSecondary,
    onSecondary = SunsetOnSecondary,
    secondaryContainer = SunsetSecondaryContainer,
    onSecondaryContainer = SunsetOnSecondaryContainer,
    tertiary = SunsetTertiary,
    onTertiary = SunsetOnTertiary,
    tertiaryContainer = SunsetTertiaryContainer,
    onTertiaryContainer = SunsetOnTertiaryContainer,
    background = SunsetBg,
    onBackground = SunsetOnSurface,
    surface = SunsetSurface,
    onSurface = SunsetOnSurface,
    surfaceVariant = SunsetSurfaceVariant,
    onSurfaceVariant = SunsetTextMuted,
    surfaceContainerLowest = SunsetSurfaceContainerLowest,
    surfaceContainerLow = SunsetSurfaceContainerLow,
    surfaceContainer = SunsetSurfaceContainer,
    surfaceContainerHigh = SunsetSurfaceContainerHigh,
    surfaceContainerHighest = SunsetSurfaceContainerHighest,
    outline = SunsetOutline,
    outlineVariant = SunsetOutlineVariant
)

private val CosmicColorScheme = darkColorScheme(
    primary = CosmicPrimary,
    onPrimary = CosmicOnPrimary,
    primaryContainer = CosmicPrimaryContainer,
    onPrimaryContainer = CosmicOnPrimaryContainer,
    secondary = CosmicSecondary,
    onSecondary = CosmicOnSecondary,
    secondaryContainer = CosmicSecondaryContainer,
    onSecondaryContainer = CosmicOnSecondaryContainer,
    tertiary = CosmicTertiary,
    onTertiary = CosmicOnTertiary,
    tertiaryContainer = CosmicTertiaryContainer,
    onTertiaryContainer = CosmicOnTertiaryContainer,
    error = CosmicError,
    onError = CosmicOnError,
    errorContainer = CosmicErrorContainer,
    onErrorContainer = CosmicOnErrorContainer,
    background = CosmicBg,
    onBackground = CosmicOnSurface,
    surface = CosmicSurface,
    onSurface = CosmicOnSurface,
    surfaceVariant = CosmicSurfaceVariant,
    onSurfaceVariant = CosmicTextMuted,
    surfaceContainerLowest = CosmicSurfaceContainerLowest,
    surfaceContainerLow = CosmicSurfaceContainerLow,
    surfaceContainer = CosmicSurfaceContainer,
    surfaceContainerHigh = CosmicSurfaceContainerHigh,
    surfaceContainerHighest = CosmicSurfaceContainerHighest,
    outline = CosmicOutline,
    outlineVariant = CosmicOutlineVariant
)

private val FounderColorScheme = darkColorScheme(
    primary = FounderPrimary,
    onPrimary = FounderOnPrimary,
    primaryContainer = FounderPrimaryContainer,
    onPrimaryContainer = FounderOnPrimaryContainer,
    secondary = FounderSecondary,
    onSecondary = FounderOnSecondary,
    secondaryContainer = FounderSecondaryContainer,
    onSecondaryContainer = FounderOnSecondaryContainer,
    tertiary = FounderTertiary,
    onTertiary = FounderOnTertiary,
    tertiaryContainer = FounderTertiaryContainer,
    onTertiaryContainer = FounderOnTertiaryContainer,
    error = FounderError,
    onError = FounderOnError,
    errorContainer = FounderErrorContainer,
    onErrorContainer = FounderOnErrorContainer,
    background = FounderBg,
    onBackground = FounderOnSurface,
    surface = FounderSurface,
    onSurface = FounderOnSurface,
    surfaceVariant = FounderSurfaceVariant,
    onSurfaceVariant = FounderTextMuted,
    surfaceContainerLowest = FounderSurfaceContainerLowest,
    surfaceContainerLow = FounderSurfaceContainerLow,
    surfaceContainer = FounderSurfaceContainer,
    surfaceContainerHigh = FounderSurfaceContainerHigh,
    surfaceContainerHighest = FounderSurfaceContainerHighest,
    outline = FounderOutline,
    outlineVariant = FounderOutlineVariant
)

private val GuardianShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun GuardianTheme(
    themeKey: String = "emerald",
    content: @Composable () -> Unit
) {
    val isSystemDark = isSystemInDarkTheme()
    val requested = GuardianAppTheme.fromKey(themeKey)
    val effectiveTheme = when (requested) {
        GuardianAppTheme.SYSTEM_DEFAULT -> if (isSystemDark) GuardianAppTheme.COSMIC_NIGHT else GuardianAppTheme.EMERALD_CALM
        else -> requested
    }

    val colorScheme = when (effectiveTheme) {
        GuardianAppTheme.EMERALD_CALM -> EmeraldColorScheme
        GuardianAppTheme.SUNSET_GLOW -> SunsetColorScheme
        GuardianAppTheme.COSMIC_NIGHT -> CosmicColorScheme
        GuardianAppTheme.FOUNDER_OBSIDIAN -> FounderColorScheme
        GuardianAppTheme.SYSTEM_DEFAULT -> if (isSystemDark) CosmicColorScheme else EmeraldColorScheme
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        LaunchedEffect(view, effectiveTheme) {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                val insetsController = WindowCompat.getInsetsController(window, view)
                val isDarkTheme = effectiveTheme == GuardianAppTheme.COSMIC_NIGHT ||
                    effectiveTheme == GuardianAppTheme.FOUNDER_OBSIDIAN
                insetsController.isAppearanceLightStatusBars = !isDarkTheme
                insetsController.isAppearanceLightNavigationBars = !isDarkTheme
            }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = GuardianTypography,
        shapes = GuardianShapes,
        content = content
    )
}
