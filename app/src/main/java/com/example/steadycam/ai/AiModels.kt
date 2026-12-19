package com.example.steadycam.ai

import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin normalized [0..1] bounding box so AI tracking & IOU math
 * execute cleanly without Android framework stub dependencies.
 */
data class NormRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun width(): Float = max(0f, right - left)
    fun height(): Float = max(0f, bottom - top)
    fun centerX(): Float = (left + right) * 0.5f
    fun centerY(): Float = (top + bottom) * 0.5f
    fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom
}

enum class SubjectKind(val label: String) {
    PERSON("Person"),
    FACE("Face"),
    OBJECT("Object")
}

data class DetectedSubject(
    val trackingId: Int?,
    val kind: SubjectKind,
    val label: String,
    val normalizedBox: NormRect,
    val confidence: Float,
    val isLockedTarget: Boolean = false
)

data class SceneExposureAdvice(
    val meanLuma: Float = 0.5f,
    val highlightClipRatio: Float = 0f,
    val shadowCrushRatio: Float = 0f,
    /** Legacy bounded AE-index suggestion retained for diagnostics. */
    val suggestedEvDelta: Int = 0,
    val hintLabel: String = "Balanced",
    /** Incremental EV correction for the current frame; add it to the camera's current AE index. */
    val suggestedEvStops: Float = 0f
)

data class AiFrameResult(
    val subjects: List<DetectedSubject> = emptyList(),
    val lockedSubject: DetectedSubject? = null,
    val histogramBins: IntArray = IntArray(64),
    val exposureAdvice: SceneExposureAdvice = SceneExposureAdvice(),
    val inferenceTimeMs: Float = 0f,
    val modelHealthy: Boolean = true,
    val statusNote: String = "AI Ready"
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AiFrameResult) return false
        return subjects == other.subjects &&
            lockedSubject == other.lockedSubject &&
            histogramBins.contentEquals(other.histogramBins) &&
            exposureAdvice == other.exposureAdvice &&
            inferenceTimeMs == other.inferenceTimeMs &&
            modelHealthy == other.modelHealthy &&
            statusNote == other.statusNote
    }

    override fun hashCode(): Int {
        var result = subjects.hashCode()
        result = 31 * result + (lockedSubject?.hashCode() ?: 0)
        result = 31 * result + histogramBins.contentHashCode()
        result = 31 * result + exposureAdvice.hashCode()
        result = 31 * result + inferenceTimeMs.hashCode()
        result = 31 * result + modelHealthy.hashCode()
        result = 31 * result + statusNote.hashCode()
        return result
    }
}
