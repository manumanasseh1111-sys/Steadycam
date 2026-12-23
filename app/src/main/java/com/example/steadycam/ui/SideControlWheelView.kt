package com.example.steadycam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.min

enum class SideControlTool(
    val shortLabel: String,
    val description: String
) {
    AE_LOCK("AE", "Exposure lock"),
    FOCUS("AF", "Autofocus and manual focus"),
    WB("WB", "White balance"),
    ISO("ISO", "ISO sensitivity"),
    AI("AI", "AI subject tracking"),
    LEVEL("LVL", "Horizon indicator"),
    GRID("GRID", "Composition guides")
}

/**
 * One compact tool selector. Swipe vertically to cycle tools; tap to activate
 * the selected tool. It deliberately exposes only one control at a time.
 */
class SideControlWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onToolActivated: ((SideControlTool) -> Unit)? = null

    private val tools = SideControlTool.entries
    private var selectedIndex = 0
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density

    private var downY = 0f
    private var lastY = 0f
    private var dragRemainder = 0f
    private var dragging = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(188, 8, 14, 18)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(126, 236, 246, 244)
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(77, 196, 174)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(244, 248, 247)
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create(
            "sans-serif-medium",
            android.graphics.Typeface.NORMAL
        )
    }
    private val indexPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 190, 205, 201)
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create(
            "sans-serif",
            android.graphics.Typeface.NORMAL
        )
    }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = accessibilityText()
    }

    fun setSelectedTool(tool: SideControlTool) {
        val index = tools.indexOf(tool)
        if (index >= 0 && index != selectedIndex) {
            selectedIndex = index
            contentDescription = accessibilityText()
            invalidate()
        }
    }

    private fun selectedTool(): SideControlTool = tools[selectedIndex]

    private fun accessibilityText(): String =
        "Selected ${selectedTool().description}. Swipe up or down to change tool, tap to activate."

    private fun moveSelection(direction: Int) {
        selectedIndex = (selectedIndex + direction + tools.size) % tools.size
        contentDescription = accessibilityText()
        performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return

        val cx = width / 2f
        val cy = height / 2f
        val radius = size / 2f - 3f * density
        val ring = RectF(
            cx - radius,
            cy - radius,
            cx + radius,
            cy + radius
        )

        canvas.drawCircle(cx, cy, radius, fillPaint)
        canvas.drawCircle(cx, cy, radius, borderPaint)
        val sweep = 360f * (selectedIndex + 1f) / tools.size
        canvas.drawArc(ring, -90f, sweep, false, progressPaint)

        val tool = selectedTool()
        labelPaint.textSize = when (tool.shortLabel.length) {
            1, 2 -> 14f * density
            3 -> 12f * density
            else -> 10f * density
        }
        canvas.drawText(tool.shortLabel, cx, cy + 4.5f * density, labelPaint)

        indexPaint.textSize = 7.5f * density
        canvas.drawText(
            "${selectedIndex + 1}/${tools.size}",
            cx,
            cy + radius - 8f * density,
            indexPaint
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downY = event.y
                lastY = event.y
                dragRemainder = 0f
                dragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (abs(event.y - downY) > touchSlop) dragging = true
                if (dragging) {
                    dragRemainder += lastY - event.y
                    val step = 22f * density
                    while (abs(dragRemainder) >= step) {
                        val direction = if (dragRemainder > 0f) 1 else -1
                        moveSelection(direction)
                        dragRemainder -= direction * step
                    }
                }
                lastY = event.y
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                } else {
                    performClick()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                dragRemainder = 0f
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onToolActivated?.invoke(selectedTool())
        return true
    }
}
