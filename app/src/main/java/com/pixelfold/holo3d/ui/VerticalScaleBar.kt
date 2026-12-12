package com.pixelfold.holo3d.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Sleek vertical pill slider for scaling the 3D hologram (0.5x to 2.2x),
 * inspired by the right-edge scale slider in the Duo-Gram demo.
 */
class VerticalScaleBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var minScale = 0.35f
    var maxScale = 1.65f
    var currentScale = 0.82f
        set(value) {
            field = value.coerceIn(minScale, maxScale)
            invalidate()
        }

    var onScaleChanged: ((Float) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC4CE0FF.toInt()
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val padY = 18f
        val trackHalfW = 4f
        val usableH = (height - padY * 2f).coerceAtLeast(1f)

        rect.set(cx - trackHalfW, padY, cx + trackHalfW, height - padY)
        canvas.drawRoundRect(rect, trackHalfW, trackHalfW, trackPaint)

        val norm = ((currentScale - minScale) / (maxScale - minScale)).coerceIn(0f, 1f)
        val thumbY = (height - padY) - norm * usableH

        rect.set(cx - trackHalfW, thumbY, cx + trackHalfW, height - padY)
        canvas.drawRoundRect(rect, trackHalfW, trackHalfW, fillPaint)

        canvas.drawCircle(cx, thumbY, 12f, knobPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val padY = 18f
                val usableH = (height - padY * 2f).coerceAtLeast(1f)
                val norm = ((height - padY - event.y) / usableH).coerceIn(0f, 1f)
                currentScale = minScale + norm * (maxScale - minScale)
                onScaleChanged?.invoke(currentScale)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
