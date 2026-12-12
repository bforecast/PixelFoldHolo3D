package com.pixelfold.holo3d.math

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class OffAxisMathTest {

    @Test
    fun `tabletop upper and lower plane normals match at 180 degrees flat`() {
        val geom = OffAxisMath.computeTabletopGeometry(
            widthM = 0.148f,
            lowerHeightM = 0.062f,
            upperHeightM = 0.062f,
            hingeAngleDeg = 180f
        )
        assertEquals(0f, geom.secondPlane.pc.y, 1e-4f)
        assertEquals(-0.062f, geom.secondPlane.pc.z, 1e-4f)
        assertEquals(0f, geom.camForward.x, 1e-4f)
        assertEquals(1f, geom.camForward.y, 1e-4f)
        assertEquals(0f, geom.camForward.z, 1e-4f)
    }

    @Test
    fun `tabletop 118 degree geometry places eye above and in front of stage`() {
        val geom = OffAxisMath.computeTabletopGeometry(
            widthM = 0.148f,
            lowerHeightM = 0.062f,
            upperHeightM = 0.062f,
            hingeAngleDeg = 118f
        )
        val eye = OffAxisMath.cameraToWorldEye(geom, camX = 0f, camY = 0f, camZ = 0.38f)
        assertTrue("Eye should be above table (y > 0.15)", eye.y > 0.15f)
        assertTrue("Eye should be in front of hinge (z > 0.20)", eye.z > 0.20f)
    }

    @Test
    fun `book mode 120 degree geometry angles both wings toward viewer`() {
        val geom = OffAxisMath.computeBookGeometry(
            leftWidthM = 0.074f,
            rightWidthM = 0.074f,
            heightM = 0.123f,
            hingeAngleDeg = 120f
        )
        assertTrue(geom.firstPlane.pa.z > 0.03f)
        assertTrue(geom.secondPlane.pb.z > 0.03f)
        assertTrue(geom.firstPlane.pa.x < -0.05f)
        assertTrue(geom.secondPlane.pb.x > 0.05f)
    }

    @Test
    fun `straight 3d vertical line crossing 120 degree fold projects with zero kink`() {
        val geom = OffAxisMath.computeTabletopGeometry(
            widthM = 0.1233f,
            lowerHeightM = 0.0738f,
            upperHeightM = 0.0738f,
            hingeAngleDeg = 120f
        )
        val eye = Vec3(0.04f, 0.22f, 0.28f)
        val lowerVP = FloatArray(16)
        val upperVP = FloatArray(16)
        OffAxisMath.computeOffAxisViewProjection(eye, geom.firstPlane, lowerVP)
        OffAxisMath.computeOffAxisViewProjection(eye, geom.secondPlane, upperVP)

        // Vertical straight 3D line at x = 0.016, z = 0.015 spanning across the crease
        val pts = listOf(
            Vec3(0.016f, 0.002f, 0.015f), // hits lower flat plane
            Vec3(0.016f, 0.008f, 0.015f), // hits lower flat plane
            Vec3(0.016f, 0.025f, 0.015f), // hits upper angled plane
            Vec3(0.016f, 0.042f, 0.015f)  // hits upper angled plane
        )

        val glassRays = pts.mapIndexed { idx, p ->
            val useLower = idx < 2
            val vp = if (useLower) lowerVP else upperVP
            val plane = if (useLower) geom.firstPlane else geom.secondPlane

            val clip = mulVec4(vp, p)
            val ndcX = clip[0] / clip[3]
            val ndcY = clip[1] / clip[3]
            val u = (ndcX + 1f) * 0.5f
            val v = (ndcY + 1f) * 0.5f

            val glassPt = plane.pa + (plane.pb - plane.pa) * u + (plane.pc - plane.pa) * v
            val glassRay = (glassPt - eye).normalized()
            val trueRay = (p - eye).normalized()

            assertEquals("Ray X mismatch at idx=$idx", trueRay.x, glassRay.x, 1e-4f)
            assertEquals("Ray Y mismatch at idx=$idx", trueRay.y, glassRay.y, 1e-4f)
            assertEquals("Ray Z mismatch at idx=$idx", trueRay.z, glassRay.z, 1e-4f)
            glassRay
        }

        // All 4 rays from viewer's eye through the bent glass must be coplanar (appear collinear = zero kink)
        val planeNormal = glassRays[0].cross(glassRays[3]).normalized()
        assertTrue(abs(planeNormal.dot(glassRays[1])) < 1e-5f)
        assertTrue(abs(planeNormal.dot(glassRays[2])) < 1e-5f)
    }

    @Test
    fun `tabletop anchor stays at exact center of lower half when folded`() {
        val lowerHeightM = 0.0738f
        for (angle in listOf(90f, 105f, 120f, 135f, 160f)) {
            assertEquals(
                "Anchor at $angle° should sit at lower-half center",
                0.0369f,
                OffAxisMath.computeTabletopStageAnchorZ(lowerHeightM, angle),
                1e-5f
            )
        }
        assertEquals(
            0.0369f * 0.5f,
            OffAxisMath.computeTabletopStageAnchorZ(lowerHeightM, 170f),
            1e-5f
        )
        assertEquals(
            0f,
            OffAxisMath.computeTabletopStageAnchorZ(lowerHeightM, 180f),
            1e-5f
        )
    }

    @Test
    fun `outer stage ring stays strictly inside lower half plane`() {
        val widthM = 0.1233f
        val lowerHeightM = 0.0738f
        val halfW = widthM * 0.5f
        val zAnchor = OffAxisMath.computeTabletopStageAnchorZ(lowerHeightM, 120f)
        val rOuter = OffAxisMath.computeStageRingRadius(widthM, lowerHeightM)
        val rInner = 0.79f * rOuter
        val rMid = (rInner + rOuter) * 0.5f
        val capR = (rOuter - rInner) * 0.5f

        for (deg in -8..188) {
            val rad = Math.toRadians(deg.toDouble()).toFloat()
            val c = cos(rad)
            val s = sin(rad)
            for (r in listOf(rInner, rOuter)) {
                val x = r * c
                val z = zAnchor + r * s
                assertTrue("Ring x out of bounds at deg=$deg: $x", abs(x) < halfW)
                assertTrue("Ring z too close to hinge at deg=$deg: $z", z > 0.005f)
                assertTrue("Ring z past front edge at deg=$deg: $z", z < lowerHeightM)
            }
        }

        for ((deg, outwardSign) in listOf(-8.0 to -1f, 188.0 to 1f)) {
            val a = Math.toRadians(deg).toFloat()
            val radX = cos(a); val radZ = sin(a)
            val tanX = -sin(a) * outwardSign; val tanZ = cos(a) * outwardSign
            val cx = radX * rMid; val cz = zAnchor + radZ * rMid
            for (i in 0..10) {
                val phi = (Math.PI * i / 10.0).toFloat()
                val x = cx + radX * (capR * cos(phi)) + tanX * (capR * sin(phi))
                val z = cz + radZ * (capR * cos(phi)) + tanZ * (capR * sin(phi))
                assertTrue("Cap x out of bounds at deg=$deg, i=$i: $x", abs(x) < halfW)
                assertTrue("Cap z too close to hinge at deg=$deg, i=$i: $z", z > 0.005f)
                assertTrue("Cap z past front edge at deg=$deg, i=$i: $z", z < lowerHeightM)
            }
        }
    }

    @Test
    fun `straight 3d vertical line standing at lower half center crosses 120 degree fold with zero kink`() {
        val geom = OffAxisMath.computeTabletopGeometry(
            widthM = 0.1233f,
            lowerHeightM = 0.0738f,
            upperHeightM = 0.0738f,
            hingeAngleDeg = 120f
        )
        val zAnchor = OffAxisMath.computeTabletopStageAnchorZ(0.0738f, 120f)
        val eye = Vec3(0.05f, 0.22f, 0.28f)
        val lowerVP = FloatArray(16)
        val upperVP = FloatArray(16)
        OffAxisMath.computeOffAxisViewProjection(eye, geom.firstPlane, lowerVP)
        OffAxisMath.computeOffAxisViewProjection(eye, geom.secondPlane, upperVP)

        val pts = listOf(
            Vec3(0.016f, 0.002f, zAnchor),
            Vec3(0.016f, 0.012f, zAnchor),
            Vec3(0.016f, 0.045f, zAnchor),
            Vec3(0.016f, 0.068f, zAnchor)
        )

        val glassRays = pts.mapIndexed { idx, p ->
            val useLower = idx < 2
            val vp = if (useLower) lowerVP else upperVP
            val plane = if (useLower) geom.firstPlane else geom.secondPlane

            val clip = mulVec4(vp, p)
            val u = (clip[0] / clip[3] + 1f) * 0.5f
            val v = (clip[1] / clip[3] + 1f) * 0.5f
            assertTrue("Expected point $idx inside plane height, v=$v", v in 0f..1f)

            val glassPt = plane.pa + (plane.pb - plane.pa) * u + (plane.pc - plane.pa) * v
            val glassRay = (glassPt - eye).normalized()
            val trueRay = (p - eye).normalized()

            assertEquals("Ray X mismatch at idx=$idx", trueRay.x, glassRay.x, 1e-4f)
            assertEquals("Ray Y mismatch at idx=$idx", trueRay.y, glassRay.y, 1e-4f)
            assertEquals("Ray Z mismatch at idx=$idx", trueRay.z, glassRay.z, 1e-4f)
            glassRay
        }

        val planeNormal = glassRays[0].cross(glassRays[3]).normalized()
        assertTrue(abs(planeNormal.dot(glassRays[1])) < 1e-5f)
        assertTrue(abs(planeNormal.dot(glassRays[2])) < 1e-5f)
    }

    @Test
    fun `half color compensation is unity when flat or viewed at equal incidence angles`() {
        val flat = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 180f)
        val (flatFirst, flatSecond) = OffAxisMath.computeHalfColorCompensation(flat, Vec3(0.08f, 0.25f, 0.18f))
        assertEquals(Vec3(1f, 1f, 1f), flatFirst)
        assertEquals(Vec3(1f, 1f, 1f), flatSecond)

        val folded = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 120f)
        // 60° elevation bisects the horizontal lower normal (90°) and tilted 120° upper normal (30°)
        val equalEye = Vec3(0f, 0.30f * 0.8660254f, 0.30f * 0.5f)
        val (eqLower, eqUpper) = OffAxisMath.computeHalfColorCompensation(folded, equalEye)
        assertEquals(1f, eqLower.y, 1e-3f)
        assertEquals(1f, eqUpper.y, 1e-3f)
    }

    @Test
    fun `half color compensation adapts monotonically to viewing elevation and flips overhead`() {
        val folded = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 120f)
        val lowEye = Vec3(0f, 0.14f, 0.32f)
        val midEye = Vec3(0f, 0.24f, 0.27f)
        val overheadEye = Vec3(0f, 0.35f, 0.07f)

        val (lowLower, lowUpper) = OffAxisMath.computeHalfColorCompensation(folded, lowEye)
        val (midLower, midUpper) = OffAxisMath.computeHalfColorCompensation(folded, midEye)
        val (topLower, topUpper) = OffAxisMath.computeHalfColorCompensation(folded, overheadEye)

        assertEquals(1f, lowLower.y, 1e-5f)
        assertEquals(1f, midLower.y, 1e-5f)
        assertTrue("Lower eye angle should dim head-on upper half more strongly", lowUpper.y < midUpper.y)
        assertTrue("Mid eye angle should still dim head-on upper half", midUpper.y < 0.85f)
        assertTrue("Positive cool colorShift should attenuate red more than blue on head-on half", lowUpper.x < lowUpper.y && lowUpper.y < lowUpper.z)

        assertEquals(1f, topUpper.y, 1e-5f)
        assertTrue("Overhead view should flip attenuation onto the lower half", topLower.y < 0.85f)

        val (_, warmUpper) = OffAxisMath.computeHalfColorCompensation(folded, lowEye, colorShift = -0.5f)
        assertTrue("Negative warm colorShift should attenuate blue more than red", warmUpper.x > warmUpper.y && warmUpper.y > warmUpper.z)
    }

    @Test
    fun `center axis head orbit rotates model right when face moves left while keeping vertical axis centered`() {
        val geom = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 120f)
        val zAnchor = OffAxisMath.computeTabletopStageAnchorZ(0.0738f, 120f)

        val (leftCenteredEye, leftTurnYaw) = OffAxisMath.computeCenterAxisHeadOrbit(Vec3(-0.10f, 0.22f, 0.30f), zAnchor)
        val (rightCenteredEye, rightTurnYaw) = OffAxisMath.computeCenterAxisHeadOrbit(Vec3(0.10f, 0.22f, 0.30f), zAnchor)

        assertEquals(0f, leftCenteredEye.x, 1e-6f)
        assertEquals(0f, rightCenteredEye.x, 1e-6f)
        assertTrue("Face left should yield positive Y-yaw (rotate front toward right)", leftTurnYaw > 20f)
        assertTrue("Face right should yield negative Y-yaw (rotate front toward left)", rightTurnYaw < -20f)

        // Vertical axis x = 0 projects strictly to horizontal screen center ndcX = 0 on BOTH screens
        val lowerVP = FloatArray(16)
        val upperVP = FloatArray(16)
        OffAxisMath.computeOffAxisViewProjection(leftCenteredEye, geom.firstPlane, lowerVP)
        OffAxisMath.computeOffAxisViewProjection(leftCenteredEye, geom.secondPlane, upperVP)

        val lowClip = mulVec4(lowerVP, Vec3(0f, 0.01f, zAnchor))
        val upClip = mulVec4(upperVP, Vec3(0f, 0.06f, zAnchor))
        assertEquals(0f, lowClip[0] / lowClip[3], 1e-5f)
        assertEquals(0f, upClip[0] / upClip[3], 1e-5f)
    }

    @Test
    fun `off-axis projection pins y=0 base ruler while separating front and rear parallax sight targets`() {
        val geom = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 120f)
        val zAnchor = OffAxisMath.computeTabletopStageAnchorZ(0.0738f, 120f)
        val sightX = 0.017f
        val sightY = 0.035f
        val frontPin = Vec3(sightX, sightY, zAnchor + 0.020f)
        val rearRing = Vec3(sightX, sightY, zAnchor - 0.020f)
        val baseOrigin = Vec3(0f, 0f, zAnchor)

        val eyeAligned = Vec3(sightX, 0.22f, 0.30f)
        val eyeShiftedRight = Vec3(sightX + 0.06f, 0.22f, 0.30f)

        val vpAlignedLow = FloatArray(16)
        val vpAlignedUp = FloatArray(16)
        val vpRightLow = FloatArray(16)
        val vpRightUp = FloatArray(16)
        OffAxisMath.computeOffAxisViewProjection(eyeAligned, geom.firstPlane, vpAlignedLow)
        OffAxisMath.computeOffAxisViewProjection(eyeAligned, geom.secondPlane, vpAlignedUp)
        OffAxisMath.computeOffAxisViewProjection(eyeShiftedRight, geom.firstPlane, vpRightLow)
        OffAxisMath.computeOffAxisViewProjection(eyeShiftedRight, geom.secondPlane, vpRightUp)

        // Base at y = 0 must remain pinned to exact same screen coordinate regardless of eye X
        val baseA = mulVec4(vpAlignedLow, baseOrigin)
        val baseR = mulVec4(vpRightLow, baseOrigin)
        assertEquals(baseA[0] / baseA[3], baseR[0] / baseR[3], 1e-4f)
        assertEquals(baseA[1] / baseA[3], baseR[1] / baseR[3], 1e-4f)

        // When viewer eye is directly in front of sightX, front pin & rear ring align horizontally
        val frontA = mulVec4(vpAlignedUp, frontPin)
        val rearA = mulVec4(vpAlignedUp, rearRing)
        val frontAx = frontA[0] / frontA[3]
        val rearAx = rearA[0] / rearA[3]
        assertEquals(rearAx, frontAx, 1e-4f)

        // When viewer eye moves right, front pin (closer to eye) shifts left relative to rear ring
        val frontR = mulVec4(vpRightUp, frontPin)
        val rearR = mulVec4(vpRightUp, rearRing)
        val frontRx = frontR[0] / frontR[3]
        val rearRx = rearR[0] / rearR[3]
        assertTrue(
            "Expected front pin ($frontRx) to project left of rear ring ($rearRx) with clear parallax",
            (rearRx - frontRx) > 0.04f
        )
    }

    @Test
    fun `tabletop rotation 90 mounts inner camera in physical left bezel and centers straight-on eye`() {
        val geom = OffAxisMath.computeTabletopGeometry(
            widthM = 0.1233f,
            lowerHeightM = 0.0738f,
            upperHeightM = 0.0738f,
            hingeAngleDeg = 120f,
            displayRotation = 1 // Surface.ROTATION_90
        )
        assertTrue(
            "Camera x (${geom.cameraPosWorld.x}) should mount near left display bezel edge",
            geom.cameraPosWorld.x < -0.050f
        )
        val straightEye = OffAxisMath.cameraToWorldEye(geom, camX = 0.056f, camY = 0f, camZ = 0.32f)
        assertEquals(0f, straightEye.x, 0.003f)
    }

    @Test
    fun `lowering eye elevation lengthens lower-screen vertical ruler projection`() {
        val geom = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 120f)
        val zAnchor = OffAxisMath.computeTabletopStageAnchorZ(0.0738f, 120f)

        fun glassSpan0To1Cm(eye: Vec3): Float {
            val lowVP = FloatArray(16)
            OffAxisMath.computeOffAxisViewProjection(eye, geom.firstPlane, lowVP)
            val c0 = mulVec4(lowVP, Vec3(0f, 0.000f, zAnchor))
            val c1 = mulVec4(lowVP, Vec3(0f, 0.010f, zAnchor))
            val ndcY0 = c0[1] / c0[3]
            val ndcY1 = c1[1] / c1[3]
            return abs(ndcY1 - ndcY0)
        }

        val spanHigh = glassSpan0To1Cm(Vec3(0f, 0.25f, 0.35f))
        val spanLow = glassSpan0To1Cm(Vec3(0f, 0.18f, 0.35f))
        assertTrue(
            "Lower elevation ($spanLow) should project significantly longer lower-screen 1cm tick than high ($spanHigh)",
            spanLow > spanHigh * 1.25f
        )
    }

    @Test
    fun `planar shadow matrix projects 3d points along light ray onto both lower floor and tilted 120 degree upper wall`() {
        val geom = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 120f)
        val lightDir = Vec3(0.36f, 0.54f, 0.76f).normalized()
        val lowerS = FloatArray(16)
        val upperS = FloatArray(16)

        assertTrue(OffAxisMath.computePlanarShadowMatrix(geom.firstPlane, lightDir, lowerS, normalBiasM = 0.0004f))
        assertTrue(OffAxisMath.computePlanarShadowMatrix(geom.secondPlane, lightDir, upperS, normalBiasM = 0.0004f))

        val p = Vec3(0.01f, 0.055f, 0.0369f)
        val pLowArr = mulVec4(lowerS, p)
        val pUpArr = mulVec4(upperS, p)
        val pLow = Vec3(pLowArr[0], pLowArr[1], pLowArr[2])
        val pUp = Vec3(pUpArr[0], pUpArr[1], pUpArr[2])

        assertEquals(0.0004f, pLow.y, 1e-5f)
        val lowRay = (p - pLow).normalized()
        assertEquals(lightDir.x, lowRay.x, 1e-4f)
        assertEquals(lightDir.y, lowRay.y, 1e-4f)
        assertEquals(lightDir.z, lowRay.z, 1e-4f)

        val upperN = OffAxisMath.planeNormal(geom.secondPlane)
        assertEquals(0.0004f, (pUp - geom.secondPlane.pa).dot(upperN), 1e-5f)
        val upRay = (p - pUp).normalized()
        assertEquals(lightDir.x, upRay.x, 1e-4f)
        assertEquals(lightDir.y, upRay.y, 1e-4f)
        assertEquals(lightDir.z, upRay.z, 1e-4f)

        // Hinge continuity: a point along L passing through origin (0,0,0) lands identically at (0,0,0) on both planes
        val lowerZeroS = FloatArray(16)
        val upperZeroS = FloatArray(16)
        assertTrue(OffAxisMath.computePlanarShadowMatrix(geom.firstPlane, lightDir, lowerZeroS, normalBiasM = 0f))
        assertTrue(OffAxisMath.computePlanarShadowMatrix(geom.secondPlane, lightDir, upperZeroS, normalBiasM = 0f))
        val h = lightDir * 0.05f
        val hLow = mulVec4(lowerZeroS, h)
        val hUp = mulVec4(upperZeroS, h)
        for (i in 0 until 3) {
            assertEquals(0f, hLow[i], 1e-5f)
            assertEquals(0f, hUp[i], 1e-5f)
        }
    }

    @Test
    fun `planar shadow matrix returns false when light is behind or grazing plane`() {
        val geom = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 120f)
        val shadowMat = FloatArray(16)
        assertFalse(OffAxisMath.computePlanarShadowMatrix(geom.firstPlane, Vec3(0f, -0.5f, 0.8f), shadowMat))
        assertFalse(OffAxisMath.computePlanarShadowMatrix(geom.firstPlane, Vec3(1f, 0.05f, 0f), shadowMat))
    }

    @Test
    fun `upperLowerBias dims selected half when folded and vanishes when flat`() {
        val folded = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 120f)
        val equalEye = Vec3(0f, 0.30f * 0.8660254f, 0.30f * 0.5f)

        val (firstNeg, secondNeg) = OffAxisMath.computeHalfColorCompensation(
            geometry = folded,
            eyeWorld = equalEye,
            upperLowerBias = -0.22f
        )
        assertEquals(1f, firstNeg.y, 1e-4f)
        assertEquals(0.78f, secondNeg.y, 1e-3f)

        val (firstPos, secondPos) = OffAxisMath.computeHalfColorCompensation(
            geometry = folded,
            eyeWorld = equalEye,
            upperLowerBias = 0.22f
        )
        assertEquals(0.78f, firstPos.y, 1e-3f)
        assertEquals(1f, secondPos.y, 1e-4f)

        val flat = OffAxisMath.computeTabletopGeometry(0.1233f, 0.0738f, 0.0738f, 180f)
        val (flatFirst, flatSecond) = OffAxisMath.computeHalfColorCompensation(
            geometry = flat,
            eyeWorld = Vec3(0.08f, 0.25f, 0.18f),
            upperLowerBias = -0.22f
        )
        assertEquals(Vec3(1f, 1f, 1f), flatFirst)
        assertEquals(Vec3(1f, 1f, 1f), flatSecond)
    }

    @Test
    fun `floorLockedPitchMatrix keeps all y=0 feet pinned to floor while leaning upper body back`() {
        val m = FloatArray(16)
        OffAxisMath.buildFloorLockedPitchMatrix(-25f, m)

        for (x in listOf(-0.04f, 0f, 0.04f)) {
            for (z in listOf(-0.04f, 0f, 0.04f)) {
                val out = mulVec4(m, Vec3(x, 0f, z))
                assertEquals(x, out[0], 1e-6f)
                assertEquals(0f, out[1], 1e-6f)
                assertEquals(z, out[2], 1e-6f)
            }
        }

        val head = mulVec4(m, Vec3(0f, 0.08f, 0f))
        assertEquals(0f, head[0], 1e-6f)
        assertTrue("Head should stay upright (y > 0.07)", head[1] > 0.07f)
        assertTrue("Negative pitch should lean top backward (-Z)", head[2] < -0.03f)
        val len = kotlin.math.sqrt(head[0] * head[0] + head[1] * head[1] + head[2] * head[2])
        assertEquals(0.08f, len, 1e-5f)
    }

    @Test
    fun `autoFacePitch tracks elevated desktop eye angle and respects fold wall safety cap`() {
        val zAnchor = -0.02f
        val seatedEye = Vec3(0f, 0.30f, 0.25f)
        val elev = OffAxisMath.computeEyeElevationDeg(seatedEye, zAnchor)
        assertTrue("Seated eye elevation should be 40..50 deg, got $elev", elev in 40f..50f)

        val pitch135 = OffAxisMath.computeAutoFacePitchDeg(seatedEye, zAnchor, hingeAngleDeg = 135f)
        assertTrue(
            "135 deg hinge seated eye should tilt backward -44..-36 deg, got $pitch135",
            pitch135 in -44f..-36f
        )

        val pitch115 = OffAxisMath.computeAutoFacePitchDeg(seatedEye, zAnchor, hingeAngleDeg = 115f)
        assertEquals(-23f, pitch115, 0.01f)

        val highEye = Vec3(0f, 0.55f, 0.12f)
        val capped120 = OffAxisMath.computeAutoFacePitchDeg(highEye, zAnchor, hingeAngleDeg = 120f)
        assertEquals(-28f, capped120, 0.01f)

        val capped90 = OffAxisMath.computeAutoFacePitchDeg(highEye, zAnchor, hingeAngleDeg = 90f)
        assertEquals(0f, capped90, 0.01f)

        assertEquals(0f, OffAxisMath.computeAutoFacePitchDeg(highEye, zAnchor, hingeAngleDeg = 175f), 0.01f)
    }

    @Test
    fun `eyeGroundedShadowCaster welds both front and back tilted feet to eye ray on floor`() {
        val projEye = Vec3(0.03f, 0.24f, 0.22f)
        val zAnchor = 0.037f
        val pitchDeg = -42f
        val pitchLiftY = 0.018f
        val stageOrigin = Vec3(0f, pitchLiftY, zAnchor)

        fun applyTilt(x1: Float, y1: Float, z1: Float): Vec3 {
            val rad = Math.toRadians(pitchDeg.toDouble()).toFloat()
            val c = kotlin.math.cos(rad)
            val s = kotlin.math.sin(rad)
            return Vec3(
                stageOrigin.x + x1,
                stageOrigin.y + y1 * c - z1 * s,
                stageOrigin.z + y1 * s + z1 * c
            )
        }

        val feet = listOf(
            applyTilt(-0.018f, 0f, 0.022f),
            applyTilt(0.018f, 0f, -0.022f)
        )
        for (footWorld in feet) {
            val caster = OffAxisMath.computeEyeGroundedShadowCaster(
                worldPos = footWorld,
                stageOrigin = stageOrigin,
                projEye = projEye,
                baseY = 0f,
                floatY = 0f,
                pitchDeg = pitchDeg
            )
            assertEquals(0f, caster.y, 1e-5f)
            val dirToFoot = (footWorld - projEye).normalized()
            val dirToCaster = (caster - projEye).normalized()
            assertEquals(dirToFoot.x, dirToCaster.x, 1e-4f)
            assertEquals(dirToFoot.y, dirToCaster.y, 1e-4f)
            assertEquals(dirToFoot.z, dirToCaster.z, 1e-4f)
        }

        val headWorld = applyTilt(0f, 0.068f, 0f)
        val headCaster = OffAxisMath.computeEyeGroundedShadowCaster(
            worldPos = headWorld,
            stageOrigin = stageOrigin,
            projEye = projEye,
            baseY = 0f,
            floatY = 0f,
            pitchDeg = pitchDeg
        )
        assertEquals(0.068f, headCaster.y, 1e-4f)
        assertTrue("Head caster should remain in front of hinge crease (z > 0), got ${headCaster.z}", headCaster.z > 0f)

        val upright = applyTilt(0f, 0.040f, 0.010f)
        assertEquals(
            upright,
            OffAxisMath.computeEyeGroundedShadowCaster(upright, stageOrigin, projEye, baseY = 0f, floatY = 0f, pitchDeg = 0f)
        )
    }

    @Test
    fun `yawCorrectedIpdPx restores foreshortened eye span during head turn and clamps extreme yaw`() {
        assertEquals(40f, OffAxisMath.computeYawCorrectedIpdPx(40f, 0f), 1e-4f)
        val foreshortened = 40f * kotlin.math.cos(Math.toRadians(30.0)).toFloat()
        assertEquals(40f, OffAxisMath.computeYawCorrectedIpdPx(foreshortened, 30f), 1e-3f)
        assertEquals(40f, OffAxisMath.computeYawCorrectedIpdPx(foreshortened, -30f), 1e-3f)
        assertEquals(40f / 0.72f, OffAxisMath.computeYawCorrectedIpdPx(40f, 70f), 0.01f)
    }

    private fun mulVec4(m: FloatArray, p: Vec3): FloatArray {
        return floatArrayOf(
            m[0] * p.x + m[4] * p.y + m[8] * p.z + m[12],
            m[1] * p.x + m[5] * p.y + m[9] * p.z + m[13],
            m[2] * p.x + m[6] * p.y + m[10] * p.z + m[14],
            m[3] * p.x + m[7] * p.y + m[11] * p.z + m[15]
        )
    }
}
