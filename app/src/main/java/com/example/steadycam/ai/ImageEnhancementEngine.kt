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
        baseParams: ColorGradeParams,
        runSemanticModels: Boolean = false
    ): EnhancementAnalysis {
        // 1. Subsample scene luminance for dynamic range & exposure evaluation
        val stats = analyzeLuminanceStats(bitmap)

        // Semantic ML is optional. The Balanced profile uses the much faster
        // full-resolution luminance analysis path; human-only segmentation and
        // face models run only when the user explicitly selects Maximum Quality.
        var maskBitmap: Bitmap? = null
        var faceCount = 0

        if (runSemanticModels) {
            val proxy = createDownscaledProxy(bitmap, 512)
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
        }

        // Scene-lighting profile: protect genuinely clipped highlights first,
        // recover usable shadow detail second, and avoid boosting contrast in
        // high-dynamic-range outdoor scenes where it would make clipping worse.
        val mixedHighDynamicRange = stats.brightRatio > 0.12f && stats.darkRatio > 0.12f
        val shadowLift = when {
            stats.darkRatio > 0.40f -> 0.20f
            stats.darkRatio > 0.27f -> 0.15f
            stats.darkRatio > 0.16f -> 0.10f
            else -> 0.02f
        }
        val highlightRecovery = when {
            stats.highlightClipRatio > 0.20f -> -0.38f
            stats.highlightClipRatio > 0.10f -> -0.30f
            stats.brightRatio > 0.28f -> -0.26f
            stats.brightRatio > 0.14f -> -0.18f
            stats.brightRatio > 0.06f -> -0.10f
            else -> -0.02f
        }
        // Keep contrast restrained in outdoor/high-dynamic-range images so
        // shadow foliage does not become muddy and bright petals do not clip.
        val contrastBoost = when {
            mixedHighDynamicRange || stats.dynamicRange > 0.78f -> 0.01f
            stats.dynamicRange < 0.45f -> 0.08f
            else -> 0.035f
        }
        // Keep luminance noise reduction restrained: strong spatial averaging
        // erases fine fur, whiskers, hair and foliage that we want to preserve.
        val nrBoost = when {
            stats.meanLuma < 0.22f || stats.shadowCrushRatio > 0.22f -> 0.12f
            stats.meanLuma < 0.30f -> 0.08f
            else -> 0.03f
        }
        // Prefer genuine sensor detail over a crispy digital edge. Do not add
        // automatic saturation; white fur, skin and foliage should keep their hue.
        val sharpBoost = 0.10f
        val saturationBoost = 0f

        val merged = baseParams.copy(
            shadows = (baseParams.shadows + shadowLift).coerceIn(-1f, 1f),
            highlights = (baseParams.highlights + highlightRecovery).coerceIn(-1f, 1f),
            contrast = (baseParams.contrast + contrastBoost).coerceIn(-1f, 1f),
            saturation = (baseParams.saturation + saturationBoost).coerceIn(-1f, 1f),
            sharpness = maxOf(baseParams.sharpness, sharpBoost),
            noiseReduction = maxOf(baseParams.noiseReduction, nrBoost)
        )

        val summary = buildString {
            append("Luma ").append((stats.meanLuma * 100).roundToInt()).append("%")
            append(" • Highlights ").append((stats.highlightClipRatio * 100).roundToInt()).append("%")
            append(" • Shadows ").append((stats.shadowCrushRatio * 100).roundToInt()).append("%")
            if (mixedHighDynamicRange) append(" • High DR")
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
        val highlightClipRatio: Float,
        val shadowCrushRatio: Float,
        val dynamicRange: Float
    )

    private fun analyzeLuminanceStats(bmp: Bitmap): LumaStats {
        val stepX = (bmp.width / 64).coerceAtLeast(1)
        val stepY = (bmp.height / 64).coerceAtLeast(1)
        val sampleColumns = (bmp.width + stepX - 1) / stepX
        val sampleRows = (bmp.height + stepY - 1) / stepY
        val samples = FloatArray((sampleColumns * sampleRows).coerceAtLeast(1))
        var sum = 0.0
        var count = 0
        var dark = 0
        var bright = 0
        var clippedHighlights = 0
        var crushedShadows = 0

        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val px = bmp.getPixel(x, y)
                val r = Color.red(px) / 255f
                val g = Color.green(px) / 255f
                val b = Color.blue(px) / 255f
                val lum = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
                sum += lum
                samples[count] = lum
                count++
                if (lum < 0.18f) dark++
                if (lum > 0.86f) bright++
                if (lum >= 0.97f) clippedHighlights++
                if (lum <= 0.10f) crushedShadows++
                x += stepX
            }
            y += stepY
        }

        val n = count.coerceAtLeast(1)
        val sorted = samples.copyOf(count).sortedArray()
        val lowIndex = (sorted.size * 0.05f).toInt().coerceIn(0, sorted.lastIndex)
        val highIndex = (sorted.size * 0.95f).toInt().coerceIn(0, sorted.lastIndex)

        return LumaStats(
            meanLuma = (sum / n).toFloat(),
            darkRatio = dark.toFloat() / n,
            brightRatio = bright.toFloat() / n,
            highlightClipRatio = clippedHighlights.toFloat() / n,
            shadowCrushRatio = crushedShadows.toFloat() / n,
            // Percentile range ignores a few hot pixels and dead-black pixels.
            dynamicRange = (sorted[highIndex] - sorted[lowIndex]).coerceIn(0f, 1f)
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
