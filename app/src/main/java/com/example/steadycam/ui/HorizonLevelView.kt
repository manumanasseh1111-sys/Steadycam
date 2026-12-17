package com.example.steadycam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.example.steadycam.stabilization.HorizonOrientation
import kotlin.math.abs

/**
 * Renders optional rule-of-thirds cinema guides and a live gyroscope-fused
 * horizon level reticle showing roll & pitch degrees.
 */
class HorizonLevelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var showGrid: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var showHorizon: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    private var orientation = HorizonOrientation()

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255)
        strokeWidth = 1.5f
    }

    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 245, 166, 35)
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }

    private val centerTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 255, 255)
        strokeWidth = 2.5f
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun updateOrientation(newOrientation: HorizonOrientation) {
        orientation = newOrientation
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (showGrid) {
            val x1 = w / 3f
            val x2 = 2f * w / 3f
            val y1 = h / 3f
            val y2 = 2f * h / 3f
            canvas.drawLine(x1, 0f, x1, h, gridPaint)
            canvas.drawLine(x2, 0f, x2, h, gridPaint)
            canvas.drawLine(0f, y1, w, y1, gridPaint)
            canvas.drawLine(0f, y2, w, y2, gridPaint)
        }

        if (showHorizon) {
            val cx = w / 2f
            val cy = h / 2f
            val isLevel = abs(orientation.rollDeg) < 1.5f
            horizonPaint.color = if (isLevel) Color.rgb(46, 229, 157) else Color.rgb(245, 166, 35)

            // Fixed reference wings
            canvas.drawLine(cx - 95f, cy, cx - 52f, cy, centerTickPaint)
            canvas.drawLine(cx + 52f, cy, cx + 95f, cy, centerTickPaint)

            // Rotating horizon bar offset by pitch
            val pitchOffset = (orientation.pitchDeg.coerceIn(-25f, 25f) * 1.4f)
            canvas.save()
            canvas.translate(cx, cy + pitchOffset)
            canvas.rotate(-orientation.rollDeg)
            canvas.drawLine(-42f, 0f, -12f, 0f, horizonPaint)
            canvas.drawLine(12f, 0f, 42f, 0f, horizonPaint)
            canvas.drawCircle(0f, 0f, 3.5f, horizonPaint)
            canvas.restore()

            textPaint.color = horizonPaint.color
            canvas.drawText(String.format("%.1f°", orientation.rollDeg), cx, cy + 54f, textPaint)
        }
    }
}
