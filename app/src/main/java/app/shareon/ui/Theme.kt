package app.shareon.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Indigo = Color(0xFF4338CA)
private val IndigoLight = Color(0xFFC3C0FF)
private val Coral = Color(0xFFFF8A6B)

private val Light = lightColorScheme(
    primary = Indigo, onPrimary = Color.White,
    primaryContainer = Color(0xFFE2DFFF), onPrimaryContainer = Color(0xFF14005E),
    secondary = Color(0xFF5D5C72), onSecondary = Color.White,
    tertiary = Color(0xFF9C3B22), onTertiary = Color.White, tertiaryContainer = Color(0xFFFFDBD1),
    error = Color(0xFFBA1A1A),
    background = Color(0xFFFCF8FF), surface = Color(0xFFFCF8FF), onSurface = Color(0xFF1B1B21),
    surfaceVariant = Color(0xFFE4E1EC), onSurfaceVariant = Color(0xFF47464F),
)

private val Dark = darkColorScheme(
    primary = IndigoLight, onPrimary = Color(0xFF261A8F),
    primaryContainer = Color(0xFF3B2FB8), onPrimaryContainer = Color(0xFFE2DFFF),
    secondary = Color(0xFFC6C4DD), tertiary = Coral, tertiaryContainer = Color(0xFF7D2A12),
    background = Color(0xFF131318), surface = Color(0xFF131318), onSurface = Color(0xFFE5E1E9),
    surfaceVariant = Color(0xFF47464F), onSurfaceVariant = Color(0xFFC8C5D0),
)

@Composable
fun ShareonTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
