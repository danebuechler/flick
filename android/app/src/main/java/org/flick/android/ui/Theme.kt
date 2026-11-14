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
 * Flick, v2: Swiss and type-led.
 *
 * Monochrome paper and ink carry the interface; the destination's name is the hero. One accent,
 * ultramarine, belongs to the throw alone: trail, armed line, code cursor, primary action.
 */
@Immutable
data class FlickPalette(
    val paper: Color,      // screen background
    val wash: Color,       // quiet fills (item preview without an image, inputs)
    val raised: Color,     // the lifted item
    val ink: Color,        // primary text and icons
    val graphite: Color,   // secondary text (>= 4.5:1 on paper)
    val faint: Color,      // decorative only, never information
    val rule: Color,       // hairlines
    val accent: Color,     // ultramarine: the throw
    val accentWash: Color, // armed zone wash
    val ready: Color,
    val danger: Color,
    val isDark: Boolean,
) {
    // Names used by the shared flight layer and components.
    val background get() = paper
    val surface get() = paper
    val hairline get() = rule
}

val LightPalette = FlickPalette(
    paper = Color(0xFFFFFFFF), wash = Color(0xFFF3F3F4), raised = Color(0xFFFFFFFF),
    ink = Color(0xFF000000), graphite = Color(0xFF5F6368), faint = Color(0xFFB4B7BC), rule = Color(0xFFE6E6E8),
    accent = Color(0xFF2D3CFF), accentWash = Color(0xFFEDEFFF), ready = Color(0xFF128A3E), danger = Color(0xFFD93025),
    isDark = false,
)

val DarkPalette = FlickPalette(
    paper = Color(0xFF000000), wash = Color(0xFF141416), raised = Color(0xFF1C1C1F),
    ink = Color(0xFFFFFFFF), graphite = Color(0xFFA0A4AB), faint = Color(0xFF55595F), rule = Color(0xFF26262A),
    accent = Color(0xFF7A84FF), accentWash = Color(0xFF121638), ready = Color(0xFF3DD17A), danger = Color(0xFFFF6B5E),
    isDark = true,
)

/** One system face; hierarchy from size, weight and tracking (tight when large, neutral when small). */
object FlickType {
    private val face = FontFamily.Default
    private val lh = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

    val display = TextStyle(fontFamily = face, fontWeight = FontWeight.Bold, fontSize = 44.sp, lineHeight = 46.sp, letterSpacing = (-1.4).sp, lineHeightStyle = lh)
    val title = TextStyle(fontFamily = face, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 32.sp, letterSpacing = (-0.7).sp, lineHeightStyle = lh)
    val heading = TextStyle(fontFamily = face, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 24.sp, letterSpacing = (-0.3).sp, lineHeightStyle = lh)
    val name = TextStyle(fontFamily = face, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = (-0.2).sp, lineHeightStyle = lh)
    val body = TextStyle(fontFamily = face, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp, lineHeightStyle = lh)
    val caption = TextStyle(fontFamily = face, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.1.sp, lineHeightStyle = lh)
    val label = TextStyle(fontFamily = face, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.1.sp, lineHeightStyle = lh)
    val button = TextStyle(fontFamily = face, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp, lineHeightStyle = lh)
    val digit = TextStyle(fontFamily = face, fontWeight = FontWeight.Medium, fontSize = 40.sp, lineHeight = 44.sp, letterSpacing = 0.sp, fontFeatureSettings = "tnum", lineHeightStyle = lh)
    val tab = TextStyle(fontFamily = face, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 18.sp, letterSpacing = 0.sp, lineHeightStyle = lh)
}

val LocalFlick = staticCompositionLocalOf { LightPalette }

object Flick {
    val colors: FlickPalette @Composable get() = LocalFlick.current
}

@Composable
fun FlickTheme(content: @Composable () -> Unit) {
    val p = if (isSystemInDarkTheme()) DarkPalette else LightPalette
    val scheme = if (p.isDark) darkColorScheme(
        primary = p.accent, onPrimary = Color.White, secondary = p.ink, onSecondary = p.paper,
        background = p.paper, onBackground = p.ink, surface = p.paper, onSurface = p.ink,
        surfaceVariant = p.wash, onSurfaceVariant = p.graphite, outline = p.rule, outlineVariant = p.rule, error = p.danger,
        surfaceContainerHigh = p.raised, surfaceContainerHighest = p.raised, inverseSurface = p.ink, inverseOnSurface = p.paper,
    ) else lightColorScheme(
        primary = p.accent, onPrimary = Color.White, secondary = p.ink, onSecondary = p.paper,
        background = p.paper, onBackground = p.ink, surface = p.paper, onSurface = p.ink,
        surfaceVariant = p.wash, onSurfaceVariant = p.graphite, outline = p.rule, outlineVariant = p.rule, error = p.danger,
        surfaceContainerHigh = p.paper, surfaceContainerHighest = p.paper, inverseSurface = p.ink, inverseOnSurface = p.paper,
    )
    val type = Typography(
        headlineMedium = FlickType.title, titleLarge = FlickType.heading, titleMedium = FlickType.name,
        bodyLarge = FlickType.body, bodyMedium = FlickType.body, bodySmall = FlickType.caption,
        labelLarge = FlickType.button, labelMedium = FlickType.label,
    )
    CompositionLocalProvider(LocalFlick provides p) {
        MaterialTheme(colorScheme = scheme, typography = type, content = content)
    }
}
