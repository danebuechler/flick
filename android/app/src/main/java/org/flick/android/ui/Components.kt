package org.flick.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// ---------------------------------------------------------------- icons

/** Line icons drawn for Flick: 24 dp grid, 1.75 dp stroke, round caps. */
object FlickIcons {
    private fun icon(name: String, vararg paths: String, filled: String? = null): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            for (d in paths) addPath(
                pathData = addPathNodes(d), fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            )
            if (filled != null) addPath(pathData = addPathNodes(filled), fill = SolidColor(Color.Black))
        }.build()

    val Throw = icon("throw", "M4.5 19.5C7 11 11.5 7.5 16 7", filled = "M18.5 4.5a2.5 2.5 0 1 1 0 5a2.5 2.5 0 1 1 0-5z")
    val Activity = icon("activity", "M8 19V5", "M4.5 8.5L8 5l3.5 3.5", "M16 5v14", "M12.5 15.5L16 19l3.5-3.5")
    val Settings = icon("settings", "M4 7h9", "M19 7h1", "M4 17h3", "M13 17h7",
        "M16 4.75a2.25 2.25 0 1 1 0 4.5a2.25 2.25 0 1 1 0-4.5z", "M10 14.75a2.25 2.25 0 1 1 0 4.5a2.25 2.25 0 1 1 0-4.5z")
    val Up = icon("up", "M12 19V5", "M6.5 10.5L12 5l5.5 5.5")
    val Down = icon("down", "M12 5v14", "M6.5 13.5L12 19l5.5-5.5")
    val Plus = icon("plus", "M12 5v14", "M5 12h14")
    val Check = icon("check", "M5 12.5l4.5 4.5L19 7.5")
    val Back = icon("back", "M15 5l-7 7 7 7")
    val Close = icon("close", "M6.5 6.5l11 11", "M17.5 6.5l-11 11")
    val Photo = icon("photo", "M4 6.5h16v11H4z", "M4 15l4.5-4.5 4 4 2.5-2.5L20 17", filled = "M15.5 8a1.5 1.5 0 1 1 0 3a1.5 1.5 0 1 1 0-3z")
    val File = icon("file", "M7 3.5h7l4.5 4.5v12.5H7z", "M14 3.5V8h4.5")
    val Text = icon("text", "M5 6.5h14", "M5 11.5h14", "M5 16.5h8.5")
    val Desktop = icon("desktop", "M5 5.5h14v10H5z", "M3 19h18")
    val Link = icon("link", "M10 14l4-4", "M8.5 11.5l-1.8 1.8a3 3 0 0 0 4.2 4.2l1.8-1.8", "M15.5 12.5l1.8-1.8a3 3 0 0 0-4.2-4.2l-1.8 1.8")
}

// ---------------------------------------------------------------- press feedback

/**
 * Clickable with physical press feedback: scales to 0.97 on touch-down (not on release), springs
 * back with no overshoot. No ripple: the scale is the feedback.
 */
fun Modifier.pressable(enabled: Boolean = true, role: Role = Role.Button, onClick: () -> Unit): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed && enabled) 0.97f else 1f,
        spring(dampingRatio = 1f, stiffness = Spring.StiffnessHigh), label = "press",
    )
    this
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .clickable(interactionSource = source, indication = null, enabled = enabled, role = role, onClick = onClick)
}

// ---------------------------------------------------------------- text and layout pieces

@Composable
fun ScreenTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = FlickType.title, color = Flick.colors.ink, modifier = modifier.padding(top = 20.dp, bottom = 4.dp))
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = FlickType.section, color = Flick.colors.graphite, modifier = modifier.padding(top = 28.dp, bottom = 6.dp))
}

@Composable
fun Hairline(modifier: Modifier = Modifier, inset: Dp = 0.dp) {
    Box(modifier.fillMaxWidth().padding(start = inset).height(1.dp).background(Flick.colors.hairline))
}

@Composable
fun StatusDot(on: Boolean, size: Dp = 8.dp) {
    val c by animateColorAsState(if (on) Flick.colors.ready else Flick.colors.faint, label = "dot")
    Box(Modifier.size(size).clip(CircleShape).background(c))
}

/**
 * A plain list row: optional leading slot, a title with an optional second line, and a trailing
 * slot. Rows are flat; grouping comes from section titles and hairlines, not cards.
 */
@Composable
fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    detailColor: Color = Flick.colors.graphite,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val base = modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
    Row(
        (if (onClick != null) base.pressable(onClick = onClick) else base).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            Box(Modifier.width(36.dp), contentAlignment = Alignment.CenterStart) { leading() }
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = FlickType.name, color = Flick.colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, style = FlickType.caption, color = detailColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) {
    val c = Flick.colors
    val bg by animateColorAsState(if (enabled) c.flare else c.hairline, label = "primaryBg")
    Box(
        modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(16.dp)).background(bg)
            .pressable(enabled = enabled && !busy, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(if (busy) "…" else text, style = FlickType.button, color = if (enabled) Color.White else c.faint)
    }
}

/** Secondary action: text only, ink colored, 44 dp touch height. */
@Composable
fun QuietButton(text: String, modifier: Modifier = Modifier, color: Color = Flick.colors.ink, onClick: () -> Unit) {
    Box(modifier.defaultMinSize(minHeight = 44.dp).pressable(onClick = onClick).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
        Text(text, style = FlickType.button, color = color)
    }
}

/** Small outlined control with an icon, used for adding things to the hand. */
@Composable
fun Pill(text: String, icon: ImageVector, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Flick.colors
    Row(
        modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).border(1.dp, c.hairline, RoundedCornerShape(20.dp))
            .background(c.surface).pressable(onClick = onClick).padding(start = 12.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = c.ink, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = FlickType.button.copy(fontSize = FlickType.caption.fontSize), color = c.ink)
    }
}

/** An inline notice: plain text on a tinted strip, with an optional action. */
@Composable
fun Notice(text: String, action: String? = null, onAction: (() -> Unit)? = null, modifier: Modifier = Modifier) {
    val c = Flick.colors
    Column(modifier.fillMaxWidth().padding(top = 12.dp).clip(RoundedCornerShape(14.dp)).background(c.flareSoft).padding(14.dp)) {
        Text(text, style = FlickType.caption.copy(fontSize = FlickType.body.fontSize, lineHeight = FlickType.body.lineHeight), color = c.ink)
        if (action != null && onAction != null) {
            QuietButton(action, color = c.flare, onClick = onAction)
        }
    }
}

/** Radio-style check for picking one row. */
@Composable
fun Choice(selected: Boolean) {
    val c = Flick.colors
    Box(
        Modifier.size(22.dp).clip(CircleShape).then(
            if (selected) Modifier.background(c.ink) else Modifier.border(1.5.dp, c.faint, CircleShape)
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) Icon(FlickIcons.Check, null, tint = c.background, modifier = Modifier.size(14.dp))
    }
}

// ---------------------------------------------------------------- 6-digit code field

/**
 * One hidden text field drawn as six boxes. The current box gets the flare outline. The semantics
 * label "pairing code" is what the adb tests look for.
 */
@Composable
fun CodeField(value: String, onValueChange: (String) -> Unit, isError: Boolean, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val c = Flick.colors
    BasicTextField(
        value = value,
        onValueChange = { v -> onValueChange(v.filter { it.isDigit() }.take(6)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onDone() }),
        textStyle = TextStyle(color = Color.Transparent),
        cursorBrush = SolidColor(Color.Transparent),
        modifier = modifier.semantics { contentDescription = "pairing code" },
        decorationBox = { inner ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (i in 0 until 6) {
                    val ch = value.getOrNull(i)?.toString() ?: ""
                    val active = i == value.length.coerceAtMost(5) && value.length < 6
                    val border = when {
                        isError -> c.danger
                        active -> c.flare
                        else -> c.hairline
                    }
                    Box(
                        Modifier.weight(1f).height(60.dp).clip(RoundedCornerShape(14.dp)).background(c.surface)
                            .border(if (active || isError) 1.5.dp else 1.dp, border, RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(ch, style = FlickType.digit, color = c.ink, textAlign = TextAlign.Center)
                    }
                    if (i == 2) Spacer(Modifier.width(4.dp))
                }
                Box(Modifier.size(0.dp)) { inner() }
            }
        },
    )
}

// ---------------------------------------------------------------- bottom tabs

data class TabSpec(val key: String, val label: String, val icon: ImageVector)

/** Three tabs, no pill: the selected one is ink, the others graphite. A hairline separates it. */
@Composable
fun TabBar(tabs: List<TabSpec>, selected: String, onSelect: (String) -> Unit) {
    val c = Flick.colors
    Column(Modifier.fillMaxWidth().background(c.background).navigationBarsPadding()) {
        Hairline()
        Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
            for (t in tabs) {
                val on = t.key == selected
                val tint by animateColorAsState(if (on) c.ink else c.faint, label = "tab")
                Column(
                    Modifier.weight(1f).height(64.dp).pressable(role = Role.Tab) { onSelect(t.key) }
                        .semantics { contentDescription = "${t.label} tab" },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    Icon(t.icon, null, tint = tint, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.height(4.dp))
                    Text(t.label, style = FlickType.tab, color = tint)
                }
            }
        }
    }
}
