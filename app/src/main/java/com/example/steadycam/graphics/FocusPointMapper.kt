package com.example.steadycam.graphics

/**
 * Snapshot of the transform used by the most recently rendered preview frame.
 * The viewport origin uses OpenGL's bottom-left coordinate system.
 */
internal data class FocusPreviewTransform(
    val viewWidth: Int,
    val viewHeight: Int,
    val viewportLeft: Int,
    val viewportBottom: Int,
    val viewportWidth: Int,
    val viewportHeight: Int,
    val aspectScaleX: Float,
    val aspectScaleY: Float,
    val stabilizationMatrix: FloatArray
)

/**
 * Converts a screen-space tap into the unwarped, surface-oriented CameraX point.
 * It reverses the GL center-crop viewport and the same 3x3 stabilization matrix
 * used by the preview shader, so the AF region follows the visible subject.
 */
internal object FocusPointMapper {

    fun displayToSurface(
        normalizedX: Float,
        normalizedY: Float,
        transform: FocusPreviewTransform
    ): Pair<Float, Float>? {
        if (!normalizedX.isFinite() || !normalizedY.isFinite()) return null
        if (transform.viewWidth <= 0 || transform.viewHeight <= 0 ||
            transform.viewportWidth <= 0 || transform.viewportHeight <= 0 ||
            transform.stabilizationMatrix.size < 9 ||
            !transform.aspectScaleX.isFinite() || transform.aspectScaleX <= 0f ||
            !transform.aspectScaleY.isFinite() || transform.aspectScaleY <= 0f
        ) return null

        val screenX = normalizedX.coerceIn(0f, 1f) * transform.viewWidth
        val screenY = normalizedY.coerceIn(0f, 1f) * transform.viewHeight
        val viewportTop = transform.viewHeight -
            (transform.viewportBottom + transform.viewportHeight)

        val outputX = (screenX - transform.viewportLeft) / transform.viewportWidth
        val outputYTop = (screenY - viewportTop) / transform.viewportHeight
        if (outputX !in 0f..1f || outputYTop !in 0f..1f) return null

        // The GL quad uses bottom-left texture coordinates; CameraX surface
        // metering points use top-left coordinates.
        val outputYGl = 1f - outputYTop
        val centeredX = (outputX - 0.5f) * transform.aspectScaleX
        val centeredY = (outputYGl - 0.5f) * transform.aspectScaleY
        val matrix = transform.stabilizationMatrix

        // Match GLSL's column-major mat3 * vec3 operation exactly.
        val warpedX = matrix[0] * centeredX +
            matrix[3] * centeredY + matrix[6]
        val warpedY = matrix[1] * centeredX +
            matrix[4] * centeredY + matrix[7]
        val warpedW = matrix[2] * centeredX +
            matrix[5] * centeredY + matrix[8]
        if (!warpedW.isFinite() || kotlin.math.abs(warpedW) < 0.0001f) return null

        val sourceX = (warpedX / warpedW) / transform.aspectScaleX + 0.5f
        val sourceYGl = (warpedY / warpedW) / transform.aspectScaleY + 0.5f
        val sourceYTop = 1f - sourceYGl
        if (!sourceX.isFinite() || !sourceYTop.isFinite()) return null

        return sourceX.coerceIn(0.01f, 0.99f) to
            sourceYTop.coerceIn(0.01f, 0.99f)
    }
}
