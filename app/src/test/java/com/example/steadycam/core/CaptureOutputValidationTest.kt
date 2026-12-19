package com.example.steadycam.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureOutputValidationTest {

    @Test
    fun recognizesFullResolution48MpInEitherOrientation() {
        assertTrue(CaptureOutputValidation.is48Mp(8000, 6000))
        assertTrue(CaptureOutputValidation.is48Mp(6000, 8000))
        assertFalse(CaptureOutputValidation.is48Mp(4000, 3000))
        assertFalse(CaptureOutputValidation.is48Mp(1920, 1080))
    }

    @Test
    fun recognizesUhd4kInEitherOrientation() {
        assertTrue(CaptureOutputValidation.isUhd4k(3840, 2160))
        assertTrue(CaptureOutputValidation.isUhd4k(2160, 3840))
        assertFalse(CaptureOutputValidation.isUhd4k(1920, 1080))
    }

    @Test
    fun calculatesTrueSixtyFrameAverageFromSavedSampleTimestamps() {
        val fps = CaptureOutputValidation.averageFrameRate(
            frameCount = 120,
            firstPresentationTimeUs = 0,
            lastPresentationTimeUs = 1_983_333
        )
        assertEquals(60.0, fps!!, 0.1)
    }

    @Test
    fun detectsWhenCameraOnlyDeliveredThirtyFramesPerSecond() {
        val fps = CaptureOutputValidation.averageFrameRate(
            frameCount = 60,
            firstPresentationTimeUs = 0,
            lastPresentationTimeUs = 1_966_667
        )
        assertEquals(30.0, fps!!, 0.1)
    }

    @Test
    fun rejectsInvalidOrInsufficientFrameTimestamps() {
        assertNull(CaptureOutputValidation.averageFrameRate(1, 0, 0))
        assertNull(CaptureOutputValidation.averageFrameRate(30, 100, 100))
        assertNull(CaptureOutputValidation.averageFrameRate(30, 200, 100))
    }

    @Test
    fun reportsVerified4k60OnlyWhenBothResolutionAndAverageFpsPass() {
        val verified = RecordedVideoMetrics(
            width = 3840,
            height = 2160,
            frameCount = 120,
            firstPresentationTimeUs = 0,
            lastPresentationTimeUs = 1_983_333,
            requestedFps = 60
        )
        val adaptiveDrop = verified.copy(
            frameCount = 60,
            lastPresentationTimeUs = 1_966_667
        )
        val lowerResolution = verified.copy(width = 1920, height = 1080)
        val requested30 = verified.copy(requestedFps = 30)
        val justBelowThreshold = verified.copy(
            frameCount = 118,
            lastPresentationTimeUs = 1_983_333
        )

        assertTrue(verified.verified4k60)
        assertFalse(adaptiveDrop.verified4k60)
        assertFalse(lowerResolution.verified4k60)
        assertFalse(requested30.verified4k60)
        assertFalse(justBelowThreshold.verified4k60)
    }
}
