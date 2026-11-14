package org.flick.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// ---------------------------------------------------------------- icons

/** Line icons drawn for Flick: 24 dp grid, one 1.75 stroke weight, round caps. */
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
    val Up = icon("up", "M12 19V5", "M6.5 10.5L12 5l5.5 5.5")
    val Down = icon("down", "M12 5v14", "M6.5 13.5L12 19l5.5-5.5")
    val Plus = icon("plus", "M12 5v14", "M5 12h14")
    val Check = icon("check", "M5 12.5l4.5 4.5L19 7.5")
    val Back = icon("back", "M15 5l-7 7 7 7")
    val Next = icon("next", "M9 5l7 7-7 7")
    val Photo = icon("photo", "M4 6.5h16v11H4z", "M4 15l4.5-4.5 4 4 2.5-2.5L20 17", filled = "M15.5 8a1.5 1.5 0 1 1 0 3a1.5 1.5 0 1 1 0-3z")
    val File = icon("file", "M7 3.5h7l4.5 4.5v12.5H7z", "M14 3.5V8h4.5")
    val Text = icon("text", "M5 6.5h14", "M5 11.5h14", "M5 16.5h8.5")
    val Desktop = icon("desktop", "M5 5.5h14v10H5z", "M3 19h18")
    val Link = icon("link", "M10 14l4-4", "M8.5 11.5l-1.8 1.8a3 3 0 0 0 4.2 4.2l1.8-1.8", "M15.5 12.5l1.8-1.8a3 3 0 0 0-4.2-4.2l-1.8 1.8")
    val Activity = icon("activity", "M8 19V5", "M4.5 8.5L8 5l3.5 3.5", "M16 5v14", "M12.5 15.5L16 19l3.5-3.5")
}

// ---------------------------------------------------------------- press feedback

/** Clickable with press feedback on touch-down: scale 0.97 and back, critically damped, no ripple. */
fun Modifier.pressable(enabled: Boolean = true, role: Role = Role.Button, onClick: () -> Unit): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed && enabled) 0.97f else 1f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessHigh), label = "press")
    this.graphicsLayer { scaleX = scale; scaleY = scale }
        .clickable(interactionSource = source, indication = null, enabled = enabled, role = role, onClick = onClick)
}

// ---------------------------------------------------------------- type and structure

@Composable
fun ScreenTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = FlickType.title, color = Flick.colors.ink, modifier = modifier.padding(top = 24.dp, bottom = 8.dp))
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, style = FlickType.label, color = Flick.colors.graphite, modifier = modifier.padding(top = 32.dp, bottom = 4.dp))
}

@Composable
fun Rule(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(Flick.colors.rule))
}

@Composable
fun StatusDot(on: Boolean, size: Dp = 8.dp) {
    val c by animateColorAsState(if (on) Flick.colors.ready else Flick.colors.faint, label = "dot")
    Box(Modifier.size(size).clip(CircleShape).background(c))
}

/**
 * A row: title, optional note under it, optional trailing control. The note never shares a line
 * with the control, so long notes wrap under the title instead of squeezing beside a switch.
 */
@Composable
fun Row2(
    title: String,
    modifier: Modifier = Modifier,
    note: String? = null,
    noteColor: Color = Flick.colors.graphite,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val base = modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
    Column((if (onClick != null) base.pressable(onClick = onClick) else base).padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.defaultMinSize(minHeight = 32.dp)) {
            if (leading != null) {
                leading()
                Spacer(Modifier.width(14.dp))
            }
            Text(title, style = FlickType.name, color = Flick.colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (trailing != null) Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
        }
        if (note != null) Text(note, style = FlickType.caption, color = noteColor, modifier = Modifier.padding(top = 2.dp, end = 8.dp))
    }
}

@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) {
    val c = Flick.colors
    val bg by animateColorAsState(if (enabled) c.accent else c.wash, label = "primaryBg")
    Box(
        modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(12.dp)).background(bg)
            .pressable(enabled = enabled && !busy, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(if (busy) "Pairing…" else text, style = FlickType.button, color = if (enabled) Color.White else c.faint)
    }
}

/** Text action, 48 dp tall touch area. */
@Composable
fun TextAction(text: String, modifier: Modifier = Modifier, color: Color = Flick.colors.ink, icon: ImageVector? = null, onClick: () -> Unit) {
    Row(
        modifier.defaultMinSize(minHeight = 48.dp).pressable(onClick = onClick).padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, tint = color, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = FlickType.button, color = color)
    }
}

/** Notice: a 2 dp accent bar and plain text. No tinted box. */
@Composable
fun Notice(text: String, action: String? = null, onAction: (() -> Unit)? = null, modifier: Modifier = Modifier) {
    val c = Flick.colors
    Row(modifier.fillMaxWidth().padding(top = 16.dp)) {
        Box(Modifier.width(2.dp).height(if (action != null) 64.dp else 40.dp).background(c.accent))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(text, style = FlickType.caption, color = c.ink)
            if (action != null && onAction != null) TextAction(action, color = c.accent, onClick = onAction)
        }
    }
}

/** Selection mark for choose-one rows: a filled ink disc with a check, or a faint ring. */
@Composable
fun Choice(selected: Boolean) {
    val c = Flick.colors
    Box(
        Modifier.size(22.dp).clip(CircleShape).then(if (selected) Modifier.background(c.ink) else Modifier.border(1.5.dp, c.faint, CircleShape)),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) Icon(FlickIcons.Check, null, tint = c.paper, modifier = Modifier.size(14.dp))
    }
}

/** Monochrome switch: ink track when on, a clearly outlined track when off. */
@Composable
fun Toggle(checked: Boolean, label: String, onChange: (Boolean) -> Unit) {
    val c = Flick.colors
    val track by animateColorAsState(if (checked) c.ink else c.paper, label = "track")
    val knob by animateColorAsState(if (checked) c.paper else c.graphite, label = "knob")
    val x by animateDpAsState(if (checked) 22.dp else 2.dp, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium), label = "knobX")
    Box(
        Modifier.size(width = 50.dp, height = 30.dp).clip(RoundedCornerShape(15.dp)).background(track)
            .border(1.5.dp, if (checked) c.ink else c.faint, RoundedCornerShape(15.dp))
            .pressable(role = Role.Switch) { onChange(!checked) }
            .semantics { contentDescription = label; stateDescription = if (checked) "On" else "Off" },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.offset(x = x).size(24.dp).clip(CircleShape).background(knob))
    }
}

// ---------------------------------------------------------------- code entry

/**
 * Six digits on underline slots, set as large tabular type. One hidden text field drives it;
 * the next slot's underline is the accent. Semantics label "pairing code" is used by the tests.
 */
@Composable
fun CodeField(value: String, onValueChange: (String) -> Unit, isError: Boolean, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val c = Flick.colors
    BasicTextField(
        value = value,
        onValueChange = { v -> onValueChange(v.filter { it.isDigit() }.take(6)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        textStyle = TextStyle(color = Color.Transparent),
        cursorBrush = SolidColor(Color.Transparent),
        modifier = modifier.semantics { contentDescription = "pairing code" },
        decorationBox = { inner ->
            Row(verticalAlignment = Alignment.Bottom) {
                for (i in 0 until 6) {
                    if (i == 3) Spacer(Modifier.width(20.dp))
                    val active = i == value.length && value.length < 6
                    val line by animateColorAsState(
                        when { isError -> c.danger; active -> c.accent; i < value.length -> c.ink; else -> c.rule },
                        label = "slot",
                    )
                    Column(Modifier.weight(1f).padding(horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(value.getOrNull(i)?.toString() ?: " ", style = FlickType.digit, color = c.ink, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(6.dp))
                        Box(Modifier.fillMaxWidth().height(if (active) 3.dp else 2.dp).background(line))
                    }
                }
                Box(Modifier.size(0.dp)) { inner() }
            }
        },
    )
}

// ---------------------------------------------------------------- tabs

data class TabSpec(val key: String, val label: String)

/** Text tabs. The selected one is ink with a short accent bar; the others graphite. */
@Composable
fun TabBar(tabs: List<TabSpec>, selectedKey: String, onSelect: (String) -> Unit) {
    val c = Flick.colors
    Column(Modifier.fillMaxWidth().background(c.paper).navigationBarsPadding()) {
        Rule()
        Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            for (t in tabs) {
                val on = t.key == selectedKey
                val color by animateColorAsState(if (on) c.ink else c.graphite, label = "tabText")
                val bar by animateDpAsState(if (on) 20.dp else 0.dp, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMedium), label = "tabBar")
                Column(
                    Modifier.weight(1f).height(60.dp).pressable(role = Role.Tab) { onSelect(t.key) }
                        .semantics { contentDescription = "${t.label} tab"; selected = on },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    Text(t.label, style = FlickType.tab, color = color)
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.width(bar).height(2.dp).clip(RoundedCornerShape(1.dp)).background(c.accent))
                }
            }
        }
    }
}
