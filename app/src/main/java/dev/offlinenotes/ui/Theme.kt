package dev.offlinenotes.ui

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

/*
 * "Ink and amber": ink-blue for the app, amber for sound, coral for recording.
 * A fixed palette rather than wallpaper colours, so the icon and the app match.
 */

val Ink = Color(0xFF1D3557)
val Amber = Color(0xFFF2A541)
val Paper = Color(0xFFF6F1E7)

/** Recording state: the record button, the timer pill, the stop button. */
val RecordRed = Color(0xFFE5484D)

private val Light = lightColorScheme(
    primary = Ink,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE4F0),
    onPrimaryContainer = Color(0xFF0E1E33),
    secondary = Color(0xFF4A5A70),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE3EAF5),
    onSecondaryContainer = Ink,
    tertiary = Color(0xFF8A5200),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFBE5C4),
    onTertiaryContainer = Color(0xFF3D2500),
    background = Color(0xFFFAF7F2),
    onBackground = Color(0xFF1B2430),
    surface = Color(0xFFFAF7F2),
    onSurface = Color(0xFF1B2430),
    onSurfaceVariant = Color(0xFF5B6675),
    surfaceVariant = Color(0xFFE9E3D8),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF5F0E8),
    surfaceContainer = Color(0xFFF0EBE2),
    surfaceContainerHigh = Color(0xFFEAE4D9),
    surfaceContainerHighest = Color(0xFFE4DDD1),
    outline = Color(0xFF8A93A0),
    outlineVariant = Color(0xFFD5CEC2),
    error = Color(0xFFBA1A1A),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFA9C7FF),
    onPrimary = Color(0xFF0B2545),
    primaryContainer = Color(0xFF2A4670),
    onPrimaryContainer = Color(0xFFD6E2F5),
    secondary = Color(0xFFB7C4D6),
    onSecondary = Color(0xFF213040),
    secondaryContainer = Color(0xFF243245),
    onSecondaryContainer = Color(0xFFD6E2F5),
    tertiary = Color(0xFFFFB95C),
    onTertiary = Color(0xFF452B00),
    tertiaryContainer = Color(0xFF4A3110),
    onTertiaryContainer = Color(0xFFFFDDB3),
    background = Color(0xFF0F1620),
    onBackground = Color(0xFFE3E8EF),
    surface = Color(0xFF0F1620),
    onSurface = Color(0xFFE3E8EF),
    onSurfaceVariant = Color(0xFF9AA7B6),
    surfaceVariant = Color(0xFF2A3442),
    surfaceContainerLowest = Color(0xFF0A1018),
    surfaceContainerLow = Color(0xFF141C27),
    surfaceContainer = Color(0xFF18212D),
    surfaceContainerHigh = Color(0xFF212B38),
    surfaceContainerHighest = Color(0xFF2B3644),
    outline = Color(0xFF6E7A8A),
    outlineVariant = Color(0xFF333E4C),
    error = Color(0xFFFFB4AB),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(28.dp),
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val base = Typography()
    val type = base.copy(
        headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
        displayMedium = base.displayMedium.copy(fontWeight = FontWeight.Medium, letterSpacing = (-1).sp),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    )
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = type,
        shapes = AppShapes,
        content = content,
    )
}
