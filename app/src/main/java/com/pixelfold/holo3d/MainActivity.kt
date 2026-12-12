package com.pixelfold.holo3d

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.pixelfold.holo3d.databinding.ActivityMainBinding
import com.pixelfold.holo3d.fold.FoldStateManager
import com.pixelfold.holo3d.library.LoadedLibraryAsset
import com.pixelfold.holo3d.library.ModelLibraryRepository
import com.pixelfold.holo3d.library.SavedModelEntry
import com.pixelfold.holo3d.render.AnimatedGltfModel
import com.pixelfold.holo3d.render.HoloModelType
import com.pixelfold.holo3d.render.HoloRenderer
import com.pixelfold.holo3d.render.MsaaConfigChooser
import com.pixelfold.holo3d.render.ProjectionMode
import com.pixelfold.holo3d.tracking.EyeTarget
import com.pixelfold.holo3d.tracking.EyeTracker
import com.pixelfold.holo3d.ui.SketchfabDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var renderer: HoloRenderer
    private lateinit var foldManager: FoldStateManager
    private lateinit var eyeTracker: EyeTracker
    private lateinit var modelLibrary: ModelLibraryRepository

    private data class SavedViewingPreset(
        val modelScale: Float,
        val autoSpin: Boolean,
        val autoFaceViewer: Boolean,
        val objectYawDeg: Float,
        val manualPitchOffsetDeg: Float
    )

    private var isHudVisible = true
    private var isSetupVisible = false
    private var isModelDockVisible = false
    private var isReverseUpsideDown = false
    private var isApplyingPrefs = false
    private var activeSavedModelId: String? = null
    private var savedBeforeRuler: SavedViewingPreset? = null

    private companion object {
        const val PREFS_NAME = "foldgram_stage_prefs"
        const val KEY_PREFS_VERSION = "prefs_version"
        const val PREFS_CAL_VERSION = 7
        const val KEY_IPD_MM = "ipd_mm"
        const val KEY_EYE_OFFSET_X_MM = "eye_offset_x_mm"
        const val KEY_EYE_OFFSET_Y_MM = "eye_offset_y_mm"
        const val KEY_ANGLE_MATCH = "angle_match"
        const val KEY_UPPER_LOWER_BIAS = "upper_lower_bias"
        const val KEY_COLOR_SHIFT = "color_shift"
        const val KEY_INVERT_X = "invert_x"
        const val KEY_EYE_TARGET = "eye_target"
        const val KEY_PROJECTION_MODE = "projection_mode"
        const val KEY_AUTO_FACE_VIEWER = "auto_face_viewer"
    }

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                eyeTracker.startCamera(this)
            } else {
                Toast.makeText(
                    this,
                    getString(R.string.camera_permission_needed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private val openObjFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            Toast.makeText(this, "正在导入 3D 模型...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    modelLibrary.saveLocalImport(uri)
                }
                res.onSuccess { entry ->
                    refreshSavedModelChips()
                    loadSavedModelIntoRenderer(entry)
                }.onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        err.message ?: "无法解析 .glb / .zip / .obj 3D 模型",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersiveMode()
        requestHighRefreshRate()

        val dm = resources.displayMetrics
        val (wM, hM) = computePhysicalScreenMeters()
        renderer = HoloRenderer(dm.xdpi, dm.ydpi, wM, hM)

        binding.glSurfaceView.apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(MsaaConfigChooser())
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {
                    applySurfaceFrameRate(h.surface)
                }

                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                    applySurfaceFrameRate(h.surface)
                }

                override fun surfaceDestroyed(h: SurfaceHolder) = Unit
            })
        }

        foldManager = FoldStateManager(this, lifecycleScope)
        eyeTracker = EyeTracker(this).apply {
            onEyePoseUpdated = { x, y, z, vx, vy, vz, captureNs, isRealtime ->
                renderer.updateEyePose(x, y, z, vx, vy, vz, captureNs, isRealtime)
            }
        }
        modelLibrary = ModelLibraryRepository(this)
        renderer.onAnimationStateChanged = { hasAnim, playing, clipLabel ->
            runOnUiThread {
                updateAnimationPill(hasAnim, playing, clipLabel)
            }
        }
        syncDisplayRotation()

        setupUiControls()
        setupTouchFallback()
        observeState()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onStart() {
        super.onStart()
        foldManager.start()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            eyeTracker.startCamera(this)
        }
    }

    override fun onResume() {
        super.onResume()
        binding.glSurfaceView.onResume()
        requestHighRefreshRate()
        syncDisplayRotation()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            eyeTracker.startCamera(this)
        }
    }

    override fun onPause() {
        super.onPause()
        binding.glSurfaceView.onPause()
    }

    override fun onStop() {
        super.onStop()
        foldManager.stop()
        eyeTracker.stopCamera()
    }

    override fun onDestroy() {
        super.onDestroy()
        eyeTracker.release()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val dm = resources.displayMetrics
        renderer.updateDisplayDensity(dm.xdpi, dm.ydpi)
        syncDisplayRotation()
    }

    private fun syncDisplayRotation() {
        val rot = display?.rotation ?: Surface.ROTATION_0
        renderer.displayRotation = rot
        eyeTracker.setDisplayRotation(rot)
    }

    private fun computePhysicalScreenMeters(): Pair<Float, Float> {
        val dm = resources.displayMetrics
        val wM = (dm.widthPixels / dm.xdpi.coerceAtLeast(100f)) * 0.0254f
        val hM = (dm.heightPixels / dm.ydpi.coerceAtLeast(100f)) * 0.0254f
        return wM.coerceIn(0.05f, 0.30f) to hM.coerceIn(0.05f, 0.30f)
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun requestHighRefreshRate() {
        val currentDisplay = display ?: return
        val currentMode = currentDisplay.mode
        val bestMode = currentDisplay.supportedModes
            .filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
            .maxByOrNull { it.refreshRate } ?: currentMode
        val attrs = window.attributes
        var changed = false
        if (attrs.preferredDisplayModeId != bestMode.modeId) {
            attrs.preferredDisplayModeId = bestMode.modeId
            changed = true
        }
        if (attrs.preferredRefreshRate != bestMode.refreshRate) {
            attrs.preferredRefreshRate = bestMode.refreshRate
            changed = true
        }
        if (changed) {
            window.attributes = attrs
        }
    }

    private fun applySurfaceFrameRate(surface: Surface?) {
        if (surface == null || !surface.isValid) return
        try {
            surface.setFrameRate(120f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        } catch (_: Throwable) {
            // Best-effort hint; display mode preference already requested
        }
    }

    private fun setupUiControls() {
        binding.telemetryText.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                eyeTracker.startCamera(this, forceRebind = true)
                Toast.makeText(this, "Restarting eye tracker...", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnCalibrate.setOnClickListener {
            isSetupVisible = !isSetupVisible
            eyeTracker.enablePreviewBitmap = isSetupVisible
            binding.calibrationCard.visibility = if (isSetupVisible) View.VISIBLE else View.GONE
            if (isSetupVisible) {
                binding.rulerTelemetryBar.visibility = View.GONE
            } else if (renderer.activeModelType == HoloModelType.RULER) {
                binding.rulerTelemetryBar.visibility = View.VISIBLE
            }
        }

        binding.btnFlip180.setOnClickListener {
            isReverseUpsideDown = !isReverseUpsideDown
            requestedOrientation = if (isReverseUpsideDown) {
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            }
            applyChipStyle(binding.btnFlip180, isReverseUpsideDown)
        }

        binding.btnSetupDone.setOnClickListener {
            isSetupVisible = false
            eyeTracker.enablePreviewBitmap = false
            binding.calibrationCard.visibility = View.GONE
            if (renderer.activeModelType == HoloModelType.RULER) {
                binding.rulerTelemetryBar.visibility = View.VISIBLE
            }
        }

        binding.btnHideHud.setOnClickListener {
            setHudVisible(false)
        }

        binding.btnRecenter.setOnClickListener {
            eyeTracker.recenterGyro()
            renderer.resetObjectRotation()
            binding.seekModelPitch.progress = 45
            updateModelPitchLabel()
        }

        binding.calibrationCard.visibility = View.GONE
        binding.bottomDock.visibility = View.GONE
        binding.btnModelMenu.setOnClickListener {
            setModelDockVisible(!isModelDockVisible)
        }
        binding.scaleSlider.currentScale = 0.82f
        binding.scaleSlider.onScaleChanged = { scale ->
            renderer.modelScale = scale
        }

        binding.switchManualAngle.setOnCheckedChangeListener { _, isChecked ->
            val sliderAngle = 75f + binding.seekAngle.progress
            foldManager.setManualOverride(isChecked, sliderAngle)
        }

        binding.seekAngle.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val angle = (75 + progress).toFloat()
                    if (!binding.switchManualAngle.isChecked) {
                        binding.switchManualAngle.isChecked = true
                    }
                    foldManager.setManualOverride(true, angle)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekIpd.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ipdMm = (40 + progress).toFloat()
                eyeTracker.setIpdMm(ipdMm)
                binding.labelIpd.text = "IPD / DEPTH: ${ipdMm.toInt()} mm"
                if (fromUser && !isApplyingPrefs) saveStagePreferences()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekEyeOffset.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val offsetMm = (progress - 80).toFloat()
                eyeTracker.setEyeOffsetXMm(offsetMm)
                binding.labelEyeOffset.text =
                    "CAM OFFSET X: ${if (offsetMm >= 0) "+" else ""}${offsetMm.toInt()} mm"
                if (fromUser && !isApplyingPrefs) saveStagePreferences()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekEyeOffsetY.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val offsetMm = (progress - 80).toFloat()
                eyeTracker.setEyeOffsetYMm(offsetMm)
                binding.labelEyeOffsetY.text =
                    "CAM OFFSET Y: ${if (offsetMm >= 0) "+" else ""}${offsetMm.toInt()} mm"
                if (fromUser && !isApplyingPrefs) saveStagePreferences()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekHalfBalance.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val strength = progress * 0.05f
                renderer.angleMatchStrength = strength
                updateAngleBalanceLabel(renderer.isHorizontalFold)
                if (fromUser && !isApplyingPrefs) saveStagePreferences()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekUpperLowerBias.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val bias = (progress - 60) * 0.01f
                renderer.upperLowerBias = bias
                updateUpperLowerBiasLabel(bias)
                updateAngleBalanceLabel(renderer.isHorizontalFold)
                if (fromUser && !isApplyingPrefs) saveStagePreferences()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekColorShift.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val shift = (progress - 20) * 0.05f
                renderer.angleColorShift = shift
                updateColorShiftLabel(shift)
                if (fromUser && !isApplyingPrefs) saveStagePreferences()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekModelPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                renderer.manualPitchOffsetDeg = (progress - 45).toFloat()
                updateModelPitchLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnEyeMid.setOnClickListener {
            eyeTracker.setEyeTarget(EyeTarget.MID)
            updateEyeTargetChipStyles(EyeTarget.MID)
            saveStagePreferences()
        }
        binding.btnEyeLeft.setOnClickListener {
            eyeTracker.setEyeTarget(EyeTarget.LEFT)
            updateEyeTargetChipStyles(EyeTarget.LEFT)
            saveStagePreferences()
        }
        binding.btnEyeRight.setOnClickListener {
            eyeTracker.setEyeTarget(EyeTarget.RIGHT)
            updateEyeTargetChipStyles(EyeTarget.RIGHT)
            saveStagePreferences()
        }

        binding.switchInvertX.setOnCheckedChangeListener { _, isChecked ->
            eyeTracker.setInvertX(isChecked)
            if (!isApplyingPrefs) saveStagePreferences()
        }

        binding.btnModelCola.setOnClickListener {
            selectBuiltInModel(HoloModelType.COLA)
        }
        binding.btnModelDino.setOnClickListener {
            selectBuiltInModel(HoloModelType.DINO)
        }
        binding.btnModelDroid.setOnClickListener {
            selectBuiltInModel(HoloModelType.DROID)
        }
        binding.btnModelCore.setOnClickListener {
            selectBuiltInModel(HoloModelType.CORE)
        }
        binding.btnModelPillar.setOnClickListener {
            selectBuiltInModel(HoloModelType.PILLAR)
        }
        binding.btnModelRuler.setOnClickListener {
            selectBuiltInModel(HoloModelType.RULER)
        }
        binding.btnSketchfab.setOnClickListener {
            openSketchfabDialog()
        }
        binding.btnLoadObj.setOnClickListener {
            openObjFile.launch(arrayOf("*/*"))
        }
        binding.btnAnimPlayPause.setOnClickListener {
            renderer.toggleAnimationPlaying()
        }
        binding.btnAnimClip.setOnClickListener {
            renderer.cycleAnimationClip()
        }

        binding.btnToggleGrid.setOnClickListener {
            renderer.showGrid = !renderer.showGrid
            applyChipStyle(binding.btnToggleGrid, renderer.showGrid)
        }
        binding.btnToggleSpin.setOnClickListener {
            renderer.autoSpin = !renderer.autoSpin
            applyChipStyle(binding.btnToggleSpin, renderer.autoSpin)
        }
        binding.btnToggleFace.setOnClickListener {
            renderer.autoFaceViewer = !renderer.autoFaceViewer
            applyChipStyle(binding.btnToggleFace, renderer.autoFaceViewer)
            updateModelPitchLabel()
            saveStagePreferences()
        }
        binding.btnToggleProjection.setOnClickListener {
            val next = if (renderer.projectionMode == ProjectionMode.OFF_AXIS) {
                ProjectionMode.ORBIT
            } else {
                ProjectionMode.OFF_AXIS
            }
            setProjectionMode(next)
        }
        binding.btnToggleShadow.setOnClickListener {
            renderer.showDynamicShadows = !renderer.showDynamicShadows
            applyChipStyle(binding.btnToggleShadow, renderer.showDynamicShadows)
        }
        binding.btnProjOffAxis.setOnClickListener {
            setProjectionMode(ProjectionMode.OFF_AXIS)
        }
        binding.btnProjOrbit.setOnClickListener {
            setProjectionMode(ProjectionMode.ORBIT)
        }
        applyChipStyle(binding.btnToggleGrid, renderer.showGrid)
        applyChipStyle(binding.btnToggleSpin, renderer.autoSpin)
        applyChipStyle(binding.btnToggleFace, renderer.autoFaceViewer)
        applyChipStyle(binding.btnToggleShadow, renderer.showDynamicShadows)
        updateModelPitchLabel()
        setProjectionMode(renderer.projectionMode)
        loadStagePreferences()
        refreshSavedModelChips()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchFallback() {
        var lastX = 0f

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!isHudVisible) {
                        setHudVisible(true)
                        return true
                    }
                    if (isModelDockVisible) {
                        setModelDockVisible(false)
                        return true
                    }
                    return false
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    eyeTracker.recenterGyro()
                    renderer.resetObjectRotation()
                    binding.seekModelPitch.progress = 45
                    updateModelPitchLabel()
                    return true
                }
            }
        )

        binding.glSurfaceView.setOnTouchListener { v, event ->
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                }

                MotionEvent.ACTION_MOVE -> {
                    val w = v.width.coerceAtLeast(1).toFloat()
                    val dx = (event.x - lastX) / w
                    // Turntable gesture: horizontal drag turns the subject only around vertical Y
                    if (renderer.autoSpin) {
                        renderer.autoSpin = false
                        applyChipStyle(binding.btnToggleSpin, false)
                    }
                    renderer.addObjectRotationDelta(dx * 260f)
                    lastX = event.x
                }
            }
            true
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(foldManager.telemetry, eyeTracker.state) { fold, eye ->
                    fold to eye
                }.collect { (fold, eye) ->
                    val angle = fold.effectiveAngleDeg
                    renderer.hingeAngleDeg = angle
                    renderer.isHorizontalFold = fold.isHorizontalFold
                    renderer.hingePulseTimestampNs = fold.hingePulseTimestampNs
                    if (!eye.isFaceLocked) {
                        renderer.eyeCamX = eye.effectiveCamX
                        renderer.eyeCamY = eye.effectiveCamY
                        renderer.eyeCamZ = eye.camZ
                    }

                    val bounds = fold.foldBoundsPx
                    val totalW = binding.glSurfaceView.width
                    val totalH = binding.glSurfaceView.height
                    renderer.foldRatio = when {
                        bounds != null && fold.isHorizontalFold && totalH > 0 ->
                            bounds.centerY().toFloat() / totalH.toFloat()
                        bounds != null && !fold.isHorizontalFold && totalW > 0 ->
                            bounds.centerX().toFloat() / totalW.toFloat()
                        else -> 0.5f
                    }

                    val trackLabel = when {
                        eye.isFaceLocked -> "EYE LOCKED"
                        eye.isCameraActive -> "GYRO+CAM"
                        else -> "TOUCH"
                    }
                    binding.telemetryText.text =
                        "${fold.postureLabel} ${angle.roundToInt()}° • $trackLabel"

                    val dotColor = when {
                        eye.isFaceLocked -> 0xFF00E676.toInt()
                        eye.isCameraActive -> 0xFFFFB300.toInt()
                        else -> 0xFF4CE0FF.toInt()
                    }
                    val dotBg = binding.trackingDot.background as? GradientDrawable
                    dotBg?.setColor(dotColor)

                    val sensorTag = if (fold.hasHingeSensor && !fold.isManualAngle) "AUTO" else "MANUAL"
                    binding.labelAngle.text = "FOLD ANGLE: ${angle.roundToInt()}° ($sensorTag)"
                    if (!fold.isManualAngle) {
                        binding.seekAngle.progress = (angle.roundToInt() - 75).coerceIn(0, 105)
                    }
                    updateAngleBalanceLabel(fold.isHorizontalFold)
                    updateModelPitchLabel()

                    updateEyeTargetChipStyles(eye.eyeTarget)
                    binding.eyeFinderView.updateDetection(
                        locked = eye.isFaceLocked,
                        boxNorm = eye.faceBoxNorm,
                        leftEyeNorm = eye.leftEyeNorm,
                        rightEyeNorm = eye.rightEyeNorm,
                        previewBmp = eye.previewBitmap,
                        target = eye.eyeTarget,
                        invertHorizontal = eye.invertX
                    )
                    binding.eyeFinderLabel.text = if (eye.isFaceLocked) {
                        val ew = renderer.lastEyeWorld
                        String.format(
                            Locale.US,
                            "EYE: LOCKED (x=%+.0f y=%.0f z=%.0f cm • d=%.0f)",
                            ew.x * 100f,
                            ew.y * 100f,
                            ew.z * 100f,
                            eye.camZ * 100f
                        )
                    } else {
                        "EYE: SEARCHING (rot ${eye.activeRotationDeg}°, f#${eye.frameCount})"
                    }

                    if (renderer.activeModelType == HoloModelType.RULER && !isSetupVisible) {
                        val eyeW = renderer.lastEyeWorld
                        val projTag = if (renderer.projectionMode == ProjectionMode.OFF_AXIS) {
                            "真离轴"
                        } else {
                            "中心旋转"
                        }
                        binding.rulerTelemetryBar.visibility = View.VISIBLE
                        binding.rulerTelemetryBar.text = String.format(
                            Locale.US,
                            "EYE X:%+.1f Y:%.1f Z:%.1f cm • HINGE %d° • Z0 %.1f cm • %.2f× • %s",
                            eyeW.x * 100f,
                            eyeW.y * 100f,
                            eyeW.z * 100f,
                            angle.roundToInt(),
                            renderer.lastStageAnchorZ * 100f,
                            renderer.modelScale,
                            projTag
                        )
                    } else {
                        binding.rulerTelemetryBar.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun setHudVisible(visible: Boolean) {
        isHudVisible = visible
        binding.hudOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            Toast.makeText(this, "Tap anywhere to restore controls", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateModelPitchLabel() {
        val eff = renderer.lastEffectivePitchDeg.roundToInt()
        val eyeElev = renderer.lastEyeElevationDeg.roundToInt()
        val off = renderer.manualPitchOffsetDeg.roundToInt()
        val mode = if (renderer.autoFaceViewer && renderer.isHorizontalFold) {
            val isHingeCapped = off == 0 && kotlin.math.abs(eff) < (eyeElev - 6) && renderer.hingeAngleDeg < 170f
            if (isHingeCapped) {
                "AUTO 正对 • 眼仰角 ${eyeElev}° • 折角限幅"
            } else {
                "AUTO 正对 • 眼仰角 ${eyeElev}°"
            }
        } else {
            "TABLETOP"
        }
        val offStr = if (off == 0) "" else String.format(Locale.US, " %+d°", off)
        binding.labelModelPitch.text = "MODEL PITCH: $eff° ($mode$offStr)"
    }

    private fun updateAngleBalanceLabel(horizontalFold: Boolean) {
        val g1 = (renderer.lastFirstHalfGain.y * 100f).roundToInt()
        val g2 = (renderer.lastSecondHalfGain.y * 100f).roundToInt()
        val pair = if (horizontalFold) "U $g2% / L $g1%" else "L $g1% / R $g2%"
        binding.labelHalfBalance.text = String.format(
            Locale.US,
            "ANGLE MATCH: %.2f (%s)",
            renderer.angleMatchStrength,
            pair
        )
    }

    private fun setModelDockVisible(visible: Boolean) {
        isModelDockVisible = visible
        binding.bottomDock.visibility = if (visible) View.VISIBLE else View.GONE
        binding.btnModelMenu.setTextColor(if (visible) 0xFF4CE0FF.toInt() else 0xFFE2EEFF.toInt())
    }

    private fun updateEyeTargetChipStyles(selected: EyeTarget) {
        applyChipStyle(binding.btnEyeMid, selected == EyeTarget.MID)
        applyChipStyle(binding.btnEyeLeft, selected == EyeTarget.LEFT)
        applyChipStyle(binding.btnEyeRight, selected == EyeTarget.RIGHT)
    }

    private fun selectBuiltInModel(type: HoloModelType) {
        if (type == HoloModelType.RULER) {
            enterRulerCalibrationMode()
        } else {
            exitRulerCalibrationModeIfNeeded()
        }
        activeSavedModelId = null
        renderer.activeModelType = type
        updateModelChipStyles(type)
        updateAnimationPill(false, false, "")
    }

    private fun enterRulerCalibrationMode() {
        if (savedBeforeRuler == null) {
            savedBeforeRuler = SavedViewingPreset(
                modelScale = renderer.modelScale,
                autoSpin = renderer.autoSpin,
                autoFaceViewer = renderer.autoFaceViewer,
                objectYawDeg = renderer.objectYawDeg,
                manualPitchOffsetDeg = renderer.manualPitchOffsetDeg
            )
        }
        renderer.modelScale = 1.0f
        binding.scaleSlider.currentScale = 1.0f
        renderer.autoSpin = false
        renderer.autoFaceViewer = false
        renderer.objectYawDeg = 0f
        renderer.manualPitchOffsetDeg = 0f
        binding.seekModelPitch.progress = 45
        applyChipStyle(binding.btnToggleSpin, false)
        applyChipStyle(binding.btnToggleFace, false)
        updateModelPitchLabel()
    }

    private fun exitRulerCalibrationModeIfNeeded() {
        val saved = savedBeforeRuler ?: return
        savedBeforeRuler = null
        renderer.modelScale = saved.modelScale
        binding.scaleSlider.currentScale = saved.modelScale
        renderer.autoSpin = saved.autoSpin
        renderer.autoFaceViewer = saved.autoFaceViewer
        renderer.objectYawDeg = saved.objectYawDeg
        renderer.manualPitchOffsetDeg = saved.manualPitchOffsetDeg
        binding.seekModelPitch.progress = (saved.manualPitchOffsetDeg.roundToInt() + 45).coerceIn(0, 90)
        applyChipStyle(binding.btnToggleSpin, saved.autoSpin)
        applyChipStyle(binding.btnToggleFace, saved.autoFaceViewer)
        updateModelPitchLabel()
    }

    private fun setProjectionMode(mode: ProjectionMode) {
        renderer.projectionMode = mode
        val isOffAxis = mode == ProjectionMode.OFF_AXIS
        binding.btnToggleProjection.text = if (isOffAxis) "真离轴" else "中心旋转"
        applyChipStyle(binding.btnToggleProjection, isOffAxis)
        applyChipStyle(binding.btnProjOffAxis, isOffAxis)
        applyChipStyle(binding.btnProjOrbit, !isOffAxis)
        if (!isApplyingPrefs) saveStagePreferences()
    }

    private fun updateUpperLowerBiasLabel(bias: Float) {
        val pct = (bias * 100f).roundToInt()
        val tag = when {
            bias < -0.005f -> "上屏压暗"
            bias > 0.005f -> "下屏压暗"
            else -> "平衡"
        }
        binding.labelUpperLowerBias.text = String.format(
            Locale.US,
            "UP/LOW TRIM: %+d%% (%s)",
            pct,
            tag
        )
    }

    private fun updateColorShiftLabel(shift: Float) {
        val tag = when {
            shift > 0.02f -> "COOL"
            shift < -0.02f -> "WARM"
            else -> "NEUTRAL"
        }
        binding.labelColorShift.text = String.format(
            Locale.US,
            "ANGLE COLOR SHIFT: %+.2f (%s)",
            shift,
            tag
        )
    }

    private fun loadStagePreferences() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val storedVer = prefs.getInt(KEY_PREFS_VERSION, 0)
        if (storedVer == 0) {
            prefs.edit()
                .clear()
                .putInt(KEY_PREFS_VERSION, PREFS_CAL_VERSION)
                .putFloat(KEY_IPD_MM, 63f)
                .putFloat(KEY_EYE_OFFSET_X_MM, 0f)
                .putFloat(KEY_EYE_OFFSET_Y_MM, -10f)
                .putFloat(KEY_ANGLE_MATCH, 1.15f)
                .putFloat(KEY_UPPER_LOWER_BIAS, -0.10f)
                .putFloat(KEY_COLOR_SHIFT, 0.35f)
                .putBoolean(KEY_INVERT_X, false)
                .putString(KEY_EYE_TARGET, EyeTarget.MID.name)
                .putString(KEY_PROJECTION_MODE, ProjectionMode.OFF_AXIS.name)
                .putBoolean(KEY_AUTO_FACE_VIEWER, true)
                .apply()
        } else if (storedVer < PREFS_CAL_VERSION) {
            prefs.edit()
                .putInt(KEY_PREFS_VERSION, PREFS_CAL_VERSION)
                .putFloat(KEY_ANGLE_MATCH, 1.15f)
                .putFloat(KEY_UPPER_LOWER_BIAS, -0.10f)
                .putFloat(KEY_COLOR_SHIFT, 0.35f)
                .putString(KEY_PROJECTION_MODE, ProjectionMode.OFF_AXIS.name)
                .putBoolean(KEY_AUTO_FACE_VIEWER, true)
                .apply()
        }

        isApplyingPrefs = true
        try {
            val ipdMm = prefs.getFloat(KEY_IPD_MM, 63f).coerceIn(40f, 80f)
            val offXMm = prefs.getFloat(KEY_EYE_OFFSET_X_MM, 0f).coerceIn(-80f, 80f)
            val offYMm = prefs.getFloat(KEY_EYE_OFFSET_Y_MM, -10f).coerceIn(-80f, 80f)
            val angleMatch = prefs.getFloat(KEY_ANGLE_MATCH, 1.15f).coerceIn(0f, 6.0f)
            val upperLowerBias = prefs.getFloat(KEY_UPPER_LOWER_BIAS, -0.10f).coerceIn(-0.60f, 0.60f)
            val colorShift = prefs.getFloat(KEY_COLOR_SHIFT, 0.35f).coerceIn(-1f, 1f)
            val invertX = prefs.getBoolean(KEY_INVERT_X, false)
            val eyeTargetName = prefs.getString(KEY_EYE_TARGET, EyeTarget.MID.name)
            val eyeTarget = EyeTarget.entries.firstOrNull { it.name == eyeTargetName } ?: EyeTarget.MID
            val projName = prefs.getString(KEY_PROJECTION_MODE, ProjectionMode.OFF_AXIS.name)
            val projMode = ProjectionMode.entries.firstOrNull { it.name == projName } ?: ProjectionMode.OFF_AXIS
            val autoFace = prefs.getBoolean(KEY_AUTO_FACE_VIEWER, true)

            eyeTracker.setIpdMm(ipdMm)
            binding.seekIpd.progress = (ipdMm - 40f).roundToInt().coerceIn(0, 40)
            binding.labelIpd.text = "IPD / DEPTH: ${ipdMm.roundToInt()} mm"

            eyeTracker.setEyeOffsetXMm(offXMm)
            binding.seekEyeOffset.progress = (offXMm + 80f).roundToInt().coerceIn(0, 160)
            binding.labelEyeOffset.text =
                "CAM OFFSET X: ${if (offXMm >= 0) "+" else ""}${offXMm.roundToInt()} mm"

            eyeTracker.setEyeOffsetYMm(offYMm)
            binding.seekEyeOffsetY.progress = (offYMm + 80f).roundToInt().coerceIn(0, 160)
            binding.labelEyeOffsetY.text =
                "CAM OFFSET Y: ${if (offYMm >= 0) "+" else ""}${offYMm.roundToInt()} mm"

            renderer.angleMatchStrength = angleMatch
            binding.seekHalfBalance.progress = (angleMatch / 0.05f).roundToInt().coerceIn(0, 120)

            renderer.upperLowerBias = upperLowerBias
            binding.seekUpperLowerBias.progress = ((upperLowerBias * 100f) + 60f).roundToInt().coerceIn(0, 120)
            updateUpperLowerBiasLabel(upperLowerBias)
            updateAngleBalanceLabel(renderer.isHorizontalFold)

            renderer.angleColorShift = colorShift
            binding.seekColorShift.progress = ((colorShift / 0.05f) + 20f).roundToInt().coerceIn(0, 40)
            updateColorShiftLabel(colorShift)

            eyeTracker.setInvertX(invertX)
            binding.switchInvertX.isChecked = invertX

            eyeTracker.setEyeTarget(eyeTarget)
            updateEyeTargetChipStyles(eyeTarget)

            setProjectionMode(projMode)

            renderer.autoFaceViewer = autoFace
            applyChipStyle(binding.btnToggleFace, autoFace)
            updateModelPitchLabel()
        } finally {
            isApplyingPrefs = false
        }
    }

    private fun saveStagePreferences() {
        val eyeState = eyeTracker.state.value
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt(KEY_PREFS_VERSION, PREFS_CAL_VERSION)
            .putFloat(KEY_IPD_MM, eyeState.ipdMm)
            .putFloat(KEY_EYE_OFFSET_X_MM, eyeState.eyeOffsetXMm)
            .putFloat(KEY_EYE_OFFSET_Y_MM, eyeState.eyeOffsetYMm)
            .putFloat(KEY_ANGLE_MATCH, renderer.angleMatchStrength)
            .putFloat(KEY_UPPER_LOWER_BIAS, renderer.upperLowerBias)
            .putFloat(KEY_COLOR_SHIFT, renderer.angleColorShift)
            .putBoolean(KEY_INVERT_X, eyeState.invertX)
            .putString(KEY_EYE_TARGET, eyeState.eyeTarget.name)
            .putString(KEY_PROJECTION_MODE, renderer.projectionMode.name)
            .putBoolean(KEY_AUTO_FACE_VIEWER, renderer.autoFaceViewer)
            .apply()
    }

    private fun openSketchfabDialog() {
        val existing = supportFragmentManager.findFragmentByTag("sketchfab_dialog")
        if (existing != null) return
        val dialog = SketchfabDialogFragment.newInstance(
            isHorizontalFold = renderer.isHorizontalFold,
            foldRatio = renderer.foldRatio
        ).apply {
            onModelSelected = { entry ->
                refreshSavedModelChips()
                loadSavedModelIntoRenderer(entry)
            }
            onPreloadedModelReady = { entry, model ->
                refreshSavedModelChips()
                applyLoadedAnimatedModel(entry, model)
            }
            onLibraryChanged = {
                refreshSavedModelChips()
            }
        }
        dialog.show(supportFragmentManager, "sketchfab_dialog")
    }

    private fun applyLoadedAnimatedModel(entry: SavedModelEntry, model: AnimatedGltfModel) {
        exitRulerCalibrationModeIfNeeded()
        activeSavedModelId = entry.id
        renderer.setCustomAnimatedModel(model)
        updateModelChipStyles(HoloModelType.CUSTOM)
        val firstClip = model.animations.firstOrNull()?.name?.ifBlank { "Anim" }.orEmpty()
        val label = if (model.animations.size > 1) {
            "$firstClip 1/${model.animations.size}"
        } else {
            firstClip
        }
        updateAnimationPill(model.hasAnimations, model.hasAnimations, label)
    }

    private fun loadSavedModelIntoRenderer(entry: SavedModelEntry) {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                modelLibrary.loadEntry(entry)
            }
            when (loaded) {
                is LoadedLibraryAsset.AnimatedGltf -> applyLoadedAnimatedModel(entry, loaded.model)
                is LoadedLibraryAsset.StaticObj -> {
                    exitRulerCalibrationModeIfNeeded()
                    activeSavedModelId = entry.id
                    renderer.setCustomMesh(loaded.mesh)
                    updateModelChipStyles(HoloModelType.CUSTOM)
                    updateAnimationPill(false, false, "")
                }
                is LoadedLibraryAsset.Error -> {
                    Toast.makeText(this@MainActivity, loaded.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun refreshSavedModelChips() {
        val entries = modelLibrary.listEntries()
        val container = binding.savedModelsContainer
        container.removeAllViews()
        val density = resources.displayMetrics.density
        val marginStartPx = (6 * density).toInt()
        val padHPx = (11 * density).toInt()
        val padVPx = (6 * density).toInt()

        for (entry in entries) {
            val shortName = if (entry.name.length > 11) entry.name.take(10) + "…" else entry.name
            val label = if (entry.isAnimated) "▶ $shortName" else shortName
            val chip = TextView(this).apply {
                text = label
                textSize = 12f
                setPadding(padHPx, padVPx, padHPx, padVPx)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = marginStartPx
                }
                layoutParams = lp
                setOnClickListener {
                    loadSavedModelIntoRenderer(entry)
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("删除离线模型")
                        .setMessage("确认从本地模型库移除「${entry.name}」？")
                        .setPositiveButton("删除") { _, _ ->
                            modelLibrary.deleteEntry(entry.id)
                            if (activeSavedModelId == entry.id) {
                                selectBuiltInModel(HoloModelType.COLA)
                            }
                            refreshSavedModelChips()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                    true
                }
            }
            applyChipStyle(chip, renderer.activeModelType == HoloModelType.CUSTOM && activeSavedModelId == entry.id)
            chip.tag = entry.id
            container.addView(chip)
        }
    }

    private fun updateAnimationPill(hasAnim: Boolean, playing: Boolean, clipLabel: String) {
        if (!hasAnim || renderer.activeModelType != HoloModelType.CUSTOM) {
            binding.animControlPill.visibility = View.GONE
            return
        }
        binding.animControlPill.visibility = View.VISIBLE
        binding.btnAnimPlayPause.text = if (playing) "⏸" else "▶"
        binding.btnAnimClip.text = clipLabel.ifBlank { "Anim" }
    }

    private fun updateModelChipStyles(selected: HoloModelType) {
        applyChipStyle(binding.btnModelCola, selected == HoloModelType.COLA)
        applyChipStyle(binding.btnModelDino, selected == HoloModelType.DINO)
        applyChipStyle(binding.btnModelDroid, selected == HoloModelType.DROID)
        applyChipStyle(binding.btnModelCore, selected == HoloModelType.CORE)
        applyChipStyle(binding.btnModelPillar, selected == HoloModelType.PILLAR)
        applyChipStyle(binding.btnModelRuler, selected == HoloModelType.RULER)
        applyChipStyle(binding.btnLoadObj, selected == HoloModelType.CUSTOM && activeSavedModelId == null)
        for (i in 0 until binding.savedModelsContainer.childCount) {
            val child = binding.savedModelsContainer.getChildAt(i) as? TextView ?: continue
            val isActive = selected == HoloModelType.CUSTOM && (child.tag as? String) == activeSavedModelId
            applyChipStyle(child, isActive)
        }
    }

    private fun applyChipStyle(view: TextView, active: Boolean) {
        view.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip_idle)
        view.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFFB8C8DF.toInt())
    }
}
