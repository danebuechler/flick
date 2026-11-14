package org.flick.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Flick palette: ink and paper neutrals with an ember-to-gold "flare" accent used for trails. */
object FlickColors {
    val Ember = Color(0xFFFF5A36)
    val Gold = Color(0xFFFFC24B)
    val Violet = Color(0xFF7C5CFF)
    val Online = Color(0xFF2FBF71)
    val Offline = Color(0xFF8A8F98)
    val Ink = Color(0xFF0F1218)
    val InkRaised = Color(0xFF1A1F29)
    val Paper = Color(0xFFF7F5F2)
}

private val Dark = darkColorScheme(
    primary = FlickColors.Ember, onPrimary = Color.White,
    secondary = FlickColors.Gold, onSecondary = FlickColors.Ink,
    tertiary = FlickColors.Violet,
    background = FlickColors.Ink, onBackground = Color(0xFFECEEF2),
    surface = FlickColors.InkRaised, onSurface = Color(0xFFECEEF2),
    surfaceVariant = Color(0xFF242A36), onSurfaceVariant = Color(0xFFB7BDC8),
)

private val Light = lightColorScheme(
    primary = Color(0xFFE2441F), onPrimary = Color.White,
    secondary = Color(0xFFB57A00), onSecondary = Color.White,
    tertiary = FlickColors.Violet,
    background = FlickColors.Paper, onBackground = Color(0xFF1B1E24),
    surface = Color.White, onSurface = Color(0xFF1B1E24),
    surfaceVariant = Color(0xFFEDE9E3), onSurfaceVariant = Color(0xFF575C66),
)

@Composable
fun FlickTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
