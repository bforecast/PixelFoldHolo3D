package com.pixelfold.holo3d.math

import android.view.Surface
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)

    fun dot(o: Vec3): Float = x * o.x + y * o.y + z * o.z

    fun cross(o: Vec3): Vec3 = Vec3(
        y * o.z - z * o.y,
        z * o.x - x * o.z,
        x * o.y - y * o.x
    )

    fun length(): Float = sqrt(x * x + y * y + z * z)

    fun normalized(): Vec3 {
        val len = length()
        return if (len > 1e-6f) Vec3(x / len, y / len, z / len) else Vec3(0f, 0f, 1f)
    }
}

/**
 * Physical screen corners in world meters:
 * pa = bottom-left, pb = bottom-right, pc = top-left
 */
data class ScreenPlane(
    val pa: Vec3,
    val pb: Vec3,
    val pc: Vec3
)

data class FoldedScreenGeometry(
    val firstPlane: ScreenPlane,
    val secondPlane: ScreenPlane,
    val cameraPosWorld: Vec3,
    val camRight: Vec3,
    val camUp: Vec3,
    val camForward: Vec3,
    val isHorizontalFold: Boolean
)

/**
 * Physically exact Kooima Generalized Perspective Projection for Pixel Fold.
 *
 * Crucial anamorphic law for bent/folded displays:
 * A straight 3D line crossing the fold crease appears straight to the viewer IF AND ONLY IF
 * the projection eye coordinate equals the viewer's true 1:1 physical 3D eye position
 * relative to the two physical display planes (no artificial parallax gain distortion!).
 */
object OffAxisMath {

    /**
     * Anchors the 3D subject's base at the physical center of the lower half-screen
     * when folded (<= 160°) for real front-to-back depth separation against the leaned-back
     * upper display, smoothly blending back to the hinge centerline as the device flattens to 180°.
     */
    fun computeTabletopStageAnchorZ(lowerHeightM: Float, hingeAngleDeg: Float): Float {
        val flatBlend = ((hingeAngleDeg - 160f) / 20f).coerceIn(0f, 1f)
        return lowerHeightM * 0.50f * (1f - flatBlend)
    }

    /**
     * Computes the outer radius of the lower-half frosted stage semicircle so the full arc
     * remains strictly inside the lower half-screen's front bezel and side margins.
     */
    fun computeStageRingRadius(widthM: Float, lowerHeightM: Float): Float {
        return minOf(lowerHeightM * 0.45f, widthM * 0.43f)
    }

    /**
     * Returns the unit front-facing normal of [plane] following right-hand rule (pb - pa) x (pc - pa).
     */
    fun planeNormal(plane: ScreenPlane): Vec3 {
        val vr = (plane.pb - plane.pa).normalized()
        val vu = (plane.pc - plane.pa).normalized()
        return vr.cross(vu).normalized()
    }

    /**
     * Builds a column-major 4x4 planar projection matrix [outMatrix] that projects world-space
     * vertices along [lightDir] (unit vector pointing toward the light) onto [plane] offset by
     * [normalBiasM] along the plane's front normal.
     *
     * Returns false when the light is grazing or behind the plane (dot(N, L) <= 0.08f).
     */
    fun computePlanarShadowMatrix(
        plane: ScreenPlane,
        lightDir: Vec3,
        outMatrix: FloatArray,
        normalBiasM: Float = 0.0004f
    ): Boolean {
        val n = planeNormal(plane)
        val l = lightDir.normalized()
        val dot = n.dot(l)
        if (dot <= 0.08f) return false

        val p0 = plane.pa + n * normalBiasM
        val d = -n.dot(p0)
        val invDot = 1f / dot

        outMatrix[0] = 1f - l.x * n.x * invDot
        outMatrix[1] = -l.y * n.x * invDot
        outMatrix[2] = -l.z * n.x * invDot
        outMatrix[3] = 0f

        outMatrix[4] = -l.x * n.y * invDot
        outMatrix[5] = 1f - l.y * n.y * invDot
        outMatrix[6] = -l.z * n.y * invDot
        outMatrix[7] = 0f

        outMatrix[8] = -l.x * n.z * invDot
        outMatrix[9] = -l.y * n.z * invDot
        outMatrix[10] = 1f - l.z * n.z * invDot
        outMatrix[11] = 0f

        outMatrix[12] = -l.x * d * invDot
        outMatrix[13] = -l.y * d * invDot
        outMatrix[14] = -l.z * d * invDot
        outMatrix[15] = 1f

        return true
    }

    /**
     * Computes per-half sRGB RGB multipliers (firstHalfGain, secondHalfGain) that compensate for
     * live viewing-angle-dependent OLED luminance falloff and microcavity off-axis color shift.
     *
     * Incidence angles are evaluated at the shared hinge seam (0, 0, 0) for both Tabletop and Book
     * postures so adjacent pixels across the crease match smoothly as the viewer moves. Only the
     * more perpendicular half is attenuated down to match the more grazing half (no > 1 clipping).
     * Positive [colorShift] cools the head-on half (gainR < gainG < gainB) to offset typical OLED
     * off-axis blueshift on the oblique panel; negative values warm it.
     */
    fun computeHalfColorCompensation(
        geometry: FoldedScreenGeometry,
        eyeWorld: Vec3,
        angleMatchStrength: Float = 1.15f,
        colorShift: Float = 0.35f,
        gamma: Float = 2.2f,
        minGain: Float = 0.14f,
        upperLowerBias: Float = 0f
    ): Pair<Vec3, Vec3> {
        val strength = angleMatchStrength.coerceIn(0f, 6.0f)
        val nFirst = planeNormal(geometry.firstPlane)
        val nSecond = planeNormal(geometry.secondPlane)
        val bendFactor = ((1f - nFirst.dot(nSecond)) / 0.15f).coerceIn(0f, 1f)
        val effBias = upperLowerBias.coerceIn(-0.65f, 0.65f) * bendFactor

        if (strength <= 1e-4f && abs(effBias) <= 1e-4f) {
            return Vec3(1f, 1f, 1f) to Vec3(1f, 1f, 1f)
        }

        val (angleFirst, angleSecond) = if (strength <= 1e-4f) {
            Vec3(1f, 1f, 1f) to Vec3(1f, 1f, 1f)
        } else {
            val viewDir = eyeWorld.normalized()
            val cosFirst = viewDir.dot(nFirst).coerceIn(0.14f, 1f)
            val cosSecond = viewDir.dot(nSecond).coerceIn(0.14f, 1f)
            val minCos = minOf(cosFirst, cosSecond)

            val shift = colorShift.coerceIn(-1f, 1f)
            val invGamma = 1f / gamma.coerceAtLeast(1f)
            val expR = (strength * (1f + shift * 0.28f)).coerceAtLeast(0f) * invGamma
            val expG = strength * invGamma
            val expB = (strength * (1f - shift * 0.28f)).coerceAtLeast(0f) * invGamma

            fun gainFor(cosTheta: Float): Vec3 {
                val ratio = (minCos / cosTheta).coerceIn(0.14f, 1f)
                if (ratio >= 0.9999f) return Vec3(1f, 1f, 1f)
                return Vec3(
                    ratio.pow(expR).coerceIn(minGain, 1f),
                    ratio.pow(expG).coerceIn(minGain, 1f),
                    ratio.pow(expB).coerceIn(minGain, 1f)
                )
            }

            gainFor(cosFirst) to gainFor(cosSecond)
        }

        val (rawFirst, rawSecond) = if (effBias < 0f) {
            angleFirst to (angleSecond * (1f + effBias))
        } else {
            (angleFirst * (1f - effBias)) to angleSecond
        }

        val peak = maxOf(
            rawFirst.x, rawFirst.y, rawFirst.z,
            rawSecond.x, rawSecond.y, rawSecond.z
        ).coerceAtLeast(1e-4f)
        val norm = 1f / peak

        return Vec3(
            (rawFirst.x * norm).coerceIn(minGain, 1f),
            (rawFirst.y * norm).coerceIn(minGain, 1f),
            (rawFirst.z * norm).coerceIn(minGain, 1f)
        ) to Vec3(
            (rawSecond.x * norm).coerceIn(minGain, 1f),
            (rawSecond.y * norm).coerceIn(minGain, 1f),
            (rawSecond.z * norm).coerceIn(minGain, 1f)
        )
    }

    /**
     * Builds a column-major 4x4 floor-locked tilt matrix that leans vertical +Y backward/forward
     * by [pitchDeg] (negative leans toward -Z to face viewer) while keeping EVERY point on the
     * y = 0 floor plane strictly fixed at y' = 0 (x' = x, y' = y * cos(p), z' = z + y * sin(p)).
     * Guarantees all feet stay flat on y = 0 and connected to their floor shadow at any yaw angle.
     */
    fun buildFloorLockedPitchMatrix(pitchDeg: Float, outMatrix: FloatArray) {
        val rad = Math.toRadians(pitchDeg.toDouble()).toFloat()
        val c = cos(rad)
        val s = sin(rad)
        outMatrix[0] = 1f; outMatrix[1] = 0f; outMatrix[2] = 0f; outMatrix[3] = 0f
        outMatrix[4] = 0f; outMatrix[5] = c;  outMatrix[6] = s;  outMatrix[7] = 0f
        outMatrix[8] = 0f; outMatrix[9] = 0f; outMatrix[10] = 1f; outMatrix[11] = 0f
        outMatrix[12] = 0f; outMatrix[13] = 0f; outMatrix[14] = 0f; outMatrix[15] = 1f
    }

    /**
     * Computes the viewer eye's elevation angle (degrees above the horizontal tabletop plane)
     * looking down at the subject center `(0, subjectMidY, zAnchor)`.
     */
    fun computeEyeElevationDeg(
        eyeWorld: Vec3,
        zAnchor: Float,
        subjectMidY: Float = 0.032f
    ): Float {
        val horizDist = hypot(eyeWorld.x, eyeWorld.z - zAnchor).coerceAtLeast(0.05f)
        val dy = (eyeWorld.y - subjectMidY).coerceAtLeast(0f)
        return Math.toDegrees(atan2(dy.toDouble(), horizDist.toDouble())).toFloat().coerceIn(0f, 80f)
    }

    /**
     * Computes the rigid X-axis tilt (negative degrees = leans head back so the +Z front faces
     * up toward the elevated viewer) for "正对" mode, bounded below the folded upper screen's
     * back-lean (`hingeAngleDeg - 92° <= wallLean`) so the tilted subject stays strictly in front
     * of the upper wall and never suffers upper-half off-axis parallax reversal across the crease.
     */
    fun computeAutoFacePitchDeg(
        eyeWorld: Vec3,
        zAnchor: Float,
        hingeAngleDeg: Float,
        subjectMidY: Float = 0.032f
    ): Float {
        if (hingeAngleDeg >= 170f) return 0f
        val eyeElevDeg = computeEyeElevationDeg(eyeWorld, zAnchor, subjectMidY)
        val desiredTilt = (eyeElevDeg - 4f).coerceAtLeast(0f)
        val maxSafeTilt = (hingeAngleDeg - 92f).coerceIn(0f, 46f)
        return -desiredTilt.coerceAtMost(maxSafeTilt)
    }

    /**
     * Compensates 2D eye-landmark foreshortening when the viewer turns their head sideways
     * (head yaw) so pinhole depth estimation `Z = IPD * f / ipdPx` stays invariant to head turn.
     */
    fun computeYawCorrectedIpdPx(rawIpdPx: Float, headYawDeg: Float): Float {
        val yawRad = Math.toRadians(headYawDeg.toDouble()).toFloat()
        val yawCos = cos(yawRad).coerceIn(0.72f, 1.0f)
        return (rawIpdPx / yawCos).coerceAtLeast(10f)
    }

    /**
     * Projects [pointWorld] along the viewer ray from [eyeWorld] onto the physical floor plane
     * `y = floorY`, preserving exact screen-space coincidence for tilted footholds.
     */
    fun projectPointToFloorFromEye(
        pointWorld: Vec3,
        eyeWorld: Vec3,
        floorY: Float = 0f
    ): Vec3 {
        val denom = (eyeWorld.y - pointWorld.y).coerceAtLeast(0.05f)
        val k = ((pointWorld.y - floorY) / denom).coerceIn(-0.35f, 1.5f)
        return Vec3(
            pointWorld.x + k * (pointWorld.x - eyeWorld.x),
            floorY,
            pointWorld.z + k * (pointWorld.z - eyeWorld.z)
        )
    }

    /**
     * Reconstructs an upright shadow caster standing directly on the physical floor glass beneath
     * each tilted vertex along the viewer ray from [projEye], eliminating foot-shadow gaps when
     * the subject is rigidly pitched backward for "正对" mode.
     */
    fun computeEyeGroundedShadowCaster(
        worldPos: Vec3,
        stageOrigin: Vec3,
        projEye: Vec3,
        baseY: Float,
        floatY: Float,
        pitchDeg: Float
    ): Vec3 {
        if (abs(pitchDeg) <= 0.1f) return worldPos
        val rad = Math.toRadians(pitchDeg.toDouble()).toFloat()
        val cosP = cos(rad)
        val sinP = sin(rad)
        val dy = worldPos.y - stageOrigin.y
        val dz = worldPos.z - stageOrigin.z
        val y1 = dy * cosP + dz * sinP
        val z1 = -dy * sinP + dz * cosP
        val footWorld = Vec3(
            worldPos.x,
            (stageOrigin.y - floatY) - z1 * sinP,
            stageOrigin.z + z1 * cosP
        )
        val footGlass = projectPointToFloorFromEye(footWorld, projEye, baseY)
        return Vec3(
            footGlass.x,
            footGlass.y + (y1 + floatY).coerceAtLeast(0f),
            footGlass.z
        )
    }

    /**
     * Converts horizontal head translation into an orbital Y-rotation around the model's own
     * centered vertical axis while keeping the projection eye centered at x = 0.
     * Moving the face left (eyeWorld.x < 0) yields positive Y-yaw (rotating front +Z toward right +X),
     * revealing the left side of the 3D subject with zero lateral translation off screen center.
     */
    fun computeCenterAxisHeadOrbit(
        eyeWorld: Vec3,
        zAnchor: Float,
        yawGain: Float = 1.35f,
        maxYawDeg: Float = 65f
    ): Pair<Vec3, Float> {
        val dz = (eyeWorld.z - zAnchor).coerceAtLeast(0.12f)
        val headAngleDeg = Math.toDegrees(atan2(eyeWorld.x.toDouble(), dz.toDouble())).toFloat()
        val modelTurnYawDeg = (-headAngleDeg * yawGain).coerceIn(-maxYawDeg, maxYawDeg)
        val radialZ = hypot(eyeWorld.x, eyeWorld.z).coerceAtLeast(0.12f)
        return Vec3(0f, eyeWorld.y, radialZ) to modelTurnYawDeg
    }

    fun computeTabletopGeometry(
        widthM: Float,
        lowerHeightM: Float,
        upperHeightM: Float,
        hingeAngleDeg: Float,
        displayRotation: Int = Surface.ROTATION_90
    ): FoldedScreenGeometry {
        val halfW = widthM * 0.5f
        val theta = Math.toRadians(hingeAngleDeg.coerceIn(30f, 180f).toDouble()).toFloat()
        val sinT = sin(theta)
        val cosT = cos(theta)

        val lowerPlane = ScreenPlane(
            pa = Vec3(-halfW, 0f, lowerHeightM),
            pb = Vec3(halfW, 0f, lowerHeightM),
            pc = Vec3(-halfW, 0f, 0f)
        )

        val upperPlane = ScreenPlane(
            pa = Vec3(-halfW, 0f, 0f),
            pb = Vec3(halfW, 0f, 0f),
            pc = Vec3(-halfW, upperHeightM * sinT, upperHeightM * cosT)
        )

        // Calibrated inner camera mount position relative to Pixel Fold active screen bounds:
        // In ROTATION_90 (tabletop, camera half up), empirical 1:1 straight-on calibration puts the
        // camera at -halfW * 0.91f (~ -56.1 mm from hinge center), ~72% up the upper half.
        val (camMountX, camDistAlongPanel) = when (displayRotation) {
            Surface.ROTATION_90 -> (-halfW * 0.91f) to (upperHeightM * 0.72f)
            Surface.ROTATION_270 -> (halfW * 0.91f) to (upperHeightM * 0.28f)
            Surface.ROTATION_180 -> (-halfW * 0.72f) to (upperHeightM + 0.0042f)
            else -> (halfW * 0.72f) to (upperHeightM + 0.0042f)
        }

        val cameraPosWorld = Vec3(
            camMountX,
            camDistAlongPanel * sinT,
            camDistAlongPanel * cosT
        )
        val camRight = Vec3(1f, 0f, 0f)
        val camUp = Vec3(0f, sinT, cosT)
        val camForward = Vec3(0f, -cosT, sinT)

        return FoldedScreenGeometry(
            firstPlane = lowerPlane,
            secondPlane = upperPlane,
            cameraPosWorld = cameraPosWorld,
            camRight = camRight,
            camUp = camUp,
            camForward = camForward,
            isHorizontalFold = true
        )
    }

    fun computeBookGeometry(
        leftWidthM: Float,
        rightWidthM: Float,
        heightM: Float,
        hingeAngleDeg: Float
    ): FoldedScreenGeometry {
        val halfH = heightM * 0.5f
        val wingAngleRad = Math.toRadians(((180f - hingeAngleDeg.coerceIn(45f, 180f)) * 0.5).toDouble()).toFloat()
        val cosA = cos(wingAngleRad)
        val sinA = sin(wingAngleRad)

        val leftOuterX = -leftWidthM * cosA
        val leftOuterZ = leftWidthM * sinA
        val leftPlane = ScreenPlane(
            pa = Vec3(leftOuterX, -halfH, leftOuterZ),
            pb = Vec3(0f, -halfH, 0f),
            pc = Vec3(leftOuterX, halfH, leftOuterZ)
        )

        val rightOuterX = rightWidthM * cosA
        val rightOuterZ = rightWidthM * sinA
        val rightPlane = ScreenPlane(
            pa = Vec3(0f, -halfH, 0f),
            pb = Vec3(rightOuterX, -halfH, rightOuterZ),
            pc = Vec3(0f, halfH, 0f)
        )

        val camPos = Vec3(rightOuterX * 0.74f, halfH + 0.004f, rightOuterZ * 0.74f)
        val camRight = Vec3(cosA, 0f, sinA)
        val camUp = Vec3(0f, 1f, 0f)
        val camForward = Vec3(-sinA, 0f, cosA)

        return FoldedScreenGeometry(
            firstPlane = leftPlane,
            secondPlane = rightPlane,
            cameraPosWorld = camPos,
            camRight = camRight,
            camUp = camUp,
            camForward = camForward,
            isHorizontalFold = false
        )
    }

    /**
     * Exact 1:1 physical transformation from camera-space eye coordinates (meters)
     * into the folded stage's world coordinate system (meters).
     */
    fun cameraToWorldEye(
        geometry: FoldedScreenGeometry,
        camX: Float,
        camY: Float,
        camZ: Float
    ): Vec3 {
        return geometry.cameraPosWorld +
            geometry.camRight * camX +
            geometry.camUp * camY +
            geometry.camForward * camZ
    }

    fun computeOffAxisViewProjection(
        eyeWorld: Vec3,
        plane: ScreenPlane,
        outVP: FloatArray,
        near: Float = 0.01f,
        far: Float = 4.0f
    ) {
        val vr = (plane.pb - plane.pa).normalized()
        val vu = (plane.pc - plane.pa).normalized()
        val vn = vr.cross(vu).normalized()

        var va = plane.pa - eyeWorld
        val rawD = -va.dot(vn)
        val safeEye = if (rawD < 0.025f) {
            eyeWorld + vn * (0.025f - rawD)
        } else {
            eyeWorld
        }

        va = plane.pa - safeEye
        val vb = plane.pb - safeEye
        val vc = plane.pc - safeEye
        val d = (-va.dot(vn)).coerceAtLeast(0.025f)

        val left = vr.dot(va) * near / d
        val right = vr.dot(vb) * near / d
        val bottom = vu.dot(va) * near / d
        val top = vu.dot(vc) * near / d

        val proj = frustumMatrix(left, right, bottom, top, near, far)

        // Column-major view = R * T(-safeEye)
        val rot = floatArrayOf(
            vr.x, vu.x, vn.x, 0f,
            vr.y, vu.y, vn.y, 0f,
            vr.z, vu.z, vn.z, 0f,
            0f, 0f, 0f, 1f
        )

        val trans = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            -safeEye.x, -safeEye.y, -safeEye.z, 1f
        )

        val view = FloatArray(16)
        multiplyMat4(view, rot, trans)
        multiplyMat4(outVP, proj, view)
    }

    fun frustumMatrix(
        left: Float,
        right: Float,
        bottom: Float,
        top: Float,
        near: Float,
        far: Float
    ): FloatArray {
        val rWidth = 1f / (right - left)
        val rHeight = 1f / (top - bottom)
        val rDepth = 1f / (near - far)
        val x = 2f * near * rWidth
        val y = 2f * near * rHeight
        val a = (right + left) * rWidth
        val b = (top + bottom) * rHeight
        val c = (far + near) * rDepth
        val d = 2f * far * near * rDepth
        return floatArrayOf(
            x, 0f, 0f, 0f,
            0f, y, 0f, 0f,
            a, b, c, -1f,
            0f, 0f, d, 0f
        )
    }

    fun multiplyMat4(out: FloatArray, lhs: FloatArray, rhs: FloatArray) {
        for (col in 0 until 4) {
            val rhsCol = col * 4
            val r0 = rhs[rhsCol]
            val r1 = rhs[rhsCol + 1]
            val r2 = rhs[rhsCol + 2]
            val r3 = rhs[rhsCol + 3]
            for (row in 0 until 4) {
                out[rhsCol + row] =
                    lhs[row] * r0 +
                    lhs[4 + row] * r1 +
                    lhs[8 + row] * r2 +
                    lhs[12 + row] * r3
            }
        }
    }
}
