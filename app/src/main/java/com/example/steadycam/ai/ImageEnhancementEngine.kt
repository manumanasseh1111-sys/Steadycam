package com.example.steadycam.ai

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import com.example.steadycam.graphics.ColorGradeParams
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class EnhancementAnalysis(
    val adjustedParams: ColorGradeParams,
    val subjectMask: Bitmap?,
    val aiEnhanceAmount: Float,
    val sceneSummary: String
)

/**
 * On-device AI photograph enhancement analyzer combining ML Kit Selfie/Person Segmentation,
 * Face Detection, and scene dynamic-range analysis to compute adaptive tone mapping,
 * shadow recovery, noise reduction, and subject-aware clarity enhancement.
 */
class ImageEnhancementEngine {

    private val segmenter by lazy {
        val opts = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        Segmentation.getClient(opts)
    }

    private val faceDetector by lazy {
        val opts = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .build()
        FaceDetection.getClient(opts)
    }

    fun analyzeAndEnhanceParams(
        bitmap: Bitmap,
        baseParams: ColorGradeParams
    ): EnhancementAnalysis {
        // 1. Subsample scene luminance for dynamic range & exposure evaluation
        val stats = analyzeLuminanceStats(bitmap)

        // 2. Run ML Kit Segmentation + Face Detection on a downscaled proxy for speed
        val proxy = createDownscaledProxy(bitmap, 512)
        var maskBitmap: Bitmap? = null
        var faceCount = 0

        try {
            val input = InputImage.fromBitmap(proxy, 0)
            val segTask = segmenter.process(input)
            val faceTask = faceDetector.process(input)
            Tasks.await(Tasks.whenAllComplete(segTask, faceTask), 1500, TimeUnit.MILLISECONDS)

            if (faceTask.isSuccessful) {
                faceCount = faceTask.result?.size ?: 0
            }
            if (segTask.isSuccessful) {
                val segMask = segTask.result
                if (segMask != null) {
                    maskBitmap = segmentationBufferToMaskBitmap(
                        segMask.buffer,
                        segMask.width,
                        segMask.height
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AI enhancement ML pass fallback to luminance-only", t)
        } finally {
            if (proxy !== bitmap) proxy.recycle()
        }

        // Compute adaptive cinematic adjustments without overriding user's extreme creative choices
        val shadowLift = when {
            stats.darkRatio > 0.30f -> 0.38f
            stats.darkRatio > 0.16f -> 0.22f
            else -> 0.08f
        }
        val highlightRecovery = when {
            stats.brightRatio > 0.14f -> -0.32f
            stats.brightRatio > 0.06f -> -0.16f
            else -> -0.05f
        }
        val contrastBoost = if (stats.dynamicRange < 0.45f) 0.22f else 0.10f
        val nrBoost = if (stats.meanLuma < 0.26f) 0.35f else 0.10f
        val sharpBoost = if (faceCount > 0) 0.22f else 0.28f

        val merged = baseParams.copy(
            shadows = (baseParams.shadows + shadowLift).coerceIn(-1f, 1f),
            highlights = (baseParams.highlights + highlightRecovery).coerceIn(-1f, 1f),
            contrast = (baseParams.contrast + contrastBoost).coerceIn(-1f, 1f),
            saturation = (baseParams.saturation + if (faceCount > 0) 0.06f else 0.12f).coerceIn(-1f, 1f),
            sharpness = maxOf(baseParams.sharpness, sharpBoost),
            noiseReduction = maxOf(baseParams.noiseReduction, nrBoost)
        )

        val summary = buildString {
            append("Luma ").append((stats.meanLuma * 100).roundToInt()).append("%")
            if (faceCount > 0) append(" • ").append(faceCount).append(" face(s)")
            if (maskBitmap != null) append(" • Subject mask")
        }

        return EnhancementAnalysis(
            adjustedParams = merged,
            subjectMask = maskBitmap,
            aiEnhanceAmount = if (maskBitmap != null) 0.85f else 0.4f,
            sceneSummary = summary
        )
    }

    fun release() {
        runCatching { segmenter.close() }
        runCatching { faceDetector.close() }
    }

    private data class LumaStats(
        val meanLuma: Float,
        val darkRatio: Float,
        val brightRatio: Float,
        val dynamicRange: Float
    )

    private fun analyzeLuminanceStats(bmp: Bitmap): LumaStats {
        val stepX = (bmp.width / 64).coerceAtLeast(1)
        val stepY = (bmp.height / 64).coerceAtLeast(1)
        var sum = 0.0
        var count = 0
        var dark = 0
        var bright = 0
        var minL = 1f
        var maxL = 0f

        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val px = bmp.getPixel(x, y)
                val r = Color.red(px) / 255f
                val g = Color.green(px) / 255f
                val b = Color.blue(px) / 255f
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                sum += lum
                count++
                if (lum < 0.18f) dark++
                if (lum > 0.86f) bright++
                if (lum < minL) minL = lum
                if (lum > maxL) maxL = lum
                x += stepX
            }
            y += stepY
        }

        val n = count.coerceAtLeast(1)
        return LumaStats(
            meanLuma = (sum / n).toFloat(),
            darkRatio = dark.toFloat() / n,
            brightRatio = bright.toFloat() / n,
            dynamicRange = (maxL - minL).coerceIn(0f, 1f)
        )
    }

    private fun createDownscaledProxy(src: Bitmap, maxDim: Int): Bitmap {
        if (src.width <= maxDim && src.height <= maxDim) return src
        val scale = maxDim.toFloat() / maxOf(src.width, src.height)
        return Bitmap.createScaledBitmap(
            src,
            (src.width * scale).toInt().coerceAtLeast(1),
            (src.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun segmentationBufferToMaskBitmap(buffer: ByteBuffer, w: Int, h: Int): Bitmap {
        buffer.rewind()
        val pixels = IntArray(w * h)
        for (i in 0 until w * h) {
            val fgProb = buffer.float.coerceIn(0f, 1f)
            val v = (fgProb * 255f + 0.5f).toInt().coerceIn(0, 255)
            pixels[i] = Color.argb(255, v, v, v)
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    companion object {
        private const val TAG = "ImageEnhancementEngine"
    }
}
