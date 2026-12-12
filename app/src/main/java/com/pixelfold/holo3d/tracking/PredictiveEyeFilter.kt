package com.pixelfold.holo3d.tracking

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sign

/**
 * Low-latency adaptive filter with velocity estimation and stationary-only micro-deadzone.
 *
 * Compared to a static 1€ filter + deadzone, this:
 * 1. Estimates smoothed velocity directly from true sensor capture timestamps.
 * 2. Applies deadzone stabilization ONLY when near-stationary (< 20 mm/s), eliminating
 *    choppy stepping during slow deliberate head motion.
 * 3. Provides phase-lead prediction via [predict] at GL draw time to compensate capture,
 *    ML Kit inference, and display scanout latency.
 */
class PredictiveEyeFilter(
    private val baseCutoffHz: Float,
    private val speedBeta: Float,
    private val velCutoffHz: Float = 5.0f,
    private val stationaryDeadzone: Float = 0.0018f,
    val maxPredictOffset: Float = 0.028f,
    private val unlockSpeedMps: Float = 0.055f,
    private val relockSpeedMps: Float = 0.015f
) {
    private var hasValue = false
    private var lastRaw = 0f
    private var pos = 0f
    private var vel = 0f
    private var settledPos = 0f
    private var settledVel = 0f
    private var isStationaryLocked = true
    private var deadzoneScale = 1f

    fun update(rawValue: Float, dtSec: Float): Pair<Float, Float> {
        if (!hasValue) {
            hasValue = true
            lastRaw = rawValue
            pos = rawValue
            vel = 0f
            settledPos = rawValue
            settledVel = 0f
            isStationaryLocked = true
            deadzoneScale = 1f
            return rawValue to 0f
        }

        val dt = dtSec.coerceIn(0.005f, 0.20f)
        val rawVel = (rawValue - lastRaw) / dt
        lastRaw = rawValue

        val alphaV = alphaFor(velCutoffHz, dt)
        vel += alphaV * (rawVel - vel)

        val cutoff = baseCutoffHz + speedBeta * abs(vel)
        val alphaP = alphaFor(cutoff, dt)
        val prevPos = pos
        pos += alphaP * (rawValue - pos)

        val posSpeed = abs(pos - prevPos) / dt
        val motionSpeed = maxOf(abs(vel), posSpeed)

        if (stationaryDeadzone <= 0f) {
            isStationaryLocked = false
            deadzoneScale = 0f
        } else if (isStationaryLocked) {
            if (abs(pos - settledPos) > stationaryDeadzone && posSpeed >= unlockSpeedMps) {
                isStationaryLocked = false
            }
        } else if (motionSpeed < relockSpeedMps && abs(pos - settledPos) <= 0.0005f) {
            isStationaryLocked = true
            deadzoneScale = 1f
        }

        if (!isStationaryLocked) {
            deadzoneScale = (deadzoneScale - dt * 10f).coerceAtLeast(0f)
        }

        val effDeadzone = stationaryDeadzone * deadzoneScale
        val delta = pos - settledPos
        val targetSettled = when {
            effDeadzone <= 0f -> pos
            abs(delta) <= effDeadzone -> settledPos
            else -> pos - sign(delta) * effDeadzone
        }
        val instSettledVel = (targetSettled - settledPos) / dt
        settledPos = targetSettled
        settledVel += alphaV * (instSettledVel - settledVel)
        if (abs(instSettledVel) < 1e-4f && abs(settledVel) < 0.005f) {
            settledVel = 0f
        }
        return settledPos to settledVel
    }

    fun reset() {
        hasValue = false
        lastRaw = 0f
        pos = 0f
        vel = 0f
        settledPos = 0f
        settledVel = 0f
        isStationaryLocked = true
        deadzoneScale = 1f
    }

    private fun alphaFor(cutoffHz: Float, dtSec: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoffHz.coerceAtLeast(1e-3f))
        return 1f / (1f + tau / dtSec)
    }

    companion object {
        fun predict(
            pos: Float,
            vel: Float,
            leadSec: Float,
            maxOffset: Float,
            velRampLow: Float = 0.055f,
            velRampHigh: Float = 0.140f
        ): Float {
            val speed = abs(vel)
            if (speed <= velRampLow || leadSec <= 0f || maxOffset <= 0f) {
                return pos
            }
            val gate = ((speed - velRampLow) / (velRampHigh - velRampLow)).coerceIn(0f, 1f)
            val smoothGate = gate * gate * (3f - 2f * gate)
            val lead = leadSec.coerceIn(0f, 0.095f)
            val offset = (vel * smoothGate * lead).coerceIn(-maxOffset, maxOffset)
            return pos + offset
        }
    }
}
