package com.example.steadycam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualControlsMathTest {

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
