package com.arkotak.guardian.ui.theme

import android.os.Build
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.util.ThemeManager

private val SunsetScheme = lightColorScheme(
    primary = Color(0xFFD9532F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDBD0),
    onPrimaryContainer = Color(0xFF3E0900),
    secondary = Color(0xFF0F766E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF042F2E),
    tertiary = Color(0xFF2563EB),
    onTertiary = Color.White,
    background = Color(0xFFFFF6F2),
    onBackground = Color(0xFF1F1613),
    surface = Color(0xFFFFF8F5),
    onSurface = Color(0xFF1F1613),
    surfaceVariant = Color(0xFFF5E5DE),
    onSurfaceVariant = Color(0xFF53433E),
    surfaceContainerLow = Color(0xFFFFF0EA),
    surfaceContainer = Color(0xFFFCE8DF),
    surfaceContainerHigh = Color(0xFFF7DFD4),
    error = Color(0xFFBA1A1A),
    onError = Color.White
)

private val GuardianLightScheme = lightColorScheme(
    primary = Color(0xFF0E7490),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCFFAFE),
    onPrimaryContainer = Color(0xFF083344),
    secondary = Color(0xFF0F766E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF042F2E),
    tertiary = Color(0xFF4F46E5),
    onTertiary = Color.White,
    background = Color(0xFFEEF2F9),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFF8FAFC),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE2E8F0),
    onSurfaceVariant = Color(0xFF475569),
    surfaceContainerLow = Color(0xFFF1F5F9),
    surfaceContainer = Color(0xFFE9EFF7),
    surfaceContainerHigh = Color(0xFFE2E8F0),
    error = Color(0xFFDC2626),
    onError = Color.White
)

private val GuardianDarkScheme = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF002538),
    primaryContainer = Color(0xFF0B3B59),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = Color(0xFF2DD4BF),
    onSecondary = Color(0xFF002B25),
    secondaryContainer = Color(0xFF0F4C45),
    onSecondaryContainer = Color(0xFF99F6E4),
    tertiary = Color(0xFFFB923C),
    onTertiary = Color(0xFF381600),
    background = Color(0xFF070914),
    onBackground = Color(0xFFE2E8F0),
    surface = Color(0xFF0D1326),
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFF1A233B),
    onSurfaceVariant = Color(0xFF94A3B8),
    surfaceContainerLow = Color(0xFF10172B),
    surfaceContainer = Color(0xFF151E36),
    surfaceContainerHigh = Color(0xFF1E2945),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A)
)

private val GuardianRedScheme = darkColorScheme(
    primary = Color(0xFFFF6B81),
    onPrimary = Color(0xFF3B0010),
    primaryContainer = Color(0xFF541022),
    onPrimaryContainer = Color(0xFFFFD9DF),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF002538),
    secondaryContainer = Color(0xFF0F354D),
    onSecondaryContainer = Color(0xFFBAE6FD),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF332100),
    background = Color(0xFF0E0307),
    onBackground = Color(0xFFF8ECEF),
    surface = Color(0xFF17080E),
    onSurface = Color(0xFFF8ECEF),
    surfaceVariant = Color(0xFF2A111A),
    onSurfaceVariant = Color(0xFFCBB2BA),
    surfaceContainerLow = Color(0xFF1C0B12),
    surfaceContainer = Color(0xFF230F17),
    surfaceContainerHigh = Color(0xFF2E151F),
    error = Color(0xFFFF5252),
    onError = Color(0xFF450A0A)
)

private val GuardianTypography = Typography(
    headlineLarge = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold),
    headlineMedium = TextStyle(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
)

private val GuardianShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun GuardianTheme(
    useDynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val prefs = runCatching { AppPreferences(context) }.getOrNull()
    val themeKey = prefs?.appTheme ?: "sunset"
    val customHex = prefs?.customThemeColor

    val colorScheme: ColorScheme = when {
        useDynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (themeKey == "dark" || themeKey == "red") dynamicDarkColorScheme(context)
            else dynamicLightColorScheme(context)
        }
        themeKey == "dark" -> GuardianDarkScheme
        themeKey == "red" -> GuardianRedScheme
        themeKey == "sunset" -> SunsetScheme
        themeKey == "custom" -> {
            val bg = ThemeManager.getThemeBgColor("custom", customHex)
            if (ThemeManager.isLight(bg)) GuardianLightScheme.copy(background = Color(bg), surface = Color(bg))
            else GuardianDarkScheme.copy(background = Color(bg), surface = Color(bg))
        }
        else -> GuardianLightScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = GuardianTypography,
        shapes = GuardianShapes,
        content = content
    )
}
