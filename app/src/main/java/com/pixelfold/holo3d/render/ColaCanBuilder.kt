package com.pixelfold.holo3d.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import com.pixelfold.holo3d.math.Vec3
import kotlin.math.cos
import kotlin.math.sin

/**
 * Generates a realistic 3D Coca-Cola Can (TexturedModel) with a 1024x512 procedural
 * red-and-white label texture and brushed aluminum top neck, rim, and 3D pull-tab.
 */
object ColaCanBuilder {

    private class TexBuilder {
        private val data = ArrayList<Float>()

        fun push(p: Vec3, n: Vec3, u: Float, v: Float) {
            data.add(p.x); data.add(p.y); data.add(p.z)
            data.add(n.x); data.add(n.y); data.add(n.z)
            data.add(u); data.add(v)
        }

        fun addTri(p0: Vec3, n0: Vec3, u0: Float, v0: Float,
                   p1: Vec3, n1: Vec3, u1: Float, v1: Float,
                   p2: Vec3, n2: Vec3, u2: Float, v2: Float) {
            push(p0, n0, u0, v0)
            push(p1, n1, u1, v1)
            push(p2, n2, u2, v2)
        }

        fun addFlatBox(
            minX: Float, maxX: Float,
            minY: Float, maxY: Float,
            minZ: Float, maxZ: Float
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
                addTri(a, n, 0f, 0f, b, n, 1f, 0f, c, n, 1f, 1f)
                addTri(a, n, 0f, 0f, c, n, 1f, 1f, d, n, 0f, 1f)
            }

            quad(p001, p101, p111, p011, Vec3(0f, 0f, 1f))
            quad(p100, p000, p010, p110, Vec3(0f, 0f, -1f))
            quad(p011, p111, p110, p010, Vec3(0f, 1f, 0f))
            quad(p000, p100, p101, p001, Vec3(0f, -1f, 0f))
            quad(p101, p100, p110, p111, Vec3(1f, 0f, 0f))
            quad(p000, p001, p011, p010, Vec3(-1f, 0f, 0f))
        }

        fun build(
            baseColor: FloatArray,
            metallic: Float,
            roughness: Float,
            textureBitmap: Bitmap?
        ): TexturedPrimitive {
            val arr = data.toFloatArray()
            return TexturedPrimitive(
                vertices = arr,
                vertexCount = arr.size / TexturedPrimitive.FLOATS_PER_VERTEX,
                baseColor = baseColor,
                metallic = metallic,
                roughness = roughness,
                textureBitmap = textureBitmap
            )
        }
    }

    fun buildCocaColaCan(): TexturedModel {
        val segs = 48
        val radius = 0.0230f
        val yBotLabel = 0.0085f
        val yTopLabel = 0.0725f

        // 1. Red Painted Label Cylinder
        val labelBuilder = TexBuilder()
        for (i in 0 until segs) {
            val tFrac0 = i.toFloat() / segs
            val tFrac1 = (i + 1).toFloat() / segs
            val a0 = (2.0 * Math.PI * tFrac0).toFloat()
            val a1 = (2.0 * Math.PI * tFrac1).toFloat()
            // Flip U so texture reads left-to-right when viewed from +Z front
            val u0 = 1f - tFrac0
            val u1 = 1f - tFrac1

            val n0 = Vec3(cos(a0), 0f, sin(a0))
            val n1 = Vec3(cos(a1), 0f, sin(a1))

            val b0 = Vec3(n0.x * radius, yBotLabel, n0.z * radius)
            val b1 = Vec3(n1.x * radius, yBotLabel, n1.z * radius)
            val t0 = Vec3(n0.x * radius, yTopLabel, n0.z * radius)
            val t1 = Vec3(n1.x * radius, yTopLabel, n1.z * radius)

            // v = 0 at top of bitmap, v = 1 at bottom of bitmap
            labelBuilder.addTri(b0, n0, u0, 1f, b1, n1, u1, 1f, t1, n1, u1, 0f)
            labelBuilder.addTri(b0, n0, u0, 1f, t1, n1, u1, 0f, t0, n0, u0, 0f)
        }
        val labelBitmap = createColaLabelBitmap()
        val labelPrimitive = labelBuilder.build(
            baseColor = floatArrayOf(1f, 1f, 1f, 1f),
            metallic = 0.25f,
            roughness = 0.20f,
            textureBitmap = labelBitmap
        )

        // 2. Brushed Aluminum Neck, Rolled Rim, Lid, Bottom Chime & 3D Pull-Tab
        val metalBuilder = TexBuilder()
        val profileRings = listOf(
            // Bottom foot & beveled chime
            0.0000f to 0.0170f,
            0.0025f to 0.0185f,
            0.0085f to 0.0230f
        )
        addLatheSection(metalBuilder, profileRings, segs)

        val upperRings = listOf(
            // Tapered shoulder, rolled rim & inner lip
            0.0725f to 0.0230f,
            0.0785f to 0.0210f,
            0.0820f to 0.0194f,
            0.0842f to 0.0201f,
            0.0850f to 0.0196f,
            0.0844f to 0.0188f,
            0.0818f to 0.0182f
        )
        addLatheSection(metalBuilder, upperRings, segs)

        // Flat top lid & recessed bottom cap
        addHorizontalCap(metalBuilder, y = 0.0818f, radius = 0.0184f, up = true, segs = segs)
        addHorizontalCap(metalBuilder, y = 0.0012f, radius = 0.0170f, up = false, segs = segs)

        // Dark scored drink-opening outline on the lid (slightly inset dark metal slab)
        val drinkTabBuilder = TexBuilder()
        drinkTabBuilder.addFlatBox(-0.0046f, 0.0046f, 0.0818f, 0.0821f, 0.0038f, 0.0135f)
        val drinkScorePrim = drinkTabBuilder.build(
            baseColor = floatArrayOf(0.28f, 0.30f, 0.34f, 1f),
            metallic = 0.70f,
            roughness = 0.40f,
            textureBitmap = null
        )

        // Raised 3D Pull-Tab loop + center rivet
        // Center rivet
        addVerticalCylinder(metalBuilder, 0f, 0.0818f, 0f, 0.0022f, 0.0019f, 16)
        // Side rails of pull-tab loop
        metalBuilder.addFlatBox(-0.0046f, -0.0024f, 0.0824f, 0.0838f, -0.0095f, 0.0055f)
        metalBuilder.addFlatBox(0.0024f, 0.0046f, 0.0824f, 0.0838f, -0.0095f, 0.0055f)
        // Rear finger-lift bar
        metalBuilder.addFlatBox(-0.0046f, 0.0046f, 0.0826f, 0.0842f, -0.0115f, -0.0085f)
        // Front tab tongue & cross bridge
        metalBuilder.addFlatBox(-0.0046f, 0.0046f, 0.0823f, 0.0836f, 0.0035f, 0.0068f)
        metalBuilder.addFlatBox(-0.0026f, 0.0026f, 0.0823f, 0.0835f, -0.0022f, 0.0022f)

        val metalPrimitive = metalBuilder.build(
            baseColor = floatArrayOf(0.85f, 0.88f, 0.91f, 1f),
            metallic = 0.88f,
            roughness = 0.22f,
            textureBitmap = null
        )

        return TexturedModel(listOf(labelPrimitive, metalPrimitive, drinkScorePrim))
    }

    private fun addLatheSection(
        builder: TexBuilder,
        rings: List<Pair<Float, Float>>,
        segs: Int
    ) {
        for (rIdx in 0 until rings.size - 1) {
            val (y0, rad0) = rings[rIdx]
            val (y1, rad1) = rings[rIdx + 1]
            val dy = y1 - y0
            val dr = rad1 - rad0

            for (i in 0 until segs) {
                val a0 = (2.0 * Math.PI * i / segs).toFloat()
                val a1 = (2.0 * Math.PI * (i + 1) / segs).toFloat()
                val c0 = cos(a0); val s0 = sin(a0)
                val c1 = cos(a1); val s1 = sin(a1)

                val p00 = Vec3(rad0 * c0, y0, rad0 * s0)
                val p10 = Vec3(rad0 * c1, y0, rad0 * s1)
                val p01 = Vec3(rad1 * c0, y1, rad1 * s0)
                val p11 = Vec3(rad1 * c1, y1, rad1 * s1)

                val n0 = Vec3(c0 * dy, -dr, s0 * dy).normalized()
                val n1 = Vec3(c1 * dy, -dr, s1 * dy).normalized()

                builder.addTri(p00, n0, 0f, 0f, p10, n1, 1f, 0f, p11, n1, 1f, 1f)
                builder.addTri(p00, n0, 0f, 0f, p11, n1, 1f, 1f, p01, n0, 0f, 1f)
            }
        }
    }

    private fun addHorizontalCap(
        builder: TexBuilder,
        y: Float,
        radius: Float,
        up: Boolean,
        segs: Int
    ) {
        val n = Vec3(0f, if (up) 1f else -1f, 0f)
        val center = Vec3(0f, y, 0f)
        for (i in 0 until segs) {
            val a0 = (2.0 * Math.PI * i / segs).toFloat()
            val a1 = (2.0 * Math.PI * (i + 1) / segs).toFloat()
            val p0 = Vec3(radius * cos(a0), y, radius * sin(a0))
            val p1 = Vec3(radius * cos(a1), y, radius * sin(a1))
            if (up) {
                builder.addTri(center, n, 0.5f, 0.5f, p1, n, 1f, 0.5f, p0, n, 0f, 0.5f)
            } else {
                builder.addTri(center, n, 0.5f, 0.5f, p0, n, 0f, 0.5f, p1, n, 1f, 0.5f)
            }
        }
    }

    private fun addVerticalCylinder(
        builder: TexBuilder,
        cx: Float,
        baseY: Float,
        cz: Float,
        radius: Float,
        height: Float,
        segs: Int
    ) {
        val y1 = baseY + height
        val upN = Vec3(0f, 1f, 0f)
        val topCenter = Vec3(cx, y1, cz)
        for (i in 0 until segs) {
            val a0 = (2.0 * Math.PI * i / segs).toFloat()
            val a1 = (2.0 * Math.PI * (i + 1) / segs).toFloat()
            val n0 = Vec3(cos(a0), 0f, sin(a0))
            val n1 = Vec3(cos(a1), 0f, sin(a1))
            val b0 = Vec3(cx + n0.x * radius, baseY, cz + n0.z * radius)
            val b1 = Vec3(cx + n1.x * radius, baseY, cz + n1.z * radius)
            val t0 = Vec3(cx + n0.x * radius, y1, cz + n0.z * radius)
            val t1 = Vec3(cx + n1.x * radius, y1, cz + n1.z * radius)
            builder.addTri(b0, n0, 0f, 0f, b1, n1, 1f, 0f, t1, n1, 1f, 1f)
            builder.addTri(b0, n0, 0f, 0f, t1, n1, 1f, 1f, t0, n0, 0f, 1f)
            builder.addTri(topCenter, upN, 0.5f, 0.5f, t1, upN, 1f, 0.5f, t0, upN, 0f, 0.5f)
        }
    }

    private fun createColaLabelBitmap(): Bitmap {
        val w = 1024
        val h = 512
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        // Deep Coca-Cola crimson gradient
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(0xFFE5001C.toInt(), 0xFFD00018.toInt(), 0xFF9F0010.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        // Top & bottom metallic silver rim trim bands
        val trimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE2E7EE.toInt()
        }
        canvas.drawRect(0f, 0f, w.toFloat(), 14f, trimPaint)
        canvas.drawRect(0f, h - 14f, w.toFloat(), h.toFloat(), trimPaint)

        // Dynamic sweeping white ribbon across full circumference (seamless at x=0 and x=1024)
        val ribbonPath = Path().apply {
            moveTo(0f, 340f)
            cubicTo(170f, 290f, 340f, 395f, 512f, 340f)
            cubicTo(684f, 285f, 854f, 390f, 1024f, 340f)
            lineTo(1024f, 368f)
            cubicTo(854f, 418f, 684f, 312f, 512f, 368f)
            cubicTo(340f, 422f, 170f, 316f, 0f, 368f)
            close()
        }
        val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF8FAFC.toInt()
        }
        canvas.drawPath(ribbonPath, ribbonPaint)

        // Secondary subtle dark-red contour highlight above ribbon
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = 0x44FFFFFF
        }
        val accentPath = Path().apply {
            moveTo(0f, 326f)
            cubicTo(170f, 276f, 340f, 381f, 512f, 326f)
            cubicTo(684f, 271f, 854f, 376f, 1024f, 326f)
        }
        canvas.drawPath(accentPath, accentPaint)

        // Bold italic serif "Coca-Cola" script branding on front & back
        val logoTypeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = logoTypeface
            textSize = 104f
            textAlign = Paint.Align.CENTER
            color = 0x55400005
        }
        val logoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = logoTypeface
            textSize = 104f
            textAlign = Paint.Align.CENTER
            color = 0xFFFFFFFF.toInt()
            letterSpacing = -0.02f
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 24f
            textAlign = Paint.Align.CENTER
            color = 0xFFF2F5F8.toInt()
            letterSpacing = 0.22f
        }
        val volPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 22f
            textAlign = Paint.Align.CENTER
            color = 0xDDFFFFFF.toInt()
        }

        for (cx in floatArrayOf(256f, 768f)) {
            canvas.save()
            canvas.rotate(-6f, cx, 238f)
            canvas.drawText("Coca-Cola", cx + 4f, 250f, shadowPaint)
            canvas.drawText("Coca-Cola", cx, 245f, logoPaint)
            canvas.restore()

            canvas.drawText("ORIGINAL TASTE", cx, 422f, subPaint)
            canvas.drawText("330 ml", cx, 466f, volPaint)
        }

        // Subtle chilled condensation droplets for specular depth
        val dropHighlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x38FFFFFF
        }
        val dropShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x26000000
        }
        for (i in 0 until 64) {
            val dx = ((i * 173 + 41) % (w - 40)) + 20f
            val dy = ((i * 97 + 33) % (h - 70)) + 35f
            val rad = 2.5f + (i % 4) * 1.4f
            canvas.drawCircle(dx + 1.5f, dy + 2f, rad, dropShadow)
            canvas.drawCircle(dx, dy, rad, dropHighlight)
        }

        return bmp
    }
}
