package com.pixelfold.holo3d.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PredictiveEyeFilterTest {

    @Test
    fun `stationary jitter within deadzone remains rock steady with zero prediction offset`() {
        val filter = PredictiveEyeFilter(
            baseCutoffHz = 3.2f,
            speedBeta = 22.0f,
            velCutoffHz = 5.0f,
            stationaryDeadzone = 0.0018f,
            maxPredictOffset = 0.028f
        )
        val dt = 1f / 30f
        filter.update(0f, dt)
        var lastPos = 0f
        var lastVel = 0f
        for (i in 0 until 40) {
            val jitter = if (i % 2 == 0) 0.0010f else -0.0010f
            val (p, v) = filter.update(jitter, dt)
            lastPos = p
            lastVel = v
        }
        assertTrue("Expected steady stationary output (< 0.8mm), got $lastPos", abs(lastPos) < 0.0008f)
        val predicted = PredictiveEyeFilter.predict(lastPos, lastVel, leadSec = 0.060f, maxOffset = 0.028f)
        assertEquals(lastPos, predicted, 1e-4f)
    }

    @Test
    fun `constant velocity sweep converges velocity and forward prediction reduces phase lag`() {
        val filter = PredictiveEyeFilter(
            baseCutoffHz = 3.2f,
            speedBeta = 22.0f,
            velCutoffHz = 8.5f,
            stationaryDeadzone = 0.0018f,
            maxPredictOffset = 0.028f
        )
        val dt = 1f / 30f
        val trueVel = 0.25f // 25 cm/s head motion
        var filteredPos = 0f
        var filteredVel = 0f
        var trueAtSample = 0f
        for (i in 0 until 20) {
            trueAtSample = i * dt * trueVel
            val (p, v) = filter.update(trueAtSample, dt)
            filteredPos = p
            filteredVel = v
        }
        assertEquals(trueVel, filteredVel, 0.03f)

        val leadSec = 0.050f
        val trueAtDisplay = trueAtSample + trueVel * leadSec
        val lagWithoutPredict = abs(trueAtDisplay - filteredPos)
        val predicted = PredictiveEyeFilter.predict(filteredPos, filteredVel, leadSec, maxOffset = 0.028f)
        val lagWithPredict = abs(trueAtDisplay - predicted)
        assertTrue(
            "Prediction ($lagWithPredict) should significantly reduce lag vs raw filtered ($lagWithoutPredict)",
            lagWithPredict < lagWithoutPredict * 0.45f
        )
    }

    @Test
    fun `sudden stop after fast motion clamps lead offset and settles smoothly without overshoot`() {
        val filter = PredictiveEyeFilter(
            baseCutoffHz = 3.2f,
            speedBeta = 22.0f,
            velCutoffHz = 8.5f,
            stationaryDeadzone = 0.0018f,
            maxPredictOffset = 0.028f
        )
        val dt = 1f / 30f
        var p = 0f
        var v = 0f
        for (i in 0 until 15) {
            val res = filter.update(i * dt * 0.60f, dt)
            p = res.first; v = res.second
        }
        val extremePred = PredictiveEyeFilter.predict(p, v, leadSec = 0.080f, maxOffset = 0.028f)
        assertTrue("Lead offset must stay clamped <= 28mm", abs(extremePred - p) <= 0.0281f)

        val stopPos = 14 * dt * 0.60f
        for (i in 0 until 20) {
            val res = filter.update(stopPos, dt)
            p = res.first; v = res.second
        }
        assertEquals(stopPos, p, 0.0015f)
        assertTrue("Velocity after settling should decay near zero, got $v", abs(v) < 0.01f)
    }

    @Test
    fun `non-alternating 320x240 stationary landmark drift produces zero snaps and zero prediction`() {
        val filter = PredictiveEyeFilter(
            baseCutoffHz = 1.2f,
            speedBeta = 26.0f,
            velCutoffHz = 3.2f,
            stationaryDeadzone = 0.0055f,
            maxPredictOffset = 0.024f
        )
        val dt = 1f / 30f
        val driftPattern = floatArrayOf(
            0f, 0.0018f, 0.0032f, 0.0020f, -0.0015f,
            -0.0034f, -0.0022f, 0.0005f, 0.0028f, -0.0025f
        )
        var prevP = 0f
        var maxStep = 0f
        var maxExcursion = 0f
        for (i in 0 until 60) {
            val sample = driftPattern[i % driftPattern.size]
            val (p, v) = filter.update(sample, dt)
            if (i > 0) {
                maxStep = maxOf(maxStep, abs(p - prevP))
            }
            maxExcursion = maxOf(maxExcursion, abs(p))
            val pred = PredictiveEyeFilter.predict(p, v, leadSec = 0.060f, maxOffset = 0.024f)
            assertEquals("Stationary prediction offset must be zero at frame $i", p, pred, 1e-5f)
            prevP = p
        }
        assertTrue("Max frame-to-frame step must be < 0.5mm, got $maxStep", maxStep < 0.0005f)
        assertTrue("Max stationary excursion must be < 1.5mm, got $maxExcursion", maxExcursion < 0.0015f)
    }
}
