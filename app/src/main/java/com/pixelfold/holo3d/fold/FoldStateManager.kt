package com.pixelfold.holo3d.fold

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.abs

data class FoldTelemetry(
    val hingeAngleDeg: Float = 118f,
    val hasHingeSensor: Boolean = false,
    val isManualAngle: Boolean = false,
    val manualAngleDeg: Float = 118f,
    val foldBoundsPx: Rect? = null,
    val isHorizontalFold: Boolean = true,
    val isHalfOpened: Boolean = false,
    val postureLabel: String = "TABLETOP",
    val hingeVelocityDegPerSec: Float = 0f,
    val hingePulseTimestampNs: Long = 0L
) {
    val effectiveAngleDeg: Float
        get() = if (isManualAngle || !hasHingeSensor) manualAngleDeg else hingeAngleDeg
}

/**
 * Combines Android's hardware hinge angle sensor (Sensor.TYPE_HINGE_ANGLE)
 * with Jetpack WindowManager's FoldingFeature layout bounds for Pixel Fold,
 * tracking live hinge velocity & interactive fold-pulse gestures.
 */
class FoldStateManager(
    private val activity: Activity,
    private val scope: CoroutineScope
) : SensorEventListener {

    private val sensorManager =
        activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val hingeSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)

    private val _telemetry = MutableStateFlow(
        FoldTelemetry(
            hasHingeSensor = hingeSensor != null,
            hingeAngleDeg = 118f,
            manualAngleDeg = 118f
        )
    )
    val telemetry: StateFlow<FoldTelemetry> = _telemetry.asStateFlow()

    private var prevAngle = 118f
    private var prevTimestampNs = 0L
    private var hasReceivedSensorSample = false
    private var windowJob: Job? = null

    fun start() {
        hingeSensor?.let { sensor ->
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
        windowJob?.cancel()
        windowJob = scope.launch {
            WindowInfoTracker.getOrCreate(activity)
                .windowLayoutInfo(activity)
                .collect { layoutInfo ->
                    val foldingFeature = layoutInfo.displayFeatures
                        .filterIsInstance<FoldingFeature>()
                        .firstOrNull()

                    _telemetry.update { current ->
                        if (foldingFeature == null) {
                            current.copy(
                                foldBoundsPx = null,
                                isHorizontalFold = true,
                                isHalfOpened = false,
                                postureLabel = computePostureLabel(
                                    current.effectiveAngleDeg,
                                    current.isManualAngle,
                                    current.hasHingeSensor,
                                    hasFeature = false
                                )
                            )
                        } else {
                            val isHoriz = foldingFeature.orientation == FoldingFeature.Orientation.HORIZONTAL
                            val isHalf = foldingFeature.state == FoldingFeature.State.HALF_OPENED
                            current.copy(
                                foldBoundsPx = foldingFeature.bounds,
                                isHorizontalFold = isHoriz,
                                isHalfOpened = isHalf,
                                postureLabel = computePostureLabel(
                                    current.effectiveAngleDeg,
                                    current.isManualAngle,
                                    current.hasHingeSensor,
                                    hasFeature = true,
                                    isHoriz = isHoriz
                                )
                            )
                        }
                    }
                }
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        windowJob?.cancel()
        windowJob = null
    }

    fun setManualOverride(enabled: Boolean, angleDeg: Float? = null) {
        _telemetry.update { current ->
            val targetAngle = (angleDeg ?: current.manualAngleDeg).coerceIn(60f, 180f)
            current.copy(
                isManualAngle = enabled,
                manualAngleDeg = targetAngle,
                postureLabel = computePostureLabel(
                    if (enabled || !current.hasHingeSensor) targetAngle else current.hingeAngleDeg,
                    enabled,
                    current.hasHingeSensor,
                    hasFeature = current.foldBoundsPx != null,
                    isHoriz = current.isHorizontalFold
                )
            )
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_HINGE_ANGLE) return
        val rawAngle = event.values[0].coerceIn(0f, 180f)
        val nowNs = event.timestamp

        if (!hasReceivedSensorSample) {
            prevAngle = rawAngle
            prevTimestampNs = nowNs
            hasReceivedSensorSample = true
        }

        val dtSec = ((nowNs - prevTimestampNs) / 1_000_000_000f).coerceAtLeast(0.01f)
        val velocity = (rawAngle - prevAngle) / dtSec
        prevAngle = rawAngle
        prevTimestampNs = nowNs

        val triggerPulse = abs(velocity) > 38f

        _telemetry.update { current ->
            current.copy(
                hingeAngleDeg = rawAngle,
                hingeVelocityDegPerSec = velocity,
                hingePulseTimestampNs = if (triggerPulse) System.nanoTime() else current.hingePulseTimestampNs,
                postureLabel = computePostureLabel(
                    if (current.isManualAngle) current.manualAngleDeg else rawAngle,
                    current.isManualAngle,
                    hasSensor = true,
                    hasFeature = current.foldBoundsPx != null,
                    isHoriz = current.isHorizontalFold
                )
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun computePostureLabel(
        angle: Float,
        isManual: Boolean,
        hasSensor: Boolean,
        hasFeature: Boolean,
        isHoriz: Boolean = true
    ): String {
        if (isManual || !hasSensor) return if (isHoriz) "MANUAL" else "BOOK MANUAL"
        if (!isHoriz && hasFeature) {
            return if (angle >= 168f) "FLAT" else "BOOK"
        }
        return when {
            angle >= 168f -> "FLAT"
            angle in 75f..155f -> "TABLETOP"
            angle < 75f -> "TIGHT FOLD"
            else -> "HALF-OPEN"
        }
    }
}
