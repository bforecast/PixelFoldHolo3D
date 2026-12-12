package com.pixelfold.holo3d.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.pixelfold.holo3d.tracking.EyeTarget

/**
 * Compact radar preview showing the live front camera thumbnail + face box & eye landmarks.
 */
class EyeFinderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var faceBox: RectF? = null
    private var leftEye: PointF? = null
    private var rightEye: PointF? = null
    private var previewBitmap: Bitmap? = null
    private var eyeTarget: EyeTarget = EyeTarget.MID
    private var invertX: Boolean = false
    private var isLocked: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF060B14.toInt()
    }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        alpha = 180
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = 0x444CE0FF
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.5f
        color = 0x33FFFFFF
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = 0xFF00E676.toInt()
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA4CE0FF.toInt()
    }
    private val activeEyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt()
    }
    private val drawRect = RectF()

    fun updateDetection(
        locked: Boolean,
        boxNorm: RectF?,
        leftEyeNorm: PointF?,
        rightEyeNorm: PointF?,
        previewBmp: Bitmap?,
        target: EyeTarget = EyeTarget.MID,
        invertHorizontal: Boolean = false
    ) {
        isLocked = locked
        faceBox = boxNorm
        leftEye = leftEyeNorm
        rightEye = rightEyeNorm
        previewBitmap = previewBmp
        eyeTarget = target
        invertX = invertHorizontal
        borderPaint.color = if (locked) 0xCC00E676.toInt() else 0x88FFB300.toInt()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        drawRect.set(1f, 1f, w - 1f, h - 1f)
        canvas.drawRoundRect(drawRect, 12f, 12f, bgPaint)

        previewBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                canvas.drawBitmap(bmp, null, drawRect, bmpPaint)
            }
        }

        canvas.drawLine(w * 0.5f, 6f, w * 0.5f, h - 6f, crossPaint)
        canvas.drawLine(6f, h * 0.5f, w - 6f, h * 0.5f, crossPaint)

        if (isLocked) {
            faceBox?.let { b ->
                drawRect.set(
                    b.left.coerceIn(0f, 1f) * w,
                    b.top.coerceIn(0f, 1f) * h,
                    b.right.coerceIn(0f, 1f) * w,
                    b.bottom.coerceIn(0f, 1f) * h
                )
                canvas.drawRoundRect(drawRect, 6f, 6f, boxPaint)
            }
            val le = leftEye
            val re = rightEye
            le?.let { e ->
                canvas.drawCircle(e.x.coerceIn(0f, 1f) * w, e.y.coerceIn(0f, 1f) * h, 4.0f, eyePaint)
            }
            re?.let { e ->
                canvas.drawCircle(e.x.coerceIn(0f, 1f) * w, e.y.coerceIn(0f, 1f) * h, 4.0f, eyePaint)
            }
            if (le != null && re != null) {
                val leftPreview = if ((!invertX && le.x <= re.x) || (invertX && le.x >= re.x)) le else re
                val rightPreview = if (leftPreview === le) re else le
                val tx: Float
                val ty: Float
                when (eyeTarget) {
                    EyeTarget.MID -> {
                        tx = (le.x + re.x) * 0.5f * w
                        ty = (le.y + re.y) * 0.5f * h
                    }
                    EyeTarget.LEFT -> {
                        tx = leftPreview.x * w
                        ty = leftPreview.y * h
                    }
                    EyeTarget.RIGHT -> {
                        tx = rightPreview.x * w
                        ty = rightPreview.y * h
                    }
                }
                canvas.drawCircle(tx.coerceIn(0f, w), ty.coerceIn(0f, h), 5.8f, activeEyePaint)
            }
        }

        drawRect.set(1f, 1f, w - 1f, h - 1f)
        canvas.drawRoundRect(drawRect, 12f, 12f, borderPaint)
    }
}
