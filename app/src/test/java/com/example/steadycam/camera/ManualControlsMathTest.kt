package com.example.steadycam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualControlsMathTest {

    @Test
    fun mainRearReferenceUsesLongestEquivalentFocalRatherThanIdOrder() {
        assertEquals(
            1,
            RearCameraReferenceSelector.chooseIndex(
                isLogicalMultiCamera = listOf(false, false, false),
                equivalentFocalLengths35mm = listOf(13f, 26f, 20f),
                rawFocalLengthsMm = listOf(2.5f, 4.7f, 3.4f)
            )
        )
    }

    @Test
    fun logicalRearCameraIsUsedOnlyWhenNoStandaloneRearCameraExists() {
        assertEquals(
            1,
            RearCameraReferenceSelector.chooseIndex(
                isLogicalMultiCamera = listOf(true, true),
                equivalentFocalLengths35mm = listOf(20f, 26f),
                rawFocalLengthsMm = listOf(3.5f, 4.7f)
            )
        )
    }

    @Test
    fun invalidReferenceMetadataDoesNotSelectAnArbitraryCamera() {
        assertEquals(
            null,
            RearCameraReferenceSelector.chooseIndex(
                isLogicalMultiCamera = listOf(false, false),
                equivalentFocalLengths35mm = listOf(null, Float.NaN),
                rawFocalLengthsMm = listOf(null, 0f)
            )
        )
    }

    @Test
    fun zoomPresetLabelsPreserveOpticalFactors() {
        assertEquals(0.6f, CameraZoomPresets.opticalFactorFromLabel("0.6x Ultra-Wide (1)"), 0f)
        assertEquals(1f, CameraZoomPresets.opticalFactorFromLabel("1x Wide (0)"), 0f)
        assertEquals(2f, CameraZoomPresets.opticalFactorFromLabel("2.0x Tele (2)"), 0f)
        assertEquals(1f, CameraZoomPresets.opticalFactorFromLabel("Rear (3)"), 0f)
    }

    @Test
    fun physicalLensMetadataTakesPriorityOverAParsedDisplayLabel() {
        assertEquals(
            0.58f,
            CameraZoomPresets.opticalFactorForLens(0.58f, "Rear (2)"),
            0f
        )
        assertEquals(
            0.6f,
            CameraZoomPresets.opticalFactorForLens(null, "0.6x Ultra-Wide (2)"),
            0f
        )
        assertEquals(
            1f,
            CameraZoomPresets.opticalFactorForLens(Float.NaN, "Rear (3)"),
            0f
        )
    }

    @Test
    fun zoomPresetSelectionUsesExpectedSteps() {
        assertEquals(0, CameraZoomPresets.nearestIndex(0.6f))
        assertEquals(1, CameraZoomPresets.nearestIndex(1.0f))
        assertEquals(2, CameraZoomPresets.nearestIndex(1.5f))
        assertEquals(3, CameraZoomPresets.nearestIndex(2.0f))
        assertEquals(4, CameraZoomPresets.nearestIndex(2.5f))
    }

    @Test
    fun returnsToMainCameraFromPhysicalUltraWideForNormalZooms() {
        assertTrue(
            CameraZoomPresets.shouldReturnToMainCameraForPreset(
                "physical-wide", 0.6f, 0.6f, 1.0f
            )
        )
        assertTrue(
            CameraZoomPresets.shouldReturnToMainCameraForPreset(
                "physical-wide", 0.6f, 0.6f, 2.5f
            )
        )
    }

    @Test
    fun returnsToMainCameraFromStandaloneUltraWideWithoutPhysicalId() {
        assertTrue(
            CameraZoomPresets.shouldReturnToMainCameraForPreset(
                null, 0.6f, 0.6f, 1.5f
            )
        )
        // Some OEM routes report a generic 1x lens label while the active
        // camera is actually running at the ultra-wide 0.6x logical ratio.
        assertTrue(
            CameraZoomPresets.shouldReturnToMainCameraForPreset(
                null, 1.0f, 0.6f, 2.5f
            )
        )
    }

    @Test
    fun doesNotReturnToMainCameraWhenAlreadyOnNormalCameraOrRequestingUltraWide() {
        assertTrue(
            !CameraZoomPresets.shouldReturnToMainCameraForPreset(
                null, 1.0f, 1.0f, 1.5f
            )
        )
        assertTrue(
            !CameraZoomPresets.shouldReturnToMainCameraForPreset(
                "physical-wide", 0.6f, 0.6f, 0.6f
            )
        )
    }

    @Test
    fun shutterFormattingProducesCinematicFractions() {
        assertEquals("1/48", ManualControlsEngine.formatShutterSpeed(1_000_000_000L / 48L))
        assertEquals("1/1000", ManualControlsEngine.formatShutterSpeed(1_000_000_000L / 1000L))
        assertEquals("1.0s", ManualControlsEngine.formatShutterSpeed(1_000_000_000L))
    }

    @Test
    fun kelvinToRggbGainsReturnsNormalizedPositiveGains() {
        val warm = ManualControlsEngine.kelvinToRggbArray(6800, 0f)
        val cool = ManualControlsEngine.kelvinToRggbArray(3000, 0f)
        assertTrue(warm[0] >= 1.0f && warm[3] >= 1.0f)
        assertTrue(cool[0] >= 1.0f && cool[3] >= 1.0f)
        assertTrue(
            "Warmer Kelvin should yield higher red/blue ratio than cool Kelvin",
            (warm[0] / warm[3]) > (cool[0] / cool[3])
        )
    }
}
