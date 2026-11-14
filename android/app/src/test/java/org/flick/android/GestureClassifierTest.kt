package org.flick.android

import org.flick.android.gesture.GestureConfig
import org.flick.android.gesture.GestureResult
import org.flick.android.gesture.Target
import org.flick.android.gesture.Vec
import org.flick.android.gesture.angleBetween
import org.flick.android.gesture.classify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** Table-driven boundary tests for the pure gesture classifier (speed, angle, distance). */
class GestureClassifierTest {
    private val cfg = GestureConfig() // 1400 px/s, 35 degrees, 60 px, drop radius 120 px
    private val start = Vec(500f, 1500f)
    private val up = Target("up", center = Vec(500f, 400f), direction = Vec.UP, radius = 250f)

    /** Velocity of [speed] px/s rotated [deg] degrees clockwise from straight up. */
    private fun vel(speed: Float, deg: Double): Vec {
        val r = Math.toRadians(deg)
        return Vec((speed * sin(r)).toFloat(), (-speed * cos(r)).toFloat())
    }

    private fun endAt(travel: Float, deg: Double = 0.0): Vec {
        val r = Math.toRadians(deg)
        return Vec(start.x + (travel * sin(r)).toFloat(), start.y - (travel * cos(r)).toFloat())
    }

    data class Case(val name: String, val speed: Float, val angle: Double, val travel: Float, val expectFlick: Boolean)

    @Test
    fun speedAngleDistanceBoundaries() {
        val cases = listOf(
            Case("fast straight up", 3000f, 0.0, 400f, true),
            Case("speed exactly 1400", 1400f, 0.0, 200f, true),
            Case("speed 1399.9", 1399.9f, 0.0, 200f, false),
            Case("speed 1401", 1401f, 0.0, 200f, true),
            Case("angle 34.9", 2000f, 34.9, 200f, true),
            Case("angle -34.9", 2000f, -34.9, 200f, true),
            Case("angle 35.1", 2000f, 35.1, 200f, false),
            Case("angle -35.1", 2000f, -35.1, 200f, false),
            Case("angle 90 (sideways)", 2000f, 90.0, 200f, false),
            Case("angle 180 (down)", 4000f, 180.0, 200f, false),
            Case("travel exactly 60", 2000f, 0.0, 60f, true),
            Case("travel 59.9", 2000f, 0.0, 59.9f, false),
            Case("travel 61", 2000f, 0.0, 61f, true),
            Case("all at threshold (60 px within float rounding)", 1400f, 34.9, 60.01f, true),
            Case("all just under", 1399f, 35.1, 59f, false),
            Case("zero velocity", 0f, 0.0, 300f, false),
        )
        for (c in cases) {
            val r = classify(start, endAt(c.travel, c.angle), vel(c.speed, c.angle), listOf(up), cfg, carouselOnSides = false)
            assertEquals("${c.name}: $r", c.expectFlick, r is GestureResult.Flick)
            if (c.expectFlick) assertEquals(c.name, "up", (r as GestureResult.Flick).targetId)
        }
    }

    @Test
    fun slowReleaseOnTargetIsDrop() {
        val end = Vec(510f, 420f) // inside the up target's radius
        assertEquals(GestureResult.Drop("up"), classify(start, end, vel(300f, 0.0), listOf(up), cfg))
        val far = Vec(500f, 1100f) // 700 px from the center, outside radius 250
        assertTrue(classify(start, far, vel(300f, 0.0), listOf(up), cfg) is GestureResult.None)
    }

    @Test
    fun dropRadiusUsesConfigMinimum() {
        val small = Target("dot", center = Vec(100f, 100f), radius = 10f, flickable = false)
        assertEquals(GestureResult.Drop("dot"), classify(Vec(100f, 600f), Vec(100f, 219f), Vec(0f, 0f), listOf(small), cfg))
        assertTrue(classify(Vec(100f, 600f), Vec(100f, 221f), Vec(0f, 0f), listOf(small), cfg) is GestureResult.None)
    }

    @Test
    fun sidewaysFlickOpensCarousel() {
        val right = classify(start, endAt(200f, 90.0), vel(2500f, 90.0), listOf(up), cfg)
        assertEquals(true, (right as GestureResult.OpenCarousel).towardRight)
        val left = classify(start, endAt(200f, -90.0), vel(2500f, -90.0), listOf(up), cfg)
        assertEquals(false, (left as GestureResult.OpenCarousel).towardRight)
        // 55 degrees off horizontal is neither up (35) nor sideways (35)
        assertTrue(classify(start, endAt(200f, 45.0), vel(2500f, 45.0), listOf(up), cfg) is GestureResult.None)
        // In the carousel, sideways throws do not reopen it
        assertTrue(classify(start, endAt(200f, 90.0), vel(2500f, 90.0), emptyList(), cfg, carouselOnSides = false) is GestureResult.None)
    }

    @Test
    fun carouselPicksCardWithSmallestAngle() {
        val s = Vec(540f, 1800f)
        val cards = listOf(
            Target("left", center = Vec(200f, 600f)),
            Target("mid", center = Vec(540f, 600f)),
            Target("right", center = Vec(880f, 600f)),
        )
        fun toward(p: Vec, speed: Float = 3000f): Vec { val d = p - s; val l = d.length; return Vec(d.x / l * speed, d.y / l * speed) }
        for (c in cards) {
            val r = classify(s, s + Vec(0f, -100f), toward(c.center!!), cards, cfg, carouselOnSides = false)
            assertEquals(c.id, (r as GestureResult.Flick).targetId)
        }
    }

    @Test
    fun dropOnlyTargetsNeverWinAFlick() {
        val row = Target("row", center = Vec(500f, 1000f), radius = 60f, flickable = false)
        val r = classify(start, endAt(300f), vel(3000f, 0.0), listOf(row), cfg, carouselOnSides = false)
        assertTrue(r is GestureResult.None)
        val r2 = classify(start, endAt(300f), vel(3000f, 0.0), listOf(row, up), cfg)
        assertEquals("up", (r2 as GestureResult.Flick).targetId)
    }

    @Test
    fun angleHelper() {
        assertEquals(0f, angleBetween(Vec.UP, Vec(0f, -5f)), 0.001f)
        assertEquals(90f, angleBetween(Vec.UP, Vec.RIGHT), 0.001f)
        assertEquals(180f, angleBetween(Vec.UP, Vec(0f, 1f)), 0.001f)
        assertEquals(180f, angleBetween(Vec(0f, 0f), Vec.UP), 0.001f)
    }

    @Test
    fun configMatchesSharedSpec() {
        val text = javaClass.classLoader!!.getResource("gesture.json")!!.readText()
        val c = GestureConfig.fromJson(text)
        assertEquals(1400f, c.minVelocityPxS)
        assertEquals(35f, c.maxAngleDeg)
        assertEquals(60f, c.minTravelPx)
        assertEquals(420, c.arcDurationMs)
        assertEquals(GestureConfig(), c)
    }
}
