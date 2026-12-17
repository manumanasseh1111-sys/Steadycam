package com.example.steadycam.stabilization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class StabilizationMathTest {

    @Test
    fun uprightPortraitGravityProducesZeroRoll() {
        val (_, roll) = HorizonLockEngine.computeAccelPitchRoll(0f, 9.81f, 0f)
        assertEquals(0f, roll, 0.01f)
    }

    @Test
    fun cropScaleIncreasesFor45DegreeHorizonLock() {
        val scale0 = StabilizationEngine.computeCropScaleForTransform(0f, 0f, 0f, 9f / 16f)
        val scale45 = StabilizationEngine.computeCropScaleForTransform((PI / 4.0).toFloat(), 0f, 0f, 9f / 16f)
        assertEquals(1.0f, scale0, 0.001f)
        assertTrue("Expected crop scale > 1.5 for 45 deg 9:16 rotation, got $scale45", scale45 > 1.5f)
    }

    @Test
    fun rotationAndTranslationCropAreCombinedForHorizonStabilization() {
        val rotation = (PI / 4.0).toFloat()
        val aspect = 9f / 16f
        val shiftX = 0.05f
        val shiftY = -0.04f

        val rotationOnly = StabilizationEngine.computeCropScaleForTransform(
            rotation, 0f, 0f, aspect
        )
        val translationOnly = StabilizationEngine.computeCropScaleForTransform(
            0f, shiftX, shiftY, aspect
        )
        val combined = StabilizationEngine.computeCropScaleForTransform(
            rotation, shiftX, shiftY, aspect
        )

        // The combined transform needs more crop than either operation alone.
        assertTrue(
            "Combined rotation + translation must exceed each individual crop",
            combined > maxOf(rotationOnly, translationOnly)
        )

        // Verify the combined scale satisfies the exact horizontal and vertical
        // source-bound constraints used by the aspect-correct shader coordinates.
        val sx = 1f
        val sy = 1f / aspect
        val c = kotlin.math.abs(kotlin.math.cos(rotation))
        val s = kotlin.math.abs(kotlin.math.sin(rotation))
        val requiredX = (c + s * (sy / sx)) / (1f - 2f * kotlin.math.abs(shiftX) / sx)
        val requiredY = (c + s * (sx / sy)) / (1f - 2f * kotlin.math.abs(shiftY) / sy)

        assertTrue("Horizontal crop is insufficient", combined + 0.001f >= requiredX)
        assertTrue("Vertical crop is insufficient", combined + 0.001f >= requiredY)
    }

    @Test
    fun angleNormalizationWrapsWithinMinusPiToPi() {
        val wrapped = HorizonLockEngine.normalizeAngleRad((3.0 * PI).toFloat())
        assertTrue(wrapped <= PI.toFloat() + 0.001f && wrapped >= -PI.toFloat() - 0.001f)
    }
}
