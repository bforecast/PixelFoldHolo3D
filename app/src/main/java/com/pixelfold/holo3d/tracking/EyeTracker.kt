package com.pixelfold.holo3d.tracking

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.pixelfold.holo3d.math.OffAxisMath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs
import kotlin.math.hypot

enum class EyeTarget(val label: String) {
    MID("Mid"),
    LEFT("Left"),
    RIGHT("Right")
}

data class EyeTrackingState(
    val camX: Float = 0.056f,     // meters relative to camera optical axis (+right)
    val camY: Float = -0.010f,    // meters relative to camera optical axis (+up)
    val camZ: Float = 0.34f,      // meters from camera lens to viewer's eyes
    val gyroOffsetX: Float = 0f,
    val gyroOffsetY: Float = 0f,
    val isFaceLocked: Boolean = false,
    val isCameraActive: Boolean = false,
    val eyeOffsetXMm: Float = 0f,
    val eyeOffsetYMm: Float = -10f,
    val ipdMm: Float = 63f,
    val invertX: Boolean = false,
    val eyeTarget: EyeTarget = EyeTarget.MID,
    val activeRotationDeg: Int = 0,
    val faceBoxNorm: RectF? = null,
    val leftEyeNorm: PointF? = null,
    val rightEyeNorm: PointF? = null,
    val previewBitmap: Bitmap? = null,
    val frameCount: Int = 0
) {
    // Pure physical eye coordinates when face is locked (gyro never corrupts anamorphic geometry)
    val effectiveCamX: Float get() = if (isFaceLocked) camX else (camX + gyroOffsetX)
    val effectiveCamY: Float get() = if (isFaceLocked) camY else (camY + gyroOffsetY)
}

/**
 * Hardware-calibrated 3D eye tracker for Pixel Fold.
 *
 * Reads actual front-camera focal length & sensor dimensions from CameraCharacteristics
 * to estimate physically accurate (camX, camY, camZ) in meters via pinhole optics + IPD.
 */
class EyeTracker(private val context: Context) : SensorEventListener {

    companion object {
        private const val TAG = "HoloEye"

        /**
         * 1:1 physical IPD depth factor verified against Pixel Fold Camera 1 uncropped
         * intrinsics (`3280x2464`, `f = 2.50mm`, `tanHalf = 0.7347`).
         */
        internal const val EYE_LANDMARK_DEPTH_SCALE = 1.00f

        internal fun selectProbeRotation(
            cameraXRot: Int,
            lockedOverride: Int?,
            consecutiveMisses: Int,
            probeStep: Int
        ): Int {
            val upsideDownRot = (cameraXRot + 180) % 360
            if (lockedOverride != null && lockedOverride != upsideDownRot) {
                return lockedOverride
            }
            if (consecutiveMisses < 12) {
                return cameraXRot
            }
            val slot = ((probeStep % 6) + 6) % 6
            return when (slot) {
                4 -> (cameraXRot + 90) % 360
                5 -> (cameraXRot + 270) % 360
                else -> cameraXRot
            }
        }

        internal fun isPlausibleOverrideFace(
            eyeMidY: Float,
            boxTop: Float,
            boxHeight: Float
        ): Boolean {
            if (boxHeight <= 1f) return false
            val relY = (eyeMidY - boxTop) / boxHeight
            return relY in 0.12f..0.58f
        }
    }

    private val _state = MutableStateFlow(EyeTrackingState())
    val state: StateFlow<EyeTrackingState> = _state.asStateFlow()

    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile
    private var isReleased = false
    private val safeAnalysisExecutor = Executor { task ->
        if (!isReleased && !analysisExecutor.isShutdown) {
            try {
                analysisExecutor.execute(task)
            } catch (_: RejectedExecutionException) {
                // Ignore late ML Kit callbacks after release()
            }
        }
    }
    private val safeCompleteExecutor = Executor { task ->
        if (isReleased || analysisExecutor.isShutdown) {
            task.run()
        } else {
            try {
                analysisExecutor.execute(task)
            } catch (_: RejectedExecutionException) {
                task.run()
            }
        }
    }
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var boundCamera: Camera? = null
    private var shouldRunCamera = false

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    // Calibrated optical half-FOV tangents (queried from Camera2 characteristics, Pixel Fold default)
    private var tanHalfFovLong = 0.7347f   // 3.6736mm / (2 * 2.50mm)
    private var tanHalfFovShort = 0.5519f  // 2.7597mm / (2 * 2.50mm)

    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.10f)
            .build()
    )

    private var smoothX = 0.056f
    private var smoothY = 0f
    private var smoothZ = 0.34f
    private var hasLockedOnce = false
    private var lastCaptureTimeNs = 0L

    private var calEyeRelX = 0f
    private var calEyeRelY = 0.36f
    private var calIpdPerBoxW = 0.435f
    private var hasCalibratedBox = false

    private val filterX = PredictiveEyeFilter(
        baseCutoffHz = 1.2f,
        speedBeta = 26.0f,
        velCutoffHz = 3.2f,
        stationaryDeadzone = 0.0055f,
        maxPredictOffset = 0.024f
    )
    private val filterY = PredictiveEyeFilter(
        baseCutoffHz = 1.0f,
        speedBeta = 22.0f,
        velCutoffHz = 3.0f,
        stationaryDeadzone = 0.0065f,
        maxPredictOffset = 0.018f
    )
    private val filterZ = PredictiveEyeFilter(
        baseCutoffHz = 1.0f,
        speedBeta = 16.0f,
        velCutoffHz = 2.8f,
        stationaryDeadzone = 0.0110f,
        maxPredictOffset = 0.020f
    )

    private var targetFpsRange: Range<Int> = Range(30, 30)
    @Volatile
    var usesRealtimeTimestamps: Boolean = true
        private set

    @Volatile
    var onEyePoseUpdated: ((
        x: Float,
        y: Float,
        z: Float,
        vx: Float,
        vy: Float,
        vz: Float,
        captureTimeNs: Long,
        usesRealtimeClock: Boolean
    ) -> Unit)? = null

    private var baseAzimuth: Float? = null
    private var basePitch: Float? = null
    private var smoothGyroX = 0f
    private var smoothGyroY = 0f
    private val rotMatrix = FloatArray(9)
    private val orientAngles = FloatArray(3)

    private var probeIdx = 0
    private var consecutiveMisses = 0
    private var lockedRotationOverride: Int? = null
    private var displayRotation = Surface.ROTATION_90
    private var framesSeen = 0
    private var isBindingInFlight = false

    @Volatile
    var enablePreviewBitmap: Boolean = false

    @Volatile
    private var isProcessingFrame = false

    init {
        queryFrontCameraIntrinsics()
    }

    private fun queryFrontCameraIntrinsics() {
        try {
            val camMgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in camMgr.cameraIdList) {
                val chars = camMgr.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    val tsSource = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                    usesRealtimeTimestamps =
                        tsSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

                    val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    if (fpsRanges != null && fpsRanges.isNotEmpty()) {
                        targetFpsRange = fpsRanges
                            .filter { it.lower == it.upper && it.upper in 24..30 }
                            .maxByOrNull { it.upper }
                            ?: fpsRanges
                                .filter { it.upper >= 30 }
                                .maxWithOrNull(compareBy<Range<Int>> { it.lower }.thenBy { it.upper })
                            ?: Range(30, 30)
                    }

                    val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    if (focalLengths != null && focalLengths.isNotEmpty() && sensorSize != null) {
                        val f = focalLengths[0].coerceAtLeast(1.0f)
                        val longSide = maxOf(sensorSize.width, sensorSize.height)
                        val shortSide = minOf(sensorSize.width, sensorSize.height)
                        if (longSide > 0f && shortSide > 0f) {
                            tanHalfFovLong = (longSide * 0.5f) / f
                            tanHalfFovShort = (shortSide * 0.5f) / f
                            Log.d(
                                TAG,
                                "Front cam[$id] intrinsics: f=${f}mm sensor=${sensorSize.width}x${sensorSize.height}mm " +
                                    "tanHalf=(%.4f, %.4f) fpsRange=%s realtimeTs=%s".format(
                                        tanHalfFovLong,
                                        tanHalfFovShort,
                                        targetFpsRange,
                                        usesRealtimeTimestamps
                                    )
                            )
                        }
                    }
                    break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Using default Pixel Fold camera intrinsics", e)
        }
    }

    fun setDisplayRotation(rotation: Int) {
        val changed = displayRotation != rotation
        displayRotation = rotation
        imageAnalysis?.targetRotation = rotation
        if (changed) {
            lockedRotationOverride = null
            consecutiveMisses = 0
            probeIdx = 0
            Log.d(TAG, "Display rotation updated: $rotation")
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun startCamera(lifecycleOwner: LifecycleOwner, forceRebind: Boolean = false) {
        shouldRunCamera = true
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }

        val currentCamState = boundCamera?.cameraInfo?.cameraState?.value?.type
        if (!forceRebind && boundCamera != null &&
            (currentCamState == CameraState.Type.OPEN || currentCamState == CameraState.Type.OPENING)
        ) {
            return
        }
        if (isBindingInFlight && !forceRebind) return
        isBindingInFlight = true

        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            isBindingInFlight = false
            if (!shouldRunCamera || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                return@addListener
            }
            try {
                val provider = future.get()
                cameraProvider = provider

                val resolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(320, 240),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val analysisBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setTargetRotation(displayRotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                Camera2Interop.Extender(analysisBuilder)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
                val analysis = analysisBuilder.build()

                imageAnalysis?.let { prev -> provider.unbind(prev) }
                analysis.setAnalyzer(analysisExecutor, ::analyzeImage)

                val cam = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    analysis
                )
                imageAnalysis = analysis
                boundCamera = cam

                Log.d(TAG, "CameraX bound DEFAULT_FRONT_CAMERA targetRot=$displayRotation")
                _state.update { it.copy(isCameraActive = true) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to bind CameraX", e)
                boundCamera = null
                _state.update { it.copy(isCameraActive = false, isFaceLocked = false) }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stopCamera() {
        shouldRunCamera = false
        isBindingInFlight = false
        sensorManager.unregisterListener(this)
        imageAnalysis?.let { active ->
            cameraProvider?.unbind(active)
        }
        boundCamera = null
        imageAnalysis = null
        _state.update { it.copy(isCameraActive = false, isFaceLocked = false) }
    }

    fun release() {
        isReleased = true
        stopCamera()
        detector.close()
        analysisExecutor.shutdown()
    }

    fun setEyeOffsetXMm(offsetMm: Float) {
        _state.update { it.copy(eyeOffsetXMm = offsetMm) }
    }

    fun setEyeOffsetYMm(offsetMm: Float) {
        _state.update { it.copy(eyeOffsetYMm = offsetMm) }
    }

    fun setIpdMm(ipdMm: Float) {
        _state.update { it.copy(ipdMm = ipdMm.coerceIn(40f, 80f)) }
    }

    fun setInvertX(invert: Boolean) {
        _state.update { it.copy(invertX = invert) }
    }

    fun setEyeTarget(target: EyeTarget) {
        _state.update { it.copy(eyeTarget = target) }
    }

    fun recenterGyro() {
        baseAzimuth = null
        basePitch = null
        smoothGyroX = 0f
        smoothGyroY = 0f
        _state.update { it.copy(gyroOffsetX = 0f, gyroOffsetY = 0f) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR) return
        if (_state.value.isFaceLocked) return
        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
        SensorManager.getOrientation(rotMatrix, orientAngles)

        val azimuth = orientAngles[0]
        val pitch = orientAngles[1]
        if (baseAzimuth == null || basePitch == null) {
            baseAzimuth = azimuth
            basePitch = pitch
            return
        }

        var dYaw = azimuth - baseAzimuth!!
        while (dYaw > Math.PI) dYaw -= (2.0 * Math.PI).toFloat()
        while (dYaw < -Math.PI) dYaw += (2.0 * Math.PI).toFloat()
        val dPitch = pitch - basePitch!!

        baseAzimuth = baseAzimuth!! + 0.008f * dYaw
        basePitch = basePitch!! + 0.008f * dPitch

        val targetGyroX = (dYaw * 0.20f).coerceIn(-0.12f, 0.12f)
        val targetGyroY = (dPitch * 0.18f).coerceIn(-0.10f, 0.10f)
        smoothGyroX += 0.25f * (targetGyroX - smoothGyroX)
        smoothGyroY += 0.25f * (targetGyroY - smoothGyroY)

        _state.update { it.copy(gyroOffsetX = smoothGyroX, gyroOffsetY = smoothGyroY) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyzeImage(imageProxy: ImageProxy) {
        if (isProcessingFrame) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        isProcessingFrame = true
        framesSeen++

        val cameraXRot = imageProxy.imageInfo.rotationDegrees
        val captureTimeNs = imageProxy.imageInfo.timestamp
        val step = if (lockedRotationOverride == null && consecutiveMisses >= 12) probeIdx++ else 0
        val rotation = selectProbeRotation(cameraXRot, lockedRotationOverride, consecutiveMisses, step)

        val rotatedWidth =
            if (rotation == 90 || rotation == 270) imageProxy.height else imageProxy.width
        val rotatedHeight =
            if (rotation == 90 || rotation == 270) imageProxy.width else imageProxy.height

        val previewBmp = if (enablePreviewBitmap && framesSeen % 4 == 1) {
            buildLumaPreview(mediaImage.planes[0], imageProxy.width, imageProxy.height, rotation)
        } else {
            null
        }

        val inputImage = InputImage.fromMediaImage(mediaImage, rotation)
        detector.process(inputImage)
            .addOnSuccessListener(safeAnalysisExecutor) { faces ->
                if (isReleased) return@addOnSuccessListener
                val rawFace = faces.maxByOrNull {
                    it.boundingBox.width() * it.boundingBox.height()
                }
                val primaryFace = if (rawFace != null && rotation != cameraXRot) {
                    val le = rawFace.getLandmark(FaceLandmark.LEFT_EYE)?.position
                    val re = rawFace.getLandmark(FaceLandmark.RIGHT_EYE)?.position
                    val b = rawFace.boundingBox
                    if (le != null && re != null &&
                        isPlausibleOverrideFace((le.y + re.y) * 0.5f, b.top.toFloat(), b.height().toFloat())
                    ) {
                        rawFace
                    } else {
                        null
                    }
                } else {
                    rawFace
                }

                if (framesSeen % 30 == 1) {
                    Log.d(
                        TAG,
                        "frame=$framesSeen ${imageProxy.width}x${imageProxy.height} cxRot=$cameraXRot usedRot=$rotation faces=${faces.size}"
                    )
                }
                if (primaryFace != null) {
                    consecutiveMisses = 0
                    lockedRotationOverride = rotation
                    updateFromFace(
                        primaryFace,
                        rotatedWidth.toFloat(),
                        rotatedHeight.toFloat(),
                        rotation,
                        captureTimeNs,
                        previewBmp
                    )
                } else {
                    consecutiveMisses++
                    if (consecutiveMisses > 20) {
                        lockedRotationOverride = null
                    }
                    if (consecutiveMisses > 16) {
                        _state.update {
                            it.copy(
                                isFaceLocked = false,
                                activeRotationDeg = rotation,
                                faceBoxNorm = null,
                                leftEyeNorm = null,
                                rightEyeNorm = null,
                                previewBitmap = previewBmp ?: it.previewBitmap,
                                frameCount = framesSeen
                            )
                        }
                    } else if (previewBmp != null) {
                        _state.update { it.copy(previewBitmap = previewBmp, frameCount = framesSeen) }
                    }
                }
            }
            .addOnFailureListener(safeAnalysisExecutor) { e ->
                if (isReleased) return@addOnFailureListener
                Log.e(TAG, "ML Kit face detection failed", e)
                consecutiveMisses++
                _state.update { it.copy(isFaceLocked = false) }
            }
            .addOnCompleteListener(safeCompleteExecutor) {
                isProcessingFrame = false
                imageProxy.close()
            }
    }

    private fun buildLumaPreview(
        yPlane: android.media.Image.Plane,
        srcW: Int,
        srcH: Int,
        rotationDeg: Int
    ): Bitmap? {
        return try {
            val step = 8
            val dw = (srcW / step).coerceAtLeast(1)
            val dh = (srcH / step).coerceAtLeast(1)
            val pixels = IntArray(dw * dh)
            val buf = yPlane.buffer
            val rowStride = yPlane.rowStride
            val pixelStride = yPlane.pixelStride
            for (y in 0 until dh) {
                val srcRow = y * step * rowStride
                for (x in 0 until dw) {
                    val idx = srcRow + x * step * pixelStride
                    val luma = if (idx in 0 until buf.limit()) buf.get(idx).toInt() and 0xFF else 0
                    pixels[y * dw + x] = (0xFF shl 24) or (luma shl 16) or (luma shl 8) or luma
                }
            }
            val rawBmp = Bitmap.createBitmap(pixels, dw, dh, Bitmap.Config.ARGB_8888)
            val mat = Matrix().apply {
                postRotate(rotationDeg.toFloat())
                postScale(-1f, 1f)
            }
            val transformed = Bitmap.createBitmap(rawBmp, 0, 0, dw, dh, mat, false)
            if (transformed !== rawBmp) rawBmp.recycle()
            transformed
        } catch (_: Exception) {
            null
        }
    }

    private fun updateFromFace(
        face: Face,
        imgW: Float,
        imgH: Float,
        rotationDeg: Int,
        captureTimeNs: Long,
        previewBmp: Bitmap?
    ) {
        if (imgW <= 1f || imgH <= 1f) return

        val dtSec = if (lastCaptureTimeNs > 0L && captureTimeNs > lastCaptureTimeNs) {
            ((captureTimeNs - lastCaptureTimeNs) / 1_000_000_000f).coerceIn(0.008f, 0.20f)
        } else {
            0.033f
        }
        lastCaptureTimeNs = captureTimeNs

        val leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position

        val b = face.boundingBox
        val boxNorm = RectF(
            1f - (b.right / imgW),
            b.top / imgH,
            1f - (b.left / imgW),
            b.bottom / imgH
        )
        val leNorm = leftEye?.let { PointF(1f - it.x / imgW, it.y / imgH) }
        val reNorm = rightEye?.let { PointF(1f - it.x / imgW, it.y / imgH) }

        // Match optical half-FOV tangents to whether the rotated image is landscape or portrait
        val isLandscapeImg = imgW >= imgH
        val tanX = if (isLandscapeImg) tanHalfFovLong else tanHalfFovShort
        val tanY = if (isLandscapeImg) tanHalfFovShort else tanHalfFovLong
        val focalPx = (imgW * 0.5f) / tanX

        val ipdM = _state.value.ipdMm * 0.001f
        val effectiveIpdM = ipdM * EYE_LANDMARK_DEPTH_SCALE

        val xSign = if (_state.value.invertX) 1f else -1f
        val eyeCenterX: Float
        val eyeCenterY: Float
        val rawZ: Float

        val boxW = b.width().toFloat().coerceAtLeast(28f)
        val boxH = b.height().toFloat().coerceAtLeast(28f)

        val loggedIpdPx: Float
        if (leftEye != null && rightEye != null) {
            val midX = (leftEye.x + rightEye.x) * 0.5f
            val midY = (leftEye.y + rightEye.y) * 0.5f
            val leftWorldNx = xSign * ((leftEye.x / imgW) - 0.5f) * 2f
            val rightWorldNx = xSign * ((rightEye.x / imgW) - 0.5f) * 2f
            val viewerLeftEye = if (leftWorldNx <= rightWorldNx) leftEye else rightEye
            val viewerRightEye = if (leftWorldNx <= rightWorldNx) rightEye else leftEye
            when (_state.value.eyeTarget) {
                EyeTarget.MID -> {
                    eyeCenterX = midX
                    eyeCenterY = midY
                }
                EyeTarget.LEFT -> {
                    eyeCenterX = viewerLeftEye.x
                    eyeCenterY = viewerLeftEye.y
                }
                EyeTarget.RIGHT -> {
                    eyeCenterX = viewerRightEye.x
                    eyeCenterY = viewerRightEye.y
                }
            }
            val ipdPx = hypot(rightEye.x - leftEye.x, rightEye.y - leftEye.y).coerceAtLeast(10f)
            val correctedIpdPx = OffAxisMath.computeYawCorrectedIpdPx(ipdPx, face.headEulerAngleY)
            loggedIpdPx = correctedIpdPx
            rawZ = ((effectiveIpdM * focalPx) / correctedIpdPx).coerceIn(0.16f, 1.00f)

            // Continuously calibrate relative eye-to-box ratios so side-profile box fallback has zero jump
            if (b.width() > 28 && b.height() > 28) {
                val relX = ((eyeCenterX - b.exactCenterX()) / boxW).coerceIn(-0.35f, 0.35f)
                val relY = ((eyeCenterY - b.top) / boxH).coerceIn(0.15f, 0.55f)
                val ipdRatio = (correctedIpdPx / boxW).coerceIn(0.28f, 0.62f)
                if (!hasCalibratedBox) {
                    calEyeRelX = relX
                    calEyeRelY = relY
                    calIpdPerBoxW = ipdRatio
                    hasCalibratedBox = true
                } else {
                    calEyeRelX += 0.15f * (relX - calEyeRelX)
                    calEyeRelY += 0.15f * (relY - calEyeRelY)
                    calIpdPerBoxW += 0.15f * (ipdRatio - calIpdPerBoxW)
                }
            }
        } else {
            eyeCenterX = b.exactCenterX() + calEyeRelX * boxW
            eyeCenterY = b.top + calEyeRelY * boxH
            val estIpdPx = (calIpdPerBoxW * boxW).coerceAtLeast(10f)
            loggedIpdPx = estIpdPx
            rawZ = ((effectiveIpdM * focalPx) / estIpdPx).coerceIn(0.16f, 1.00f)
        }

        val nx = xSign * ((eyeCenterX / imgW) - 0.5f) * 2f
        val ny = -((eyeCenterY / imgH) - 0.5f) * 2f

        var clampedZ = rawZ
        val vx: Float
        val vy: Float
        val vz: Float
        if (!hasLockedOnce) {
            filterX.reset()
            filterY.reset()
            filterZ.reset()
            val (pz, zVel) = filterZ.update(clampedZ, dtSec)
            val rawX = nx * tanX * pz
            val rawY = ny * tanY * pz
            val (px, xVel) = filterX.update(rawX, dtSec)
            val (py, yVel) = filterY.update(rawY, dtSec)
            smoothX = px; vx = xVel
            smoothY = py; vy = yVel
            smoothZ = pz; vz = zVel
            hasLockedOnce = true
        } else {
            // Filter Z first so 320x240 IPD quantization doesn't couple depth noise into rawX/rawY
            clampedZ = clampedZ.coerceIn(smoothZ - 0.080f, smoothZ + 0.080f)
            val (pz, zVel) = filterZ.update(clampedZ, dtSec)
            val rawX = (nx * tanX * pz).coerceIn(smoothX - 0.085f, smoothX + 0.085f)
            val rawY = (ny * tanY * pz).coerceIn(smoothY - 0.065f, smoothY + 0.065f)
            val (px, xVel) = filterX.update(rawX, dtSec)
            val (py, yVel) = filterY.update(rawY, dtSec)
            smoothX = px; vx = xVel
            smoothY = py; vy = yVel
            smoothZ = pz; vz = zVel
        }

        val currentState = _state.value
        val finalX = smoothX + currentState.eyeOffsetXMm * 0.001f
        val finalY = smoothY + currentState.eyeOffsetYMm * 0.001f

        onEyePoseUpdated?.invoke(
            finalX,
            finalY,
            smoothZ,
            vx,
            vy,
            vz,
            captureTimeNs,
            usesRealtimeTimestamps
        )

        if (framesSeen % 30 == 1) {
            Log.d(
                TAG,
                "eye cam=(%.3f, %.3f, %.3f) v=(%.2f, %.2f) dt=%.0fms yaw=%.0f° ipdPx=%.1f".format(
                    finalX,
                    finalY,
                    smoothZ,
                    vx,
                    vy,
                    dtSec * 1000f,
                    face.headEulerAngleY,
                    loggedIpdPx
                )
            )
        }
        _state.update {
            it.copy(
                camX = finalX,
                camY = finalY,
                camZ = smoothZ,
                isFaceLocked = true,
                activeRotationDeg = rotationDeg,
                faceBoxNorm = boxNorm,
                leftEyeNorm = leNorm,
                rightEyeNorm = reNorm,
                previewBitmap = previewBmp ?: it.previewBitmap,
                frameCount = framesSeen
            )
        }
    }
}
