package org.flick.android.gesture

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

/** Wrist-flick thresholds from the "gyro" section of /protocol/gesture.json. */
data class GyroConfig(
    val enabledByDefault: Boolean = true,
    val requireHold: Boolean = false,
    val minRateRadS: Float = 6.0f,
    val axisDominance: Float = 1.8f,
    val minSamples: Int = 2,
    val windowMs: Long = 120,
    val cooldownMs: Long = 1200,
) {
    companion object {
        fun fromJson(text: String): GyroConfig {
            val g = JSONObject(text).optJSONObject("gyro") ?: return GyroConfig()
            val d = GyroConfig()
            return GyroConfig(
                enabledByDefault = g.optBoolean("enabled_by_default", d.enabledByDefault),
                requireHold = g.optBoolean("require_hold", d.requireHold),
                minRateRadS = g.optDouble("min_rate_rad_s", d.minRateRadS.toDouble()).toFloat(),
                axisDominance = g.optDouble("axis_dominance", d.axisDominance.toDouble()).toFloat(),
                minSamples = g.optInt("min_samples", d.minSamples),
                windowMs = g.optLong("window_ms", d.windowMs),
                cooldownMs = g.optLong("cooldown_ms", d.cooldownMs),
            )
        }
    }
}

/**
 * Detects a wrist flick from gyroscope samples. Pure: feed it (time, x, y, z) in ms and rad/s.
 *
 * A flick is a forward snap: rotation about the device X axis with the top of the phone moving
 * away from the user (negative x), at least [GyroConfig.minRateRadS], clearly dominant over the
 * other two axes, held for [GyroConfig.minSamples] samples inside [GyroConfig.windowMs]. The
 * wind-up (top toward the user, positive x) never fires, so the send happens on the throw.
 */
class GyroFlickDetector(private val cfg: GyroConfig) {
    private data class Sample(val t: Long, val forward: Float, val qualifies: Boolean)

    private val window = ArrayDeque<Sample>()
    private var lastFire = Long.MIN_VALUE / 2

    fun reset() = window.clear()

    /** Returns the peak forward rate in rad/s when a flick completes, otherwise null. */
    fun onSample(tMs: Long, x: Float, y: Float, z: Float): Float? {
        val forward = -x
        val other = max(abs(y), abs(z))
        val qualifies = forward >= cfg.minRateRadS && forward >= cfg.axisDominance * other
        window.addLast(Sample(tMs, forward, qualifies))
        while (window.isNotEmpty() && window.first().t < tMs - cfg.windowMs) window.removeFirst()
        if (tMs - lastFire < cfg.cooldownMs) return null
        val hits = window.filter { it.qualifies }
        if (hits.size < cfg.minSamples) return null
        lastFire = tMs
        window.clear()
        return hits.maxOf { it.forward }
    }
}
