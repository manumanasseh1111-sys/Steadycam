package com.example.steadycam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * Compact live luminance histogram widget driven by Y-plane samples from AIEngine.
 */
class HistogramOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bins = IntArray(64)
    private val path = Path()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 12, 16, 22)
        style = Paint.Style.FILL
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 235, 240, 248)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    fun updateBins(newBins: IntArray) {
        if (newBins.size == 64) {
            bins = newBins
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRoundRect(0f, 0f, w, h, 12f, 12f, bgPaint)
        canvas.drawRoundRect(1f, 1f, w - 1f, h - 1f, 12f, 12f, borderPaint)

        val maxVal = (bins.maxOrNull() ?: 1).coerceAtLeast(1).toFloat()
        val stepX = w / bins.size.toFloat()

        path.reset()
        path.moveTo(0f, h)
        for (i in bins.indices) {
            val norm = (bins[i] / maxVal).coerceIn(0f, 1f)
            val x = i * stepX + stepX * 0.5f
            val y = h - norm * (h * 0.85f) - 4f
            path.lineTo(x, y)
        }
        path.lineTo(w, h)
        path.close()
        canvas.drawPath(path, fillPaint)
    }
}
