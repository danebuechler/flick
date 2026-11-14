package org.flick.android

import org.flick.android.gesture.GyroConfig
import org.flick.android.gesture.GyroFlickDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Table-driven boundary tests for the wrist-flick detector (rate, axis, duration, cooldown). */
class GyroFlickTest {
    private val cfg = GyroConfig() // 6 rad/s, 1.8x dominance, 2 samples in 120 ms, 1200 ms cooldown

    /** Feed `n` samples 20 ms apart (50 Hz) of the same reading; true if any fired. */
    private fun fires(x: Float, y: Float = 0f, z: Float = 0f, n: Int = 4, d: GyroFlickDetector = GyroFlickDetector(cfg), t0: Long = 1000): Boolean =
        (0 until n).any { d.onSample(t0 + it * 20L, x, y, z) != null }

    data class Case(val name: String, val x: Float, val y: Float, val z: Float, val n: Int, val expect: Boolean)

    @Test
    fun rateAxisAndDurationBoundaries() {
        val cases = listOf(
            Case("forward 9 rad/s", -9f, 0f, 0f, 4, true),
            Case("forward exactly 6", -6f, 0f, 0f, 4, true),
            Case("forward 5.9", -5.9f, 0f, 0f, 4, false),
            Case("wind-up (top toward you) 12 rad/s", 12f, 0f, 0f, 4, false),
            Case("twist around Y dominates", -7f, 4f, 0f, 4, false),
            Case("exactly 1.8x dominant", -7.2f, 4f, 0f, 4, true),
            Case("turn around Z dominates", -7f, 0f, 5f, 4, false),
            Case("single sample spike", -15f, 0f, 0f, 1, false),
            Case("two samples is enough", -8f, 0f, 0f, 2, true),
            Case("still phone", 0.05f, -0.02f, 0.01f, 10, false),
            Case("walking sway", -2.5f, 1.5f, 1f, 10, false),
        )
        for (c in cases) assertEquals(c.name, c.expect, fires(c.x, c.y, c.z, c.n))
    }

    @Test
    fun samplesMustBeCloseTogether() {
        val d = GyroFlickDetector(cfg)
        assertNull(d.onSample(1000, -8f, 0f, 0f))
        assertNull(d.onSample(1200, -8f, 0f, 0f)) // 200 ms later: first sample left the 120 ms window
        assertNotNull(d.onSample(1260, -8f, 0f, 0f))
    }

    @Test
    fun cooldownStopsDoubleSends() {
        val d = GyroFlickDetector(cfg)
        assertTrue(fires(-9f, n = 3, d = d, t0 = 1000))
        assertTrue(!fires(-9f, n = 10, d = d, t0 = 1100))   // still inside 1200 ms
        assertTrue(fires(-9f, n = 3, d = d, t0 = 2400))     // after the cooldown
    }

    @Test
    fun peakIsReported() {
        val d = GyroFlickDetector(cfg)
        d.onSample(1000, -7f, 0f, 0f)
        assertEquals(11f, d.onSample(1020, -11f, 0f, 0f)!!, 0.001f)
    }

    @Test
    fun configMatchesSharedSpec() {
        val text = javaClass.classLoader!!.getResource("gesture.json")!!.readText()
        assertEquals(GyroConfig(), GyroConfig.fromJson(text))
    }
}
