package com.pixelfold.holo3d.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.cos
import kotlin.math.sin

/**
 * Generates a 1024x1024 frosted turntable dial textured quad with degree graduations
 * (-90 deg .. 0 deg .. +90 deg) and a live glowing cyan yaw pointer chevron.
 */
object StageRingBuilder {

    const val RING_QUAD_HALF_EXTENT = 1.06f
    const val RING_INNER_R = 0.76f
    const val RING_OUTER_R = 1.00f

    /**
     * Wraps an arbitrary yaw angle in degrees into (-180, 180].
     */
    fun normalizeSignedYawDeg(yawDeg: Float): Float {
        var a = yawDeg % 360f
        if (a <= -180f) a += 360f
        if (a > 180f) a -= 360f
        if (a == -0f) a = 0f
        return a
    }

    /**
     * Unit-radius quad in XZ on y = 0.0005m matching [TexturedPrimitive.STRIDE_BYTES].
     * UV maps directly to Android ARGB_8888 Bitmap coordinates (top-left = u:0,v:0).
     */
    fun buildDialQuadVertices(): FloatArray {
        val h = RING_QUAD_HALF_EXTENT
        val y = 0.0005f
        return floatArrayOf(
            // Triangle 1: BL -> BR -> TR
            -h, y,  h,  0f, 1f, 0f,  0f, 1f,
             h, y,  h,  0f, 1f, 0f,  1f, 1f,
             h, y, -h,  0f, 1f, 0f,  1f, 0f,
            // Triangle 2: BL -> TR -> TL
            -h, y,  h,  0f, 1f, 0f,  0f, 1f,
             h, y, -h,  0f, 1f, 0f,  1f, 0f,
            -h, y, -h,  0f, 1f, 0f,  0f, 0f
        )
    }

    /**
     * Builds a small glowing cyan chevron anchored at 0 deg (+Z) pointing radially outward
     * toward the inner graduation rim. Rotating by signed yaw around +Y tracks current turn angle.
     */
    fun buildYawPointerMesh(): MeshData {
        val y = 0.0009f
        val leftX = -0.048f
        val rightX = 0.048f
        val wingZ = 0.652f
        val notchZ = 0.684f
        val tipZ = 0.774f

        val cr = 0.28f
        val cg = 0.92f
        val cb = 1.00f
        val hiR = 0.85f
        val hiG = 0.99f
        val hiB = 1.00f

        val coreLeftX = -0.022f
        val coreRightX = 0.022f
        val coreWingZ = 0.674f
        val coreTipZ = 0.752f

        val verts = floatArrayOf(
            // Left chevron blade
            leftX, y, wingZ,     0f, 1f, 0f, cr, cg, cb,
            0f,    y, tipZ,      0f, 1f, 0f, hiR, hiG, hiB,
            0f,    y, notchZ,    0f, 1f, 0f, cr, cg, cb,
            // Right chevron blade
            0f,    y, notchZ,    0f, 1f, 0f, cr, cg, cb,
            0f,    y, tipZ,      0f, 1f, 0f, hiR, hiG, hiB,
            rightX, y, wingZ,    0f, 1f, 0f, cr, cg, cb,
            // Bright inner needle core
            coreLeftX, y + 0.0001f, coreWingZ,  0f, 1f, 0f, hiR, hiG, hiB,
            0f,        y + 0.0001f, coreTipZ,   0f, 1f, 0f, 1f, 1f, 1f,
            coreRightX, y + 0.0001f, coreWingZ, 0f, 1f, 0f, hiR, hiG, hiB
        )
        return MeshData(verts, verts.size / MeshData.FLOATS_PER_VERTEX)
    }

    /**
     * Generates the 1024x1024 translucent frosted semicircular turntable dial with -90..+90
     * degree ticks and bold readable angle numerals.
     */
    fun buildStageRingDial(): TexturedPrimitive {
        val size = 1024
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = size * 0.5f
        val cy = size * 0.5f
        val pxPerUnit = (size * 0.5f) / RING_QUAD_HALF_EXTENT

        fun px(r: Float, yawDeg: Float): Float {
            val rad = Math.toRadians(yawDeg.toDouble()).toFloat()
            return cx + r * sin(rad) * pxPerUnit
        }

        fun py(r: Float, yawDeg: Float): Float {
            val rad = Math.toRadians(yawDeg.toDouble()).toFloat()
            return cy + r * cos(rad) * pxPerUnit
        }

        // 1. Frosted semicircular band (-90° left -> 0° front -> +90° right)
        val rMid = (RING_INNER_R + RING_OUTER_R) * 0.5f
        val bandRadiusPx = rMid * pxPerUnit
        val bandOval = RectF(
            cx - bandRadiusPx, cy - bandRadiusPx,
            cx + bandRadiusPx, cy + bandRadiusPx
        )
        val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (RING_OUTER_R - RING_INNER_R) * pxPerUnit
            color = Color.argb(148, 210, 222, 238)
        }
        canvas.drawArc(bandOval, 0f, 180f, false, bandPaint)

        // Concentric crisp hairline highlights
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 3.2f
            color = Color.argb(190, 238, 246, 255)
        }
        for (rimR in floatArrayOf(RING_OUTER_R - 0.005f, RING_INNER_R + 0.005f)) {
            val rPx = rimR * pxPerUnit
            canvas.drawArc(
                RectF(cx - rPx, cy - rPx, cx + rPx, cy + rPx),
                0f, 180f, false, rimPaint
            )
        }

        // 2. Radial degree tick marks (-90° to +90°, every 5°)
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
        }
        for (deg in -90..90 step 5) {
            val isZero = deg == 0
            val isMajor = deg % 30 == 0
            val isMed = deg % 15 == 0
            val outerTickR = when {
                isZero -> 0.858f
                isMajor -> 0.848f
                isMed -> 0.824f
                else -> 0.802f
            }
            tickPaint.strokeWidth = when {
                isZero -> 6.4f
                isMajor -> 5.0f
                isMed -> 3.6f
                else -> 2.5f
            }
            tickPaint.color = when {
                isZero -> Color.argb(255, 88, 238, 255)
                isMajor -> Color.argb(248, 255, 255, 255)
                isMed -> Color.argb(215, 240, 248, 255)
                else -> Color.argb(160, 225, 238, 252)
            }
            val degF = deg.toFloat()
            canvas.drawLine(
                px(RING_INNER_R + 0.006f, degF),
                py(RING_INNER_R + 0.006f, degF),
                px(outerTickR, degF),
                py(outerTickR, degF),
                tickPaint
            )
        }

        // 3. Crisp angle labels (-90°, -60°, -30°, 0°, +30°, +60°, +90°)
        val textFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 36f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val textHalo = Paint(textFill).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeJoin = Paint.Join.ROUND
            color = Color.argb(215, 10, 16, 26)
        }
        val fm = textFill.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) * 0.5f

        for (deg in intArrayOf(-90, -60, -30, 0, 30, 60, 90)) {
            val label = when {
                deg == 0 -> "0°"
                deg > 0 -> "+${deg}°"
                else -> "${deg}°"
            }
            val degF = deg.toFloat()
            val tx = px(0.920f, degF)
            val ty = py(0.920f, degF)
            textFill.color = if (deg == 0) {
                Color.argb(255, 115, 246, 255)
            } else {
                Color.argb(255, 255, 255, 255)
            }

            canvas.save()
            canvas.translate(tx, ty)
            canvas.rotate(-degF)
            canvas.drawText(label, 0f, baselineOffset, textHalo)
            canvas.drawText(label, 0f, baselineOffset, textFill)
            canvas.restore()
        }

        return TexturedPrimitive(
            vertices = buildDialQuadVertices(),
            vertexCount = 6,
            baseColor = floatArrayOf(1f, 1f, 1f, 1f),
            metallic = 0f,
            roughness = 1f,
            textureBitmap = bmp
        )
    }
}
