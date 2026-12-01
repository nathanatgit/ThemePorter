package com.nathanhanapps.nebulathemestudio.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LightColors = lightColorScheme(
    primary = Color(0xFF425B8E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDEE6F8),
    onPrimaryContainer = Color(0xFF213662),
    secondary = Color(0xFF565D6A),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE3E7EE),
    onSecondaryContainer = Color(0xFF3E4552),
    tertiary = Color(0xFF4C6374),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDDE8F2),
    onTertiaryContainer = Color(0xFF283E4F),
    background = Color(0xFFF6F7FB),
    onBackground = Color(0xFF191B20),
    surface = Color(0xFFF6F7FB),
    onSurface = Color(0xFF191B20),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFEEF1F7),
    surfaceContainerHigh = Color(0xFFE6EAF2),
    surfaceVariant = Color(0xFFE0E3EC),
    onSurfaceVariant = Color(0xFF454852),
    outline = Color(0xFF747882),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB3C7FA),
    onPrimary = Color(0xFF1C325E),
    primaryContainer = Color(0xFF2E4470),
    onPrimaryContainer = Color(0xFFDCE6FF),
    secondary = Color(0xFFC2C6D1),
    onSecondary = Color(0xFF2B3039),
    secondaryContainer = Color(0xFF3E434E),
    onSecondaryContainer = Color(0xFFE2E5EE),
    tertiary = Color(0xFFAAC7DF),
    onTertiary = Color(0xFF1E3647),
    tertiaryContainer = Color(0xFF344B5D),
    onTertiaryContainer = Color(0xFFD7E9F8),
    background = Color(0xFF101217),
    onBackground = Color(0xFFE3E5EC),
    surface = Color(0xFF101217),
    onSurface = Color(0xFFE3E5EC),
    surfaceContainerLow = Color(0xFF171A21),
    surfaceContainer = Color(0xFF1D2028),
    surfaceContainerHigh = Color(0xFF252933),
    surfaceVariant = Color(0xFF3D414C),
    onSurfaceVariant = Color(0xFFC2C5D0),
    outline = Color(0xFF8B8F9A),
)

private val StudioShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

private val DefaultTypography = Typography()
private val StudioTypography = Typography(
    displaySmall = DefaultTypography.displaySmall.copy(
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.5).sp,
    ),
    headlineMedium = DefaultTypography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
    headlineSmall = DefaultTypography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
    titleLarge = DefaultTypography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = DefaultTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
)

@Composable
fun StudioTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = androidx.compose.ui.platform.LocalContext.current
    // Material You from the wallpaper, so the studio matches the phone it is reshaping.
    val colors = runCatching {
        if (dark) androidx.compose.material3.dynamicDarkColorScheme(context) else androidx.compose.material3.dynamicLightColorScheme(context)
    }.getOrElse { if (dark) DarkColors else LightColors }
    MaterialTheme(
        colorScheme = colors,
        typography = StudioTypography,
        shapes = StudioShapes,
        content = content,
    )
}
