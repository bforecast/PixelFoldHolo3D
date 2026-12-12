package com.pixelfold.holo3d.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import com.pixelfold.holo3d.math.Vec3
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/**
 * Raw pure-Kotlin geometry buffers for the 1:1 physical-meter 3D calibration ruler rig.
 * Separated from Android Bitmap generation so JVM unit tests can validate exact physical bounds.
 */
data class RulerMeshBuffers(
    val xRulerFace: FloatArray,
    val zRulerFace: FloatArray,
    val yTowerFaces: FloatArray,
    val metalFrame: FloatArray,
    val portalLightBands: FloatArray,
    val portalDarkBands: FloatArray,
    val frontSightRed: FloatArray,
    val rearTargetCyan: FloatArray,
    val cantileverAmber: FloatArray
)

/**
 * Generates a 1:1 true-millimeter 3D optical calibration rig (`TexturedModel`) for Pixel Fold:
 * - X-axis ruler (-4.0 .. +4.0 cm) flat on y = 0 lower screen
 * - Z-axis depth ruler (-3.5 .. +3.5 cm) flat on y = 0 toward/away from hinge crease
 * - Y-axis vertical tower (0 .. 8.0 cm) crossing the fold crease with 1 mm / 5 mm / 1 cm ticks
 * - 6.0 x 6.0 cm segmented portal frame (X = ±3.0 cm, Y = 0 .. 6.0 cm)
 * - Unobstructed 4.0 cm depth parallax sight (front red pin at z = +2.0 cm, rear cyan ring at z = -2.0 cm)
 * - Top 5.0 cm depth cantilever beam at y = 6.0 cm (z = -2.5 .. +2.5 cm)
 */
object RulerBuilder {

    const val X_HALF_SPAN_M = 0.040f
    const val Z_HALF_SPAN_M = 0.035f
    const val Y_HEIGHT_M = 0.070f

    const val PORTAL_HALF_X_M = 0.030f
    const val PORTAL_HEIGHT_M = 0.060f

    const val SIGHT_X_M = 0.017f
    const val SIGHT_Y_M = 0.035f
    const val FRONT_PIN_Z_M = 0.020f
    const val REAR_RING_Z_M = -0.020f

    const val CANTILEVER_Y_M = 0.060f
    const val CANTILEVER_HALF_Z_M = 0.025f

    private const val X_SLAB_TOP_Y = 0.0016f
    private const val X_SLAB_HALF_Z = 0.0070f
    private const val Z_SLAB_TOP_Y = 0.00145f
    private const val Z_SLAB_HALF_X = 0.0056f
    private const val Z_GAP_CLEARANCE = 0.0072f
    private const val Y_TOWER_HALF_W = 0.0056f
    private const val Y_TOWER_HALF_T = 0.0016f

    private class TexMeshBuilder {
        private val data = ArrayList<Float>()

        fun push(p: Vec3, n: Vec3, u: Float, v: Float) {
            data.add(p.x); data.add(p.y); data.add(p.z)
            data.add(n.x); data.add(n.y); data.add(n.z)
            data.add(u); data.add(v)
        }

        fun addTri(
            p0: Vec3, n0: Vec3, u0: Float, v0: Float,
            p1: Vec3, n1: Vec3, u1: Float, v1: Float,
            p2: Vec3, n2: Vec3, u2: Float, v2: Float
        ) {
            push(p0, n0, u0, v0)
            push(p1, n1, u1, v1)
            push(p2, n2, u2, v2)
        }

        fun addSolidBox(
            minX: Float, maxX: Float,
            minY: Float, maxY: Float,
            minZ: Float, maxZ: Float,
            includeTop: Boolean = true
        ) {
            val p000 = Vec3(minX, minY, minZ)
            val p100 = Vec3(maxX, minY, minZ)
            val p110 = Vec3(maxX, maxY, minZ)
            val p010 = Vec3(minX, maxY, minZ)
            val p001 = Vec3(minX, minY, maxZ)
            val p101 = Vec3(maxX, minY, maxZ)
            val p111 = Vec3(maxX, maxY, maxZ)
            val p011 = Vec3(minX, maxY, maxZ)

            fun quad(a: Vec3, b: Vec3, c: Vec3, d: Vec3, n: Vec3) {
                addTri(a, n, 0.5f, 0.5f, b, n, 0.5f, 0.5f, c, n, 0.5f, 0.5f)
                addTri(a, n, 0.5f, 0.5f, c, n, 0.5f, 0.5f, d, n, 0.5f, 0.5f)
            }

            quad(p001, p101, p111, p011, Vec3(0f, 0f, 1f))   // +Z front
            quad(p100, p000, p010, p110, Vec3(0f, 0f, -1f))  // -Z back
            if (includeTop) {
                quad(p011, p111, p110, p010, Vec3(0f, 1f, 0f))   // +Y top
            }
            quad(p000, p100, p101, p001, Vec3(0f, -1f, 0f))  // -Y bottom
            quad(p101, p100, p110, p111, Vec3(1f, 0f, 0f))   // +X right
            quad(p000, p001, p011, p010, Vec3(-1f, 0f, 0f))  // -X left
        }

        fun addOctaMarker(center: Vec3, rx: Float, ry: Float, rz: Float) {
            val top = Vec3(center.x, center.y + ry, center.z)
            val bot = Vec3(center.x, center.y - ry, center.z)
            val r = Vec3(center.x + rx, center.y, center.z)
            val l = Vec3(center.x - rx, center.y, center.z)
            val f = Vec3(center.x, center.y, center.z + rz)
            val b = Vec3(center.x, center.y, center.z - rz)

            fun triOut(a: Vec3, bPt: Vec3, c: Vec3) {
                val n = (bPt - a).cross(c - a).normalized()
                addTri(a, n, 0.5f, 0.5f, bPt, n, 0.5f, 0.5f, c, n, 0.5f, 0.5f)
            }
            triOut(f, r, top); triOut(r, b, top); triOut(b, l, top); triOut(l, f, top)
            triOut(r, f, bot); triOut(b, r, bot); triOut(l, b, bot); triOut(f, l, bot)
        }

        fun addTargetRingZ(
            center: Vec3,
            innerR: Float,
            outerR: Float,
            halfDepthZ: Float,
            segments: Int = 24
        ) {
            val zF = center.z + halfDepthZ
            val zB = center.z - halfDepthZ
            val nF = Vec3(0f, 0f, 1f)
            val nB = Vec3(0f, 0f, -1f)

            for (i in 0 until segments) {
                val a0 = (2.0 * Math.PI * i / segments).toFloat()
                val a1 = (2.0 * Math.PI * (i + 1) / segments).toFloat()
                val c0 = cos(a0); val s0 = sin(a0)
                val c1 = cos(a1); val s1 = sin(a1)

                val if0 = Vec3(center.x + innerR * c0, center.y + innerR * s0, zF)
                val if1 = Vec3(center.x + innerR * c1, center.y + innerR * s1, zF)
                val of0 = Vec3(center.x + outerR * c0, center.y + outerR * s0, zF)
                val of1 = Vec3(center.x + outerR * c1, center.y + outerR * s1, zF)

                val ib0 = Vec3(center.x + innerR * c0, center.y + innerR * s0, zB)
                val ib1 = Vec3(center.x + innerR * c1, center.y + innerR * s1, zB)
                val ob0 = Vec3(center.x + outerR * c0, center.y + outerR * s0, zB)
                val ob1 = Vec3(center.x + outerR * c1, center.y + outerR * s1, zB)

                // Front ring face (+Z)
                addTri(if0, nF, 0.5f, 0.5f, of0, nF, 0.5f, 0.5f, of1, nF, 0.5f, 0.5f)
                addTri(if0, nF, 0.5f, 0.5f, of1, nF, 0.5f, 0.5f, if1, nF, 0.5f, 0.5f)
                // Back ring face (-Z)
                addTri(ib0, nB, 0.5f, 0.5f, ob1, nB, 0.5f, 0.5f, ob0, nB, 0.5f, 0.5f)
                addTri(ib0, nB, 0.5f, 0.5f, ib1, nB, 0.5f, 0.5f, ob1, nB, 0.5f, 0.5f)

                val aMid = (a0 + a1) * 0.5f
                val nOut = Vec3(cos(aMid), sin(aMid), 0f)
                val nIn = Vec3(-cos(aMid), -sin(aMid), 0f)

                // Outer rim
                addTri(ob0, nOut, 0.5f, 0.5f, ob1, nOut, 0.5f, 0.5f, of1, nOut, 0.5f, 0.5f)
                addTri(ob0, nOut, 0.5f, 0.5f, of1, nOut, 0.5f, 0.5f, of0, nOut, 0.5f, 0.5f)
                // Inner rim
                addTri(if0, nIn, 0.5f, 0.5f, if1, nIn, 0.5f, 0.5f, ib1, nIn, 0.5f, 0.5f)
                addTri(if0, nIn, 0.5f, 0.5f, ib1, nIn, 0.5f, 0.5f, ib0, nIn, 0.5f, 0.5f)
            }
        }

        fun toFloatArray(): FloatArray = data.toFloatArray()
    }

    fun buildRulerMeshes(): RulerMeshBuffers {
        val xFace = TexMeshBuilder()
        val zFace = TexMeshBuilder()
        val yFaces = TexMeshBuilder()
        val metal = TexMeshBuilder()
        val lightBands = TexMeshBuilder()
        val darkBands = TexMeshBuilder()
        val redSight = TexMeshBuilder()
        val cyanTarget = TexMeshBuilder()
        val amberBeam = TexMeshBuilder()

        // 1. X-Axis Floor Ruler (-4.0 .. +4.0 cm)
        metal.addSolidBox(
            minX = -X_HALF_SPAN_M, maxX = X_HALF_SPAN_M,
            minY = 0f, maxY = X_SLAB_TOP_Y,
            minZ = -X_SLAB_HALF_Z, maxZ = X_SLAB_HALF_Z,
            includeTop = false
        )
        run {
            val nTop = Vec3(0f, 1f, 0f)
            val bl = Vec3(-X_HALF_SPAN_M, X_SLAB_TOP_Y, X_SLAB_HALF_Z)
            val br = Vec3(X_HALF_SPAN_M, X_SLAB_TOP_Y, X_SLAB_HALF_Z)
            val tr = Vec3(X_HALF_SPAN_M, X_SLAB_TOP_Y, -X_SLAB_HALF_Z)
            val tl = Vec3(-X_HALF_SPAN_M, X_SLAB_TOP_Y, -X_SLAB_HALF_Z)
            xFace.addTri(bl, nTop, 0.002f, 0.998f, br, nTop, 0.998f, 0.998f, tr, nTop, 0.998f, 0.002f)
            xFace.addTri(bl, nTop, 0.002f, 0.998f, tr, nTop, 0.998f, 0.002f, tl, nTop, 0.002f, 0.002f)
        }

        // 2. Z-Axis Floor Ruler (-3.5 .. +3.5 cm), split cleanly around X ruler to prevent Z-fighting
        val zSegments = listOf(
            -Z_HALF_SPAN_M to -Z_GAP_CLEARANCE,
            Z_GAP_CLEARANCE to Z_HALF_SPAN_M
        )
        for ((zMin, zMax) in zSegments) {
            metal.addSolidBox(
                minX = -Z_SLAB_HALF_X, maxX = Z_SLAB_HALF_X,
                minY = 0f, maxY = Z_SLAB_TOP_Y,
                minZ = zMin, maxZ = zMax,
                includeTop = false
            )
            val vMin = ((zMin + Z_HALF_SPAN_M) / (2f * Z_HALF_SPAN_M)).coerceIn(0.002f, 0.998f)
            val vMax = ((zMax + Z_HALF_SPAN_M) / (2f * Z_HALF_SPAN_M)).coerceIn(0.002f, 0.998f)
            val nTop = Vec3(0f, 1f, 0f)
            val bl = Vec3(-Z_SLAB_HALF_X, Z_SLAB_TOP_Y, zMax)
            val br = Vec3(Z_SLAB_HALF_X, Z_SLAB_TOP_Y, zMax)
            val tr = Vec3(Z_SLAB_HALF_X, Z_SLAB_TOP_Y, zMin)
            val tl = Vec3(-Z_SLAB_HALF_X, Z_SLAB_TOP_Y, zMin)
            zFace.addTri(bl, nTop, 0.002f, vMax, br, nTop, 0.998f, vMax, tr, nTop, 0.998f, vMin)
            zFace.addTri(bl, nTop, 0.002f, vMax, tr, nTop, 0.998f, vMin, tl, nTop, 0.002f, vMin)
        }

        // 3. Y-Axis Vertical Tower Ruler (0.0 .. 8.0 cm), starting cleanly above X slab at y = 0.0017f
        val yTowerBase = X_SLAB_TOP_Y + 0.0001f
        run {
            val xL = -Y_TOWER_HALF_W
            val xR = Y_TOWER_HALF_W
            val zF = Y_TOWER_HALF_T
            val zB = -Y_TOWER_HALF_T
            val vBot = (1f - yTowerBase / Y_HEIGHT_M).coerceIn(0.002f, 0.998f)

            // Side, top, and bottom walls in titanium metal
            val p000 = Vec3(xL, yTowerBase, zB); val p100 = Vec3(xR, yTowerBase, zB)
            val p110 = Vec3(xR, Y_HEIGHT_M, zB); val p010 = Vec3(xL, Y_HEIGHT_M, zB)
            val p001 = Vec3(xL, yTowerBase, zF); val p101 = Vec3(xR, yTowerBase, zF)
            val p111 = Vec3(xR, Y_HEIGHT_M, zF); val p011 = Vec3(xL, Y_HEIGHT_M, zF)

            fun metalQuad(a: Vec3, b: Vec3, c: Vec3, d: Vec3, n: Vec3) {
                metal.addTri(a, n, 0.5f, 0.5f, b, n, 0.5f, 0.5f, c, n, 0.5f, 0.5f)
                metal.addTri(a, n, 0.5f, 0.5f, c, n, 0.5f, 0.5f, d, n, 0.5f, 0.5f)
            }
            metalQuad(p011, p111, p110, p010, Vec3(0f, 1f, 0f))
            metalQuad(p000, p100, p101, p001, Vec3(0f, -1f, 0f))
            metalQuad(p101, p100, p110, p111, Vec3(1f, 0f, 0f))
            metalQuad(p000, p001, p011, p010, Vec3(-1f, 0f, 0f))

            // Front (+Z) textured scale face
            val nF = Vec3(0f, 0f, 1f)
            yFaces.addTri(p001, nF, 0.002f, vBot, p101, nF, 0.998f, vBot, p111, nF, 0.998f, 0.002f)
            yFaces.addTri(p001, nF, 0.002f, vBot, p111, nF, 0.998f, 0.002f, p011, nF, 0.002f, 0.002f)

            // Back (-Z) textured scale face
            val nB = Vec3(0f, 0f, -1f)
            yFaces.addTri(p100, nB, 0.002f, vBot, p000, nB, 0.998f, vBot, p010, nB, 0.998f, 0.002f)
            yFaces.addTri(p100, nB, 0.002f, vBot, p010, nB, 0.998f, 0.002f, p110, nB, 0.998f, 0.002f)
        }

        // 4. 6.0 x 6.0 cm Portal Frame with 1 cm Alternating Bands (X = ±3.0 cm, Y = 0 .. 6.0 cm)
        val pillarHalf = 0.0012f
        for (px in floatArrayOf(-PORTAL_HALF_X_M, PORTAL_HALF_X_M)) {
            for (cm in 0 until 6) {
                val y0 = (cm * 0.010f).let { if (cm == 0) 0f else it }
                val y1 = (cm + 1) * 0.010f
                val target = if (cm % 2 == 0) darkBands else lightBands
                target.addSolidBox(
                    minX = px - pillarHalf, maxX = px + pillarHalf,
                    minY = y0, maxY = y1,
                    minZ = -pillarHalf, maxZ = pillarHalf
                )
            }
            // Small base foot pad at y = 0..0.0014m
            metal.addSolidBox(
                minX = px - 0.0032f, maxX = px + 0.0032f,
                minY = 0f, maxY = 0.0014f,
                minZ = -0.0032f, maxZ = 0.0032f
            )
        }
        // Horizontal Portal Crossbar at y = 6.0 cm
        metal.addSolidBox(
            minX = -PORTAL_HALF_X_M - pillarHalf, maxX = PORTAL_HALF_X_M + pillarHalf,
            minY = PORTAL_HEIGHT_M - pillarHalf, maxY = PORTAL_HEIGHT_M + pillarHalf,
            minZ = -pillarHalf, maxZ = pillarHalf
        )

        // 5. Unobstructed 4.0 cm Depth Parallax Sight Assembly at X = +1.7 cm, Y = 3.5 cm
        run {
            val bracketY = 0.024f
            // Horizontal bracket connecting center Y tower (edge x = +0.0056) out to SIGHT_X_M
            metal.addSolidBox(
                minX = Y_TOWER_HALF_W, maxX = SIGHT_X_M + 0.0008f,
                minY = bracketY - 0.0008f, maxY = bracketY + 0.0008f,
                minZ = -0.0008f, maxZ = 0.0008f
            )
            // Depth rail running z = -0.020 .. +0.020 at y = 2.4 cm (below the 3.5 cm optical sightline)
            metal.addSolidBox(
                minX = SIGHT_X_M - 0.0007f, maxX = SIGHT_X_M + 0.0007f,
                minY = bracketY - 0.0007f, maxY = bracketY + 0.0007f,
                minZ = REAR_RING_Z_M - 0.0007f, maxZ = FRONT_PIN_Z_M + 0.0007f
            )
            // Front vertical riser stem to z = +2.0 cm pin (stops just beneath pin center)
            metal.addSolidBox(
                minX = SIGHT_X_M - 0.0006f, maxX = SIGHT_X_M + 0.0006f,
                minY = bracketY, maxY = SIGHT_Y_M - 0.0016f,
                minZ = FRONT_PIN_Z_M - 0.0006f, maxZ = FRONT_PIN_Z_M + 0.0006f
            )
            // Rear vertical riser stem to z = -2.0 cm ring outer bottom
            metal.addSolidBox(
                minX = SIGHT_X_M - 0.0006f, maxX = SIGHT_X_M + 0.0006f,
                minY = bracketY, maxY = SIGHT_Y_M - 0.0056f,
                minZ = REAR_RING_Z_M - 0.0006f, maxZ = REAR_RING_Z_M + 0.0006f
            )

            // Front Red Sight Pin + Crosshair at (SIGHT_X_M, SIGHT_Y_M, +2.0 cm)
            val pinCenter = Vec3(SIGHT_X_M, SIGHT_Y_M, FRONT_PIN_Z_M)
            redSight.addOctaMarker(pinCenter, rx = 0.0018f, ry = 0.0018f, rz = 0.0018f)
            redSight.addSolidBox(
                minX = SIGHT_X_M - 0.0044f, maxX = SIGHT_X_M + 0.0044f,
                minY = SIGHT_Y_M - 0.00032f, maxY = SIGHT_Y_M + 0.00032f,
                minZ = FRONT_PIN_Z_M - 0.00032f, maxZ = FRONT_PIN_Z_M + 0.00032f
            )
            redSight.addSolidBox(
                minX = SIGHT_X_M - 0.00032f, maxX = SIGHT_X_M + 0.00032f,
                minY = SIGHT_Y_M - 0.0044f, maxY = SIGHT_Y_M + 0.0044f,
                minZ = FRONT_PIN_Z_M - 0.00032f, maxZ = FRONT_PIN_Z_M + 0.00032f
            )

            // Rear Cyan Target Ring at (SIGHT_X_M, SIGHT_Y_M, -2.0 cm)
            cyanTarget.addTargetRingZ(
                center = Vec3(SIGHT_X_M, SIGHT_Y_M, REAR_RING_Z_M),
                innerR = 0.0040f,
                outerR = 0.0058f,
                halfDepthZ = 0.0007f
            )
        }

        // 6. Top 5.0 cm Depth Cantilever Beam at Y = 6.0 cm (Z = -2.5 .. +2.5 cm), 1 cm color bands
        run {
            val halfW = 0.0028f
            val halfH = 0.0011f
            for (idx in 0 until 5) {
                val z0 = -CANTILEVER_HALF_Z_M + idx * 0.010f
                val z1 = z0 + 0.010f
                val target = if (idx % 2 == 0) amberBeam else lightBands
                target.addSolidBox(
                    minX = -halfW, maxX = halfW,
                    minY = CANTILEVER_Y_M - halfH, maxY = CANTILEVER_Y_M + halfH,
                    minZ = z0, maxZ = z1
                )
            }
            // Front tip bead at z = +2.5 cm for crisp depth edge perception
            redSight.addOctaMarker(
                center = Vec3(0f, CANTILEVER_Y_M, CANTILEVER_HALF_Z_M + 0.0012f),
                rx = 0.0016f,
                ry = 0.0016f,
                rz = 0.0016f
            )
        }

        return RulerMeshBuffers(
            xRulerFace = xFace.toFloatArray(),
            zRulerFace = zFace.toFloatArray(),
            yTowerFaces = yFaces.toFloatArray(),
            metalFrame = metal.toFloatArray(),
            portalLightBands = lightBands.toFloatArray(),
            portalDarkBands = darkBands.toFloatArray(),
            frontSightRed = redSight.toFloatArray(),
            rearTargetCyan = cyanTarget.toFloatArray(),
            cantileverAmber = amberBeam.toFloatArray()
        )
    }

    fun buildCalibrationRuler(): TexturedModel {
        val m = buildRulerMeshes()
        fun prim(verts: FloatArray, rgba: FloatArray, metal: Float, rough: Float, bmp: Bitmap?): TexturedPrimitive {
            return TexturedPrimitive(
                vertices = verts,
                vertexCount = verts.size / TexturedPrimitive.FLOATS_PER_VERTEX,
                baseColor = rgba,
                metallic = metal,
                roughness = rough,
                textureBitmap = bmp
            )
        }

        return TexturedModel(
            primitives = listOf(
                prim(m.xRulerFace, floatArrayOf(1f, 1f, 1f, 1f), 0.04f, 0.62f, createXRulerBitmap()),
                prim(m.zRulerFace, floatArrayOf(1f, 1f, 1f, 1f), 0.04f, 0.62f, createZRulerBitmap()),
                prim(m.yTowerFaces, floatArrayOf(1f, 1f, 1f, 1f), 0.04f, 0.60f, createYRulerBitmap()),
                prim(m.metalFrame, floatArrayOf(0.56f, 0.66f, 0.78f, 1f), 0.68f, 0.28f, null),
                prim(m.portalLightBands, floatArrayOf(0.92f, 0.96f, 1.00f, 1f), 0.12f, 0.35f, null),
                prim(m.portalDarkBands, floatArrayOf(0.22f, 0.28f, 0.38f, 1f), 0.20f, 0.42f, null),
                prim(m.frontSightRed, floatArrayOf(1.00f, 0.26f, 0.26f, 1f), 0.08f, 0.32f, null),
                prim(m.rearTargetCyan, floatArrayOf(0.18f, 0.92f, 1.00f, 1f), 0.08f, 0.30f, null),
                prim(m.cantileverAmber, floatArrayOf(1.00f, 0.78f, 0.22f, 1f), 0.10f, 0.35f, null)
            )
        )
    }

    private fun createXRulerBitmap(): Bitmap {
        val w = 1024
        val h = 224
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFD8E4F2.toInt())

        val stripePaint = Paint().apply { color = 0xFFE53935.toInt() }
        c.drawRect(0f, 0f, w.toFloat(), 14f, stripePaint)

        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.SQUARE
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0B1320.toInt()
            textSize = 44f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        // -40 mm .. +40 mm
        for (mm in -40..40) {
            val frac = (mm + 40) / 80f
            val x = (frac * w).coerceIn(3f, w - 3f)
            val tickLen = when {
                mm % 10 == 0 -> {
                    tickPaint.color = 0xFF0B1320.toInt()
                    tickPaint.strokeWidth = 4.5f
                    74f
                }
                mm % 5 == 0 -> {
                    tickPaint.color = 0xFF1F324D.toInt()
                    tickPaint.strokeWidth = 3.2f
                    52f
                }
                else -> {
                    tickPaint.color = 0xFF4B6282.toInt()
                    tickPaint.strokeWidth = 2.0f
                    30f
                }
            }
            c.drawLine(x, 14f, x, 14f + tickLen, tickPaint)

            if (mm % 10 == 0 && mm in -30..30) {
                val cm = mm / 10
                val label = if (cm > 0) "+$cm" else "$cm"
                c.drawText(label, x, 178f, textPaint)
            }
        }
        textPaint.textSize = 30f
        textPaint.color = 0xFFC62828.toInt()
        c.drawText("X cm", 52f, 178f, textPaint)
        c.drawText("±4", w - 42f, 178f, textPaint)
        return bmp
    }

    private fun createZRulerBitmap(): Bitmap {
        val w = 208
        val h = 1024
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFD8E4F2.toInt())

        val stripePaint = Paint().apply { color = 0xFF0288D1.toInt() }
        c.drawRect(0f, 0f, 12f, h.toFloat(), stripePaint)

        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0B1320.toInt()
            textSize = 42f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        // -35 mm (top / hinge) .. +35 mm (bottom / viewer)
        for (mm in -35..35) {
            val frac = (mm + 35) / 70f
            val y = (frac * h).coerceIn(3f, h - 3f)
            val tickLen = when {
                mm % 10 == 0 -> {
                    tickPaint.color = 0xFF0B1320.toInt()
                    tickPaint.strokeWidth = 4.5f
                    50f
                }
                mm % 5 == 0 -> {
                    tickPaint.color = 0xFF1F324D.toInt()
                    tickPaint.strokeWidth = 3.2f
                    35f
                }
                else -> {
                    tickPaint.color = 0xFF4B6282.toInt()
                    tickPaint.strokeWidth = 2.0f
                    20f
                }
            }
            c.drawLine(12f, y, 12f + tickLen, y, tickPaint)
            c.drawLine(w.toFloat(), y, w - tickLen * 0.50f, y, tickPaint)

            if (mm % 10 == 0 && mm != 0) {
                val cm = mm / 10
                val label = String.format(Locale.US, "%+d", cm)
                c.drawText(label, w * 0.56f, y + 15f, textPaint)
            }
        }
        textPaint.textSize = 28f
        textPaint.color = 0xFF01579B.toInt()
        c.drawText("Z cm", w * 0.56f, 44f, textPaint)
        return bmp
    }

    private fun createYRulerBitmap(): Bitmap {
        val w = 224
        val h = 1024
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFD8E4F2.toInt())

        val stripePaint = Paint().apply { color = 0xFF00C853.toInt() }
        c.drawRect(0f, 0f, 12f, h.toFloat(), stripePaint)

        // Crisp center plumb line for hinge straightness verification
        val plumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF00A152.toInt()
            strokeWidth = 4.5f
        }
        c.drawLine(w * 0.5f, 0f, w * 0.5f, h.toFloat(), plumbPaint)

        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0B1320.toInt()
            textSize = 50f
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        // y = 0 cm at bitmap bottom (v=1), y = 7 cm at bitmap top (v=0)
        val maxMm = 70
        for (mm in 0..maxMm) {
            val fracFromBottom = mm.toFloat() / maxMm.toFloat()
            val y = ((1f - fracFromBottom) * h).coerceIn(3f, h - 3f)
            val tickLen = when {
                mm % 10 == 0 -> {
                    tickPaint.color = 0xFF0B1320.toInt()
                    tickPaint.strokeWidth = 5.0f
                    56f
                }
                mm % 5 == 0 -> {
                    tickPaint.color = 0xFF1F324D.toInt()
                    tickPaint.strokeWidth = 3.2f
                    38f
                }
                else -> {
                    tickPaint.color = 0xFF4B6282.toInt()
                    tickPaint.strokeWidth = 2.0f
                    22f
                }
            }
            c.drawLine(12f, y, 12f + tickLen, y, tickPaint)
            c.drawLine(w.toFloat(), y, w - tickLen * 0.60f, y, tickPaint)

            if (mm % 10 == 0 && mm in 10..60) {
                val cm = mm / 10
                c.drawText("$cm", w - 42f, y + 17f, textPaint)
            }
        }
        textPaint.textSize = 30f
        textPaint.color = 0xFF00793F.toInt()
        c.drawText("Y cm", w - 16f, 40f, textPaint)
        return bmp
    }
}
