package com.pixelfold.holo3d.render

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.pixelfold.holo3d.math.OffAxisMath
import com.pixelfold.holo3d.math.ScreenPlane
import com.pixelfold.holo3d.math.Vec3
import com.pixelfold.holo3d.tracking.PredictiveEyeFilter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

enum class ProjectionMode {
    OFF_AXIS,
    ORBIT
}

/**
 * Dual-Plane Off-Axis OpenGL ES 3.0 Renderer for Pixel Fold.
 *
 * Uses exact 1:1 physical fullscreen dimensions (recomputed from GLSurfaceView pixel size
 * and physical xdpi/ydpi) so straight 3D lines crossing the hinge crease stay collinear.
 */
class HoloRenderer(
    @Volatile var xdpi: Float,
    @Volatile var ydpi: Float,
    @Volatile var physicalWidthM: Float,
    @Volatile var physicalHeightM: Float
) : GLSurfaceView.Renderer {

    fun updateDisplayDensity(newXdpi: Float, newYdpi: Float) {
        xdpi = newXdpi.coerceAtLeast(100f)
        ydpi = newYdpi.coerceAtLeast(100f)
        if (viewWidthPx > 1 && viewHeightPx > 1) {
            physicalWidthM = (viewWidthPx / xdpi) * 0.0254f
            physicalHeightM = (viewHeightPx / ydpi) * 0.0254f
            cachedDotWidthPx = -1
        }
    }

    @Volatile var hingeAngleDeg: Float = 118f
    @Volatile var isHorizontalFold: Boolean = true
    @Volatile var displayRotation: Int = Surface.ROTATION_90
    @Volatile var foldRatio: Float = 0.5f

    @Volatile var eyeCamX: Float = 0.056f
    @Volatile var eyeCamY: Float = -0.010f
    @Volatile var eyeCamZ: Float = 0.34f

    @Volatile var modelScale: Float = 0.82f
    @Volatile var showGrid: Boolean = true
    @Volatile var showDynamicShadows: Boolean = true
    @Volatile var autoSpin: Boolean = false
    @Volatile var autoFaceViewer: Boolean = true
    @Volatile var projectionMode: ProjectionMode = ProjectionMode.OFF_AXIS
    @Volatile var manualPitchOffsetDeg: Float = 0f
    @Volatile var lastEffectivePitchDeg: Float = 0f
        private set
    @Volatile var lastEyeElevationDeg: Float = 38f
        private set
    @Volatile var lastStageAnchorZ: Float = 0.0369f
        private set
    @Volatile var objectYawDeg: Float = 18f
    @Volatile var hingePulseTimestampNs: Long = 0L
    @Volatile var angleMatchStrength: Float = 1.15f
    @Volatile var upperLowerBias: Float = -0.10f
    @Volatile var angleColorShift: Float = 0.35f
    @Volatile var lastFirstHalfGain: Vec3 = Vec3(1f, 1f, 1f)
        private set
    @Volatile var lastSecondHalfGain: Vec3 = Vec3(1f, 1f, 1f)
        private set

    fun addObjectRotationDelta(dYawDeg: Float) {
        objectYawDeg = (objectYawDeg + dYawDeg) % 360f
    }

    fun resetObjectRotation() {
        objectYawDeg = if (activeModelType == HoloModelType.RULER) 0f else 18f
        manualPitchOffsetDeg = 0f
    }

    @Volatile var activeModelType: HoloModelType = HoloModelType.COLA

    @Volatile private var customMesh: MeshData? = null
    @Volatile private var pendingCustomMesh: MeshData? = null
    @Volatile private var customTexturedModel: TexturedModel? = null
    @Volatile private var pendingCustomTexturedModel: TexturedModel? = null
    @Volatile private var pendingAnimatedModel: AnimatedGltfModel? = null
    @Volatile private var activeAnimatedModel: AnimatedGltfModel? = null
    @Volatile private var gltfAnimator: GltfAnimator? = null
    @Volatile private var pendingDeleteTexIds: IntArray? = null
    @Volatile private var pendingRecycleModel: AnimatedGltfModel? = null

    @Volatile var onAnimationStateChanged: ((hasAnim: Boolean, playing: Boolean, clipLabel: String) -> Unit)? = null

    @Volatile var lastEyeWorld: Vec3 = Vec3(0f, 0.22f, 0.28f)
        private set

    private var viewWidthPx = 1
    private var viewHeightPx = 1

    private var holoProgram = 0
    private var texturedProgram = 0
    private var skinnedTexturedProgram = 0
    private var dotProgram = 0
    private var ringProgram = 0
    private var ringDialProgram = 0
    private var shadowProgram = 0
    private var stageBackdropProgram = 0
    private var planarShadowProgram = 0
    private var planarShadowSkinnedProgram = 0
    private var hasStencilBuffer = false

    private lateinit var colaModel: TexturedModel
    private lateinit var rulerModel: TexturedModel
    private lateinit var dinoMesh: MeshData
    private lateinit var droidMesh: MeshData
    private lateinit var coreMesh: MeshData
    private lateinit var pillarMesh: MeshData
    private lateinit var floorShadowMesh: MeshData
    private lateinit var stageRingMesh: MeshData
    private lateinit var stageRingDial: TexturedPrimitive
    private lateinit var yawPointerMesh: MeshData

    private var firstSurfaceDots: MeshData? = null
    private var secondSurfaceDots: MeshData? = null
    @Volatile private var cachedDotWidthPx = -1
    private var cachedDotHeightPx = -1
    private var cachedDotHorizontal = true
    private var cachedDotRatio = -1f

    private data class EyePoseSnapshot(
        val x: Float,
        val y: Float,
        val z: Float,
        val vx: Float,
        val vy: Float,
        val vz: Float,
        val captureTimeNs: Long,
        val usesRealtimeClock: Boolean
    )

    @Volatile private var latestEyePose: EyePoseSnapshot? = null

    fun updateEyePose(
        x: Float,
        y: Float,
        z: Float,
        vx: Float,
        vy: Float,
        vz: Float,
        captureTimeNs: Long,
        usesRealtimeClock: Boolean
    ) {
        eyeCamX = x
        eyeCamY = y
        eyeCamZ = z
        latestEyePose = EyePoseSnapshot(x, y, z, vx, vy, vz, captureTimeNs, usesRealtimeClock)
    }

    private var hasRenderState = false
    private var renderEyeX = 0.056f
    private var renderEyeY = -0.010f
    private var renderEyeZ = 0.34f
    private var renderHingeAngleDeg = 118f
    private var renderFirstGain = Vec3(1f, 1f, 1f)
    private var renderSecondGain = Vec3(1f, 1f, 1f)
    private var renderFrameCounter = 0
    private var renderFpsWindowStartNs = System.nanoTime()

    private val firstVP = FloatArray(16)
    private val secondVP = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private var smoothAutoPitchDeg: Float = 0f
    private var wasAutoFaceActive: Boolean = false
    private val stageMatrix = FloatArray(16)
    private val pointerMatrix = FloatArray(16)
    private val shadowMatrix = FloatArray(16)
    private val planarShadowMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val animBaseMatrix = FloatArray(16)
    private val animNodeMatrix = FloatArray(16)
    private val backdropQuadBuffer = ByteBuffer
        .allocateDirect(6 * 3 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
    private var currentTotalYawDeg = 18f
    private var contactShadowAlpha = 1f
    private var frameUseEyeGroundedShadow = false
    private var frameStageOriginY = 0f
    private var frameStageOriginZ = 0f
    private var frameBaseY = 0f
    private var frameFloatY = 0f
    private var framePitchSin = 0f
    private var framePitchCos = 1f
    private var frameProjEye = Vec3(0f, 0.25f, 0.25f)

    private var startTimeNs = System.nanoTime()
    private var lastFrameNs = System.nanoTime()

    fun setCustomMesh(mesh: MeshData) {
        activeAnimatedModel?.let { old ->
            pendingDeleteTexIds = old.collectTextureIds()
            pendingRecycleModel = old
        }
        pendingAnimatedModel = null
        activeAnimatedModel = null
        gltfAnimator = null
        pendingCustomTexturedModel = null
        customTexturedModel = null
        pendingCustomMesh = mesh
        activeModelType = HoloModelType.CUSTOM
        onAnimationStateChanged?.invoke(false, false, "")
    }

    fun setCustomTexturedModel(model: TexturedModel) {
        activeAnimatedModel?.let { old ->
            pendingDeleteTexIds = old.collectTextureIds()
            pendingRecycleModel = old
        }
        pendingAnimatedModel = null
        activeAnimatedModel = null
        gltfAnimator = null
        pendingCustomMesh = null
        customMesh = null
        pendingCustomTexturedModel = model
        activeModelType = HoloModelType.CUSTOM
        onAnimationStateChanged?.invoke(false, false, "")
    }

    fun setCustomAnimatedModel(model: AnimatedGltfModel) {
        pendingCustomMesh = null
        customMesh = null
        pendingCustomTexturedModel = null
        customTexturedModel = null
        pendingAnimatedModel = model
        activeModelType = HoloModelType.CUSTOM
    }

    fun setAnimationPlaying(playing: Boolean) {
        val anim = gltfAnimator ?: return
        anim.isPlaying = playing
        notifyAnimState(anim)
    }

    fun toggleAnimationPlaying(): Boolean {
        val anim = gltfAnimator ?: return false
        anim.isPlaying = !anim.isPlaying
        notifyAnimState(anim)
        return anim.isPlaying
    }

    fun cycleAnimationClip(): String? {
        val anim = gltfAnimator ?: return null
        if (anim.model.animations.isEmpty()) return null
        val next = (anim.activeClipIndex + 1) % anim.model.animations.size
        val name = anim.setClip(next)
        notifyAnimState(anim)
        return name
    }

    fun currentAnimationStatus(): Triple<Boolean, Boolean, String> {
        val anim = gltfAnimator
        return if (activeModelType == HoloModelType.CUSTOM && anim != null && anim.model.hasAnimations) {
            Triple(true, anim.isPlaying, anim.currentClipDisplayLabel())
        } else {
            Triple(false, false, "")
        }
    }

    private fun notifyAnimState(anim: GltfAnimator) {
        onAnimationStateChanged?.invoke(
            anim.model.hasAnimations,
            anim.isPlaying,
            anim.currentClipDisplayLabel()
        )
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.004f, 0.006f, 0.012f, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        val stencilArr = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_STENCIL_BITS, stencilArr, 0)
        hasStencilBuffer = stencilArr[0] > 0
        Log.d("HoloRender", "Surface created: stencilBits=${stencilArr[0]}")

        holoProgram = createProgram(HOLO_VERT, HOLO_FRAG)
        texturedProgram = createProgram(TEX_VERT, TEX_FRAG)
        skinnedTexturedProgram = createProgram(TEX_SKINNED_VERT, TEX_FRAG)
        dotProgram = createProgram(SURFACE_DOT_VERT, SURFACE_DOT_FRAG)
        ringProgram = createProgram(RING_VERT, RING_FRAG)
        ringDialProgram = createProgram(RING_DIAL_VERT, RING_DIAL_FRAG)
        shadowProgram = createProgram(SHADOW_VERT, SHADOW_FRAG)
        stageBackdropProgram = createProgram(STAGE_BACKDROP_VERT, STAGE_BACKDROP_FRAG)
        planarShadowProgram = createProgram(PLANAR_SHADOW_VERT, PLANAR_SHADOW_FRAG)
        planarShadowSkinnedProgram = createProgram(PLANAR_SHADOW_SKINNED_VERT, PLANAR_SHADOW_FRAG)

        colaModel = ColaCanBuilder.buildCocaColaCan()
        rulerModel = RulerBuilder.buildCalibrationRuler()
        customTexturedModel?.resetGlTextures()
        activeAnimatedModel?.resetGlTextures()
        dinoMesh = ProceduralModels.buildHoloDino()
        droidMesh = ProceduralModels.buildHoloDroid()
        coreMesh = ProceduralModels.buildHoloCore()
        pillarMesh = ProceduralModels.buildCalibPillar()
        floorShadowMesh = ProceduralModels.buildFloorShadow()
        stageRingMesh = ProceduralModels.buildStageRing()
        stageRingDial = StageRingBuilder.buildStageRingDial()
        yawPointerMesh = StageRingBuilder.buildYawPointerMesh()
        firstSurfaceDots = null
        secondSurfaceDots = null
        cachedDotWidthPx = -1
        hasRenderState = false
        wasAutoFaceActive = false

        startTimeNs = System.nanoTime()
        lastFrameNs = startTimeNs
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidthPx = width.coerceAtLeast(1)
        viewHeightPx = height.coerceAtLeast(1)
        // Recompute exact fullscreen physical dimensions (fixes 2124 vs 2208 inset mismatch)
        physicalWidthM = (viewWidthPx / xdpi.coerceAtLeast(100f)) * 0.0254f
        physicalHeightM = (viewHeightPx / ydpi.coerceAtLeast(100f)) * 0.0254f
    }

    override fun onDrawFrame(gl: GL10?) {
        pendingDeleteTexIds?.let { ids ->
            if (ids.isNotEmpty()) GLES30.glDeleteTextures(ids.size, ids, 0)
            pendingDeleteTexIds = null
        }
        pendingRecycleModel?.let { old ->
            old.recycleBitmaps()
            pendingRecycleModel = null
        }
        pendingCustomMesh?.let {
            customMesh = it
            pendingCustomMesh = null
        }
        pendingCustomTexturedModel?.let {
            customTexturedModel = it
            pendingCustomTexturedModel = null
        }
        pendingAnimatedModel?.let { newModel ->
            pendingAnimatedModel = null
            val old = activeAnimatedModel
            if (old != null && old !== newModel) {
                val ids = old.collectTextureIds()
                if (ids.isNotEmpty()) GLES30.glDeleteTextures(ids.size, ids, 0)
                old.recycleBitmaps()
            }
            activeAnimatedModel = newModel
            val animator = GltfAnimator(newModel)
            gltfAnimator = animator
            notifyAnimState(animator)
        }

        val nowNs = System.nanoTime()
        val timeSec = (nowNs - startTimeNs) / 1_000_000_000f
        val dtSec = ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.1f)
        lastFrameNs = nowNs
        renderFrameCounter++
        if (renderFrameCounter >= 300) {
            val winSec = ((nowNs - renderFpsWindowStartNs) / 1_000_000_000f).coerceAtLeast(1e-3f)
            Log.d("HoloRender", "renderFps=%.1f".format(renderFrameCounter / winSec))
            renderFrameCounter = 0
            renderFpsWindowStartNs = nowNs
        }
        if (autoSpin) {
            objectYawDeg = (objectYawDeg + dtSec * 26f) % 360f
        }
        if (activeModelType == HoloModelType.CUSTOM) {
            gltfAnimator?.advance(dtSec)
        }

        val pulseAgeSec = ((nowNs - hingePulseTimestampNs) / 1_000_000_000f).coerceAtLeast(0f)
        val hingePulse = if (hingePulseTimestampNs > 0L && pulseAgeSec < 0.9f) {
            exp(-pulseAgeSec * 4.5f) * sin(pulseAgeSec * 14f).coerceAtLeast(0f)
        } else {
            0f
        }

        val pose = latestEyePose
        val targetEyeX: Float
        val targetEyeY: Float
        val targetEyeZ: Float
        if (pose != null) {
            val clockNowNs = if (pose.usesRealtimeClock) {
                SystemClock.elapsedRealtimeNanos()
            } else {
                nowNs
            }
            val rawAgeSec = (clockNowNs - pose.captureTimeNs) / 1_000_000_000f
            if (rawAgeSec in 0f..0.15f) {
                val leadSec = (rawAgeSec.coerceAtMost(0.080f) + 0.016f).coerceIn(0f, 0.090f)
                targetEyeX = PredictiveEyeFilter.predict(pose.x, pose.vx, leadSec, maxOffset = 0.024f)
                targetEyeY = PredictiveEyeFilter.predict(pose.y, pose.vy, leadSec, maxOffset = 0.018f)
                targetEyeZ = PredictiveEyeFilter.predict(pose.z, pose.vz, leadSec, maxOffset = 0.020f)
            } else {
                targetEyeX = eyeCamX
                targetEyeY = eyeCamY
                targetEyeZ = eyeCamZ
            }
        } else {
            targetEyeX = eyeCamX
            targetEyeY = eyeCamY
            targetEyeZ = eyeCamZ
        }

        val targetHinge = hingeAngleDeg
        val isFirstFrame = !hasRenderState
        if (isFirstFrame) {
            renderEyeX = targetEyeX
            renderEyeY = targetEyeY
            renderEyeZ = targetEyeZ
            renderHingeAngleDeg = targetHinge
            hasRenderState = true
        } else {
            // Speed-adaptive eye blend: calm sub-3mm noise floor while staying snappy on deliberate turns
            val dx = targetEyeX - renderEyeX
            val dy = targetEyeY - renderEyeY
            val dz = targetEyeZ - renderEyeZ
            val eyeDeltaM = sqrt(dx * dx + dy * dy + dz * dz)
            val blendRate = when {
                eyeDeltaM <= 0.003f -> 14f
                eyeDeltaM >= 0.015f -> 42f
                else -> 14f + ((eyeDeltaM - 0.003f) / 0.012f) * 28f
            }
            val eyeAlpha = (1f - exp(-dtSec * blendRate)).coerceIn(0f, 1f)
            renderEyeX += dx * eyeAlpha
            renderEyeY += dy * eyeAlpha
            renderEyeZ += dz * eyeAlpha

            if (abs(targetHinge - renderHingeAngleDeg) < 0.05f) {
                renderHingeAngleDeg = targetHinge
            } else {
                val hingeAlpha = (1f - exp(-dtSec * 18f)).coerceIn(0f, 1f)
                renderHingeAngleDeg += (targetHinge - renderHingeAngleDeg) * hingeAlpha
            }
        }

        val ratio = foldRatio.coerceIn(0.25f, 0.75f)
        val horizontal = isHorizontalFold
        val lowerHeightM = physicalHeightM * (1f - ratio)
        val geometry = if (horizontal) {
            OffAxisMath.computeTabletopGeometry(
                widthM = physicalWidthM,
                lowerHeightM = lowerHeightM,
                upperHeightM = physicalHeightM * ratio,
                hingeAngleDeg = renderHingeAngleDeg,
                displayRotation = displayRotation
            )
        } else {
            OffAxisMath.computeBookGeometry(
                leftWidthM = physicalWidthM * ratio,
                rightWidthM = physicalWidthM * (1f - ratio),
                heightM = physicalHeightM,
                hingeAngleDeg = renderHingeAngleDeg
            )
        }

        val eyeWorld = OffAxisMath.cameraToWorldEye(
            geometry = geometry,
            camX = renderEyeX,
            camY = renderEyeY,
            camZ = renderEyeZ
        )
        lastEyeWorld = eyeWorld

        val zAnchor = if (horizontal) {
            OffAxisMath.computeTabletopStageAnchorZ(lowerHeightM, renderHingeAngleDeg)
        } else {
            0f
        }
        lastStageAnchorZ = zAnchor
        val (projEye, headTurnYawDeg) = when (projectionMode) {
            ProjectionMode.OFF_AXIS -> eyeWorld to 0f
            ProjectionMode.ORBIT -> OffAxisMath.computeCenterAxisHeadOrbit(eyeWorld, zAnchor)
        }

        OffAxisMath.computeOffAxisViewProjection(projEye, geometry.firstPlane, firstVP)
        OffAxisMath.computeOffAxisViewProjection(projEye, geometry.secondPlane, secondVP)

        if (showGrid) {
            ensureSurfaceDots(ratio, horizontal)
        }
        val dotSizePx = ((xdpi / 25.4f) * 1.55f).coerceIn(6f, 18f)

        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.setIdentityM(stageMatrix, 0)
        Matrix.setIdentityM(shadowMatrix, 0)

        val bobY = if (activeModelType == HoloModelType.CORE) 0.0045f * sin(timeSec * 2.4f) else 0f
        val pulseJump = hingePulse * 0.018f
        val baseY = if (horizontal) 0f else -0.042f
        val ringRadius = if (horizontal) {
            OffAxisMath.computeStageRingRadius(physicalWidthM, lowerHeightM)
        } else {
            OffAxisMath.computeStageRingRadius(physicalHeightM, physicalWidthM * 0.5f)
        }

        Matrix.translateM(stageMatrix, 0, 0f, baseY, zAnchor)
        Matrix.scaleM(stageMatrix, 0, ringRadius, 1f, ringRadius)

        val s = (modelScale * (1f + hingePulse * 0.14f)).coerceIn(0.35f, 2.2f)
        val eyeElevDeg = OffAxisMath.computeEyeElevationDeg(eyeWorld, zAnchor)
        lastEyeElevationDeg = eyeElevDeg
        val autoActive = horizontal && autoFaceViewer && renderHingeAngleDeg < 170f
        val autoPitch = if (autoActive) {
            val targetAutoPitch = OffAxisMath.computeAutoFacePitchDeg(
                eyeWorld = eyeWorld,
                zAnchor = zAnchor,
                hingeAngleDeg = renderHingeAngleDeg
            )
            if (!wasAutoFaceActive || isFirstFrame) {
                smoothAutoPitchDeg = targetAutoPitch
            } else if (abs(targetAutoPitch - smoothAutoPitchDeg) > 4.0f) {
                val pitchAlpha = (1f - exp(-dtSec * 2.2f)).coerceIn(0f, 1f)
                smoothAutoPitchDeg += (targetAutoPitch - smoothAutoPitchDeg) * pitchAlpha
            }
            smoothAutoPitchDeg
        } else {
            0f
        }
        wasAutoFaceActive = autoActive

        val effectivePitchDeg = if (horizontal) {
            (autoPitch + manualPitchOffsetDeg).coerceIn(-65f, 35f)
        } else {
            manualPitchOffsetDeg.coerceIn(-45f, 45f)
        }
        lastEffectivePitchDeg = effectivePitchDeg

        currentTotalYawDeg = objectYawDeg + headTurnYawDeg

        val animM = if (activeModelType == HoloModelType.CUSTOM) activeAnimatedModel else null
        val (pitchLiftY, footOffX, footOffZ) = if (horizontal && abs(effectivePitchDeg) > 0.1f) {
            if (animM != null) {
                val gc = animM.computeExactGroundContact(effectivePitchDeg, currentTotalYawDeg, s)
                Triple(gc.liftY, gc.footCenterX, gc.footCenterZ)
            } else {
                val baseR = when (activeModelType) {
                    HoloModelType.COLA -> 0.0185f
                    HoloModelType.DROID -> 0.020f
                    HoloModelType.DINO -> 0.022f
                    HoloModelType.CORE -> 0.024f
                    HoloModelType.PILLAR -> 0.024f
                    HoloModelType.RULER -> 0.022f
                    HoloModelType.CUSTOM -> 0.020f
                }
                val pitchRad = Math.toRadians(effectivePitchDeg.toDouble()).toFloat()
                val lift = baseR * s * abs(sin(pitchRad))
                val zShift = (baseR * s * sin(pitchRad) * 0.6f).coerceIn(-0.022f, 0.022f)
                Triple(lift, 0f, zShift)
            }
        } else {
            Triple(0f, 0f, 0f)
        }

        val floatLiftY = (bobY + pulseJump).coerceAtLeast(0f)
        contactShadowAlpha = (1f / (1f + floatLiftY * 14f)).coerceIn(0.45f, 1.0f)

        val useEyeGrounded = horizontal && abs(effectivePitchDeg) > 0.1f
        val stageOriginY = baseY + bobY + pulseJump + pitchLiftY
        frameUseEyeGroundedShadow = useEyeGrounded
        frameStageOriginY = stageOriginY
        frameStageOriginZ = zAnchor
        frameBaseY = baseY
        frameFloatY = bobY + pulseJump
        val effPitchRad = Math.toRadians(effectivePitchDeg.toDouble()).toFloat()
        framePitchSin = sin(effPitchRad)
        framePitchCos = cos(effPitchRad)
        frameProjEye = projEye

        val contactScale = if (showDynamicShadows) s * 1.18f else s
        if (useEyeGrounded) {
            val contactCenter = OffAxisMath.projectPointToFloorFromEye(
                Vec3(0f, baseY + pitchLiftY, zAnchor),
                projEye,
                baseY
            )
            Matrix.translateM(shadowMatrix, 0, contactCenter.x, baseY, contactCenter.z)
        } else {
            Matrix.translateM(shadowMatrix, 0, footOffX, baseY, zAnchor + footOffZ)
        }
        Matrix.scaleM(shadowMatrix, 0, contactScale, 1f, contactScale)

        Matrix.translateM(modelMatrix, 0, 0f, stageOriginY, zAnchor)
        if (abs(effectivePitchDeg) > 0.1f) {
            Matrix.rotateM(modelMatrix, 0, effectivePitchDeg, 1f, 0f, 0f)
        }
        Matrix.rotateM(modelMatrix, 0, currentTotalYawDeg, 0f, 1f, 0f)
        Matrix.scaleM(modelMatrix, 0, s, s, s)

        val (targetFirstGain, targetSecondGain) = OffAxisMath.computeHalfColorCompensation(
            geometry = geometry,
            eyeWorld = eyeWorld,
            angleMatchStrength = angleMatchStrength,
            colorShift = angleColorShift,
            upperLowerBias = upperLowerBias
        )
        if (isFirstFrame) {
            renderFirstGain = targetFirstGain
            renderSecondGain = targetSecondGain
        } else {
            val gainAlpha = (1f - exp(-dtSec * 14f)).coerceIn(0f, 1f)
            renderFirstGain = Vec3(
                renderFirstGain.x + (targetFirstGain.x - renderFirstGain.x) * gainAlpha,
                renderFirstGain.y + (targetFirstGain.y - renderFirstGain.y) * gainAlpha,
                renderFirstGain.z + (targetFirstGain.z - renderFirstGain.z) * gainAlpha
            )
            renderSecondGain = Vec3(
                renderSecondGain.x + (targetSecondGain.x - renderSecondGain.x) * gainAlpha,
                renderSecondGain.y + (targetSecondGain.y - renderSecondGain.y) * gainAlpha,
                renderSecondGain.z + (targetSecondGain.z - renderSecondGain.z) * gainAlpha
            )
        }
        lastFirstHalfGain = renderFirstGain
        lastSecondHalfGain = renderSecondGain

        val stageCenter = Vec3(0f, baseY, zAnchor)

        if (horizontal) {
            val upperPx = (viewHeightPx * ratio).toInt().coerceIn(1, viewHeightPx - 1)
            val lowerPx = (viewHeightPx - upperPx).coerceAtLeast(1)
            val allowUpperFloorDecor = renderHingeAngleDeg >= 168f

            renderHalfPass(
                0, 0, viewWidthPx, lowerPx, firstVP, geometry.firstPlane, stageCenter,
                projEye, timeSec, hingePulse,
                firstSurfaceDots, dotSizePx, drawFloorDecor = true, isFloorPlane = true, halfGain = renderFirstGain
            )
            renderHalfPass(
                0, lowerPx, viewWidthPx, upperPx, secondVP, geometry.secondPlane, stageCenter,
                projEye, timeSec, hingePulse,
                secondSurfaceDots, dotSizePx, drawFloorDecor = allowUpperFloorDecor, isFloorPlane = false, halfGain = renderSecondGain
            )
        } else {
            val leftPx = (viewWidthPx * ratio).toInt().coerceIn(1, viewWidthPx - 1)
            val rightPx = (viewWidthPx - leftPx).coerceAtLeast(1)

            renderHalfPass(
                0, 0, leftPx, viewHeightPx, firstVP, geometry.firstPlane, stageCenter,
                projEye, timeSec, hingePulse,
                firstSurfaceDots, dotSizePx, drawFloorDecor = true, isFloorPlane = false, halfGain = renderFirstGain
            )
            renderHalfPass(
                leftPx, 0, rightPx, viewHeightPx, secondVP, geometry.secondPlane, stageCenter,
                projEye, timeSec, hingePulse,
                secondSurfaceDots, dotSizePx, drawFloorDecor = true, isFloorPlane = false, halfGain = renderSecondGain
            )
        }
    }

    private fun ensureSurfaceDots(ratio: Float, horizontal: Boolean) {
        if (firstSurfaceDots != null &&
            secondSurfaceDots != null &&
            viewWidthPx == cachedDotWidthPx &&
            viewHeightPx == cachedDotHeightPx &&
            horizontal == cachedDotHorizontal &&
            abs(ratio - cachedDotRatio) <= 0.002f
        ) {
            return
        }
        val (first, second) = ProceduralModels.buildSurfaceDots(
            physicalWidthM = physicalWidthM,
            physicalHeightM = physicalHeightM,
            foldRatio = ratio,
            horizontalFold = horizontal
        )
        firstSurfaceDots = first
        secondSurfaceDots = second
        cachedDotWidthPx = viewWidthPx
        cachedDotHeightPx = viewHeightPx
        cachedDotHorizontal = horizontal
        cachedDotRatio = ratio
    }

    private fun renderHalfPass(
        vpX: Int,
        vpY: Int,
        vpW: Int,
        vpH: Int,
        vpMatrix: FloatArray,
        activePlane: ScreenPlane,
        stageCenter: Vec3,
        eyeWorld: Vec3,
        timeSec: Float,
        hingePulse: Float,
        surfaceDotsMesh: MeshData?,
        dotSizePx: Float,
        drawFloorDecor: Boolean,
        isFloorPlane: Boolean,
        halfGain: Vec3
    ) {
        GLES30.glViewport(vpX, vpY, vpW, vpH)
        GLES30.glScissor(vpX, vpY, vpW, vpH)
        GLES30.glClear(
            GLES30.GL_COLOR_BUFFER_BIT or
                GLES30.GL_DEPTH_BUFFER_BIT or
                GLES30.GL_STENCIL_BUFFER_BIT
        )

        if (showDynamicShadows) {
            drawStageBackdrop(activePlane, vpMatrix, stageCenter, halfGain)
        }

        if (showGrid && surfaceDotsMesh != null) {
            drawSurfaceDots(surfaceDotsMesh, dotSizePx, halfGain)
        }

        if (drawFloorDecor) {
            drawStageRingDial(vpMatrix, stageMatrix, timeSec, hingePulse, halfGain)
            drawYawPointer(vpMatrix, stageMatrix, timeSec, hingePulse, halfGain)
            drawShadow(floorShadowMesh, vpMatrix, shadowMatrix, contactShadowAlpha)
        }

        if (showDynamicShadows) {
            drawDynamicPlanarShadow(activePlane, vpMatrix, isFloorPlane, halfGain)
        }

        val animModel = activeAnimatedModel
        val animator = gltfAnimator
        val customTex = customTexturedModel
        when {
            activeModelType == HoloModelType.COLA ->
                drawTexturedModel(colaModel, vpMatrix, modelMatrix, eyeWorld, hingePulse, halfGain)
            activeModelType == HoloModelType.RULER ->
                drawTexturedModel(rulerModel, vpMatrix, modelMatrix, eyeWorld, hingePulse, halfGain)
            activeModelType == HoloModelType.CUSTOM && animModel != null && animator != null ->
                drawAnimatedGltfModel(animModel, animator, vpMatrix, modelMatrix, eyeWorld, hingePulse, halfGain)
            activeModelType == HoloModelType.CUSTOM && customTex != null ->
                drawTexturedModel(customTex, vpMatrix, modelMatrix, eyeWorld, hingePulse, halfGain)
            else -> {
                val mesh = when (activeModelType) {
                    HoloModelType.DINO -> dinoMesh
                    HoloModelType.DROID -> droidMesh
                    HoloModelType.CORE -> coreMesh
                    HoloModelType.PILLAR -> pillarMesh
                    HoloModelType.CUSTOM -> customMesh ?: dinoMesh
                    HoloModelType.COLA, HoloModelType.RULER -> dinoMesh
                }
                drawHoloMesh(mesh, vpMatrix, modelMatrix, eyeWorld, timeSec, hingePulse, halfGain)
            }
        }
    }

    private fun drawAnimatedGltfModel(
        model: AnimatedGltfModel,
        animator: GltfAnimator,
        vpMatrix: FloatArray,
        stageMat: FloatArray,
        eyeWorld: Vec3,
        hingePulse: Float,
        halfGain: Vec3
    ) {
        Matrix.multiplyMM(animBaseMatrix, 0, stageMat, 0, model.normalizationMatrix, 0)

        for (node in model.nodes) {
            val mesh = model.meshes.getOrNull(node.meshIndex) ?: continue
            val skin = if (node.skinIndex in model.skins.indices) model.skins[node.skinIndex] else null
            val hasGpuSkin = skin != null && skin.joints.size <= GltfAnimator.MAX_GPU_JOINTS
            val hasCpuSkin = skin != null && skin.joints.size > GltfAnimator.MAX_GPU_JOINTS

            for (prim in mesh.primitives) {
                val useGpuSkin = prim.isSkinned && hasGpuSkin
                val useCpuSkin = prim.isSkinned && hasCpuSkin

                if (useGpuSkin) {
                    val jointCount = animator.fillGpuJointMatrices(node.skinIndex)
                    GLES30.glUseProgram(skinnedTexturedProgram)
                    GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(skinnedTexturedProgram, "uVP"), 1, false, vpMatrix, 0)
                    GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(skinnedTexturedProgram, "uModel"), 1, false, animBaseMatrix, 0)
                    if (jointCount > 0) {
                        GLES30.glUniformMatrix4fv(
                            GLES30.glGetUniformLocation(skinnedTexturedProgram, "uJointMatrices"),
                            jointCount,
                            false,
                            animator.jointPalette,
                            0
                        )
                    }
                    bindAndDrawSkinnedPrimitive(
                        skinnedTexturedProgram,
                        prim,
                        eyeWorld,
                        hingePulse,
                        halfGain,
                        useSkinAttrs = true,
                        overrideBuf = null
                    )
                } else if (useCpuSkin) {
                    val cpuBuf = animator.evaluateCpuSkinnedBuffer(prim, node.skinIndex)
                    GLES30.glUseProgram(texturedProgram)
                    Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, animBaseMatrix, 0)
                    GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(texturedProgram, "uMVP"), 1, false, mvpMatrix, 0)
                    GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(texturedProgram, "uModel"), 1, false, animBaseMatrix, 0)
                    bindAndDrawSkinnedPrimitive(
                        texturedProgram,
                        prim,
                        eyeWorld,
                        hingePulse,
                        halfGain,
                        useSkinAttrs = false,
                        overrideBuf = cpuBuf
                    )
                } else {
                    Matrix.multiplyMM(animNodeMatrix, 0, animBaseMatrix, 0, animator.worldMatrices[node.index], 0)
                    GLES30.glUseProgram(texturedProgram)
                    Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, animNodeMatrix, 0)
                    GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(texturedProgram, "uMVP"), 1, false, mvpMatrix, 0)
                    GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(texturedProgram, "uModel"), 1, false, animNodeMatrix, 0)
                    bindAndDrawSkinnedPrimitive(
                        texturedProgram,
                        prim,
                        eyeWorld,
                        hingePulse,
                        halfGain,
                        useSkinAttrs = false,
                        overrideBuf = null
                    )
                }
            }
        }
    }

    private fun bindAndDrawSkinnedPrimitive(
        program: Int,
        prim: SkinnedPrimitive,
        eyeWorld: Vec3,
        hingePulse: Float,
        halfGain: Vec3,
        useSkinAttrs: Boolean,
        overrideBuf: java.nio.FloatBuffer?
    ) {
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uEyePos"), eyeWorld.x, eyeWorld.y, eyeWorld.z)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPulse"), hingePulse)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uHalfGain"), halfGain.x, halfGain.y, halfGain.z)
        GLES30.glUniform4fv(GLES30.glGetUniformLocation(program, "uBaseColor"), 1, prim.baseColor, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uMetallic"), prim.metallic)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uRoughness"), prim.roughness)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uAlphaCutoff"), prim.alphaCutoff)

        val texId = ensureSkinnedTextureUploaded(prim)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHasTex"), if (texId != 0) 1 else 0)
        if (texId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTex"), 0)
        }

        val buf = overrideBuf ?: prim.staticOrGpuBuffer
        val strideBytes = if (useSkinAttrs) SkinnedPrimitive.STRIDE_SKINNED_BYTES else SkinnedPrimitive.STRIDE_STATIC_BYTES
        val aPos = GLES30.glGetAttribLocation(program, "aPos")
        val aNormal = GLES30.glGetAttribLocation(program, "aNormal")
        val aUv = GLES30.glGetAttribLocation(program, "aUv")
        val aJoints = if (useSkinAttrs) GLES30.glGetAttribLocation(program, "aJoints") else -1
        val aWeights = if (useSkinAttrs) GLES30.glGetAttribLocation(program, "aWeights") else -1

        if (aPos >= 0) {
            buf.position(0)
            GLES30.glEnableVertexAttribArray(aPos)
            GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, strideBytes, buf)
        }
        if (aNormal >= 0) {
            buf.position(3)
            GLES30.glEnableVertexAttribArray(aNormal)
            GLES30.glVertexAttribPointer(aNormal, 3, GLES30.GL_FLOAT, false, strideBytes, buf)
        }
        if (aUv >= 0) {
            buf.position(6)
            GLES30.glEnableVertexAttribArray(aUv)
            GLES30.glVertexAttribPointer(aUv, 2, GLES30.GL_FLOAT, false, strideBytes, buf)
        }
        if (aJoints >= 0) {
            buf.position(8)
            GLES30.glEnableVertexAttribArray(aJoints)
            GLES30.glVertexAttribPointer(aJoints, 4, GLES30.GL_FLOAT, false, strideBytes, buf)
        }
        if (aWeights >= 0) {
            buf.position(12)
            GLES30.glEnableVertexAttribArray(aWeights)
            GLES30.glVertexAttribPointer(aWeights, 4, GLES30.GL_FLOAT, false, strideBytes, buf)
        }

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, prim.vertexCount)

        if (aPos >= 0) GLES30.glDisableVertexAttribArray(aPos)
        if (aNormal >= 0) GLES30.glDisableVertexAttribArray(aNormal)
        if (aUv >= 0) GLES30.glDisableVertexAttribArray(aUv)
        if (aJoints >= 0) GLES30.glDisableVertexAttribArray(aJoints)
        if (aWeights >= 0) GLES30.glDisableVertexAttribArray(aWeights)
    }

    private fun ensureSkinnedTextureUploaded(prim: SkinnedPrimitive): Int {
        if (prim.glTextureId != 0) return prim.glTextureId
        val bmp = prim.textureBitmap ?: return 0
        if (bmp.isRecycled) return 0

        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (texId == 0) return 0

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        prim.glTextureId = texId
        return texId
    }

    private fun drawTexturedModel(
        model: TexturedModel,
        vpMatrix: FloatArray,
        modelMat: FloatArray,
        eyeWorld: Vec3,
        hingePulse: Float,
        halfGain: Vec3
    ) {
        GLES30.glUseProgram(texturedProgram)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMat, 0)

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(texturedProgram, "uMVP"), 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(texturedProgram, "uModel"), 1, false, modelMat, 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(texturedProgram, "uEyePos"), eyeWorld.x, eyeWorld.y, eyeWorld.z)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(texturedProgram, "uPulse"), hingePulse)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(texturedProgram, "uHalfGain"), halfGain.x, halfGain.y, halfGain.z)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(texturedProgram, "uAlphaCutoff"), -1.0f)

        val locBaseColor = GLES30.glGetUniformLocation(texturedProgram, "uBaseColor")
        val locMetallic = GLES30.glGetUniformLocation(texturedProgram, "uMetallic")
        val locRoughness = GLES30.glGetUniformLocation(texturedProgram, "uRoughness")
        val locHasTex = GLES30.glGetUniformLocation(texturedProgram, "uHasTex")
        val locTex = GLES30.glGetUniformLocation(texturedProgram, "uTex")

        val aPos = GLES30.glGetAttribLocation(texturedProgram, "aPos")
        val aNormal = GLES30.glGetAttribLocation(texturedProgram, "aNormal")
        val aUv = GLES30.glGetAttribLocation(texturedProgram, "aUv")

        for (prim in model.primitives) {
            val texId = ensureTextureUploaded(prim)
            GLES30.glUniform4fv(locBaseColor, 1, prim.baseColor, 0)
            GLES30.glUniform1f(locMetallic, prim.metallic)
            GLES30.glUniform1f(locRoughness, prim.roughness)
            GLES30.glUniform1i(locHasTex, if (texId != 0) 1 else 0)

            if (texId != 0) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
                GLES30.glUniform1i(locTex, 0)
            }

            val buf = prim.floatBuffer
            if (aPos >= 0) {
                buf.position(0)
                GLES30.glEnableVertexAttribArray(aPos)
                GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, TexturedPrimitive.STRIDE_BYTES, buf)
            }
            if (aNormal >= 0) {
                buf.position(3)
                GLES30.glEnableVertexAttribArray(aNormal)
                GLES30.glVertexAttribPointer(aNormal, 3, GLES30.GL_FLOAT, false, TexturedPrimitive.STRIDE_BYTES, buf)
            }
            if (aUv >= 0) {
                buf.position(6)
                GLES30.glEnableVertexAttribArray(aUv)
                GLES30.glVertexAttribPointer(aUv, 2, GLES30.GL_FLOAT, false, TexturedPrimitive.STRIDE_BYTES, buf)
            }

            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, prim.vertexCount)

            if (aPos >= 0) GLES30.glDisableVertexAttribArray(aPos)
            if (aNormal >= 0) GLES30.glDisableVertexAttribArray(aNormal)
            if (aUv >= 0) GLES30.glDisableVertexAttribArray(aUv)
        }
    }

    private fun ensureTextureUploaded(prim: TexturedPrimitive): Int {
        if (prim.glTextureId != 0) return prim.glTextureId
        val bmp = prim.textureBitmap ?: return 0
        if (bmp.isRecycled) return 0

        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (texId == 0) return 0

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        prim.glTextureId = texId
        return texId
    }

    private fun drawHoloMesh(
        mesh: MeshData,
        vpMatrix: FloatArray,
        modelMat: FloatArray,
        eyeWorld: Vec3,
        timeSec: Float,
        hingePulse: Float,
        halfGain: Vec3
    ) {
        GLES30.glUseProgram(holoProgram)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMat, 0)

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(holoProgram, "uMVP"), 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(holoProgram, "uModel"), 1, false, modelMat, 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(holoProgram, "uEyePos"), eyeWorld.x, eyeWorld.y, eyeWorld.z)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(holoProgram, "uTime"), timeSec)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(holoProgram, "uPulse"), hingePulse)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(holoProgram, "uHalfGain"), halfGain.x, halfGain.y, halfGain.z)

        bindInterleavedAttributes(holoProgram, mesh)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, mesh.vertexCount)
        disableInterleavedAttributes(holoProgram)
    }

    private fun drawStageBackdrop(
        plane: ScreenPlane,
        vpMatrix: FloatArray,
        stageCenter: Vec3,
        halfGain: Vec3
    ) {
        val pd = plane.pb + (plane.pc - plane.pa)
        backdropQuadBuffer.position(0)
        backdropQuadBuffer.put(plane.pa.x); backdropQuadBuffer.put(plane.pa.y); backdropQuadBuffer.put(plane.pa.z)
        backdropQuadBuffer.put(plane.pb.x); backdropQuadBuffer.put(plane.pb.y); backdropQuadBuffer.put(plane.pb.z)
        backdropQuadBuffer.put(pd.x); backdropQuadBuffer.put(pd.y); backdropQuadBuffer.put(pd.z)
        backdropQuadBuffer.put(plane.pa.x); backdropQuadBuffer.put(plane.pa.y); backdropQuadBuffer.put(plane.pa.z)
        backdropQuadBuffer.put(pd.x); backdropQuadBuffer.put(pd.y); backdropQuadBuffer.put(pd.z)
        backdropQuadBuffer.put(plane.pc.x); backdropQuadBuffer.put(plane.pc.y); backdropQuadBuffer.put(plane.pc.z)
        backdropQuadBuffer.position(0)

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(stageBackdropProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(stageBackdropProgram, "uVP"), 1, false, vpMatrix, 0)
        GLES30.glUniform3f(
            GLES30.glGetUniformLocation(stageBackdropProgram, "uStageCenter"),
            stageCenter.x, stageCenter.y, stageCenter.z
        )
        GLES30.glUniform3f(
            GLES30.glGetUniformLocation(stageBackdropProgram, "uHalfGain"),
            halfGain.x, halfGain.y, halfGain.z
        )

        val aPos = GLES30.glGetAttribLocation(stageBackdropProgram, "aPos")
        if (aPos >= 0) {
            GLES30.glEnableVertexAttribArray(aPos)
            GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, 3 * 4, backdropQuadBuffer)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6)
            GLES30.glDisableVertexAttribArray(aPos)
        }
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private fun drawDynamicPlanarShadow(
        plane: ScreenPlane,
        vpMatrix: FloatArray,
        isFloorPlane: Boolean,
        halfGain: Vec3
    ) {
        if (!OffAxisMath.computePlanarShadowMatrix(plane, SHADOW_LIGHT_DIR, planarShadowMatrix, SHADOW_BIAS_M)) {
            return
        }
        val planeNormal = OffAxisMath.planeNormal(plane)
        val planePoint = plane.pa + planeNormal * SHADOW_BIAS_M
        val alphaScale = if (hasStencilBuffer) 1.0f else 0.35f
        val isFloorFloat = if (isFloorPlane) 1.0f else 0.0f

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        if (hasStencilBuffer) {
            GLES30.glEnable(GLES30.GL_STENCIL_TEST)
            GLES30.glStencilMask(0xFF)
            GLES30.glStencilFunc(GLES30.GL_EQUAL, 0, 0xFF)
            GLES30.glStencilOp(GLES30.GL_KEEP, GLES30.GL_KEEP, GLES30.GL_INCR)
        }

        try {
            val animModel = activeAnimatedModel
            val animator = gltfAnimator
            val customTex = customTexturedModel
            when {
                activeModelType == HoloModelType.COLA ->
                    drawTexturedModelShadow(colaModel, vpMatrix, modelMatrix, planePoint, planeNormal, alphaScale, isFloorFloat, halfGain)
                activeModelType == HoloModelType.RULER ->
                    drawTexturedModelShadow(rulerModel, vpMatrix, modelMatrix, planePoint, planeNormal, alphaScale, isFloorFloat, halfGain)
                activeModelType == HoloModelType.CUSTOM && animModel != null && animator != null ->
                    drawAnimatedGltfShadow(animModel, animator, vpMatrix, modelMatrix, planePoint, planeNormal, alphaScale, isFloorFloat, halfGain)
                activeModelType == HoloModelType.CUSTOM && customTex != null ->
                    drawTexturedModelShadow(customTex, vpMatrix, modelMatrix, planePoint, planeNormal, alphaScale, isFloorFloat, halfGain)
                else -> {
                    val mesh = when (activeModelType) {
                        HoloModelType.DINO -> dinoMesh
                        HoloModelType.DROID -> droidMesh
                        HoloModelType.CORE -> coreMesh
                        HoloModelType.PILLAR -> pillarMesh
                        HoloModelType.CUSTOM -> customMesh ?: dinoMesh
                        HoloModelType.COLA, HoloModelType.RULER -> dinoMesh
                    }
                    drawMeshDataShadow(mesh, vpMatrix, modelMatrix, planePoint, planeNormal, alphaScale, isFloorFloat, halfGain)
                }
            }
        } finally {
            if (hasStencilBuffer) {
                GLES30.glDisable(GLES30.GL_STENCIL_TEST)
            }
            GLES30.glDepthMask(true)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        }
    }

    private fun bindCommonPlanarShadowUniforms(
        program: Int,
        vpMatrix: FloatArray,
        modelMat: FloatArray,
        planePoint: Vec3,
        planeNormal: Vec3,
        alphaScale: Float,
        isFloorFloat: Float,
        halfGain: Vec3
    ) {
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uVP"), 1, false, vpMatrix, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uModel"), 1, false, modelMat, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uShadowMat"), 1, false, planarShadowMatrix, 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uPlanePoint"), planePoint.x, planePoint.y, planePoint.z)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uPlaneNormal"), planeNormal.x, planeNormal.y, planeNormal.z)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uShadowAlphaScale"), alphaScale)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uIsFloor"), isFloorFloat)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uHalfGain"), halfGain.x, halfGain.y, halfGain.z)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseEyeGrounded"), if (frameUseEyeGroundedShadow) 1 else 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uStageOrigin"), 0f, frameStageOriginY, frameStageOriginZ)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uProjEye"), frameProjEye.x, frameProjEye.y, frameProjEye.z)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uBaseY"), frameBaseY)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uFloatY"), frameFloatY)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPitchSin"), framePitchSin)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPitchCos"), framePitchCos)
    }

    private fun drawMeshDataShadow(
        mesh: MeshData,
        vpMatrix: FloatArray,
        modelMat: FloatArray,
        planePoint: Vec3,
        planeNormal: Vec3,
        alphaScale: Float,
        isFloorFloat: Float,
        halfGain: Vec3
    ) {
        GLES30.glUseProgram(planarShadowProgram)
        bindCommonPlanarShadowUniforms(planarShadowProgram, vpMatrix, modelMat, planePoint, planeNormal, alphaScale, isFloorFloat, halfGain)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(planarShadowProgram, "uHasTex"), 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(planarShadowProgram, "uAlphaCutoff"), -1.0f)

        val buf = mesh.floatBuffer
        val aPos = GLES30.glGetAttribLocation(planarShadowProgram, "aPos")
        if (aPos >= 0) {
            buf.position(0)
            GLES30.glEnableVertexAttribArray(aPos)
            GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, MeshData.STRIDE_BYTES, buf)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, mesh.vertexCount)
            GLES30.glDisableVertexAttribArray(aPos)
        }
    }

    private fun drawTexturedModelShadow(
        model: TexturedModel,
        vpMatrix: FloatArray,
        modelMat: FloatArray,
        planePoint: Vec3,
        planeNormal: Vec3,
        alphaScale: Float,
        isFloorFloat: Float,
        halfGain: Vec3
    ) {
        GLES30.glUseProgram(planarShadowProgram)
        bindCommonPlanarShadowUniforms(planarShadowProgram, vpMatrix, modelMat, planePoint, planeNormal, alphaScale, isFloorFloat, halfGain)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(planarShadowProgram, "uHasTex"), 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(planarShadowProgram, "uAlphaCutoff"), -1.0f)

        val aPos = GLES30.glGetAttribLocation(planarShadowProgram, "aPos")
        if (aPos < 0) return

        for (prim in model.primitives) {
            val buf = prim.floatBuffer
            buf.position(0)
            GLES30.glEnableVertexAttribArray(aPos)
            GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, TexturedPrimitive.STRIDE_BYTES, buf)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, prim.vertexCount)
            GLES30.glDisableVertexAttribArray(aPos)
        }
    }

    private fun drawAnimatedGltfShadow(
        model: AnimatedGltfModel,
        animator: GltfAnimator,
        vpMatrix: FloatArray,
        stageMat: FloatArray,
        planePoint: Vec3,
        planeNormal: Vec3,
        alphaScale: Float,
        isFloorFloat: Float,
        halfGain: Vec3
    ) {
        Matrix.multiplyMM(animBaseMatrix, 0, stageMat, 0, model.normalizationMatrix, 0)

        for (node in model.nodes) {
            val mesh = model.meshes.getOrNull(node.meshIndex) ?: continue
            val skin = if (node.skinIndex in model.skins.indices) model.skins[node.skinIndex] else null
            val hasGpuSkin = skin != null && skin.joints.size <= GltfAnimator.MAX_GPU_JOINTS
            val hasCpuSkin = skin != null && skin.joints.size > GltfAnimator.MAX_GPU_JOINTS

            for (prim in mesh.primitives) {
                val useGpuSkin = prim.isSkinned && hasGpuSkin
                val useCpuSkin = prim.isSkinned && hasCpuSkin

                if (useGpuSkin) {
                    val jointCount = animator.fillGpuJointMatrices(node.skinIndex)
                    GLES30.glUseProgram(planarShadowSkinnedProgram)
                    bindCommonPlanarShadowUniforms(
                        planarShadowSkinnedProgram, vpMatrix, animBaseMatrix,
                        planePoint, planeNormal, alphaScale, isFloorFloat, halfGain
                    )
                    if (jointCount > 0) {
                        GLES30.glUniformMatrix4fv(
                            GLES30.glGetUniformLocation(planarShadowSkinnedProgram, "uJointMatrices"),
                            jointCount,
                            false,
                            animator.jointPalette,
                            0
                        )
                    }
                    bindAndDrawSkinnedShadowPrimitive(
                        planarShadowSkinnedProgram,
                        prim,
                        useSkinAttrs = true,
                        overrideBuf = null
                    )
                } else if (useCpuSkin) {
                    val cpuBuf = animator.evaluateCpuSkinnedBuffer(prim, node.skinIndex)
                    GLES30.glUseProgram(planarShadowProgram)
                    bindCommonPlanarShadowUniforms(
                        planarShadowProgram, vpMatrix, animBaseMatrix,
                        planePoint, planeNormal, alphaScale, isFloorFloat, halfGain
                    )
                    bindAndDrawSkinnedShadowPrimitive(
                        planarShadowProgram,
                        prim,
                        useSkinAttrs = false,
                        overrideBuf = cpuBuf
                    )
                } else {
                    Matrix.multiplyMM(animNodeMatrix, 0, animBaseMatrix, 0, animator.worldMatrices[node.index], 0)
                    GLES30.glUseProgram(planarShadowProgram)
                    bindCommonPlanarShadowUniforms(
                        planarShadowProgram, vpMatrix, animNodeMatrix,
                        planePoint, planeNormal, alphaScale, isFloorFloat, halfGain
                    )
                    bindAndDrawSkinnedShadowPrimitive(
                        planarShadowProgram,
                        prim,
                        useSkinAttrs = false,
                        overrideBuf = null
                    )
                }
            }
        }
    }

    private fun bindAndDrawSkinnedShadowPrimitive(
        program: Int,
        prim: SkinnedPrimitive,
        useSkinAttrs: Boolean,
        overrideBuf: java.nio.FloatBuffer?
    ) {
        val texId = if (prim.alphaCutoff >= 0f) ensureSkinnedTextureUploaded(prim) else 0
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uAlphaCutoff"), prim.alphaCutoff)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHasTex"), if (texId != 0) 1 else 0)
        if (texId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTex"), 0)
        }

        val buf = overrideBuf ?: prim.staticOrGpuBuffer
        val strideBytes = if (useSkinAttrs) SkinnedPrimitive.STRIDE_SKINNED_BYTES else SkinnedPrimitive.STRIDE_STATIC_BYTES
        val aPos = GLES30.glGetAttribLocation(program, "aPos")
        val aUv = if (texId != 0) GLES30.glGetAttribLocation(program, "aUv") else -1
        val aJoints = if (useSkinAttrs) GLES30.glGetAttribLocation(program, "aJoints") else -1
        val aWeights = if (useSkinAttrs) GLES30.glGetAttribLocation(program, "aWeights") else -1

        if (aPos >= 0) {
            buf.position(0)
            GLES30.glEnableVertexAttribArray(aPos)
            GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, strideBytes, buf)
        }
        if (aUv >= 0) {
            buf.position(6)
            GLES30.glEnableVertexAttribArray(aUv)
            GLES30.glVertexAttribPointer(aUv, 2, GLES30.GL_FLOAT, false, strideBytes, buf)
        }
        if (aJoints >= 0) {
            buf.position(8)
            GLES30.glEnableVertexAttribArray(aJoints)
            GLES30.glVertexAttribPointer(aJoints, 4, GLES30.GL_FLOAT, false, strideBytes, buf)
        }
        if (aWeights >= 0) {
            buf.position(12)
            GLES30.glEnableVertexAttribArray(aWeights)
            GLES30.glVertexAttribPointer(aWeights, 4, GLES30.GL_FLOAT, false, strideBytes, buf)
        }

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, prim.vertexCount)

        if (aPos >= 0) GLES30.glDisableVertexAttribArray(aPos)
        if (aUv >= 0) GLES30.glDisableVertexAttribArray(aUv)
        if (aJoints >= 0) GLES30.glDisableVertexAttribArray(aJoints)
        if (aWeights >= 0) GLES30.glDisableVertexAttribArray(aWeights)
    }

    private fun drawShadow(mesh: MeshData, vpMatrix: FloatArray, shadowMat: FloatArray, alphaScale: Float = 1.0f) {
        GLES30.glUseProgram(shadowProgram)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, shadowMat, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(shadowProgram, "uMVP"), 1, false, mvpMatrix, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(shadowProgram, "uAlphaScale"), alphaScale)
        bindInterleavedAttributes(shadowProgram, mesh)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, mesh.vertexCount)
        disableInterleavedAttributes(shadowProgram)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private fun drawStageRingDial(
        vpMatrix: FloatArray,
        stageMat: FloatArray,
        timeSec: Float,
        hingePulse: Float,
        halfGain: Vec3
    ) {
        val texId = ensureDialTextureUploaded(stageRingDial)
        if (texId == 0) {
            drawRing(stageRingMesh, vpMatrix, stageMat, timeSec, hingePulse, halfGain)
            return
        }

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(ringDialProgram)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, stageMat, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(ringDialProgram, "uMVP"), 1, false, mvpMatrix, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(ringDialProgram, "uTime"), timeSec)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(ringDialProgram, "uPulse"), hingePulse)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(ringDialProgram, "uHalfGain"), halfGain.x, halfGain.y, halfGain.z)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(ringDialProgram, "uTex"), 0)

        val buf = stageRingDial.floatBuffer
        val aPos = GLES30.glGetAttribLocation(ringDialProgram, "aPos")
        val aUv = GLES30.glGetAttribLocation(ringDialProgram, "aUv")
        // Android ARGB_8888 bitmaps uploaded via GLUtils.texImage2D carry premultiplied RGB
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        try {
            if (aPos >= 0) {
                buf.position(0)
                GLES30.glEnableVertexAttribArray(aPos)
                GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, TexturedPrimitive.STRIDE_BYTES, buf)
            }
            if (aUv >= 0) {
                buf.position(6)
                GLES30.glEnableVertexAttribArray(aUv)
                GLES30.glVertexAttribPointer(aUv, 2, GLES30.GL_FLOAT, false, TexturedPrimitive.STRIDE_BYTES, buf)
            }
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, stageRingDial.vertexCount)
        } finally {
            if (aPos >= 0) GLES30.glDisableVertexAttribArray(aPos)
            if (aUv >= 0) GLES30.glDisableVertexAttribArray(aUv)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glDepthMask(true)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        }
    }

    private fun ensureDialTextureUploaded(prim: TexturedPrimitive): Int {
        if (prim.glTextureId != 0) return prim.glTextureId
        val bmp = prim.textureBitmap ?: return 0
        if (bmp.isRecycled) return 0

        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (texId == 0) return 0

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        prim.glTextureId = texId
        return texId
    }

    private fun drawYawPointer(
        vpMatrix: FloatArray,
        stageMat: FloatArray,
        timeSec: Float,
        hingePulse: Float,
        halfGain: Vec3
    ) {
        val signedYaw = StageRingBuilder.normalizeSignedYawDeg(currentTotalYawDeg)
        if (abs(signedYaw) > 96f) return

        System.arraycopy(stageMat, 0, pointerMatrix, 0, 16)
        Matrix.rotateM(pointerMatrix, 0, signedYaw, 0f, 1f, 0f)

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(ringProgram)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, pointerMatrix, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(ringProgram, "uMVP"), 1, false, mvpMatrix, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(ringProgram, "uTime"), timeSec)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(ringProgram, "uPulse"), hingePulse)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(ringProgram, "uHalfGain"), halfGain.x, halfGain.y, halfGain.z)
        bindInterleavedAttributes(ringProgram, yawPointerMesh)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, yawPointerMesh.vertexCount)
        disableInterleavedAttributes(ringProgram)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private fun drawRing(
        mesh: MeshData,
        vpMatrix: FloatArray,
        stageMat: FloatArray,
        timeSec: Float,
        hingePulse: Float,
        halfGain: Vec3
    ) {
        GLES30.glUseProgram(ringProgram)
        GLES30.glDepthMask(false)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, stageMat, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(ringProgram, "uMVP"), 1, false, mvpMatrix, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(ringProgram, "uTime"), timeSec)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(ringProgram, "uPulse"), hingePulse)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(ringProgram, "uHalfGain"), halfGain.x, halfGain.y, halfGain.z)
        bindInterleavedAttributes(ringProgram, mesh)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, mesh.vertexCount)
        disableInterleavedAttributes(ringProgram)
        GLES30.glDepthMask(true)
    }

    private fun drawSurfaceDots(
        mesh: MeshData,
        pointSizePx: Float,
        halfGain: Vec3
    ) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(dotProgram)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(dotProgram, "uPointSizePx"), pointSizePx)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(dotProgram, "uHalfGain"), halfGain.x, halfGain.y, halfGain.z)
        bindInterleavedAttributes(dotProgram, mesh)
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, mesh.vertexCount)
        disableInterleavedAttributes(dotProgram)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private fun bindInterleavedAttributes(program: Int, mesh: MeshData) {
        val buf = mesh.floatBuffer
        val aPos = GLES30.glGetAttribLocation(program, "aPos")
        val aNormal = GLES30.glGetAttribLocation(program, "aNormal")
        val aColor = GLES30.glGetAttribLocation(program, "aColor")

        if (aPos >= 0) {
            buf.position(0)
            GLES30.glEnableVertexAttribArray(aPos)
            GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, MeshData.STRIDE_BYTES, buf)
        }
        if (aNormal >= 0) {
            buf.position(3)
            GLES30.glEnableVertexAttribArray(aNormal)
            GLES30.glVertexAttribPointer(aNormal, 3, GLES30.GL_FLOAT, false, MeshData.STRIDE_BYTES, buf)
        }
        if (aColor >= 0) {
            buf.position(6)
            GLES30.glEnableVertexAttribArray(aColor)
            GLES30.glVertexAttribPointer(aColor, 3, GLES30.GL_FLOAT, false, MeshData.STRIDE_BYTES, buf)
        }
    }

    private fun disableInterleavedAttributes(program: Int) {
        val aPos = GLES30.glGetAttribLocation(program, "aPos")
        val aNormal = GLES30.glGetAttribLocation(program, "aNormal")
        val aColor = GLES30.glGetAttribLocation(program, "aColor")
        if (aPos >= 0) GLES30.glDisableVertexAttribArray(aPos)
        if (aNormal >= 0) GLES30.glDisableVertexAttribArray(aNormal)
        if (aColor >= 0) GLES30.glDisableVertexAttribArray(aColor)
    }

    private fun createProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e("HoloRender", "Program link failed: ${GLES30.glGetProgramInfoLog(prog)}")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e("HoloRender", "Shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}")
        }
        return shader
    }

    companion object {
        private const val SHADOW_BIAS_M = 0.0004f
        private val SHADOW_LIGHT_DIR = Vec3(0.40f, 0.68f, 0.61f).normalized()

        private const val STAGE_BACKDROP_VERT = """#version 300 es
            layout(location = 0) in vec3 aPos;
            uniform mat4 uVP;
            out vec3 vWorldPos;
            void main() {
                vWorldPos = aPos;
                gl_Position = uVP * vec4(aPos, 1.0);
            }
        """

        private const val STAGE_BACKDROP_FRAG = """#version 300 es
            precision highp float;
            in vec3 vWorldPos;
            uniform vec3 uStageCenter;
            uniform vec3 uHalfGain;
            out vec4 fragColor;
            void main() {
                vec3 poolCenter = vec3(0.0, uStageCenter.y + 0.010, uStageCenter.z * 0.72);
                vec3 delta = (vWorldPos - poolCenter) * vec3(0.95, 1.08, 0.90);
                float d2 = dot(delta, delta);
                float pool = exp(-d2 / (0.070 * 0.070));
                float innerGlow = exp(-d2 / (0.039 * 0.039));
                vec3 bg = vec3(0.004, 0.006, 0.012);
                vec3 spot = vec3(0.21, 0.26, 0.34) * pool + vec3(0.10, 0.13, 0.17) * innerGlow;
                vec3 finalCol = clamp((bg + spot) * uHalfGain, 0.0, 1.0);
                fragColor = vec4(finalCol, 1.0);
            }
        """

        private const val PLANAR_SHADOW_VERT = """#version 300 es
            in vec3 aPos;
            in vec2 aUv;
            uniform mat4 uVP;
            uniform mat4 uModel;
            uniform mat4 uShadowMat;
            uniform vec3 uPlanePoint;
            uniform vec3 uPlaneNormal;
            uniform int uUseEyeGrounded;
            uniform vec3 uStageOrigin;
            uniform vec3 uProjEye;
            uniform float uBaseY;
            uniform float uFloatY;
            uniform float uPitchSin;
            uniform float uPitchCos;
            out float vSignedDist;
            out float vShadowDist;
            out vec2 vUv;
            void main() {
                vec4 worldPos = uModel * vec4(aPos, 1.0);
                vec3 casterPos = worldPos.xyz;
                if (uUseEyeGrounded == 1) {
                    vec3 d = worldPos.xyz - uStageOrigin;
                    float y1 = d.y * uPitchCos + d.z * uPitchSin;
                    float z1 = -d.y * uPitchSin + d.z * uPitchCos;
                    vec3 footWorld = vec3(
                        worldPos.x,
                        (uStageOrigin.y - uFloatY) - z1 * uPitchSin,
                        uStageOrigin.z + z1 * uPitchCos
                    );
                    float denom = max(uProjEye.y - footWorld.y, 0.05);
                    float k = clamp((footWorld.y - uBaseY) / denom, -0.35, 1.5);
                    vec3 footGlass = vec3(
                        footWorld.x + k * (footWorld.x - uProjEye.x),
                        uBaseY,
                        footWorld.z + k * (footWorld.z - uProjEye.z)
                    );
                    casterPos = footGlass + vec3(0.0, max(y1 + uFloatY, 0.0), 0.0);
                }
                vec4 shadowWorld = uShadowMat * vec4(casterPos, 1.0);
                vSignedDist = dot(casterPos - uPlanePoint, uPlaneNormal);
                vShadowDist = length(shadowWorld.xyz - casterPos);
                vUv = aUv;
                gl_Position = uVP * shadowWorld;
            }
        """

        private const val PLANAR_SHADOW_SKINNED_VERT = """#version 300 es
            in vec3 aPos;
            in vec2 aUv;
            in vec4 aJoints;
            in vec4 aWeights;
            uniform mat4 uVP;
            uniform mat4 uModel;
            uniform mat4 uShadowMat;
            uniform vec3 uPlanePoint;
            uniform vec3 uPlaneNormal;
            uniform mat4 uJointMatrices[128];
            uniform int uUseEyeGrounded;
            uniform vec3 uStageOrigin;
            uniform vec3 uProjEye;
            uniform float uBaseY;
            uniform float uFloatY;
            uniform float uPitchSin;
            uniform float uPitchCos;
            out float vSignedDist;
            out float vShadowDist;
            out vec2 vUv;
            void main() {
                mat4 skinMat =
                    aWeights.x * uJointMatrices[int(aJoints.x)] +
                    aWeights.y * uJointMatrices[int(aJoints.y)] +
                    aWeights.z * uJointMatrices[int(aJoints.z)] +
                    aWeights.w * uJointMatrices[int(aJoints.w)];
                vec4 skinnedPos = skinMat * vec4(aPos, 1.0);
                vec4 worldPos = uModel * skinnedPos;
                vec3 casterPos = worldPos.xyz;
                if (uUseEyeGrounded == 1) {
                    vec3 d = worldPos.xyz - uStageOrigin;
                    float y1 = d.y * uPitchCos + d.z * uPitchSin;
                    float z1 = -d.y * uPitchSin + d.z * uPitchCos;
                    vec3 footWorld = vec3(
                        worldPos.x,
                        (uStageOrigin.y - uFloatY) - z1 * uPitchSin,
                        uStageOrigin.z + z1 * uPitchCos
                    );
                    float denom = max(uProjEye.y - footWorld.y, 0.05);
                    float k = clamp((footWorld.y - uBaseY) / denom, -0.35, 1.5);
                    vec3 footGlass = vec3(
                        footWorld.x + k * (footWorld.x - uProjEye.x),
                        uBaseY,
                        footWorld.z + k * (footWorld.z - uProjEye.z)
                    );
                    casterPos = footGlass + vec3(0.0, max(y1 + uFloatY, 0.0), 0.0);
                }
                vec4 shadowWorld = uShadowMat * vec4(casterPos, 1.0);
                vSignedDist = dot(casterPos - uPlanePoint, uPlaneNormal);
                vShadowDist = length(shadowWorld.xyz - casterPos);
                vUv = aUv;
                gl_Position = uVP * shadowWorld;
            }
        """

        private const val PLANAR_SHADOW_FRAG = """#version 300 es
            precision highp float;
            in float vSignedDist;
            in float vShadowDist;
            in vec2 vUv;
            uniform int uHasTex;
            uniform sampler2D uTex;
            uniform float uAlphaCutoff;
            uniform float uShadowAlphaScale;
            uniform float uIsFloor;
            uniform vec3 uHalfGain;
            out vec4 fragColor;
            void main() {
                if (vSignedDist < -0.004) {
                    discard;
                }
                if (uAlphaCutoff >= 0.0 && uHasTex == 1 && texture(uTex, vUv).a < uAlphaCutoff) {
                    discard;
                }
                float nearAlpha = mix(0.70, 0.88, uIsFloor);
                float farAlpha = mix(0.40, 0.62, uIsFloor);
                float alpha = mix(nearAlpha, farAlpha, smoothstep(0.0, 0.11, vShadowDist)) * uShadowAlphaScale;
                vec3 col = clamp(vec3(0.006, 0.009, 0.016) * uHalfGain, 0.0, 1.0);
                fragColor = vec4(col, alpha);
            }
        """
        private const val HOLO_VERT = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec3 aColor;
            uniform mat4 uMVP;
            uniform mat4 uModel;
            out vec3 vWorldPos;
            out vec3 vWorldNormal;
            out vec3 vColor;
            void main() {
                vec4 worldPos = uModel * vec4(aPos, 1.0);
                vWorldPos = worldPos.xyz;
                vWorldNormal = normalize(mat3(uModel) * aNormal);
                vColor = aColor;
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """

        private const val HOLO_FRAG = """#version 300 es
            precision highp float;
            in vec3 vWorldPos;
            in vec3 vWorldNormal;
            in vec3 vColor;
            uniform vec3 uEyePos;
            uniform float uTime;
            uniform float uPulse;
            uniform vec3 uHalfGain;
            out vec4 fragColor;
            void main() {
                vec3 N = normalize(vWorldNormal);
                vec3 V = normalize(uEyePos - vWorldPos);
                vec3 L1 = normalize(vec3(0.4, 0.85, 0.6));
                vec3 L2 = normalize(vec3(-0.5, 0.3, -0.4));

                float diff1 = max(dot(N, L1), 0.0);
                float diff2 = max(dot(N, L2), 0.0) * 0.45;
                vec3 H = normalize(L1 + V);
                float spec = pow(max(dot(N, H), 0.0), 32.0) * 0.55;

                float ao = mix(0.92, 1.0, smoothstep(0.0, 0.008, vWorldPos.y));
                float fresnel = pow(1.0 - max(dot(N, V), 0.0), 2.1);
                float scan = 0.90 + 0.10 * sin(vWorldPos.y * 420.0 - uTime * 3.8);

                vec3 base = vColor * (0.28 + 0.68 * diff1 + diff2) * ao;
                vec3 rim = vec3(0.45, 0.92, 1.0) * fresnel * (0.90 + uPulse * 0.8);
                vec3 finalCol = clamp((base + rim + vec3(spec)) * scan * uHalfGain, 0.0, 1.0);

                fragColor = vec4(finalCol, 0.97);
            }
        """

        private const val SHADOW_VERT = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec3 aColor;
            uniform mat4 uMVP;
            out float vFalloff;
            void main() {
                vFalloff = aColor.r;
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """

        private const val SHADOW_FRAG = """#version 300 es
            precision mediump float;
            in float vFalloff;
            uniform float uAlphaScale;
            out vec4 fragColor;
            void main() {
                float alpha = smoothstep(0.0, 1.0, vFalloff) * 0.66 * uAlphaScale;
                fragColor = vec4(0.0, 0.01, 0.03, alpha);
            }
        """

        private const val SURFACE_DOT_VERT = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec3 aColor;
            uniform float uPointSizePx;
            out vec3 vColor;
            void main() {
                gl_Position = vec4(aPos.xy, 0.0, 1.0);
                gl_PointSize = uPointSizePx;
                vColor = aColor;
            }
        """

        private const val SURFACE_DOT_FRAG = """#version 300 es
            precision mediump float;
            in vec3 vColor;
            uniform vec3 uHalfGain;
            out vec4 fragColor;
            void main() {
                vec2 c = gl_PointCoord - vec2(0.5);
                float r = length(c);
                if (r > 0.5) discard;
                float alpha = smoothstep(0.5, 0.30, r) * 0.90;
                vec3 col = clamp(vColor * uHalfGain, 0.0, 1.0);
                fragColor = vec4(col, alpha);
            }
        """

        private const val RING_VERT = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec3 aColor;
            uniform mat4 uMVP;
            out vec3 vColor;
            void main() {
                vColor = aColor;
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """

        private const val RING_FRAG = """#version 300 es
            precision mediump float;
            in vec3 vColor;
            uniform float uTime;
            uniform float uPulse;
            uniform vec3 uHalfGain;
            out vec4 fragColor;
            void main() {
                float pulse = 0.94 + 0.06 * sin(uTime * 2.0) + uPulse * 0.35;
                vec3 col = clamp(vColor * pulse * uHalfGain, 0.0, 1.0);
                fragColor = vec4(col, 0.85);
            }
        """

        private const val RING_DIAL_VERT = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 2) in vec2 aUv;
            uniform mat4 uMVP;
            out vec2 vUv;
            void main() {
                vUv = aUv;
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """

        private const val RING_DIAL_FRAG = """#version 300 es
            precision mediump float;
            in vec2 vUv;
            uniform sampler2D uTex;
            uniform float uTime;
            uniform float uPulse;
            uniform vec3 uHalfGain;
            out vec4 fragColor;
            void main() {
                vec4 tex = texture(uTex, vUv);
                if (tex.a < 0.004) discard;
                float pulse = 0.96 + 0.04 * sin(uTime * 2.0) + uPulse * 0.25;
                vec3 col = clamp(tex.rgb * pulse * uHalfGain, 0.0, 1.0);
                fragColor = vec4(col, tex.a);
            }
        """

        private const val TEX_VERT = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec2 aUv;
            uniform mat4 uMVP;
            uniform mat4 uModel;
            out vec3 vWorldPos;
            out vec3 vWorldNormal;
            out vec2 vUv;
            void main() {
                vec4 worldPos = uModel * vec4(aPos, 1.0);
                vWorldPos = worldPos.xyz;
                vWorldNormal = normalize(mat3(uModel) * aNormal);
                vUv = aUv;
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """

        private const val TEX_SKINNED_VERT = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec2 aUv;
            layout(location = 3) in vec4 aJoints;
            layout(location = 4) in vec4 aWeights;
            uniform mat4 uVP;
            uniform mat4 uModel;
            uniform mat4 uJointMatrices[128];
            out vec3 vWorldPos;
            out vec3 vWorldNormal;
            out vec2 vUv;
            void main() {
                mat4 skinMat =
                    aWeights.x * uJointMatrices[int(aJoints.x)] +
                    aWeights.y * uJointMatrices[int(aJoints.y)] +
                    aWeights.z * uJointMatrices[int(aJoints.z)] +
                    aWeights.w * uJointMatrices[int(aJoints.w)];
                vec4 skinnedPos = skinMat * vec4(aPos, 1.0);
                vec3 skinnedNorm = mat3(skinMat) * aNormal;
                vec4 worldPos = uModel * skinnedPos;
                vWorldPos = worldPos.xyz;
                vWorldNormal = normalize(mat3(uModel) * skinnedNorm);
                vUv = aUv;
                gl_Position = uVP * worldPos;
            }
        """

        private const val TEX_FRAG = """#version 300 es
            precision highp float;
            in vec3 vWorldPos;
            in vec3 vWorldNormal;
            in vec2 vUv;
            uniform vec3 uEyePos;
            uniform vec4 uBaseColor;
            uniform float uMetallic;
            uniform float uRoughness;
            uniform float uAlphaCutoff;
            uniform int uHasTex;
            uniform sampler2D uTex;
            uniform float uPulse;
            uniform vec3 uHalfGain;
            out vec4 fragColor;
            void main() {
                vec4 albedo = uBaseColor;
                if (uHasTex == 1) {
                    albedo *= texture(uTex, vUv);
                }
                if (uAlphaCutoff >= 0.0 && albedo.a < uAlphaCutoff) {
                    discard;
                }

                vec3 N = normalize(vWorldNormal);
                vec3 V = normalize(uEyePos - vWorldPos);
                vec3 L1 = normalize(vec3(0.45, 0.85, 0.75));
                vec3 L2 = normalize(vec3(-0.65, 0.35, 0.25));
                vec3 L3 = normalize(vec3(0.0, 0.25, -0.9));

                float diff1 = max(dot(N, L1), 0.0);
                float diff2 = max(dot(N, L2), 0.0) * 0.42;
                float diff3 = max(dot(N, L3), 0.0) * 0.25;

                vec3 H1 = normalize(L1 + V);
                vec3 H2 = normalize(L2 + V);
                float shininess = mix(96.0, 12.0, clamp(uRoughness, 0.05, 1.0));
                float specStrength = mix(0.28, 0.95, uMetallic) * (1.15 - uRoughness * 0.5);
                float spec1 = pow(max(dot(N, H1), 0.0), shininess) * specStrength;
                float spec2 = pow(max(dot(N, H2), 0.0), shininess * 0.6) * specStrength * 0.45;

                // Subtle brushed-aluminum studio environment reflection
                vec3 R = reflect(-V, N);
                float envBand = smoothstep(-0.2, 0.8, R.y) * 0.55 + 0.25 * pow(max(R.x, 0.0), 2.0);
                vec3 envTint = mix(vec3(0.18, 0.20, 0.24), vec3(0.75, 0.82, 0.90), envBand);

                float ao = mix(0.92, 1.0, smoothstep(0.0, 0.008, vWorldPos.y));
                float fresnel = pow(1.0 - max(dot(N, V), 0.0), 3.0);

                vec3 diffuseCol = albedo.rgb * (1.0 - uMetallic * 0.55) * (0.28 + 0.75 * diff1 + diff2 + diff3);
                vec3 metalCol = albedo.rgb * envTint * uMetallic * 0.85;
                vec3 specCol = mix(vec3(1.0), albedo.rgb, uMetallic * 0.65) * (spec1 + spec2);
                vec3 rimCol = vec3(0.55, 0.82, 1.0) * fresnel * (0.18 + uPulse * 0.5);

                vec3 finalCol = clamp((diffuseCol + metalCol + specCol + rimCol) * ao * uHalfGain, 0.0, 1.0);
                fragColor = vec4(finalCol, albedo.a);
            }
        """
    }
}
