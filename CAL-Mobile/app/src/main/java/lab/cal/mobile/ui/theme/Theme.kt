package lab.cal.mobile.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object CalColors {
    val Background = Color(0xFF050407)
    val Surface = Color(0xFF0E0B14)
    val SurfaceHigh = Color(0xFF161122)
    val Outline = Color(0xFF2A2140)
    val Purple = Color(0xFF8B5CF6)
    val PurpleDeep = Color(0xFF6D3FF0)
    val Lilac = Color(0xFFC9A7FF)
    val Ink = Color(0xFFECE4FF)
    val Muted = Color(0xFF9A90B3)
    val Warning = Color(0xFFFFB86B)
    val Danger = Color(0xFFFF6B8A)
}

private val scheme = darkColorScheme(
    primary = CalColors.Purple,
    onPrimary = Color.White,
    primaryContainer = CalColors.PurpleDeep,
    onPrimaryContainer = Color.White,
    secondary = CalColors.Lilac,
    onSecondary = Color(0xFF1A0F33),
    background = CalColors.Background,
    onBackground = CalColors.Ink,
    surface = CalColors.Surface,
    onSurface = CalColors.Ink,
    surfaceVariant = CalColors.SurfaceHigh,
    onSurfaceVariant = CalColors.Muted,
    surfaceContainer = CalColors.Surface,
    surfaceContainerHigh = CalColors.SurfaceHigh,
    surfaceContainerHighest = CalColors.SurfaceHigh,
    surfaceContainerLow = CalColors.Surface,
    outline = CalColors.Outline,
    outlineVariant = CalColors.Outline,
    error = CalColors.Danger,
)

private val type = Typography(
    displayLarge = TextStyle(fontSize = 64.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1.5).sp),
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun CalTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = type, content = content)
}
