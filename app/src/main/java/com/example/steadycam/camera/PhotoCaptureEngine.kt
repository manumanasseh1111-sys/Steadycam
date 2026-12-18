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
    val aiEnhanced: Boolean,
    val capturedWidth: Int,
    val capturedHeight: Int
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
                    val jpegBytes: ByteArray
                    val rotationDeg: Int
                    val capturedWidth: Int
                    val capturedHeight: Int
                    try {
                        jpegBytes = extractJpegBytes(image)
                        rotationDeg = image.imageInfo.rotationDegrees
                        capturedWidth = if (rotationDeg % 180 != 0) image.height else image.width
                        capturedHeight = if (rotationDeg % 180 != 0) image.width else image.height
                    } finally {
                        image.close()
                    }

                    ioScope.launch(Dispatchers.Default) {
                        var workBitmap: Bitmap? = null
                        try {
                            val timestamp = System.currentTimeMillis()
                            val needsColorGrade = activeLut != null || !colorParams.isIdentity()
                            val needsProcessing = needsColorGrade || aiEnhanceEnabled

                            // Keep the rear-camera original as the exact JPEG produced
                            // by CameraX. Decoding and recompressing it again softens detail.
                            val originalUri = if (!isFrontCamera) {
                                galleryManager.savePhotoJpegBytes(
                                    jpegBytes = jpegBytes,
                                    displayName = "SC_ORIG_$timestamp.jpg",
                                    orientationDegrees = rotationDeg
                                )
                            } else {
                                null
                            }

                            // Decode only when processing is requested, or when the
                            // front-camera image must be mirrored for the saved original.
                            if (needsProcessing || isFrontCamera) {
                                val bitmapRaw = BitmapFactory.decodeByteArray(
                                    jpegBytes,
                                    0,
                                    jpegBytes.size
                                ) ?: error("Failed to decode captured JPEG")
                                workBitmap = rotateAndMirrorIfNeeded(
                                    bitmapRaw,
                                    rotationDeg,
                                    isFrontCamera
                                )
                                if (workBitmap !== bitmapRaw) bitmapRaw.recycle()
                            }

                            val finalOriginalUri = if (isFrontCamera) {
                                galleryManager.savePhotoBitmap(
                                    bitmap = workBitmap ?: error("Front-camera bitmap unavailable"),
                                    displayName = "SC_ORIG_$timestamp.jpg",
                                    isProcessedVersion = false,
                                    lutTitle = null
                                )
                            } else {
                                originalUri
                            }

                            var processedUri: Uri? = null
                            if (needsProcessing) {
                                val sourceBitmap = workBitmap
                                    ?: error("Photo bitmap unavailable for processing")
                                val enhancedParams = if (aiEnhanceEnabled) {
                                    val analysis = imageEnhancementEngine.analyzeAndEnhanceParams(
                                        sourceBitmap,
                                        colorParams
                                    )
                                    analysis.adjustedParams
                                } else {
                                    colorParams
                                }

                                val processedBitmap = photoProcessingEngine.processBitmap(
                                    source = sourceBitmap,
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
                                if (processedBitmap !== sourceBitmap) processedBitmap.recycle()
                            }

                            workBitmap?.recycle()
                            workBitmap = null

                            onComplete(
                                Result.success(
                                    PhotoCaptureResult(
                                        originalUri = finalOriginalUri,
                                        processedUri = processedUri,
                                        wasProcessed = needsProcessing,
                                        aiEnhanced = aiEnhanceEnabled,
                                        capturedWidth = capturedWidth,
                                        capturedHeight = capturedHeight
                                    )
                                )
                            )
                        } catch (t: Throwable) {
                            workBitmap?.recycle()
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
