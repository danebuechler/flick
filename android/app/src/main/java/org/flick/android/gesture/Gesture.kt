package org.flick.android.gesture

import org.json.JSONObject
import kotlin.math.acos
import kotlin.math.hypot

/** Thresholds from /protocol/gesture.json. */
data class GestureConfig(
    val minVelocityPxS: Float = 1400f,
    val maxAngleDeg: Float = 35f,
    val minTravelPx: Float = 60f,
    val dropRadiusPx: Float = 120f,
    val longPressMs: Long = 400,
    val arcDurationMs: Int = 420,
    val arcHeightRatio: Float = 0.28f,
    val trailLength: Int = 14,
    val trailBlurPx: Float = 6f,
    val landingPulseMs: Int = 180,
    val reducedMotionFadeMs: Int = 200,
) {
    companion object {
        fun fromJson(text: String): GestureConfig {
            val o = JSONObject(text)
            val f = o.getJSONObject("flick")
            val d = o.getJSONObject("drop")
            val p = o.getJSONObject("phone")
            val a = o.getJSONObject("animation")
            return GestureConfig(
                minVelocityPxS = f.getDouble("min_velocity_px_s").toFloat(),
                maxAngleDeg = f.getDouble("max_angle_deg").toFloat(),
                minTravelPx = f.getDouble("min_travel_px").toFloat(),
                dropRadiusPx = d.getDouble("target_radius_px").toFloat(),
                longPressMs = p.getLong("pickup_long_press_ms"),
                arcDurationMs = a.getInt("arc_duration_ms"),
                arcHeightRatio = a.getDouble("arc_height_ratio").toFloat(),
                trailLength = a.getInt("trail_length"),
                trailBlurPx = a.getDouble("trail_blur_px").toFloat(),
                landingPulseMs = a.getInt("landing_pulse_ms"),
                reducedMotionFadeMs = a.getInt("reduced_motion_fade_ms"),
            )
        }
    }
}

data class Vec(val x: Float, val y: Float) {
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y)
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y)
    val length: Float get() = hypot(x, y)

    companion object {
        /** Screen coordinates: y grows downward, so "up" is (0, -1). */
        val UP = Vec(0f, -1f)
        val LEFT = Vec(-1f, 0f)
        val RIGHT = Vec(1f, 0f)
    }
}

/**
 * Something the user can throw an item at. A target has a screen position (a device card or the
 * big "flick here" circle) and/or a fixed throw direction (an upward flick always means the
 * last-used desktop, wherever the finger is).
 */
data class Target(
    val id: String,
    val center: Vec? = null,
    val direction: Vec? = null,
    /** Visual radius; drops count within max(radius, drop.target_radius_px) of the center. */
    val radius: Float = 0f,
    /** False for drop-only targets (for example device rows), which a throw never picks. */
    val flickable: Boolean = true,
)

sealed interface GestureResult {
    /** Fast throw aimed at [targetId]. */
    data class Flick(val targetId: String, val speed: Float, val angleErrorDeg: Float) : GestureResult

    /** Slow release on top of (or near) [targetId]. */
    data class Drop(val targetId: String) : GestureResult

    /** Fast sideways throw with no target in that direction: open the device carousel. */
    data class OpenCarousel(val towardRight: Boolean, val speed: Float) : GestureResult

    /** Nothing: the item returns to where it was picked up. */
    data class None(val reason: String) : GestureResult
}

/** Angle in degrees between two vectors, 0..180. */
fun angleBetween(a: Vec, b: Vec): Float {
    val la = a.length
    val lb = b.length
    if (la == 0f || lb == 0f) return 180f
    val cos = ((a.x * b.x + a.y * b.y) / (la * lb)).coerceIn(-1f, 1f)
    return Math.toDegrees(acos(cos.toDouble())).toFloat()
}

/**
 * Classify a release. Pure function: no Android types, so it is unit-tested on the JVM.
 *
 * A flick needs all three: speed >= minVelocity, travel >= minTravel, and the release velocity
 * within maxAngle of a target direction. When several targets qualify, the smallest angle wins.
 * Otherwise a release within dropRadius of a target's center is a normal drop.
 *
 * @param start where the item was picked up
 * @param end where the finger lifted
 * @param velocity release velocity in px/s (from a VelocityTracker)
 * @param carouselOnSides when true, fast sideways throws with no matching target open the carousel
 */
fun classify(
    start: Vec,
    end: Vec,
    velocity: Vec,
    targets: List<Target>,
    cfg: GestureConfig,
    carouselOnSides: Boolean = true,
): GestureResult {
    val travel = (end - start).length
    val speed = velocity.length
    val fastEnough = speed >= cfg.minVelocityPxS
    val farEnough = travel >= cfg.minTravelPx

    if (fastEnough && farEnough) {
        var best: GestureResult.Flick? = null
        for (t in targets) {
            if (!t.flickable) continue
            val dir = t.direction ?: t.center?.let { it - start } ?: continue
            val err = angleBetween(velocity, dir)
            if (err <= cfg.maxAngleDeg && (best == null || err < best.angleErrorDeg)) {
                best = GestureResult.Flick(t.id, speed, err)
            }
        }
        if (best != null) return best
        if (carouselOnSides) {
            val toLeft = angleBetween(velocity, Vec.LEFT)
            val toRight = angleBetween(velocity, Vec.RIGHT)
            if (toRight <= cfg.maxAngleDeg) return GestureResult.OpenCarousel(true, speed)
            if (toLeft <= cfg.maxAngleDeg) return GestureResult.OpenCarousel(false, speed)
        }
    }

    // Not a flick: is it a drop onto a nearby target?
    var nearest: Pair<String, Float>? = null
    for (t in targets) {
        val c = t.center ?: continue
        val dist = (end - c).length
        if (dist <= maxOf(cfg.dropRadiusPx, t.radius) && (nearest == null || dist < nearest.second)) nearest = t.id to dist
    }
    if (nearest != null) return GestureResult.Drop(nearest.first)

    return GestureResult.None(
        when {
            !fastEnough -> "slow"
            !farEnough -> "short"
            else -> "off-angle"
        }
    )
}

/** Describe a result for logs (numbers only, never item contents). */
fun GestureResult.describe(): String = when (this) {
    is GestureResult.Flick -> "flick speed=${speed.toInt()}px/s angle=${"%.1f".format(angleErrorDeg)} -> send"
    is GestureResult.Drop -> "drop -> send"
    is GestureResult.OpenCarousel -> "sideways flick speed=${speed.toInt()}px/s -> carousel ${if (towardRight) "right" else "left"}"
    is GestureResult.None -> "no send ($reason)"
}
