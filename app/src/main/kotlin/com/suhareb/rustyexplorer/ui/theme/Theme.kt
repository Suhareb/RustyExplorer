package com.suhareb.rustyexplorer.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Neutral surfaces with one restrained rust accent (desktop file-manager look).
private val Rust = Color(0xFFD2693F)

private val DarkColors = darkColorScheme(
    primary = Rust,
    onPrimary = Color(0xFF1B0D06),
    primaryContainer = Color(0xFF4A2A1B),
    onPrimaryContainer = Color(0xFFFFDBCC),
    background = Color(0xFF161617),
    onBackground = Color(0xFFE6E6E8),
    surface = Color(0xFF1B1B1D),
    onSurface = Color(0xFFE6E6E8),
    surfaceVariant = Color(0xFF2A2A2D),
    onSurfaceVariant = Color(0xFFA9A9AF),
    surfaceContainerLowest = Color(0xFF121213),
    surfaceContainerLow = Color(0xFF1B1B1D),
    surfaceContainer = Color(0xFF202023),
    surfaceContainerHigh = Color(0xFF28282B),
    surfaceContainerHighest = Color(0xFF303034),
    outlineVariant = Color(0xFF38383C),
    error = Color(0xFFFF8A80),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFFB4532A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDBCC),
    onPrimaryContainer = Color(0xFF3A1706),
    background = Color(0xFFF6F6F7),
    onBackground = Color(0xFF1B1B1D),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1B1B1D),
    surfaceVariant = Color(0xFFEAEAEC),
    onSurfaceVariant = Color(0xFF5B5B61),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF9F9FA),
    surfaceContainer = Color(0xFFF0F0F2),
    surfaceContainerHigh = Color(0xFFE8E8EB),
    surfaceContainerHighest = Color(0xFFE0E0E4),
    outlineVariant = Color(0xFFD8D8DC),
)

private val RestrainedShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(8.dp),
    large = RoundedCornerShape(12.dp),
    extraLarge = RoundedCornerShape(16.dp),
)

private val CompactTypography = Typography(
    titleLarge = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    bodySmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun RustyTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        shapes = RestrainedShapes,
        typography = CompactTypography,
        content = content,
    )
}
