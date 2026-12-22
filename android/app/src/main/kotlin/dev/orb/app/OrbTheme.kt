package dev.orb.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object OrbColors {
    val Background = Color(0xFF0E1015)
    val Surface = Color(0xFF171A21)
    val SurfaceElevated = Color(0xFF1F242E)
    val Accent = Color(0xFF7AA2F7)
    val AccentMuted = Color(0xFF33467C)
    val TextPrimary = Color(0xFFE6EBF5)
    val TextSecondary = Color(0xFF9AA5CE)
    val Success = Color(0xFF73DACA)
    val Warning = Color(0xFFE0AF68)
    val Danger = Color(0xFFF7768E)
}

private val OrbDarkScheme = darkColorScheme(
    primary = OrbColors.Accent,
    background = OrbColors.Background,
    surface = OrbColors.Surface,
    surfaceVariant = OrbColors.SurfaceElevated,
    onPrimary = Color(0xFF0B0D12),
    onBackground = OrbColors.TextPrimary,
    onSurface = OrbColors.TextPrimary,
    error = OrbColors.Danger,
)

@Composable
fun OrbTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = OrbDarkScheme, content = content)
}
