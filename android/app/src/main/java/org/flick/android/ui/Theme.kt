package org.flick.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp

/**
 * Flick design tokens.
 *
 * Cool "mist" neutrals carry the whole interface. One warm accent, flare, is reserved for the
 * throw itself: the trail, the armed landing pad and the one primary action on a screen.
 * Dark mode is a blue night, not neutral black.
 */
@Immutable
data class FlickPalette(
    val background: Color,
    val surface: Color,
    val raised: Color,
    val ink: Color,
    val graphite: Color,
    val faint: Color,
    val hairline: Color,
    val flare: Color,
    val flareSoft: Color,
    val ready: Color,
    val danger: Color,
    val isDark: Boolean,
)

val LightPalette = FlickPalette(
    background = Color(0xFFF3F5F8),
    surface = Color(0xFFFFFFFF),
    raised = Color(0xFFFFFFFF),
    ink = Color(0xFF121722),
    graphite = Color(0xFF697281),
    faint = Color(0xFFA4ABB6),
    hairline = Color(0xFFE2E6EC),
    flare = Color(0xFFFF4D2E),
    flareSoft = Color(0xFFFFE6E0),
    ready = Color(0xFF1E9E5A),
    danger = Color(0xFFD23A2B),
    isDark = false,
)

val DarkPalette = FlickPalette(
    background = Color(0xFF0F1726),
    surface = Color(0xFF162033),
    raised = Color(0xFF1C2840),
    ink = Color(0xFFEEF2F8),
    graphite = Color(0xFF8E99AD),
    faint = Color(0xFF5B677C),
    hairline = Color(0xFF243149),
    flare = Color(0xFFFF7A59),
    flareSoft = Color(0xFF3A2430),
    ready = Color(0xFF4CC986),
    danger = Color(0xFFFF6B5E),
    isDark = true,
)

/** Type scale: system face, tight tracking on large sizes, near zero on body. */
object FlickType {
    private val face = FontFamily.Default
    private val trim = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

    val title = TextStyle(fontFamily = face, fontWeight = FontWeight.SemiBold, fontSize = 30.sp, lineHeight = 34.sp, letterSpacing = (-0.6).sp, lineHeightStyle = trim)
    val heading = TextStyle(fontFamily = face, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 24.sp, letterSpacing = (-0.3).sp, lineHeightStyle = trim)
    val name = TextStyle(fontFamily = face, fontWeight = FontWeight.Medium, fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = (-0.2).sp, lineHeightStyle = trim)
    val body = TextStyle(fontFamily = face, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp, lineHeightStyle = trim)
    val caption = TextStyle(fontFamily = face, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.1.sp, lineHeightStyle = trim)
    val section = TextStyle(fontFamily = face, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.1.sp, lineHeightStyle = trim)
    val button = TextStyle(fontFamily = face, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp, lineHeightStyle = trim)
    val digit = TextStyle(fontFamily = face, fontWeight = FontWeight.SemiBold, fontSize = 30.sp, lineHeight = 36.sp, letterSpacing = 0.sp, fontFeatureSettings = "tnum", lineHeightStyle = trim)
    val tab = TextStyle(fontFamily = face, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.1.sp, lineHeightStyle = trim)
}

val LocalFlick = staticCompositionLocalOf { LightPalette }

/** Shortcut: `Flick.colors.ink` inside composables. */
object Flick {
    val colors: FlickPalette @Composable get() = LocalFlick.current
}

@Composable
fun FlickTheme(content: @Composable () -> Unit) {
    val p = if (isSystemInDarkTheme()) DarkPalette else LightPalette
    // Material components (text fields, switches, dialogs) read these so they match the tokens.
    val scheme = if (p.isDark) darkColorScheme(
        primary = p.flare, onPrimary = Color.White, secondary = p.ink, onSecondary = p.background,
        background = p.background, onBackground = p.ink, surface = p.surface, onSurface = p.ink,
        surfaceVariant = p.raised, onSurfaceVariant = p.graphite, outline = p.hairline, outlineVariant = p.hairline,
        error = p.danger, surfaceContainerHigh = p.raised, surfaceContainerHighest = p.raised, inverseSurface = p.ink, inverseOnSurface = p.background,
    ) else lightColorScheme(
        primary = p.flare, onPrimary = Color.White, secondary = p.ink, onSecondary = p.background,
        background = p.background, onBackground = p.ink, surface = p.surface, onSurface = p.ink,
        surfaceVariant = p.background, onSurfaceVariant = p.graphite, outline = p.hairline, outlineVariant = p.hairline,
        error = p.danger, surfaceContainerHigh = p.surface, surfaceContainerHighest = p.surface, inverseSurface = p.ink, inverseOnSurface = p.background,
    )
    val type = Typography(
        headlineMedium = FlickType.title, titleLarge = FlickType.heading, titleMedium = FlickType.name,
        bodyLarge = FlickType.body, bodyMedium = FlickType.body, labelLarge = FlickType.button, labelMedium = FlickType.caption,
        bodySmall = FlickType.caption,
    )
    CompositionLocalProvider(LocalFlick provides p) {
        MaterialTheme(colorScheme = scheme, typography = type, content = content)
    }
}
