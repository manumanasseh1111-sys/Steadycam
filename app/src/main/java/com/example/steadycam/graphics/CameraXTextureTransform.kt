package com.example.steadycam.graphics

import android.graphics.Matrix as ImageMatrix
import android.graphics.Rect
import android.graphics.RectF
import android.opengl.Matrix
import android.util.Size

/**
 * Reproduces the additional texture transform used by AndroidX CameraX
 * SurfaceOutputImpl. CameraX's SurfaceTexture matrix contains the producer
 * transform; this matrix adds the use-case rotation, mirror and crop.
 *
 * The returned matrix is intended to be right-multiplied onto the current
 * SurfaceTexture matrix: combined = surfaceTextureMatrix * additional.
 */
internal object CameraXTextureTransform {

    fun buildAdditionalTransform(
        bufferSize: Size,
        cropRect: Rect,
        rotationDegrees: Int,
        mirroring: Boolean,
        hasCameraTransform: Boolean,
        sensorOrientationDegrees: Int,
        isFrontCamera: Boolean
    ): FloatArray {
        val rotation = normalizeRightAngle(rotationDegrees)
        val width = bufferSize.width.coerceAtLeast(1)
        val height = bufferSize.height.coerceAtLeast(1)

        val safeCrop = Rect(cropRect)
        if (!safeCrop.intersect(0, 0, width, height) ||
            safeCrop.width() <= 0 || safeCrop.height() <= 0
        ) {
            safeCrop.set(0, 0, width, height)
        }

        val rotatedWidth = if (rotation % 180 != 0) height else width
        val rotatedHeight = if (rotation % 180 != 0) width else height

        val additional = FloatArray(16)
        Matrix.setIdentityM(additional, 0)

        // Match AndroidX MatrixExt.preVerticalFlip(..., 0.5f).
        preVerticalFlip(additional, 0.5f)

        // Match AndroidX MatrixExt.preRotate(..., rotation, 0.5f, 0.5f).
        preRotate(additional, rotation.toFloat(), 0.5f, 0.5f)

        if (mirroring) {
            Matrix.translateM(additional, 0, 1f, 0f, 0f)
            Matrix.scaleM(additional, 0, -1f, 1f, 1f)
        }

        // Transform the crop rectangle into the rotated/mirrored buffer space.
        val sourceRect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val normalizedRect = RectF(-1f, -1f, 1f, 1f)
        val imageTransform = ImageMatrix().apply {
            setRectToRect(sourceRect, normalizedRect, ImageMatrix.ScaleToFit.FILL)
            postRotate(rotation.toFloat())
            if (mirroring) postScale(-1f, 1f)
        }
        val restoreToRotatedBuffer = ImageMatrix().apply {
            setRectToRect(
                normalizedRect,
                RectF(0f, 0f, rotatedWidth.toFloat(), rotatedHeight.toFloat()),
                ImageMatrix.ScaleToFit.FILL
            )
        }
        imageTransform.postConcat(restoreToRotatedBuffer)

        val rotatedCrop = RectF(safeCrop)
        imageTransform.mapRect(rotatedCrop)

        val offsetX = rotatedCrop.left / rotatedWidth.toFloat()
        val offsetY = (
            rotatedHeight.toFloat() - rotatedCrop.height() - rotatedCrop.top
        ) / rotatedHeight.toFloat()
        val scaleX = rotatedCrop.width() / rotatedWidth.toFloat()
        val scaleY = rotatedCrop.height() / rotatedHeight.toFloat()

        Matrix.translateM(additional, 0, offsetX, offsetY, 0f)
        Matrix.scaleM(additional, 0, scaleX, scaleY, 1f)

        // Undo the producer-side transform already contained by SurfaceTexture.
        // SurfaceTexture always contributes the GL vertical flip. When CameraX
        // connects the surface directly to a camera, it also contains the
        // camera sensor orientation and front-camera mirroring.
        val producerTransform = FloatArray(16)
        Matrix.setIdentityM(producerTransform, 0)
        preVerticalFlip(producerTransform, 0.5f)

        if (hasCameraTransform) {
            preRotate(
                producerTransform,
                normalizeRightAngle(sensorOrientationDegrees).toFloat(),
                0.5f,
                0.5f
            )
            if (isFrontCamera) {
                Matrix.translateM(producerTransform, 0, 1f, 0f, 0f)
                Matrix.scaleM(producerTransform, 0, -1f, 1f, 1f)
            }
        }

        val inverseProducerTransform = FloatArray(16)
        if (!Matrix.invertM(inverseProducerTransform, 0, producerTransform, 0)) {
            return identityMatrix()
        }

        val result = FloatArray(16)
        Matrix.multiplyMM(result, 0, inverseProducerTransform, 0, additional, 0)
        return result
    }

    private fun preVerticalFlip(matrix: FloatArray, y: Float) {
        Matrix.translateM(matrix, 0, 0f, y, 0f)
        Matrix.scaleM(matrix, 0, 1f, -1f, 1f)
        Matrix.translateM(matrix, 0, 0f, -y, 0f)
    }

    private fun preRotate(
        matrix: FloatArray,
        degrees: Float,
        pivotX: Float,
        pivotY: Float
    ) {
        Matrix.translateM(matrix, 0, pivotX, pivotY, 0f)
        Matrix.rotateM(matrix, 0, degrees, 0f, 0f, 1f)
        Matrix.translateM(matrix, 0, -pivotX, -pivotY, 0f)
    }

    private fun normalizeRightAngle(degrees: Int): Int {
        val normalized = ((degrees % 360) + 360) % 360
        require(normalized % 90 == 0) {
            "CameraX rotation must be a multiple of 90 degrees: $degrees"
        }
        return normalized
    }

    private fun identityMatrix(): FloatArray =
        FloatArray(16).also { Matrix.setIdentityM(it, 0) }
}
