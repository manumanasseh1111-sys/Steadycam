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
    fun angleNormalizationWrapsWithinMinusPiToPi() {
        val wrapped = HorizonLockEngine.normalizeAngleRad((3.0 * PI).toFloat())
        assertTrue(wrapped <= PI.toFloat() + 0.001f && wrapped >= -PI.toFloat() - 0.001f)
    }
}
