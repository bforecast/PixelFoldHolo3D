package com.pixelfold.holo3d.tracking

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sign

/**
 * Adaptive 1€ ("One Euro") low-pass filter with a continuous soft deadzone.
 * Eliminates stationary ML Kit detection micro-jitter while preserving responsive tracking
 * when the viewer intentionally moves their head. Pure Kotlin so JVM unit tests run directly.
 */
class OneEuroFilter(
    private val minCutoff: Float,
    private val beta: Float,
    private val dCutoff: Float = 1.0f,
    private val deadzone: Float = 0f
) {
    private var hasValue = false
    private var lastRaw = 0f
    private var lastFiltered = 0f
    private var lastDeriv = 0f
    private var settled = 0f

    fun filter(value: Float, dtSec: Float): Float {
        if (!hasValue) {
            hasValue = true
            lastRaw = value
            lastFiltered = value
            lastDeriv = 0f
            settled = value
            return value
        }

        val dt = dtSec.coerceIn(1e-3f, 0.25f)
        val rawDeriv = (value - lastRaw) / dt
        lastRaw = value

        val alphaD = alphaFor(dCutoff, dt)
        val deriv = lastDeriv + alphaD * (rawDeriv - lastDeriv)
        lastDeriv = deriv

        val cutoff = minCutoff + beta * abs(deriv)
        val alpha = alphaFor(cutoff, dt)
        val filtered = lastFiltered + alpha * (value - lastFiltered)
        lastFiltered = filtered

        if (deadzone <= 0f) {
            settled = filtered
        } else {
            val delta = filtered - settled
            if (abs(delta) > deadzone) {
                settled = filtered - sign(delta) * deadzone
            }
        }
        return settled
    }

    fun reset() {
        hasValue = false
        lastRaw = 0f
        lastFiltered = 0f
        lastDeriv = 0f
        settled = 0f
    }

    private fun alphaFor(cutoffHz: Float, dtSec: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoffHz.coerceAtLeast(1e-3f))
        return 1f / (1f + tau / dtSec)
    }
}
