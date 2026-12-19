package com.example.steadycam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.example.steadycam.stabilization.HorizonOrientation
import kotlin.math.cos
import kotlin.math.sin

enum class FrameGuideStyle(val shortLabel: String, val description: String) {
    THIRDS("3×3", "Rule of thirds"),
    GOLDEN_RATIO("GOLD", "Golden ratio"),
    CENTER_CROSS("CTR", "Center cross"),
    DIAGONAL("DIAG", "Diagonal composition"),
    OFF("OFF", "Off")
}

/** Lightweight composition guides and Steadycam's signature Steady Ring. */
class HorizonLevelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var gridVisible = true
    var showGrid: Boolean
        get() = gridVisible
        set(value) {
            gridVisible = value
            if (!value) frameGuideStyle = FrameGuideStyle.OFF
            else if (frameGuideStyle == FrameGuideStyle.OFF) frameGuideStyle = FrameGuideStyle.THIRDS
            invalidate()
        }

    var frameGuideStyle: FrameGuideStyle = FrameGuideStyle.THIRDS
        private set

    var showHorizon: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    private var orientation = HorizonOrientation()

    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(92, 77, 231, 198)
        strokeWidth = 1.15f
        style = Paint.Style.STROKE
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 77, 231, 198)
        strokeWidth = 1.35f
        style = Paint.Style.STROKE
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 220, 250, 243)
        strokeWidth = 1.5f
        strokeCap = Paint.Cap.ROUND
    }
    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(77, 231, 198)
        strokeWidth = 2.6f
        strokeCap = Paint.Cap.ROUND
    }
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(77, 231, 198)
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(230, 250, 245)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun cycleFrameGuideStyle(): FrameGuideStyle {
        val styles = FrameGuideStyle.entries
        val next = styles[(frameGuideStyle.ordinal + 1) % styles.size]
        setFrameGuideStyle(next)
        return next
    }

    fun setFrameGuideStyle(style: FrameGuideStyle) {
        frameGuideStyle = style
        gridVisible = style != FrameGuideStyle.OFF
        invalidate()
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
        if (gridVisible) drawFrameGuides(canvas, w, h)
        if (showHorizon) drawSteadyRing(canvas, w, h)
    }

    private fun drawFrameGuides(canvas: Canvas, w: Float, h: Float) {
        when (frameGuideStyle) {
            FrameGuideStyle.THIRDS -> {
                canvas.drawLine(w / 3f, 0f, w / 3f, h, guidePaint)
                canvas.drawLine(w * 2f / 3f, 0f, w * 2f / 3f, h, guidePaint)
                canvas.drawLine(0f, h / 3f, w, h / 3f, guidePaint)
                canvas.drawLine(0f, h * 2f / 3f, w, h * 2f / 3f, guidePaint)
            }
            FrameGuideStyle.GOLDEN_RATIO -> {
                val first = 0.382f
                val second = 0.618f
                canvas.drawLine(w * first, 0f, w * first, h, guidePaint)
                canvas.drawLine(w * second, 0f, w * second, h, guidePaint)
                canvas.drawLine(0f, h * first, w, h * first, guidePaint)
                canvas.drawLine(0f, h * second, w, h * second, guidePaint)
            }
            FrameGuideStyle.CENTER_CROSS -> {
                canvas.drawLine(w / 2f, 0f, w / 2f, h, guidePaint)
                canvas.drawLine(0f, h / 2f, w, h / 2f, guidePaint)
            }
            FrameGuideStyle.DIAGONAL -> {
                canvas.drawLine(0f, 0f, w, h, guidePaint)
                canvas.drawLine(w, 0f, 0f, h, guidePaint)
                canvas.drawLine(w / 2f, 0f, 0f, h / 2f, guidePaint)
                canvas.drawLine(w / 2f, 0f, w, h / 2f, guidePaint)
                canvas.drawLine(0f, h / 2f, w / 2f, h, guidePaint)
                canvas.drawLine(w, h / 2f, w / 2f, h, guidePaint)
            }
            FrameGuideStyle.OFF -> Unit
        }
    }

    private fun drawSteadyRing(canvas: Canvas, w: Float, h: Float) {
        val density = resources.displayMetrics.density
        val cx = w / 2f
        val cy = h / 2f
        val radius = 31f * density
        val isLevel = orientation.isLevel
        val accent = if (isLevel) Color.rgb(77, 231, 198) else Color.rgb(247, 183, 93)

        ringPaint.color = Color.argb(158, Color.red(accent), Color.green(accent), Color.blue(accent))
        horizonPaint.color = accent
        centerPaint.color = accent
        labelPaint.color = accent
        labelPaint.textSize = 9f * density

        canvas.drawCircle(cx, cy, radius, ringPaint)
        for (i in 0 until 24) {
            val angle = Math.toRadians((i * 15.0) - 90.0)
            val inner = radius - if (i % 6 == 0) 7f * density else 3.5f * density
            canvas.drawLine(
                cx + cos(angle).toFloat() * inner,
                cy + sin(angle).toFloat() * inner,
                cx + cos(angle).toFloat() * radius,
                cy + sin(angle).toFloat() * radius,
                tickPaint
            )
        }

        val pitchOffset = orientation.pitchDeg.coerceIn(-25f, 25f) * 1.05f * density
        canvas.save()
        canvas.translate(cx, cy + pitchOffset)
        canvas.rotate(-orientation.rollDeg)
        canvas.drawLine(-94f * density, 0f, -17f * density, 0f, horizonPaint)
        canvas.drawLine(17f * density, 0f, 94f * density, 0f, horizonPaint)
        canvas.drawCircle(0f, 0f, 2.8f * density, centerPaint)
        canvas.restore()

        val status = if (isLevel) "LEVEL" else String.format(
            java.util.Locale.US, "%+.1f°", orientation.rollDeg
        )
        canvas.drawText(status, cx, cy - radius - 9f * density, labelPaint)
    }
}