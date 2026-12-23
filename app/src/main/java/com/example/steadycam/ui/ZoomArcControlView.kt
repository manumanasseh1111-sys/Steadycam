package com.example.steadycam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Right-edge half-disc zoom scrubber. Drag vertically along the arc for
 * continuous optical-equivalent zoom; actual hardware limits are fed back
 * by CameraEngine and reflected in the readout.
 */
class ZoomArcControlView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onZoomChanged: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private var minimumZoom = 0.6f
    private var maximumZoom = 10f
    private var currentZoom = 1f
    private var dragging = false
    private var lastHapticStop = -1

    private val arcBounds = RectF()
    private val panelPath = Path()

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(104, 7, 13, 17)
        style = Paint.Style.FILL
    }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(138, 224, 238, 235)
        style = Paint.Style.STROKE
        strokeWidth = 1.15f * density
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(154, 204, 219, 215)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(237, 176, 91)
        style = Paint.Style.STROKE
        strokeWidth = 2.1f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 207, 132)
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(232, 240, 237)
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create(
            "sans-serif-medium",
            android.graphics.Typeface.NORMAL
        )
    }
    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 207, 132)
        textAlign = Paint.Align.RIGHT
        typeface = android.graphics.Typeface.create(
            "sans-serif-medium",
            android.graphics.Typeface.NORMAL
        )
    }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Swipe vertically along the curved control to change zoom."
    }

    fun setZoomRange(minimum: Float, maximum: Float) {
        minimumZoom = minimum.coerceAtLeast(0.1f)
        maximumZoom = max(maximum, minimumZoom + 0.1f)
        currentZoom = currentZoom.coerceIn(minimumZoom, maximumZoom)
        invalidate()
    }

    fun setZoom(zoom: Float) {
        currentZoom = zoom.coerceIn(minimumZoom, maximumZoom)
        invalidate()
    }

    private fun yForZoom(zoom: Float): Float {
        val fraction = (
            ln((zoom / minimumZoom).coerceAtLeast(1f)) /
                ln((maximumZoom / minimumZoom).coerceAtLeast(1.0001f))
            ).coerceIn(0f, 1f)
        return height * (1f - fraction)
    }

    private fun xForY(y: Float): Float {
        val h = height.toFloat().coerceAtLeast(1f)
        val radius = h / 2f
        val centerX = width + 12f * density
        val dy = (y - radius).coerceIn(-radius, radius)
        val inside = (radius * radius - dy * dy).coerceAtLeast(0f)
        return centerX - sqrt(inside)
    }

    private fun zoomForY(y: Float): Float {
        val fraction = (1f - (y / height.toFloat().coerceAtLeast(1f))).coerceIn(0f, 1f)
        val ratio = maximumZoom / minimumZoom
        return (minimumZoom * exp(ln(ratio) * fraction))
            .coerceIn(minimumZoom, maximumZoom)
    }

    private fun snapIndex(value: Float): Int {
        val stops = floatArrayOf(0.6f, 1f, 1.5f, 2f, 2.5f, 5f, 10f)
            .filter { it >= minimumZoom && it <= maximumZoom }
        if (stops.isEmpty()) return 0
        return stops.indices.minByOrNull { abs(stops[it] - value) } ?: 0
    }

    private fun updateFromY(y: Float) {
        val requested = zoomForY(y)
        if (abs(requested - currentZoom) < 0.012f) return

        currentZoom = requested
        invalidate()

        val stop = snapIndex(requested)
        if (stop != lastHapticStop) {
            lastHapticStop = stop
            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
        onZoomChanged?.invoke(requested)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val centerX = w + 12f * density
        arcBounds.set(centerX - h / 2f, 0f, centerX + h / 2f, h)

        panelPath.reset()
        panelPath.moveTo(centerX, 0f)
        panelPath.arcTo(arcBounds, 270f, -180f, false)
        panelPath.lineTo(centerX, 0f)
        panelPath.close()
        canvas.drawPath(panelPath, panelPaint)
        canvas.drawArc(arcBounds, 270f, -180f, false, edgePaint)

        val stops = listOf(0.6f, 1f, 2f, 5f, 10f)
            .filter { it >= minimumZoom && it <= maximumZoom }
        labelPaint.textSize = 10f * density
        for (stop in stops) {
            val y = yForZoom(stop)
            val x = xForY(y)
            val tickStart = (x + 3f * density).coerceIn(1f * density, w - 10f * density)
            canvas.drawLine(
                tickStart,
                y,
                (tickStart + 10f * density).coerceAtMost(w - 3f * density),
                y,
                tickPaint
            )
            val labelX = (x + 43f * density).coerceIn(25f * density, w - 17f * density)
            val label = if (stop < 1f) "0.6×" else String.format(Locale.US, "%.0f×", stop)
            canvas.drawText(label, labelX, y + 3.5f * density, labelPaint)
        }

        val markerY = yForZoom(currentZoom)
        val markerX = (xForY(markerY) + 2f * density)
            .coerceIn(2f * density, w - 3f * density)
        canvas.drawLine(markerX, markerY, w - 5f * density, markerY, activePaint)
        canvas.drawCircle(markerX, markerY, 3.1f * density, dotPaint)

        readoutPaint.textSize = 11f * density
        val readout = String.format(Locale.US, "%.1f×", currentZoom)
        canvas.drawText(
            readout,
            w - 7f * density,
            (markerY - 9f * density).coerceIn(13f * density, h - 4f * density),
            readoutPaint
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                lastHapticStop = -1
                updateFromY(event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) updateFromY(event.y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) updateFromY(event.y)
                dragging = false
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
