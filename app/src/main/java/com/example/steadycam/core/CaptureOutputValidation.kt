package com.example.steadycam.core

/**
 * Shared, conservative checks for the dimensions and timing of saved camera output.
 * These checks validate the file dimensions/timestamps, not a camera's advertised modes.
 */
object CaptureOutputValidation {
    const val MIN_48MP_PIXELS = 44_000_000L
    const val MIN_VERIFIED_60_FPS = 59.0

    fun is48Mp(width: Int, height: Int): Boolean =
        width > 0 && height > 0 &&
            width.toLong() * height.toLong() >= MIN_48MP_PIXELS

    fun isUhd4k(width: Int, height: Int): Boolean =
        maxOf(width, height) >= 3840 && minOf(width, height) >= 2160

    fun averageFrameRate(
        frameCount: Long,
        firstPresentationTimeUs: Long,
        lastPresentationTimeUs: Long
    ): Double? {
        if (frameCount < 2L || firstPresentationTimeUs < 0L ||
            lastPresentationTimeUs <= firstPresentationTimeUs
        ) return null

        val elapsedUs = lastPresentationTimeUs - firstPresentationTimeUs
        return (frameCount - 1L).toDouble() * 1_000_000.0 / elapsedUs.toDouble()
    }
}

/** Measured from the finished MP4's video samples, not the selected camera setting. */
data class RecordedVideoMetrics(
    val width: Int,
    val height: Int,
    val frameCount: Long,
    val firstPresentationTimeUs: Long,
    val lastPresentationTimeUs: Long,
    val requestedFps: Int
) {
    val averageFrameRate: Double?
        get() = CaptureOutputValidation.averageFrameRate(
            frameCount,
            firstPresentationTimeUs,
            lastPresentationTimeUs
        )

    val isUhd4k: Boolean
        get() = CaptureOutputValidation.isUhd4k(width, height)

    val sustained60Fps: Boolean
        get() = averageFrameRate?.let {
            it >= CaptureOutputValidation.MIN_VERIFIED_60_FPS
        } == true

    val verified4k60: Boolean
        get() = requestedFps >= 60 && isUhd4k && sustained60Fps
}
