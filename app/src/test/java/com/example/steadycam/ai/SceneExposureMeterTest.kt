package com.example.steadycam.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneExposureMeterTest {

    @Test
    fun subStepExposureNoiseDoesNotToggleCameraEv() {
        assertEquals(
            0,
            SceneExposureMeter.toAeCompensationIndexDelta(
                suggestedEvStops = 0.15f,
                compensationStep = 1f / 3f
            )
        )
    }

    @Test
    fun meaningfulExposureCorrectionMapsToHardwareEvStep() {
        assertEquals(
            1,
            SceneExposureMeter.toAeCompensationIndexDelta(
                suggestedEvStops = 0.34f,
                compensationStep = 1f / 3f
            )
        )
        assertEquals(
            -1,
            SceneExposureMeter.toAeCompensationIndexDelta(
                suggestedEvStops = -0.34f,
                compensationStep = 1f / 3f
            )
        )
    }

    @Test
    fun balancedSceneDoesNotReceiveUnnecessaryExposureCorrection() {
        val advice = SceneExposureMeter.recommend(
            meanLuma = 0.42f,
            medianLuma = 0.42f,
            p90Luma = 0.62f,
            p95Luma = 0.72f,
            highlightClipRatio = 0f,
            brightRatio = 0.02f,
            shadowCrushRatio = 0.05f
        )

        assertEquals(0f, advice.suggestedEvStops, 0.001f)
    }

    @Test
    fun darkSceneReceivesGentlePositiveExposureCorrection() {
        val advice = SceneExposureMeter.recommend(
            meanLuma = 0.25f,
            medianLuma = 0.22f,
            p90Luma = 0.50f,
            p95Luma = 0.56f,
            highlightClipRatio = 0f,
            brightRatio = 0.05f,
            shadowCrushRatio = 0.20f
        )

        assertTrue("Dark scene should be lifted", advice.suggestedEvStops > 0f)
        assertTrue("Correction should remain restrained", advice.suggestedEvStops <= 0.75f)
    }

    @Test
    fun moderatelyDarkSubjectStillGetsAUsableExposureCorrection() {
        val advice = SceneExposureMeter.recommend(
            meanLuma = 0.31f,
            medianLuma = 0.317f,
            p90Luma = 0.562f,
            p95Luma = 0.587f,
            highlightClipRatio = 0f,
            brightRatio = 0f,
            shadowCrushRatio = 0.18f
        )

        val evStep = 1f / 3f
        assertTrue(
            "A visibly dark subject should receive a positive camera EV step",
            SceneExposureMeter.toAeCompensationIndexDelta(
                advice.suggestedEvStops,
                evStep
            ) > 0
        )
    }

    @Test
    fun brightSceneReducesExposureToProtectHighlights() {
        val advice = SceneExposureMeter.recommend(
            meanLuma = 0.58f,
            medianLuma = 0.55f,
            p90Luma = 0.91f,
            p95Luma = 0.98f,
            highlightClipRatio = 0.05f,
            brightRatio = 0.18f,
            shadowCrushRatio = 0.01f
        )

        assertTrue("Bright scene should receive negative EV", advice.suggestedEvStops < 0f)
    }

    @Test
    fun darkSubjectAndBrightSkyDoNotTriggerAggressiveGlobalBrightening() {
        val advice = SceneExposureMeter.recommend(
            meanLuma = 0.34f,
            medianLuma = 0.22f,
            p90Luma = 0.90f,
            p95Luma = 0.97f,
            highlightClipRatio = 0.01f,
            brightRatio = 0.18f,
            shadowCrushRatio = 0.16f
        )

        assertTrue(
            "High dynamic range scenes should have a capped positive correction",
            advice.suggestedEvStops <= 0.20f
        )
    }

    @Test
    fun severeClippingGetsStrongHighlightProtection() {
        val advice = SceneExposureMeter.recommend(
            meanLuma = 0.62f,
            medianLuma = 0.55f,
            p90Luma = 0.97f,
            p95Luma = 1f,
            highlightClipRatio = 0.20f,
            brightRatio = 0.40f,
            shadowCrushRatio = 0f
        )

        assertEquals(-1.5f, advice.suggestedEvStops, 0.001f)
    }
}
