package com.example.steadycam.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.ImageFormat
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executor

data class PhotoCaptureResult(
    val originalUri: Uri?,
    val processedUri: Uri?,
    val wasProcessed: Boolean,
    val aiEnhanced: Boolean,
    val capturedWidth: Int,
    val capturedHeight: Int,
    val rawDngUri: Uri? = null,
    val processingPending: Boolean = false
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

    // Large bitmap/GPU enhancement jobs are serialized so consecutive shutter
    // presses cannot start several 12 MP GL pipelines and exhaust memory.
    private val processingMutex = Mutex()

    fun capturePhoto(
        imageCapture: ImageCapture,
        executor: Executor,
        activeLut: CubeLut?,
        colorParams: ColorGradeParams,
        aiEnhanceEnabled: Boolean,
        isFrontCamera: Boolean,
        captureRawJpegPair: Boolean = false,
        allowSemanticAi: Boolean = false,
        onProcessingComplete: ((Result<Uri?>) -> Unit)? = null,
        onComplete: (Result<PhotoCaptureResult>) -> Unit
    ) {
        if (captureRawJpegPair) {
            captureFullSensorRawJpegPair(imageCapture, executor, onComplete)
            return
        }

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
                        // Return the CameraX buffer immediately. Do not hold the
                        // camera pipeline while AI or OpenGL post-processing runs.
                        image.close()
                    }

                    ioScope.launch(Dispatchers.Default) {
                        var workBitmap: Bitmap? = null
                        var aiSubjectMask: Bitmap? = null
                        var aiEnhanceAmount = 0f
                        var processedBitmap: Bitmap? = null
                        var initialResultDelivered = false

                        try {
                            val timestamp = System.currentTimeMillis()
                            val needsColorGrade = activeLut != null || !colorParams.isIdentity()
                            val needsProcessing = needsColorGrade || aiEnhanceEnabled

                            // Persist the sensor JPEG first. The shutter callback can
                            // complete as soon as the untouched original is safely saved.
                            val originalUri = if (!isFrontCamera) {
                                withContext(Dispatchers.IO) {
                                    galleryManager.savePhotoJpegBytes(
                                        jpegBytes = jpegBytes,
                                        displayName = "SC_ORIG_$timestamp.jpg",
                                        orientationDegrees = rotationDeg
                                    ) ?: error("Unable to save original JPEG")
                                }
                            } else {
                                val bitmapRaw = BitmapFactory.decodeByteArray(
                                    jpegBytes, 0, jpegBytes.size
                                ) ?: error("Failed to decode captured JPEG")
                                workBitmap = rotateAndMirrorIfNeeded(
                                    bitmapRaw,
                                    rotationDeg,
                                    mirrorHorizontal = true
                                )
                                if (workBitmap !== bitmapRaw) bitmapRaw.recycle()

                                withContext(Dispatchers.IO) {
                                    galleryManager.savePhotoBitmap(
                                        bitmap = workBitmap ?: error("Front-camera original unavailable"),
                                        displayName = "SC_ORIG_$timestamp.jpg",
                                        isProcessedVersion = false,
                                        lutTitle = null
                                    ) ?: error("Unable to save front-camera original")
                                }
                            }

                            onComplete(
                                Result.success(
                                    PhotoCaptureResult(
                                        originalUri = originalUri,
                                        processedUri = null,
                                        wasProcessed = false,
                                        aiEnhanced = false,
                                        capturedWidth = capturedWidth,
                                        capturedHeight = capturedHeight,
                                        processingPending = needsProcessing
                                    )
                                )
                            )
                            initialResultDelivered = true

                            if (!needsProcessing) return@launch

                            // Heavy semantic AI + full-resolution GL processing happens
                            // after the original is saved and the shutter is released.
                            processingMutex.withLock {
                                if (workBitmap == null) {
                                    workBitmap = BitmapFactory.decodeByteArray(
                                        jpegBytes, 0, jpegBytes.size
                                    ) ?: error("Failed to decode captured JPEG for enhancement")
                                    workBitmap = rotateAndMirrorIfNeeded(
                                        workBitmap!!,
                                        rotationDeg,
                                        mirrorHorizontal = false
                                    ).also { rotated ->
                                        if (rotated !== workBitmap) workBitmap?.recycle()
                                    }
                                }

                                val sourceBitmap = workBitmap
                                    ?: error("Photo bitmap unavailable for processing")

                                val enhancedParams = if (aiEnhanceEnabled) {
                                    val analysis = imageEnhancementEngine.analyzeAndEnhanceParams(
                                        sourceBitmap,
                                        colorParams,
                                        runSemanticModels = allowSemanticAi
                                    )
                                    aiSubjectMask = analysis.subjectMask
                                    aiEnhanceAmount = analysis.aiEnhanceAmount
                                    analysis.adjustedParams
                                } else {
                                    colorParams
                                }

                                processedBitmap = photoProcessingEngine.processBitmap(
                                    source = sourceBitmap,
                                    lut = activeLut,
                                    params = enhancedParams,
                                    subjectMaskBitmap = aiSubjectMask,
                                    aiEnhanceAmount = aiEnhanceAmount
                                )

                                val tag = buildString {
                                    if (activeLut != null) append(activeLut.id)
                                    if (aiEnhanceEnabled) {
                                        if (isNotEmpty()) append("_")
                                        append("AI")
                                    }
                                }.ifBlank { "GRADED" }

                                val processedUri = withContext(Dispatchers.IO) {
                                    galleryManager.savePhotoBitmap(
                                        bitmap = processedBitmap
                                            ?: error("Processed bitmap unavailable"),
                                        displayName = "SC_PRO_${timestamp}_$tag.jpg",
                                        isProcessedVersion = true,
                                        lutTitle = activeLut?.title
                                            ?: if (aiEnhanceEnabled) "AI Enhanced" else "Graded"
                                    ) ?: error("Unable to save processed photo")
                                }

                                processedBitmap?.recycle()
                                processedBitmap = null
                                aiSubjectMask?.recycle()
                                aiSubjectMask = null

                                onProcessingComplete?.invoke(Result.success(processedUri))
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "Photo processing failed", t)
                            if (initialResultDelivered) {
                                onProcessingComplete?.invoke(Result.failure(t))
                            } else {
                                onComplete(Result.failure(t))
                            }
                        } finally {
                            processedBitmap?.recycle()
                            aiSubjectMask?.recycle()
                            workBitmap?.recycle()
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    onComplete(Result.failure(exception))
                }
            }
        )
    }

    private fun captureFullSensorRawJpegPair(
        imageCapture: ImageCapture,
        executor: Executor,
        onComplete: (Result<PhotoCaptureResult>) -> Unit
    ) {
        val timestamp = System.currentTimeMillis()
        val dngTarget = galleryManager.prepareCameraXPhotoOutput(
            displayName = "SC_RAW_$timestamp.dng",
            mimeType = "image/x-adobe-dng",
            relativeFolder = "Pictures/SteadyCamPro/RAW"
        )
        val jpegTarget = galleryManager.prepareCameraXPhotoOutput(
            displayName = "SC_ORIG_$timestamp.jpg",
            mimeType = "image/jpeg",
            relativeFolder = "Pictures/SteadyCamPro/Originals"
        )

        val lock = Any()
        var jpegUri: Uri? = null
        var dngUri: Uri? = null
        var completed = false

        fun finishSuccessIfReady() {
            val savedJpeg: Uri
            val savedDng: Uri
            synchronized(lock) {
                if (completed || jpegUri == null || dngUri == null) return
                completed = true
                savedJpeg = jpegUri!!
                savedDng = dngUri!!
            }

            val dimensions = galleryManager.getPhotoDimensions(savedJpeg)
            if (dimensions == null) {
                galleryManager.deleteCameraXPhoto(savedJpeg)
                galleryManager.deleteCameraXPhoto(savedDng)
                onComplete(Result.failure(IllegalStateException(
                    "Full-resolution JPEG saved, but its pixel dimensions could not be read."
                )))
                return
            }

            onComplete(
                Result.success(
                    PhotoCaptureResult(
                        originalUri = savedJpeg,
                        processedUri = null,
                        wasProcessed = false,
                        aiEnhanced = false,
                        capturedWidth = dimensions.first,
                        capturedHeight = dimensions.second,
                        rawDngUri = savedDng
                    )
                )
            )
        }

        imageCapture.takePicture(
            dngTarget.options,
            jpegTarget.options,
            executor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    val isJpeg = outputFileResults.imageFormat == ImageFormat.JPEG
                    val uri = outputFileResults.savedUri ?: if (isJpeg) {
                        jpegTarget.fallbackUri
                    } else {
                        dngTarget.fallbackUri
                    }

                    if (uri == null) {
                        onError(ImageCaptureException(
                            ImageCapture.ERROR_FILE_IO,
                            "CameraX did not return a saved URI for the RAW+JPEG output.",
                            null
                        ))
                        return
                    }

                    galleryManager.publishCameraXPhoto(uri)
                    synchronized(lock) {
                        if (completed) {
                            galleryManager.deleteCameraXPhoto(uri)
                            return
                        }
                        if (isJpeg) jpegUri = uri else dngUri = uri
                    }
                    finishSuccessIfReady()
                }

                override fun onError(exception: ImageCaptureException) {
                    val cleanupJpeg: Uri?
                    val cleanupDng: Uri?
                    synchronized(lock) {
                        if (completed) return
                        completed = true
                        cleanupJpeg = jpegUri ?: jpegTarget.fallbackUri
                        cleanupDng = dngUri ?: dngTarget.fallbackUri
                    }
                    galleryManager.deleteCameraXPhoto(cleanupJpeg)
                    galleryManager.deleteCameraXPhoto(cleanupDng)
                    Log.e(TAG, "Full-sensor RAW+JPEG capture failed", exception)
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
