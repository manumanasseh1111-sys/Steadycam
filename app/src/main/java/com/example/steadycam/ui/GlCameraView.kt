
package com.example.steadycam.ui

import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.example.steadycam.graphics.GraphicsEngine

/**
 * Camera viewfinder supporting pinch-to-zoom,
 * tap-to-focus and before/after comparison dragging.
 */
class GlCameraView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    private var graphicsEngine: GraphicsEngine? = null

    var onTapNormalized: ((Float, Float) -> Unit)? = null
    var onPinchZoomScale: ((Float) -> Unit)? = null
    var onCompareSplitDragged: ((Float) -> Unit)? = null
    var onExposureDragSteps: ((Int) -> Unit)? = null
    var isCompareModeActive: Boolean = false

    private var exposureGestureActive = false
    private var lastExposureY = 0f
    private var exposureStepRemainder = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                onPinchZoomScale?.invoke(detector.scaleFactor)
                return true
            }
        }
    )

    private val tapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onLongPress(e: MotionEvent) {
                if (isCompareModeActive) return
                exposureGestureActive = true
                lastExposureY = e.y
                exposureStepRemainder = 0f
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (width > 0 && height > 0) {
                    val nx = (e.x / width.toFloat()).coerceIn(0f, 1f)
                    val ny = (e.y / height.toFloat()).coerceIn(0f, 1f)
                    onTapNormalized?.invoke(nx, ny)
                }
                return true
            }
        }
    )

    init {
        holder.addCallback(this)
    }

    fun attachGraphicsEngine(engine: GraphicsEngine) {
        graphicsEngine = engine
        engine.displayContext = context

        if (holder.surface.isValid && width > 0 && height > 0) {
            engine.setDisplaySurface(holder.surface, width, height)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        graphicsEngine?.setDisplaySurface(
            holder.surface,
            width.coerceAtLeast(1),
            height.coerceAtLeast(1)
        )
    }

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int
    ) {
        graphicsEngine?.setDisplaySurface(holder.surface, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        graphicsEngine?.setDisplaySurface(null, 1, 1)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) exposureGestureActive = false

        if (!scaleDetector.isInProgress) {
            tapDetector.onTouchEvent(event)

            if (exposureGestureActive && event.actionMasked == MotionEvent.ACTION_MOVE) {
                val density = resources.displayMetrics.density.coerceAtLeast(1f)
                val deltaPx = lastExposureY - event.y
                exposureStepRemainder += deltaPx / (18f * density)
                val steps = exposureStepRemainder.toInt()
                if (steps != 0) {
                    exposureStepRemainder -= steps
                    onExposureDragSteps?.invoke(steps)
                }
                lastExposureY = event.y
            }

            if (
                isCompareModeActive &&
                event.actionMasked == MotionEvent.ACTION_MOVE &&
                width > 0
            ) {
                val split = (event.x / width.toFloat())
                    .coerceIn(0.05f, 0.95f)

                onCompareSplitDragged?.invoke(split)
            }
        }

        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            exposureGestureActive = false
            exposureStepRemainder = 0f
        }

        return true
    }
}
