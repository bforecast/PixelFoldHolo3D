package com.pixelfold.holo3d.lint

import android.view.Surface
import com.pixelfold.holo3d.math.OffAxisMath
import com.pixelfold.holo3d.math.Vec3
import com.pixelfold.holo3d.render.GlbLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Behavioral invariant tests paired with Gradle's `holoLint` (`HOLO001`–`HOLO010`)
 * to catch regressions in 3D off-axis math, ground locking, OLED brightness balance,
 * and dual-plane planar shadows.
 */
class HoloInvariantsLintTest {

    @Test
    fun `HOLO002 desktop eye elevation autoFacePitch stays strongly face-on without exceeding wall clearance`() {
        val zAnchor = 0.036f
        val eyes = listOf(Vec3(0f, 0.30f, 0.24f), Vec3(0f, 0.35f, 0.22f))
        for (eye in eyes) {
            for (hinge in listOf(130f, 135f)) {
                val pitch = OffAxisMath.computeAutoFacePitchDeg(eye, zAnchor, hingeAngleDeg = hinge)
                assertTrue(
                    "Seated eye $eye at ${hinge}° fold must face viewer (-46..-34), got $pitch",
                    pitch in -46f..-34f
                )
            }
            for (hinge in listOf(100f, 115f, 120f, 135f)) {
                val pitch = OffAxisMath.computeAutoFacePitchDeg(eye, zAnchor, hingeAngleDeg = hinge)
                assertTrue(
                    "|autoPitch| ($pitch) at ${hinge}° fold must stay <= hinge - 92° (${hinge - 92f}°)",
                    abs(pitch) <= (hinge - 92f) + 0.01f
                )
            }
        }

        // Verify 7cm cylinder at 115 deg fold under left-shifted eye preserves upper-wall clearance
        // and never reverses horizontal parallax on the upper display.
        val leftEye = Vec3(-0.10f, 0.24f, 0.24f)
        val pitch115 = OffAxisMath.computeAutoFacePitchDeg(leftEye, 0.037f, hingeAngleDeg = 115f)
        val geom115 = OffAxisMath.computeTabletopGeometry(
            widthM = 0.123f,
            lowerHeightM = 0.074f,
            upperHeightM = 0.074f,
            hingeAngleDeg = 115f,
            displayRotation = Surface.ROTATION_90
        )
        val rad = Math.toRadians(pitch115.toDouble()).toFloat()
        val cosP = kotlin.math.cos(rad)
        val sinP = kotlin.math.sin(rad)
        val lift = 0.019f * abs(sinP)
        val backTop = Vec3(0f, lift + 0.07f * cosP - (-0.019f) * sinP, 0.037f + 0.07f * sinP + (-0.019f) * cosP)
        val nUpper = OffAxisMath.planeNormal(geom115.secondPlane)
        val clearance = (backTop - geom115.secondPlane.pa).dot(nUpper)
        assertTrue("Back-top clearance to upper wall must exceed 1.4cm, got $clearance", clearance > 0.014f)

        val secondVP = FloatArray(16)
        OffAxisMath.computeOffAxisViewProjection(leftEye, geom115.secondPlane, secondVP)
        val pMid = Vec3(0f, lift + 0.03f * cosP, 0.037f + 0.03f * sinP)
        val pTop = Vec3(0f, lift + 0.07f * cosP, 0.037f + 0.07f * sinP)
        val ndcMid = projectNdc(secondVP, pMid)
        val ndcTop = projectNdc(secondVP, pTop)
        assertTrue(
            "Upper half NDC X must not reverse left (${ndcTop.x} >= ${ndcMid.x})",
            ndcTop.x >= ndcMid.x - 1e-4f
        )
    }

    @Test
    fun `HOLO003 tilted front and back feet weld to eye ray on floor and dancing plateau stays grounded`() {
        val projEye = Vec3(0.02f, 0.28f, 0.24f)
        val zAnchor = 0.036f
        val pitchDeg = -42f
        val stageOrigin = Vec3(0f, 0.018f, zAnchor)
        val rad = Math.toRadians(pitchDeg.toDouble()).toFloat()
        val cosP = kotlin.math.cos(rad)
        val sinP = kotlin.math.sin(rad)

        for (footZLocal in listOf(0.025f, -0.025f)) {
            val footWorld = Vec3(
                stageOrigin.x + 0.014f,
                stageOrigin.y - footZLocal * sinP,
                stageOrigin.z + footZLocal * cosP
            )
            val caster = OffAxisMath.computeEyeGroundedShadowCaster(
                worldPos = footWorld,
                stageOrigin = stageOrigin,
                projEye = projEye,
                baseY = 0f,
                floatY = 0f,
                pitchDeg = pitchDeg
            )
            assertEquals(0f, caster.y, 1e-5f)
            val r1 = (footWorld - projEye).normalized()
            val r2 = (caster - projEye).normalized()
            assertEquals(r1.x, r2.x, 1e-4f)
            assertEquals(r1.y, r2.y, 1e-4f)
            assertEquals(r1.z, r2.z, 1e-4f)
        }

        val plateauFloor = GlbLoader.selectRobustFloorY(
            frameMinYs = floatArrayOf(0.0f, 0.001f, 0.0f, 0.002f, 0.03f, 0.04f),
            globalMinY = 0f,
            globalMaxY = 0.1f
        )
        assertTrue("Standing plateau floorY should stay grounded (<= 0.003f), got $plateauFloor", plateauFloor <= 0.003f)
    }

    @Test
    fun `HOLO005 default OLED upper-lower brightness compensation stays balanced without inversion`() {
        val eye = Vec3(0f, 0.28f, 0.24f)
        for (hinge in listOf(120f, 135f)) {
            val geom = OffAxisMath.computeTabletopGeometry(
                widthM = 0.14f,
                lowerHeightM = 0.088f,
                upperHeightM = 0.088f,
                hingeAngleDeg = hinge,
                displayRotation = Surface.ROTATION_90
            )
            val (firstGain, secondGain) = OffAxisMath.computeHalfColorCompensation(
                geometry = geom,
                eyeWorld = eye,
                angleMatchStrength = 1.15f,
                colorShift = 0.35f,
                upperLowerBias = -0.10f
            )
            assertTrue("Lower panel gain should remain near 1.0 (>= 0.90), got ${firstGain.y}", firstGain.y >= 0.90f)
            assertTrue(
                "Upper panel gain at $hinge deg should gently match (0.50..0.88), got ${secondGain.y}",
                secondGain.y in 0.50f..0.88f
            )
        }
    }

    @Test
    fun `HOLO006 planar shadow matrix projects cleanly onto both floor and upper back wall`() {
        val lightDir = Vec3(0.40f, 0.68f, 0.61f).normalized()
        val torso = Vec3(0f, 0.04f, 0.03f)
        for (hinge in listOf(120f, 135f)) {
            val geom = OffAxisMath.computeTabletopGeometry(
                widthM = 0.14f,
                lowerHeightM = 0.088f,
                upperHeightM = 0.088f,
                hingeAngleDeg = hinge,
                displayRotation = Surface.ROTATION_90
            )
            val floorMat = FloatArray(16)
            val wallMat = FloatArray(16)
            assertTrue(OffAxisMath.computePlanarShadowMatrix(geom.firstPlane, lightDir, floorMat, 0.0004f))
            assertTrue(OffAxisMath.computePlanarShadowMatrix(geom.secondPlane, lightDir, wallMat, 0.0004f))

            val pFloor = mulMat4Vec3(floorMat, torso)
            val nFloor = OffAxisMath.planeNormal(geom.firstPlane)
            val distFloor = (pFloor - geom.firstPlane.pa).dot(nFloor)
            assertEquals(0.0004f, distFloor, 0.001f)

            val pWall = mulMat4Vec3(wallMat, torso)
            val nWall = OffAxisMath.planeNormal(geom.secondPlane)
            val distWall = (pWall - geom.secondPlane.pa).dot(nWall)
            assertEquals(0.0004f, distWall, 0.001f)
        }
    }

    @Test
    fun `HOLO008 vertical line crossing the hinge crease stays collinear across upper and lower planes`() {
        val eye = Vec3(0.02f, 0.25f, 0.22f)
        val firstVP = FloatArray(16)
        val secondVP = FloatArray(16)
        for (hinge in listOf(100f, 120f, 135f)) {
            val geom = OffAxisMath.computeTabletopGeometry(
                widthM = 0.14f,
                lowerHeightM = 0.088f,
                upperHeightM = 0.088f,
                hingeAngleDeg = hinge,
                displayRotation = Surface.ROTATION_90
            )
            OffAxisMath.computeOffAxisViewProjection(eye, geom.firstPlane, firstVP)
            OffAxisMath.computeOffAxisViewProjection(eye, geom.secondPlane, secondVP)

            val creasePt = Vec3(0.01f, 0f, 0f)
            val ndcFirst = projectNdc(firstVP, creasePt)
            val ndcSecond = projectNdc(secondVP, creasePt)
            assertTrue(
                "NDC X at hinge crease must agree within 1e-3 at $hinge deg (${ndcFirst.x} vs ${ndcSecond.x})",
                abs(ndcFirst.x - ndcSecond.x) < 1e-3f
            )
            assertEquals(1.0f, ndcFirst.y, 1e-3f)
            assertEquals(-1.0f, ndcSecond.y, 1e-3f)
        }
    }

    private fun mulMat4Vec3(m: FloatArray, p: Vec3): Vec3 {
        val w = m[3] * p.x + m[7] * p.y + m[11] * p.z + m[15]
        val invW = if (abs(w) > 1e-6f) 1f / w else 1f
        return Vec3(
            (m[0] * p.x + m[4] * p.y + m[8] * p.z + m[12]) * invW,
            (m[1] * p.x + m[5] * p.y + m[9] * p.z + m[13]) * invW,
            (m[2] * p.x + m[6] * p.y + m[10] * p.z + m[14]) * invW
        )
    }

    private fun projectNdc(vp: FloatArray, p: Vec3): Vec3 {
        val x = vp[0] * p.x + vp[4] * p.y + vp[8] * p.z + vp[12]
        val y = vp[1] * p.x + vp[5] * p.y + vp[9] * p.z + vp[13]
        val z = vp[2] * p.x + vp[6] * p.y + vp[10] * p.z + vp[14]
        val w = vp[3] * p.x + vp[7] * p.y + vp[11] * p.z + vp[15]
        return Vec3(x / w, y / w, z / w)
    }
}
