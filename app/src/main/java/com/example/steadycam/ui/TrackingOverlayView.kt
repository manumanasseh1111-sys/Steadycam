package com.example.steadycam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.example.steadycam.ai.DetectedSubject

/**
 * Draws real-time AI subject tracking bounding boxes (Persons, Faces, Objects),
 * locked target cinema brackets, and tap-to-focus ring feedback.
 */
class TrackingOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var subjects: List<DetectedSubject> = emptyList()
    private var focusRingX: Float = -1f
    private var focusRingY: Float = -1f
    private var focusRingStartMs: Long = 0L
    private var focusRingToken: Long = 0L
    private var focusSuccessful: Boolean? = null

    private val lockedBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(77, 231, 198)
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
    }

    private val secondaryBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 137, 255, 232)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 14, 18, 26)
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
        isFakeBoldText = true
    }

    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(77, 231, 198)
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }

    fun updateSubjects(newSubjects: List<DetectedSubject>) {
        subjects = newSubjects
        invalidate()
    }

    fun showFocusTap(normX: Float, normY: Float): Long {
        focusRingToken += 1L
        focusSuccessful = null
        focusRingX = normX
        focusRingY = normY
        focusRingStartMs = SystemClock.elapsedRealtime()
        invalidate()
        return focusRingToken
    }

    fun showFocusResult(token: Long, successful: Boolean) {
        if (token != focusRingToken) return
        focusSuccessful = successful
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        for (s in subjects) {
            val r = RectF(
                s.normalizedBox.left * w,
                s.normalizedBox.top * h,
                s.normalizedBox.right * w,
                s.normalizedBox.bottom * h
            )
            if (s.isLockedTarget) {
                drawCornerBrackets(canvas, r, lockedBoxPaint)
                val badge = "LOCK • ${s.label}"
                val tw = labelTextPaint.measureText(badge)
                val bgRect = RectF(r.left, (r.top - 36f).coerceAtLeast(8f), r.left + tw + 18f, (r.top - 4f).coerceAtLeast(40f))
                canvas.drawRoundRect(bgRect, 8f, 8f, labelBgPaint)
                labelTextPaint.color = Color.rgb(77, 231, 198)
                canvas.drawText(badge, bgRect.left + 9f, bgRect.bottom - 9f, labelTextPaint)
            } else {
                canvas.drawRoundRect(r, 10f, 10f, secondaryBoxPaint)
                labelTextPaint.color = Color.rgb(170, 255, 238)
                canvas.drawText(s.label, r.left + 6f, (r.top - 8f).coerceAtLeast(24f), labelTextPaint)
            }
        }

        val elapsed = SystemClock.elapsedRealtime() - focusRingStartMs
        if (focusRingX >= 0f && elapsed in 0..2200L) {
            val fx = focusRingX * w
            val fy = focusRingY * h
            val alpha = ((1f - elapsed / 2200f) * 255).toInt().coerceIn(0, 255)
            focusPaint.color = when (focusSuccessful) {
                true -> Color.rgb(77, 231, 198)
                false -> Color.rgb(255, 104, 96)
                null -> Color.rgb(77, 231, 198)
            }
            focusPaint.alpha = alpha
            val radius = 48f - (elapsed.coerceAtMost(250L) / 250f) * 10f
            canvas.drawCircle(fx, fy, radius, focusPaint)
            canvas.drawLine(fx - 10f, fy, fx + 10f, fy, focusPaint)
            canvas.drawLine(fx, fy - 10f, fx, fy + 10f, focusPaint)
            postInvalidateDelayed(33L)
        }
    }

    private fun drawCornerBrackets(canvas: Canvas, r: RectF, paint: Paint) {
        val len = (minOf(r.width(), r.height()) * 0.24f).coerceIn(18f, 44f)
        // Top-left
        canvas.drawLine(r.left, r.top, r.left + len, r.top, paint)
        canvas.drawLine(r.left, r.top, r.left, r.top + len, paint)
        // Top-right
        canvas.drawLine(r.right - len, r.top, r.right, r.top, paint)
        canvas.drawLine(r.right, r.top, r.right, r.top + len, paint)
        // Bottom-left
        canvas.drawLine(r.left, r.bottom - len, r.left, r.bottom, paint)
        canvas.drawLine(r.left, r.bottom, r.left + len, r.bottom, paint)
        // Bottom-right
        canvas.drawLine(r.right - len, r.bottom, r.right, r.bottom, paint)
        canvas.drawLine(r.right, r.bottom - len, r.right, r.bottom, paint)
    }
}
