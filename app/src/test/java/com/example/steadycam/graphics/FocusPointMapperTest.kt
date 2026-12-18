package com.example.steadycam.graphics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FocusPointMapperTest {

    private fun identityMatrix() = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )

    private fun transform(
        left: Int = 0,
        bottom: Int = 0,
        viewportWidth: Int = 1000,
        viewportHeight: Int = 1000,
        viewWidth: Int = 1000,
        viewHeight: Int = 1000,
        aspectX: Float = 1f,
        aspectY: Float = 1f,
        matrix: FloatArray = identityMatrix()
    ) = FocusPreviewTransform(
        viewWidth = viewWidth,
        viewHeight = viewHeight,
        viewportLeft = left,
        viewportBottom = bottom,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        aspectScaleX = aspectX,
        aspectScaleY = aspectY,
        stabilizationMatrix = matrix
    )

    @Test
    fun identityTransformPreservesTapCoordinates() {
        val point = FocusPointMapper.displayToSurface(0.25f, 0.75f, transform())
        assertEquals(0.25f, point!!.first, 0.0001f)
        assertEquals(0.75f, point.second, 0.0001f)
    }

    @Test
    fun centerCropViewportMapsVisibleRegionToCorrectSurfaceCoordinates() {
        val point = FocusPointMapper.displayToSurface(
            0f,
            0.5f,
            transform(left = -500, viewportWidth = 2000)
        )
        assertEquals(0.25f, point!!.first, 0.0001f)
        assertEquals(0.5f, point.second, 0.0001f)
    }

    @Test
    fun inverseMappingFollowsStabilizationTranslation() {
        val matrix = identityMatrix().also {
            it[6] = 0.1f
            it[7] = 0.1f
        }
        val point = FocusPointMapper.displayToSurface(0.5f, 0.5f, transform(matrix = matrix))
        assertEquals(0.6f, point!!.first, 0.0001f)
        assertEquals(0.4f, point.second, 0.0001f)
    }

    @Test
    fun pointsOutsideLetterboxedViewportAreRejected() {
        // 0.05 maps to x=50px, which is clearly left of the viewport
        // boundary at 100px (0.1 would sit exactly on the accepted edge).
        val point = FocusPointMapper.displayToSurface(
            0.05f,
            0.5f,
            transform(left = 100, viewportWidth = 800)
        )
        assertNull(point)
    }

    @Test
    fun exactViewportBoundaryRemainsFocusable() {
        val point = FocusPointMapper.displayToSurface(
            0.1f,
            0.5f,
            transform(left = 100, viewportWidth = 800)
        )
        assertEquals(0.01f, point!!.first, 0.0001f)
        assertEquals(0.5f, point.second, 0.0001f)
    }
}
