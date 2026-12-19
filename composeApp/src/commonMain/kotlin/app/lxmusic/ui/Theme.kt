package app.lxmusic.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF9A1B6B),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD8EC),
    onPrimaryContainer = Color(0xFF3D0027),
    secondary = Color(0xFF6F5570),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF9D8F6),
    onSecondaryContainer = Color(0xFF28132B),
    tertiary = Color(0xFF3E5F8A),
    background = Color(0xFFFFF7FA),
    onBackground = Color(0xFF221A1E),
    surface = Color(0xFFFFF7FA),
    onSurface = Color(0xFF221A1E),
    surfaceVariant = Color(0xFFF2DDE5),
    onSurfaceVariant = Color(0xFF51434A),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFFFAFD9),
    onPrimary = Color(0xFF5E003F),
    primaryContainer = Color(0xFF7D0E57),
    onPrimaryContainer = Color(0xFFFFD8EC),
    secondary = Color(0xFFDCBBDD),
    onSecondary = Color(0xFF3F2842),
    secondaryContainer = Color(0xFF563E59),
    onSecondaryContainer = Color(0xFFF9D8F6),
    tertiary = Color(0xFFA8C7FA),
    background = Color(0xFF1B1117),
    onBackground = Color(0xFFF0DEE5),
    surface = Color(0xFF1B1117),
    onSurface = Color(0xFFF0DEE5),
    surfaceVariant = Color(0xFF51434A),
    onSurfaceVariant = Color(0xFFD5C2CA),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

@Composable
fun LxMusicTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}
