package dev.tether.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.tether.app.R

@OptIn(ExperimentalTextApi::class)
private fun sans(weight: FontWeight) =
    Font(R.font.plex_sans, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))

private val Sans = FontFamily(sans(FontWeight.Normal), sans(FontWeight.Medium), sans(FontWeight.SemiBold))
val Mono = FontFamily(Font(R.font.plex_mono))

// Tertiary is reserved for "needs you", everywhere in the app.
private val Light = lightColorScheme(
    primary = Color(0xFF175B87),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD3E6F3),
    onPrimaryContainer = Color(0xFF0C2F47),
    secondaryContainer = Color(0xFFD9E3EA),
    onSecondaryContainer = Color(0xFF12222E),
    tertiary = Color(0xFF9A5B00),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFE9C4),
    onTertiaryContainer = Color(0xFF3D2500),
    error = Color(0xFFB3261E),
    background = Color(0xFFEFF3F5),
    onBackground = Color(0xFF12222E),
    surface = Color(0xFFEFF3F5),
    onSurface = Color(0xFF12222E),
    onSurfaceVariant = Color(0xFF546672),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F9FA),
    surfaceContainer = Color(0xFFE6ECEF),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFDDE5EA),
    outline = Color(0xFF7C8E9A),
    outlineVariant = Color(0xFFC6D1D8),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF8FC1E8),
    onPrimary = Color(0xFF07304C),
    primaryContainer = Color(0xFF1C3F58),
    onPrimaryContainer = Color(0xFFD5E8F6),
    secondaryContainer = Color(0xFF263742),
    onSecondaryContainer = Color(0xFFE1EAF0),
    tertiary = Color(0xFFFFC24D),
    onTertiary = Color(0xFF3D2500),
    tertiaryContainer = Color(0xFF3A2B0E),
    onTertiaryContainer = Color(0xFFFFE4B5),
    error = Color(0xFFFFB4AB),
    background = Color(0xFF0E161C),
    onBackground = Color(0xFFE1EAF0),
    surface = Color(0xFF0E161C),
    onSurface = Color(0xFFE1EAF0),
    onSurfaceVariant = Color(0xFF9BADB9),
    surfaceContainerLowest = Color(0xFF16212A),
    surfaceContainerLow = Color(0xFF131D25),
    surfaceContainer = Color(0xFF1A2731),
    surfaceContainerHigh = Color(0xFF1C2A34),
    surfaceContainerHighest = Color(0xFF263742),
    outline = Color(0xFF72858F),
    outlineVariant = Color(0xFF2D3E4A),
)

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
    TextStyle(fontFamily = Sans, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight)

private val Type = Typography(
    headlineMedium = style(28, 34, FontWeight.SemiBold),
    titleLarge = style(20, 26, FontWeight.SemiBold),
    titleMedium = style(16, 22, FontWeight.Medium),
    titleSmall = style(14, 20, FontWeight.SemiBold),
    bodyLarge = style(16, 24),
    bodyMedium = style(15, 22),
    bodySmall = style(13, 18),
    labelLarge = style(15, 20, FontWeight.Medium),
    labelMedium = style(13, 18, FontWeight.Medium),
    labelSmall = style(12, 16, FontWeight.Medium),
)

@Composable
fun TetherTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = Type,
        content = content,
    )
}
