package org.flick.android.ui

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import org.flick.android.gesture.GestureConfig
import kotlin.math.hypot

/** One in-flight item: from the release point to the target, along a short arc. */
data class Flight(val id: Long, val from: Offset, val to: Offset, val color: Color, val reduceMotion: Boolean)

class FlightState {
    val flights = mutableStateListOf<Flight>()
    private var next = 0L
    fun launch(from: Offset, to: Offset, color: Color, reduceMotion: Boolean) {
        flights += Flight(next++, from, to, color, reduceMotion)
    }
}

/** Point on the quadratic Bezier arc at t (control point lifted perpendicular to the chord). */
fun arcPoint(from: Offset, to: Offset, heightRatio: Float, t: Float): Offset {
    val mid = Offset((from.x + to.x) / 2, (from.y + to.y) / 2)
    val dx = to.x - from.x
    val dy = to.y - from.y
    val len = hypot(dx, dy).coerceAtLeast(1f)
    // Perpendicular, chosen to bow the arc upward on screen.
    var nx = -dy / len
    var ny = dx / len
    if (ny > 0) { nx = -nx; ny = -ny }
    val ctrl = Offset(mid.x + nx * len * heightRatio, mid.y + ny * len * heightRatio)
    val u = 1 - t
    return Offset(u * u * from.x + 2 * u * t * ctrl.x + t * t * to.x, u * u * from.y + 2 * u * t * ctrl.y + t * t * to.y)
}

@Composable
fun FlightLayer(state: FlightState, cfg: GestureConfig, modifier: Modifier = Modifier) {
    for (f in state.flights) {
        androidx.compose.runtime.key(f.id) {
            FlightView(f, cfg, modifier) { state.flights.remove(f) }
        }
    }
}

@Composable
private fun FlightView(f: Flight, cfg: GestureConfig, modifier: Modifier, onDone: () -> Unit) {
    val progress = remember { Animatable(0f) }
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(f.id) {
        if (f.reduceMotion) {
            progress.snapTo(1f)
            pulse.animateTo(1f, tween(cfg.reducedMotionFadeMs, easing = LinearEasing))
        } else {
            progress.animateTo(1f, tween(cfg.arcDurationMs, easing = FastOutSlowInEasing))
            pulse.animateTo(1f, tween(cfg.landingPulseMs, easing = LinearEasing))
        }
        onDone()
    }
    val glowMod = if (Build.VERSION.SDK_INT >= 31) Modifier.blur(cfg.trailBlurPx.dp) else Modifier
    if (!f.reduceMotion) {
        // Glow layer: the same trail, wider, blurred (API 31+) or just translucent before that.
        Canvas(modifier.fillMaxSize().then(glowMod)) {
            drawTrail(f, cfg, progress.value, widthScale = 2.6f, alpha = 0.55f)
        }
        Canvas(modifier.fillMaxSize()) {
            drawTrail(f, cfg, progress.value, widthScale = 1f, alpha = 1f)
            if (progress.value < 1f) {
                drawCircle(Color.White, radius = 7.dp.toPx(), center = arcPoint(f.from, f.to, cfg.arcHeightRatio, progress.value))
            }
            drawPulse(f, pulse.value)
        }
    } else {
        Canvas(modifier.fillMaxSize()) {
            // Reduced motion: no travel; the item fades where it was released and the target pulses softly.
            drawCircle(f.color.copy(alpha = 1f - pulse.value), radius = 18.dp.toPx(), center = f.from)
            drawCircle(f.color.copy(alpha = 0.4f * (1f - pulse.value)), radius = 34.dp.toPx(), center = f.to, style = Stroke(3.dp.toPx()))
        }
    }
}

private fun DrawScope.drawTrail(f: Flight, cfg: GestureConfig, t: Float, widthScale: Float, alpha: Float) {
    if (t <= 0f || t >= 1f) return
    val window = 0.32f
    val start = (t - window).coerceAtLeast(0f)
    val steps = cfg.trailLength.coerceAtLeast(4)
    val path = Path()
    var tail = Offset.Zero
    for (i in 0..steps) {
        val tt = start + (t - start) * i / steps
        val p = arcPoint(f.from, f.to, cfg.arcHeightRatio, tt)
        if (i == 0) { path.moveTo(p.x, p.y); tail = p } else path.lineTo(p.x, p.y)
    }
    val head = arcPoint(f.from, f.to, cfg.arcHeightRatio, t)
    val brush = Brush.linearGradient(
        colors = listOf(Color.Transparent, FlickColors.Ember.copy(alpha = alpha), FlickColors.Gold.copy(alpha = alpha), Color.White.copy(alpha = alpha)),
        start = tail, end = head,
    )
    drawPath(path, brush, style = Stroke(width = 6.dp.toPx() * widthScale, cap = StrokeCap.Round))
}

private fun DrawScope.drawPulse(f: Flight, p: Float) {
    if (p <= 0f || p >= 1f) return
    val r = 14.dp.toPx() + 42.dp.toPx() * p
    drawCircle(FlickColors.Gold.copy(alpha = 1f - p), radius = r, center = f.to, style = Stroke(width = 4.dp.toPx() * (1f - p) + 1f))
    drawCircle(FlickColors.Ember.copy(alpha = 0.35f * (1f - p)), radius = r * 0.6f, center = f.to)
}
