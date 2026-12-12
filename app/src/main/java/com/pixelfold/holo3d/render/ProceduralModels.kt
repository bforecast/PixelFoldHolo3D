package com.pixelfold.holo3d.render

import com.pixelfold.holo3d.math.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

enum class HoloModelType(val label: String) {
    COLA("Cola"),
    DINO("Dino"),
    DROID("Droid"),
    CORE("Core"),
    PILLAR("Pillar"),
    RULER("Ruler"),
    CUSTOM("Custom 3D")
}

/**
 * Generates procedural 3D models, physical surface-locked dot matrices,
 * soft floor contact shadow, and single frosted semicircular outer stage arc.
 */
object ProceduralModels {

    private class MeshBuilder {
        private val data = ArrayList<Float>()

        fun addTri(p0: Vec3, p1: Vec3, p2: Vec3, r: Float, g: Float, b: Float) {
            val n = (p1 - p0).cross(p2 - p0).normalized()
            push(p0, n, r, g, b)
            push(p1, n, r, g, b)
            push(p2, n, r, g, b)
        }

        fun addQuad(p0: Vec3, p1: Vec3, p2: Vec3, p3: Vec3, r: Float, g: Float, b: Float) {
            addTri(p0, p1, p2, r, g, b)
            addTri(p0, p2, p3, r, g, b)
        }

        fun addTaperedBox(
            c0: Vec3, rx0: Float, ry0: Float,
            c1: Vec3, rx1: Float, ry1: Float,
            r: Float, g: Float, b: Float
        ) {
            val dir = (c1 - c0)
            val forward = if (dir.length() > 1e-5f) dir.normalized() else Vec3(0f, 1f, 0f)
            val worldRef = if (kotlin.math.abs(forward.y) > 0.9f) Vec3(0f, 0f, 1f) else Vec3(0f, 1f, 0f)
            val right = forward.cross(worldRef).normalized()
            val up = right.cross(forward).normalized()

            val a0 = c0 - right * rx0 - up * ry0
            val b0 = c0 + right * rx0 - up * ry0
            val c0p = c0 + right * rx0 + up * ry0
            val d0 = c0 - right * rx0 + up * ry0

            val a1 = c1 - right * rx1 - up * ry1
            val b1 = c1 + right * rx1 - up * ry1
            val c1p = c1 + right * rx1 + up * ry1
            val d1 = c1 - right * rx1 + up * ry1

            addQuad(a0, b0, b1, a1, r, g, b)
            addQuad(b0, c0p, c1p, b1, r, g, b)
            addQuad(c0p, d0, d1, c1p, r, g, b)
            addQuad(d0, a0, a1, d1, r, g, b)
            addQuad(d0, c0p, b0, a0, r, g, b)
            addQuad(a1, b1, c1p, d1, r, g, b)
        }

        fun addCylinder(
            center: Vec3,
            radiusBottom: Float,
            radiusTop: Float,
            height: Float,
            segments: Int,
            r: Float, g: Float, b: Float
        ) {
            val y0 = center.y
            val y1 = center.y + height
            for (i in 0 until segments) {
                val a0 = (2.0 * Math.PI * i / segments).toFloat()
                val a1 = (2.0 * Math.PI * (i + 1) / segments).toFloat()
                val cos0 = cos(a0); val sin0 = sin(a0)
                val cos1 = cos(a1); val sin1 = sin(a1)

                val p00 = Vec3(center.x + radiusBottom * cos0, y0, center.z + radiusBottom * sin0)
                val p10 = Vec3(center.x + radiusBottom * cos1, y0, center.z + radiusBottom * sin1)
                val p01 = Vec3(center.x + radiusTop * cos0, y1, center.z + radiusTop * sin0)
                val p11 = Vec3(center.x + radiusTop * cos1, y1, center.z + radiusTop * sin1)

                addQuad(p00, p10, p11, p01, r, g, b)
                addTri(Vec3(center.x, y1, center.z), p01, p11, r, g, b)
                addTri(Vec3(center.x, y0, center.z), p10, p00, r, g, b)
            }
        }

        fun addDome(
            center: Vec3,
            radius: Float,
            rings: Int,
            segments: Int,
            r: Float, g: Float, b: Float
        ) {
            for (ring in 0 until rings) {
                val phi0 = (Math.PI * 0.5 * ring / rings).toFloat()
                val phi1 = (Math.PI * 0.5 * (ring + 1) / rings).toFloat()
                val r0 = radius * cos(phi0); val y0 = center.y + radius * sin(phi0)
                val r1 = radius * cos(phi1); val y1 = center.y + radius * sin(phi1)

                for (seg in 0 until segments) {
                    val t0 = (2.0 * Math.PI * seg / segments).toFloat()
                    val t1 = (2.0 * Math.PI * (seg + 1) / segments).toFloat()
                    val p00 = Vec3(center.x + r0 * cos(t0), y0, center.z + r0 * sin(t0))
                    val p10 = Vec3(center.x + r0 * cos(t1), y0, center.z + r0 * sin(t1))
                    val p01 = Vec3(center.x + r1 * cos(t0), y1, center.z + r1 * sin(t0))
                    val p11 = Vec3(center.x + r1 * cos(t1), y1, center.z + r1 * sin(t1))
                    if (ring == rings - 1) {
                        addTri(p00, p10, Vec3(center.x, center.y + radius, center.z), r, g, b)
                    } else {
                        addQuad(p00, p10, p11, p01, r, g, b)
                    }
                }
            }
        }

        fun addTorusRing(
            center: Vec3,
            majorR: Float,
            minorR: Float,
            majorSegs: Int,
            minorSegs: Int,
            tiltRadX: Float,
            tiltRadZ: Float,
            r: Float, g: Float, b: Float
        ) {
            val cosX = cos(tiltRadX); val sinX = sin(tiltRadX)
            val cosZ = cos(tiltRadZ); val sinZ = sin(tiltRadZ)

            fun xform(p: Vec3): Vec3 {
                val y1 = p.y * cosX - p.z * sinX
                val z1 = p.y * sinX + p.z * cosX
                val x2 = p.x * cosZ - y1 * sinZ
                val y2 = p.x * sinZ + y1 * cosZ
                return Vec3(center.x + x2, center.y + y2, center.z + z1)
            }

            for (i in 0 until majorSegs) {
                val u0 = (2.0 * Math.PI * i / majorSegs).toFloat()
                val u1 = (2.0 * Math.PI * (i + 1) / majorSegs).toFloat()
                for (j in 0 until minorSegs) {
                    val v0 = (2.0 * Math.PI * j / minorSegs).toFloat()
                    val v1 = (2.0 * Math.PI * (j + 1) / minorSegs).toFloat()

                    fun pt(u: Float, v: Float): Vec3 {
                        val ring = majorR + minorR * cos(v)
                        return xform(Vec3(ring * cos(u), minorR * sin(v), ring * sin(u)))
                    }

                    addQuad(pt(u0, v0), pt(u1, v0), pt(u1, v1), pt(u0, v1), r, g, b)
                }
            }
        }

        fun pushRaw(p: Vec3, n: Vec3, r: Float, g: Float, b: Float) {
            push(p, n, r, g, b)
        }

        private fun push(p: Vec3, n: Vec3, r: Float, g: Float, b: Float) {
            data.add(p.x); data.add(p.y); data.add(p.z)
            data.add(n.x); data.add(n.y); data.add(n.z)
            data.add(r); data.add(g); data.add(b)
        }

        fun build(isPointCloud: Boolean = false): MeshData {
            val arr = data.toFloatArray()
            return MeshData(arr, arr.size / MeshData.FLOATS_PER_VERTEX, isPointCloud)
        }
    }

    /**
     * Articulated blue holographic Raptor (~8.5 cm tall) standing upright from the stage floor.
     */
    fun buildHoloDino(): MeshData {
        val m = MeshBuilder()
        val r = 0.25f; val g = 0.48f; val b = 1.0f
        val rHi = 0.45f; val gHi = 0.85f; val bHi = 1.0f

        m.addTaperedBox(
            Vec3(0f, 0.034f, -0.015f), 0.013f, 0.014f,
            Vec3(0f, 0.045f, 0.018f), 0.012f, 0.013f,
            r, g, b
        )
        m.addTaperedBox(
            Vec3(0f, 0.047f, 0.017f), 0.009f, 0.010f,
            Vec3(0f, 0.068f, 0.028f), 0.0075f, 0.0085f,
            r, g, b
        )
        m.addTaperedBox(
            Vec3(0f, 0.070f, 0.027f), 0.0085f, 0.0072f,
            Vec3(0f, 0.069f, 0.050f), 0.0048f, 0.0045f,
            rHi, gHi, bHi
        )
        m.addTaperedBox(
            Vec3(0f, 0.061f, 0.028f), 0.0068f, 0.0034f,
            Vec3(0f, 0.056f, 0.046f), 0.0038f, 0.0024f,
            r, g, b
        )

        for (side in listOf(-1f, 1f)) {
            m.addTaperedBox(
                Vec3(side * 0.0078f, 0.073f, 0.032f), 0.0015f, 0.0015f,
                Vec3(side * 0.0078f, 0.073f, 0.036f), 0.0015f, 0.0015f,
                0.85f, 0.98f, 1.0f
            )
        }

        val tailPts = listOf(
            Vec3(0f, 0.035f, -0.014f) to 0.011f,
            Vec3(0.004f, 0.038f, -0.033f) to 0.0082f,
            Vec3(0.009f, 0.043f, -0.052f) to 0.0052f,
            Vec3(0.013f, 0.049f, -0.068f) to 0.0028f,
            Vec3(0.016f, 0.056f, -0.082f) to 0.0011f
        )
        for (i in 0 until tailPts.size - 1) {
            val (p0, rad0) = tailPts[i]
            val (p1, rad1) = tailPts[i + 1]
            m.addTaperedBox(p0, rad0 * 0.85f, rad0, p1, rad1 * 0.85f, rad1, r, g, b)
        }

        val spines = listOf(
            Vec3(0f, 0.077f, 0.029f),
            Vec3(0f, 0.064f, 0.021f),
            Vec3(0f, 0.058f, 0.009f),
            Vec3(0f, 0.053f, -0.003f),
            Vec3(0f, 0.048f, -0.015f),
            Vec3(0.002f, 0.045f, -0.028f)
        )
        for (sp in spines) {
            m.addTaperedBox(
                sp - Vec3(0f, 0.002f, 0f), 0.0020f, 0.0028f,
                sp + Vec3(0f, 0.0065f, -0.002f), 0.0005f, 0.0005f,
                rHi, gHi, bHi
            )
        }

        for (side in listOf(-1f, 1f)) {
            val hipX = side * 0.014f
            val footX = side * 0.015f
            m.addTaperedBox(
                Vec3(hipX, 0.034f, -0.008f), 0.0065f, 0.0075f,
                Vec3(footX, 0.018f, 0.001f), 0.0048f, 0.0052f,
                r, g, b
            )
            m.addTaperedBox(
                Vec3(footX, 0.018f, 0.001f), 0.0045f, 0.0045f,
                Vec3(footX, 0.003f, -0.004f), 0.0034f, 0.0034f,
                r, g, b
            )
            m.addTaperedBox(
                Vec3(footX, 0.002f, -0.005f), 0.0068f, 0.0022f,
                Vec3(footX, 0.0020f, 0.010f), 0.0082f, 0.0020f,
                rHi, gHi, bHi
            )
        }

        for (side in listOf(-1f, 1f)) {
            val ax = side * 0.012f
            m.addTaperedBox(
                Vec3(ax, 0.038f, 0.017f), 0.0030f, 0.0030f,
                Vec3(ax, 0.027f, 0.024f), 0.0022f, 0.0022f,
                rHi, gHi, bHi
            )
            m.addTaperedBox(
                Vec3(ax, 0.027f, 0.024f), 0.0022f, 0.0022f,
                Vec3(ax, 0.025f, 0.030f), 0.0015f, 0.0015f,
                rHi, gHi, bHi
            )
        }

        return m.build()
    }

    /**
     * Sci-fi Astromech Droid standing on the stage.
     */
    fun buildHoloDroid(): MeshData {
        val m = MeshBuilder()
        val whiteR = 0.70f; val whiteG = 0.88f; val whiteB = 1.0f
        val blueR = 0.22f; val blueG = 0.56f; val blueB = 1.0f

        m.addCylinder(Vec3(0f, 0.014f, 0f), 0.020f, 0.020f, 0.040f, 22, whiteR, whiteG, whiteB)
        m.addCylinder(Vec3(0f, 0.050f, 0f), 0.0208f, 0.0208f, 0.0045f, 22, blueR, blueG, blueB)
        m.addDome(Vec3(0f, 0.054f, 0f), 0.020f, 9, 22, whiteR, whiteG, whiteB)
        m.addTaperedBox(
            Vec3(0f, 0.063f, 0.016f), 0.005f, 0.005f,
            Vec3(0f, 0.063f, 0.023f), 0.0036f, 0.0036f,
            0.25f, 0.98f, 1.0f
        )

        for (side in listOf(-1f, 1f)) {
            val x = side * 0.026f
            m.addTaperedBox(
                Vec3(x, 0.047f, 0f), 0.0045f, 0.0055f,
                Vec3(x, 0.005f, 0f), 0.0045f, 0.0055f,
                whiteR, whiteG, whiteB
            )
            m.addTaperedBox(
                Vec3(x, 0.003f, -0.009f), 0.0068f, 0.0032f,
                Vec3(x, 0.003f, 0.012f), 0.0068f, 0.0032f,
                blueR, blueG, blueB
            )
        }
        m.addTaperedBox(
            Vec3(0f, 0.014f, 0.006f), 0.0040f, 0.0040f,
            Vec3(0f, 0.003f, 0.016f), 0.0055f, 0.0030f,
            blueR, blueG, blueB
        )
        return m.build()
    }

    /**
     * Quantum Core: nested holographic gimbal rings around a glowing floating crystal.
     */
    fun buildHoloCore(): MeshData {
        val m = MeshBuilder()
        m.addTorusRing(Vec3(0f, 0.050f, 0f), 0.036f, 0.0025f, 40, 8, 0.55f, 0.25f, 0.35f, 0.88f, 1.0f)
        m.addTorusRing(Vec3(0f, 0.050f, 0f), 0.027f, 0.0022f, 34, 8, -0.75f, 0.60f, 0.55f, 0.45f, 1.0f)
        m.addTorusRing(Vec3(0f, 0.050f, 0f), 0.018f, 0.0018f, 30, 8, 0.20f, -0.90f, 0.20f, 1.0f, 0.88f)

        val cY = 0.050f
        val top = Vec3(0f, cY + 0.017f, 0f)
        val bot = Vec3(0f, cY - 0.017f, 0f)
        val r = 0.0115f
        val pts = listOf(
            Vec3(r, cY, 0f), Vec3(0f, cY, r), Vec3(-r, cY, 0f), Vec3(0f, cY, -r)
        )
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            m.addTri(top, b, a, 0.45f, 0.96f, 1.0f)
            m.addTri(bot, a, b, 0.25f, 0.70f, 1.0f)
        }
        m.addTorusRing(Vec3(0f, 0.002f, 0f), 0.024f, 0.0016f, 32, 6, 0f, 0f, 0.28f, 0.75f, 1.0f)
        return m.build()
    }

    /**
     * Straight-line calibration Pillar gate: 3 vertical columns (y = 0..0.085m) + top crossbeam
     * spanning directly across the physical hinge crease so users can verify zero kink.
     */
    fun buildCalibPillar(): MeshData {
        val m = MeshBuilder()
        val colR = 0.35f; val colG = 0.88f; val colB = 1.0f
        val beamR = 0.75f; val beamG = 0.96f; val beamB = 1.0f

        for (xPos in listOf(-0.024f, 0f, 0.024f)) {
            m.addTaperedBox(
                Vec3(xPos, 0f, 0f), 0.0042f, 0.0042f,
                Vec3(xPos, 0.085f, 0f), 0.0042f, 0.0042f,
                colR, colG, colB
            )
            // Base foot pad at y = 0
            m.addTaperedBox(
                Vec3(xPos, 0f, 0f), 0.0075f, 0.0075f,
                Vec3(xPos, 0.004f, 0f), 0.0075f, 0.0075f,
                beamR, beamG, beamB
            )
        }
        // Top horizontal crossbeam connecting all 3 straight columns
        m.addTaperedBox(
            Vec3(-0.030f, 0.082f, 0f), 0.0042f, 0.0042f,
            Vec3(0.030f, 0.082f, 0f), 0.0042f, 0.0042f,
            beamR, beamG, beamB
        )
        return m.build()
    }

    /**
     * Soft radial dark contact shadow disc (alpha encodes radial fade in vertex color.r = alpha weight).
     */
    fun buildFloorShadow(): MeshData {
        val m = MeshBuilder()
        val segs = 40
        val rInner = 0.011f
        val rOuter = 0.030f
        val y = 0.0004f
        val n = Vec3(0f, 1f, 0f)
        val center = Vec3(0f, y, 0f)

        for (i in 0 until segs) {
            val a0 = (2.0 * Math.PI * i / segs).toFloat()
            val a1 = (2.0 * Math.PI * (i + 1) / segs).toFloat()
            val p0 = Vec3(rInner * cos(a0), y, rInner * sin(a0))
            val p1 = Vec3(rInner * cos(a1), y, rInner * sin(a1))
            val o0 = Vec3(rOuter * cos(a0), y, rOuter * sin(a0))
            val o1 = Vec3(rOuter * cos(a1), y, rOuter * sin(a1))

            // Use color.r as radial falloff factor (1.0 at center -> 0.68 -> 0.0 at edge)
            m.pushRaw(center, n, 1.0f, 0f, 0f)
            m.pushRaw(p1, n, 0.68f, 0f, 0f)
            m.pushRaw(p0, n, 0.68f, 0f, 0f)

            m.pushRaw(p0, n, 0.68f, 0f, 0f)
            m.pushRaw(p1, n, 0.68f, 0f, 0f)
            m.pushRaw(o1, n, 0.0f, 0f, 0f)

            m.pushRaw(p0, n, 0.68f, 0f, 0f)
            m.pushRaw(o1, n, 0.0f, 0f, 0f)
            m.pushRaw(o0, n, 0.0f, 0f, 0f)
        }
        return m.build()
    }

    /**
     * Unit-radius translucent frosted-white outer semicircular arc (-8° .. +188°) centered at
     * local origin (0, 0.0005, 0) with rounded end caps and a subtle bright centerline groove.
     * Scaled in world space by OffAxisMath.computeStageRingRadius so it stays strictly on the lower half.
     */
    fun buildStageRing(): MeshData {
        val m = MeshBuilder()
        val segs = 64
        val capSegs = 10
        val rInner = 0.79f
        val rOuter = 1.0f
        val rMid = (rInner + rOuter) * 0.5f
        val capR = (rOuter - rInner) * 0.5f
        val startDeg = -8.0
        val sweepDeg = 196.0 // -8° .. +188°
        val y = 0.0005f
        val grooveY = 0.0006f
        val grooveIn = 0.885f
        val grooveOut = 0.905f
        val baseR = 0.84f; val baseG = 0.87f; val baseB = 0.92f
        val hiR = 0.96f; val hiG = 0.98f; val hiB = 1.0f

        for (i in 0 until segs) {
            val a0 = Math.toRadians(startDeg + sweepDeg * i / segs).toFloat()
            val a1 = Math.toRadians(startDeg + sweepDeg * (i + 1) / segs).toFloat()
            val c0 = cos(a0); val s0 = sin(a0)
            val c1 = cos(a1); val s1 = sin(a1)

            m.addQuad(
                Vec3(rInner * c0, y, rInner * s0),
                Vec3(rOuter * c0, y, rOuter * s0),
                Vec3(rOuter * c1, y, rOuter * s1),
                Vec3(rInner * c1, y, rInner * s1),
                baseR, baseG, baseB
            )

            m.addQuad(
                Vec3(grooveIn * c0, grooveY, grooveIn * s0),
                Vec3(grooveOut * c0, grooveY, grooveOut * s0),
                Vec3(grooveOut * c1, grooveY, grooveOut * s1),
                Vec3(grooveIn * c1, grooveY, grooveIn * s1),
                hiR, hiG, hiB
            )
        }

        fun addEndCap(angleRad: Float, outwardSign: Float) {
            val rad = Vec3(cos(angleRad), 0f, sin(angleRad))
            val tan = Vec3(-sin(angleRad) * outwardSign, 0f, cos(angleRad) * outwardSign)
            val center = rad * rMid + Vec3(0f, y, 0f)
            for (i in 0 until capSegs) {
                val p0 = (Math.PI * i / capSegs).toFloat()
                val p1 = (Math.PI * (i + 1) / capSegs).toFloat()
                val v0 = center + rad * (capR * cos(p0)) + tan * (capR * sin(p0))
                val v1 = center + rad * (capR * cos(p1)) + tan * (capR * sin(p1))
                m.addTri(center, v0, v1, baseR, baseG, baseB)
            }
        }

        addEndCap(Math.toRadians(startDeg).toFloat(), outwardSign = -1f)
        addEndCap(Math.toRadians(startDeg + sweepDeg).toFloat(), outwardSign = 1f)

        return m.build()
    }

    /**
     * Generates a pair of physical screen-surface locked NDC dot clouds (z = 0) for both halves
     * of the folded display. Columns (or rows in Book mode) align 1:1 across the hinge crease
     * with a seamless 1.0 * pitchM crossing step so dot lines appear strictly straight from any angle.
     */
    fun buildSurfaceDots(
        physicalWidthM: Float,
        physicalHeightM: Float,
        foldRatio: Float,
        horizontalFold: Boolean
    ): Pair<MeshData, MeshData> {
        val ratio = foldRatio.coerceIn(0.25f, 0.75f)
        val firstPts = ArrayList<Float>()
        val secondPts = ArrayList<Float>()
        val edgeMarginM = 0.0025f
        val baseR = 0.86f
        val baseG = 0.90f
        val baseB = 0.96f

        fun pushDot(target: ArrayList<Float>, ndcX: Float, ndcY: Float, fade: Float) {
            target.add(ndcX); target.add(ndcY); target.add(0f)
            target.add(0f); target.add(0f); target.add(1f)
            target.add(baseR * fade); target.add(baseG * fade); target.add(baseB * fade)
        }

        if (horizontalFold) {
            val upperH = (physicalHeightM * ratio).coerceAtLeast(0.01f)
            val lowerH = (physicalHeightM * (1f - ratio)).coerceAtLeast(0.01f)
            val halfW = (physicalWidthM * 0.5f).coerceAtLeast(0.01f)
            val pitchM = (physicalWidthM / 15f).coerceIn(0.0065f, 0.010f)
            val kMax = floor(((halfW - edgeMarginM).coerceAtLeast(0f)) / pitchM).toInt()

            fun fillHalf(target: ArrayList<Float>, spanM: Float, isLower: Boolean) {
                var s = 0.5f * pitchM
                val limit = spanM - edgeMarginM
                while (s <= limit) {
                    val vEdge = (s / spanM).coerceIn(0f, 1f)
                    val ndcY = if (isLower) 1f - 2f * vEdge else -1f + 2f * vEdge
                    val fadeV = 1f - 0.32f * vEdge * vEdge
                    for (k in -kMax..kMax) {
                        val ndcX = (k * pitchM) / halfW
                        val uEdge = abs(ndcX).coerceIn(0f, 1f)
                        val fadeX = 1f - 0.35f * uEdge * uEdge
                        val fade = (fadeX * fadeV).coerceIn(0.55f, 1f)
                        pushDot(target, ndcX, ndcY, fade)
                    }
                    s += pitchM
                }
            }

            fillHalf(firstPts, lowerH, isLower = true)
            fillHalf(secondPts, upperH, isLower = false)
        } else {
            val leftW = (physicalWidthM * ratio).coerceAtLeast(0.01f)
            val rightW = (physicalWidthM * (1f - ratio)).coerceAtLeast(0.01f)
            val halfH = (physicalHeightM * 0.5f).coerceAtLeast(0.01f)
            val pitchM = (physicalHeightM / 15f).coerceIn(0.0065f, 0.010f)
            val kMax = floor(((halfH - edgeMarginM).coerceAtLeast(0f)) / pitchM).toInt()

            fun fillHalf(target: ArrayList<Float>, spanM: Float, isLeft: Boolean) {
                var s = 0.5f * pitchM
                val limit = spanM - edgeMarginM
                while (s <= limit) {
                    val hEdge = (s / spanM).coerceIn(0f, 1f)
                    val ndcX = if (isLeft) 1f - 2f * hEdge else -1f + 2f * hEdge
                    val fadeH = 1f - 0.32f * hEdge * hEdge
                    for (k in -kMax..kMax) {
                        val ndcY = (k * pitchM) / halfH
                        val vEdge = abs(ndcY).coerceIn(0f, 1f)
                        val fadeV = 1f - 0.35f * vEdge * vEdge
                        val fade = (fadeH * fadeV).coerceIn(0.55f, 1f)
                        pushDot(target, ndcX, ndcY, fade)
                    }
                    s += pitchM
                }
            }

            fillHalf(firstPts, leftW, isLeft = true)
            fillHalf(secondPts, rightW, isLeft = false)
        }

        val firstArr = firstPts.toFloatArray()
        val secondArr = secondPts.toFloatArray()
        return MeshData(firstArr, firstArr.size / MeshData.FLOATS_PER_VERTEX, isPointCloud = true) to
            MeshData(secondArr, secondArr.size / MeshData.FLOATS_PER_VERTEX, isPointCloud = true)
    }
}
