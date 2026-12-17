package com.example.steadycam.ai

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Maintains stable multi-frame subject tracking by combining ML Kit tracking IDs,
 * IOU spatial matching, exponential bounding-box smoothing, and AF/AE metering hysteresis.
 */
class SubjectTrackingEngine {

    private var lockedTrackingId: Int? = null
    private var lockedKind: SubjectKind? = null
    private var lastLockedBox: NormRect? = null
    private var lostFrameCount: Int = 0
    private var pendingSelectPoint: Pair<Float, Float>? = null

    private var lastMeteredX: Float = -1f
    private var lastMeteredY: Float = -1f
    private var lastMeterTimeMs: Long = 0L

    var autoSelectPrimarySubject: Boolean = true

    @Synchronized
    fun selectTargetAt(normX: Float, normY: Float) {
        pendingSelectPoint = normX to normY
        lockedTrackingId = null
        lockedKind = null
        lastLockedBox = null
        lostFrameCount = 0
    }

    @Synchronized
    fun clearTarget() {
        pendingSelectPoint = null
        lockedTrackingId = null
        lockedKind = null
        lastLockedBox = null
        lostFrameCount = 0
    }

    /**
     * Associates detected subjects with the currently locked target (or locks onto
     * a newly tapped or primary subject) and returns smoothed display detections
     * plus optional normalized (x, y) focus metering point if target moved significantly.
     */
    @Synchronized
    fun updateFrame(
        detections: List<DetectedSubject>,
        nowMs: Long
    ): Pair<List<DetectedSubject>, Pair<Float, Float>?> {
        if (detections.isEmpty()) {
            lostFrameCount++
            if (lostFrameCount > MAX_LOST_FRAMES) {
                lockedTrackingId = null
                lastLockedBox = null
            }
            return emptyList<DetectedSubject>() to null
        }

        var chosen: DetectedSubject? = null

        // 1. Handle explicit tap-to-track selection
        val tap = pendingSelectPoint
        if (tap != null) {
            pendingSelectPoint = null
            chosen = detections.firstOrNull { it.normalizedBox.contains(tap.first, tap.second) }
                ?: detections.minByOrNull {
                    hypot(
                        (it.normalizedBox.centerX() - tap.first).toDouble(),
                        (it.normalizedBox.centerY() - tap.second).toDouble()
                    )
                }
        }

        // 2. Match existing trackingId
        if (chosen == null && lockedTrackingId != null) {
            chosen = detections.firstOrNull {
                it.trackingId == lockedTrackingId && (lockedKind == null || it.kind == lockedKind)
            }
        }

        // 3. Fallback to highest IOU spatial match if trackingId rotated
        val prevBox = lastLockedBox
        if (chosen == null && prevBox != null) {
            chosen = detections
                .map { it to computeIou(prevBox, it.normalizedBox) }
                .filter { it.second > 0.18f }
                .maxByOrNull { it.second }
                ?.first
        }

        // 4. Auto-lock onto primary Face -> Person -> Largest Object when enabled
        if (chosen == null && autoSelectPrimarySubject && lostFrameCount >= 0) {
            chosen = detections.firstOrNull { it.kind == SubjectKind.FACE }
                ?: detections.firstOrNull { it.kind == SubjectKind.PERSON }
                ?: detections.maxByOrNull { it.normalizedBox.width() * it.normalizedBox.height() }
        }

        val updatedList = detections.map { d ->
            if (d === chosen) {
                val smoothed = smoothBox(lastLockedBox, d.normalizedBox)
                lockedTrackingId = d.trackingId
                lockedKind = d.kind
                lastLockedBox = smoothed
                lostFrameCount = 0
                d.copy(normalizedBox = smoothed, isLockedTarget = true)
            } else {
                d
            }
        }

        var focusTarget: Pair<Float, Float>? = null
        val locked = updatedList.firstOrNull { it.isLockedTarget }
        if (locked != null) {
            val cx = locked.normalizedBox.centerX().coerceIn(0.05f, 0.95f)
            val cy = locked.normalizedBox.centerY().coerceIn(0.05f, 0.95f)
            val moved = lastMeteredX < 0f ||
                hypot((cx - lastMeteredX).toDouble(), (cy - lastMeteredY).toDouble()) > 0.065
            if (moved && nowMs - lastMeterTimeMs >= 700L) {
                lastMeteredX = cx
                lastMeteredY = cy
                lastMeterTimeMs = nowMs
                focusTarget = cx to cy
            }
        }

        return updatedList to focusTarget
    }

    private fun smoothBox(prev: NormRect?, curr: NormRect): NormRect {
        if (prev == null) return curr
        val alpha = 0.45f
        return NormRect(
            prev.left + (curr.left - prev.left) * alpha,
            prev.top + (curr.top - prev.top) * alpha,
            prev.right + (curr.right - prev.right) * alpha,
            prev.bottom + (curr.bottom - prev.bottom) * alpha
        )
    }

    companion object {
        private const val MAX_LOST_FRAMES = 8

        fun computeIou(a: NormRect, b: NormRect): Float {
            val interLeft = max(a.left, b.left)
            val interTop = max(a.top, b.top)
            val interRight = min(a.right, b.right)
            val interBottom = min(a.bottom, b.bottom)
            if (interRight <= interLeft || interBottom <= interTop) return 0f
            val interArea = (interRight - interLeft) * (interBottom - interTop)
            val unionArea = a.width() * a.height() + b.width() * b.height() - interArea
            return if (unionArea > 0f) interArea / unionArea else 0f
        }
    }
}
