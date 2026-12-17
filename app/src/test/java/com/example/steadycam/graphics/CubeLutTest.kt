package com.example.steadycam.graphics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CubeLutTest {

    @Test
    fun parseValid2x2x2CubeLut() {
        val cube = """
            # Test 3D LUT
            TITLE "Cinema Test"
            LUT_3D_SIZE 2
            DOMAIN_MIN 0.0 0.0 0.0
            DOMAIN_MAX 1.0 1.0 1.0
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()

        val lut = CubeLut.parse(cube.byteInputStream(), id = "test_id", fallbackTitle = "Fallback")
        assertEquals("Cinema Test", lut.title)
        assertEquals(2, lut.size)
        assertEquals(8 * 4, lut.rgbaBytes.size)
        // Entry 1 (1, 0, 0) -> R=255, G=0, B=0, A=255
        assertEquals(255, lut.rgbaBytes[4].toInt() and 0xFF)
        assertEquals(0, lut.rgbaBytes[5].toInt() and 0xFF)
    }

    @Test(expected = IllegalArgumentException::class)
    fun reject1dLutFile() {
        val bad = """
            LUT_1D_SIZE 4
            0.0 0.0 0.0
            0.3 0.3 0.3
            0.6 0.6 0.6
            1.0 1.0 1.0
        """.trimIndent()
        CubeLut.parse(bad.byteInputStream(), id = "bad", fallbackTitle = "Bad")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectMismatchedEntryCount() {
        val bad = """
            LUT_3D_SIZE 2
            0.0 0.0 0.0
            1.0 1.0 1.0
        """.trimIndent()
        CubeLut.parse(bad.byteInputStream(), id = "bad2", fallbackTitle = "Bad2")
    }

    @Test
    fun builtInFilmProfilesHaveValidCubeDimensions() {
        val profiles = CubeLut.builtInFilmProfiles()
        assertTrue(profiles.size >= 6)
        for (p in profiles) {
            assertEquals(17, p.size)
            assertEquals(17 * 17 * 17 * 4, p.rgbaBytes.size)
        }
    }
}
