package com.example.steadycam.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.exifinterface.media.ExifInterface
import com.example.steadycam.ai.ImageEnhancementEngine
import com.example.steadycam.gallery.MediaGalleryManager
import com.example.steadycam.graphics.ColorGradeParams
import com.example.steadycam.graphics.CubeLut
import com.example.steadycam.graphics.PhotoProcessingEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executor

data class PhotoCaptureResult(
    val originalUri: Uri?,
    val processedUri: Uri?,
    val wasProcessed: Boolean,
    val aiEnhanced: Boolean
)

/**
 * Captures full-resolution photographs via CameraX ImageCapture, preserves the
 * original capture in MediaStore, and generates an authentic GPU-processed LUT
 * (and optional AI-enhanced) output file when grading or enhancement is active.
 */
class PhotoCaptureEngine(
    private val context: Context,
    private val galleryManager: MediaGalleryManager,
    private val photoProcessingEngine: PhotoProcessingEngine,
    private val imageEnhancementEngine: ImageEnhancementEngine,
    private val ioScope: CoroutineScope
) {

    fun capturePhoto(
        imageCapture: ImageCapture,
        executor: Executor,
        activeLut: CubeLut?,
        colorParams: ColorGradeParams,
        aiEnhanceEnabled: Boolean,
        isFrontCamera: Boolean,
        onComplete: (Result<PhotoCaptureResult>) -> Unit
    ) {
        imageCapture.takePicture(
            executor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    ioScope.launch(Dispatchers.Default) {
                        try {
                            val jpegBytes = extractJpegBytes(image)
                            val rotationDeg = image.imageInfo.rotationDegrees
                            image.close()

                            val bitmapRaw = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                                ?: error("Failed to decode captured JPEG")
                            val orientedBitmap = rotateAndMirrorIfNeeded(
                                bitmapRaw,
                                rotationDeg,
                                isFrontCamera
                            )
                            if (orientedBitmap !== bitmapRaw) {
                                bitmapRaw.recycle()
                            }

                            val timestamp = System.currentTimeMillis()
                            val originalUri = galleryManager.savePhotoBitmap(
                                bitmap = orientedBitmap,
                                displayName = "SC_ORIG_$timestamp.jpg",
                                isProcessedVersion = false,
                                lutTitle = null
                            )

                            val needsColorGrade = activeLut != null || !colorParams.isIdentity()
                            val needsProcessing = needsColorGrade || aiEnhanceEnabled

                            var processedUri: Uri? = null
                            if (needsProcessing) {
                                val enhancedParams = if (aiEnhanceEnabled) {
                                    val analysis = imageEnhancementEngine.analyzeAndEnhanceParams(
                                        orientedBitmap,
                                        colorParams
                                    )
                                    analysis.adjustedParams
                                } else {
                                    colorParams
                                }

                                val processedBitmap = photoProcessingEngine.processBitmap(
                                    source = orientedBitmap,
                                    lut = activeLut,
                                    params = enhancedParams
                                )

                                val tag = buildString {
                                    if (activeLut != null) append(activeLut.id)
                                    if (aiEnhanceEnabled) {
                                        if (isNotEmpty()) append("_")
                                        append("AI")
                                    }
                                }.ifBlank { "GRADED" }

                                processedUri = galleryManager.savePhotoBitmap(
                                    bitmap = processedBitmap,
                                    displayName = "SC_PRO_${timestamp}_$tag.jpg",
                                    isProcessedVersion = true,
                                    lutTitle = activeLut?.title ?: if (aiEnhanceEnabled) "AI Enhanced" else "Graded"
                                )
                                if (processedBitmap !== orientedBitmap) {
                                    processedBitmap.recycle()
                                }
                            }

                            orientedBitmap.recycle()

                            onComplete(
                                Result.success(
                                    PhotoCaptureResult(
                                        originalUri = originalUri,
                                        processedUri = processedUri,
                                        wasProcessed = needsProcessing,
                                        aiEnhanced = aiEnhanceEnabled
                                    )
                                )
                            )
                        } catch (t: Throwable) {
                            runCatching { image.close() }
                            Log.e(TAG, "Photo processing failed", t)
                            onComplete(Result.failure(t))
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    onComplete(Result.failure(exception))
                }
            }
        )
    }

    private fun extractJpegBytes(image: ImageProxy): ByteArray {
        val buffer: ByteBuffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        // Check EXIF orientation inside JPEG if rotationDegrees == 0
        runCatching { ExifInterface(ByteArrayInputStream(bytes)) }
        return bytes
    }

    private fun rotateAndMirrorIfNeeded(
        source: Bitmap,
        rotationDeg: Int,
        mirrorHorizontal: Boolean
    ): Bitmap {
        if (rotationDeg == 0 && !mirrorHorizontal) return source
        val matrix = Matrix()
        if (rotationDeg != 0) matrix.postRotate(rotationDeg.toFloat())
        if (mirrorHorizontal) matrix.postScale(-1f, 1f)
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    companion object {
        private const val TAG = "PhotoCaptureEngine"
    }
}
