package com.pixelfold.holo3d.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class OneEuroFilterTest {

    @Test
    fun `stationary micro-jitter inside deadzone produces zero output drift`() {
        val filter = OneEuroFilter(
            minCutoff = 1.15f,
            beta = 14.0f,
            dCutoff = 1.0f,
            deadzone = 0.0045f
        )
        val baseline = filter.filter(0.050f, 0.06f)
        assertEquals(0.050f, baseline, 1e-6f)

        // Simulate realistic 17 FPS ML Kit landmark noise (+/- 2.5 mm) while user sits still
        val noiseOffsets = floatArrayOf(0.0018f, -0.0022f, 0.0014f, -0.0019f, 0.0024f, -0.0015f, 0.0008f)
        for (n in noiseOffsets) {
            val out = filter.filter(0.050f + n, 0.06f)
            assertEquals("Output must stay locked with zero jitter inside deadzone", baseline, out, 1e-6f)
        }
    }

    @Test
    fun `intentional head shift tracks rapidly and settles cleanly`() {
        val filter = OneEuroFilter(
            minCutoff = 1.15f,
            beta = 14.0f,
            dCutoff = 1.0f,
            deadzone = 0.0045f
        )
        filter.filter(0f, 0.06f)
        var out = 0f
        repeat(8) {
            out = filter.filter(0.12f, 0.06f)
        }
        assertTrue("Filter should track close to target 0.12m within 8 frames, got $out", abs(0.12f - out) < 0.01f)
    }

    @Test
    fun `rotation probing never chooses upside down angle and stays native during brief misses`() {
        for (cx in listOf(0, 90, 180, 270)) {
            val upsideDown = (cx + 180) % 360
            // Brief 0..11 misses: strictly keep native cameraXRot
            for (miss in 0 until 12) {
                for (step in 0..20) {
                    assertEquals(cx, EyeTracker.selectProbeRotation(cx, null, miss, step))
                }
            }
            // Extended misses or even stale upsideDown override: never return upsideDown
            for (step in 0..100) {
                assertNotEquals(upsideDown, EyeTracker.selectProbeRotation(cx, null, 20, step))
                assertNotEquals(upsideDown, EyeTracker.selectProbeRotation(cx, upsideDown, 0, step))
            }
        }
        // Valid override is preserved
        assertEquals(90, EyeTracker.selectProbeRotation(0, 90, 0, 0))
    }

    @Test
    fun `override sanity guard rejects upside down eyes in lower half of face box`() {
        assertTrue(EyeTracker.isPlausibleOverrideFace(eyeMidY = 135f, boxTop = 100f, boxHeight = 100f))
        assertFalse(EyeTracker.isPlausibleOverrideFace(eyeMidY = 165f, boxTop = 100f, boxHeight = 100f))
    }
}
