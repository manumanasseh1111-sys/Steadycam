package com.example.steadycam.ai

import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.example.steadycam.core.PerformanceManager
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Coordinates real-time offline ML Kit inference (Face Detection, Pose-based Person Detection,
 * and Multi-Object Detection & Tracking) plus Y-plane histogram & exposure analysis.
 * Adaptively throttles frame rate based on PerformanceManager and thermal state.
 */
class AIEngine(
    private val trackingEngine: SubjectTrackingEngine,
    private val performanceManager: PerformanceManager
) : ImageAnalysis.Analyzer {

    private val _results = MutableStateFlow(AiFrameResult())
    val results: StateFlow<AiFrameResult> = _results.asStateFlow()

    @Volatile
    var trackingEnabled: Boolean = true

    @Volatile
    var histogramEnabled: Boolean = false

    @Volatile
    var exposureAssistEnabled: Boolean = true

    @Volatile
    var isFrontCamera: Boolean = false

    var onSubjectFocusRequested: ((Float, Float) -> Unit)? = null

    private val isBusy = AtomicBoolean(false)
    private var lastAnalysisWallMs = 0L

    private var objectDetector: ObjectDetector? = null
    private var faceDetector: FaceDetector? = null
    private var poseDetector: PoseDetector? = null
    private var modelsInitialized = false
    private var modelInitFailed = false

    private fun ensureModels() {
        if (modelsInitialized || modelInitFailed) return
        try {
            objectDetector = ObjectDetection.getClient(
                ObjectDetectorOptions.Builder()
                    .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                    .enableMultipleObjects()
                    .enableClassification()
                    .build()
            )
            faceDetector = FaceDetection.getClient(
                FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .enableTracking()
                    .build()
            )
            poseDetector = PoseDetection.getClient(
                PoseDetectorOptions.Builder()
                    .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
                    .build()
            )
            modelsInitialized = true
        } catch (t: Throwable) {
            modelInitFailed = true
            Log.e(TAG, "Failed to initialize ML Kit detectors", t)
            _results.value = AiFrameResult(
                modelHealthy = false,
                statusNote = "AI Init Error: ${t.localizedMessage}"
            )
        }
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        val nowMs = SystemClock.elapsedRealtime()
        val interval = performanceManager.getEffectiveAiIntervalMs()

        // Always compute quick Y-plane histogram if requested, even between ML ticks
        val shouldRunMl = trackingEnabled && !modelInitFailed &&
            (nowMs - lastAnalysisWallMs >= interval) && isBusy.compareAndSet(false, true)

        if (!shouldRunMl) {
            // Keep scene-metering data fresh even when automatic exposure feedback
            // is switched off. The one-tap Auto button still needs the latest frame.
            val (bins, advice) = computeYPlaneHistogramAndAdvice(imageProxy)
            val cur = _results.value
            _results.value = cur.copy(
                histogramBins = if (histogramEnabled) bins else cur.histogramBins,
                exposureAdvice = advice
            )
            imageProxy.close()
            return
        }

        lastAnalysisWallMs = nowMs
        ensureModels()
        val mediaImage = imageProxy.image
        if (mediaImage == null || modelInitFailed) {
            isBusy.set(false)
            imageProxy.close()
            return
        }

        val startNs = System.nanoTime()
        val rotation = imageProxy.imageInfo.rotationDegrees
        val rotatedW = if (rotation == 90 || rotation == 270) imageProxy.height else imageProxy.width
        val rotatedH = if (rotation == 90 || rotation == 270) imageProxy.width else imageProxy.height

        val (bins, advice) = computeYPlaneHistogramAndAdvice(imageProxy)

        val inputImage = InputImage.fromMediaImage(mediaImage, rotation)
        val objTask = objectDetector!!.process(inputImage)
        val faceTask = faceDetector!!.process(inputImage)
        val poseTask = poseDetector!!.process(inputImage)

        Tasks.whenAllComplete(objTask, faceTask, poseTask)
            .addOnCompleteListener {
                try {
                    val detections = ArrayList<DetectedSubject>(12)

                    if (faceTask.isSuccessful) {
                        for (face in faceTask.result.orEmpty()) {
                            detections += DetectedSubject(
                                trackingId = face.trackingId,
                                kind = SubjectKind.FACE,
                                label = "Face",
                                normalizedBox = toNormalizedRect(face.boundingBox, rotatedW, rotatedH, isFrontCamera),
                                confidence = 0.95f
                            )
                        }
                    }

                    // Full-body Person detection via Pose landmarks bounding box
                    if (poseTask.isSuccessful) {
                        val pose = poseTask.result
                        val landmarks = pose?.allPoseLandmarks.orEmpty()
                            .filter { it.inFrameLikelihood > 0.55f }
                        if (landmarks.size >= 4) {
                            var minX = Float.MAX_VALUE
                            var minY = Float.MAX_VALUE
                            var maxX = 0f
                            var maxY = 0f
                            for (lm in landmarks) {
                                minX = min(minX, lm.position.x)
                                minY = min(minY, lm.position.y)
                                maxX = max(maxX, lm.position.x)
                                maxY = max(maxY, lm.position.y)
                            }
                            val padX = (maxX - minX) * 0.14f
                            val padY = (maxY - minY) * 0.12f
                            val personRect = Rect(
                                (minX - padX).toInt().coerceAtLeast(0),
                                (minY - padY).toInt().coerceAtLeast(0),
                                (maxX + padX).toInt().coerceAtMost(rotatedW),
                                (maxY + padY).toInt().coerceAtMost(rotatedH)
                            )
                            val avgConf = landmarks.map { it.inFrameLikelihood }.average().toFloat()
                            detections += DetectedSubject(
                                trackingId = 10001, // Pose tracks single primary person cleanly
                                kind = SubjectKind.PERSON,
                                label = "Person",
                                normalizedBox = toNormalizedRect(personRect, rotatedW, rotatedH, isFrontCamera),
                                confidence = avgConf
                            )
                        }
                    }

                    if (objTask.isSuccessful) {
                        for (obj in objTask.result.orEmpty()) {
                            val topLabel = obj.labels.maxByOrNull { it.confidence }
                            val labelStr = topLabel?.text?.takeIf { it.isNotBlank() } ?: "Subject"
                            val conf = topLabel?.confidence ?: 0.7f
                            detections += DetectedSubject(
                                trackingId = obj.trackingId,
                                kind = SubjectKind.OBJECT,
                                label = labelStr,
                                normalizedBox = toNormalizedRect(obj.boundingBox, rotatedW, rotatedH, isFrontCamera),
                                confidence = conf
                            )
                        }
                    }

                    val (tracked, focusPt) = trackingEngine.updateFrame(detections, SystemClock.elapsedRealtime())
                    if (focusPt != null) {
                        onSubjectFocusRequested?.invoke(focusPt.first, focusPt.second)
                    }

                    val elapsedNs = System.nanoTime() - startNs
                    performanceManager.onAiInferenceCompleted(elapsedNs)
                    val elapsedMs = (elapsedNs / 1_000_000f * 10f).roundToInt() / 10f

                    _results.value = AiFrameResult(
                        subjects = tracked,
                        lockedSubject = tracked.firstOrNull { it.isLockedTarget },
                        histogramBins = bins,
                        exposureAdvice = advice,
                        inferenceTimeMs = elapsedMs,
                        modelHealthy = true,
                        statusNote = if (tracked.isEmpty()) "Scanning" else "${tracked.size} tracked"
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "AI post-process error", t)
                } finally {
                    isBusy.set(false)
                    imageProxy.close()
                }
            }
    }

    private fun toNormalizedRect(box: Rect, imgW: Int, imgH: Int, mirrorX: Boolean): NormRect {
        val w = imgW.coerceAtLeast(1).toFloat()
        val h = imgH.coerceAtLeast(1).toFloat()
        val l = (box.left / w).coerceIn(0f, 1f)
        val t = (box.top / h).coerceIn(0f, 1f)
        val r = (box.right / w).coerceIn(0f, 1f)
        val b = (box.bottom / h).coerceIn(0f, 1f)
        return if (mirrorX) {
            NormRect(1f - r, t, 1f - l, b)
        } else {
            NormRect(l, t, r, b)
        }
    }

    private fun computeYPlaneHistogramAndAdvice(proxy: ImageProxy): Pair<IntArray, SceneExposureAdvice> {
        val bins = IntArray(64)
        val plane = proxy.planes.firstOrNull() ?: return bins to SceneExposureAdvice()
        val buf = plane.buffer.duplicate()
        buf.rewind()
        val rowStride = plane.rowStride
        val w = proxy.width
        val h = proxy.height

        var totalSamples = 0
        var sumLuma = 0L
        var clippedHigh = 0
        var crushedLow = 0

        var y = 0
        while (y < h) {
            val rowOffset = y * rowStride
            var x = 0
            while (x < w) {
                val idx = rowOffset + x
                if (idx < buf.limit()) {
                    val luma = buf.get(idx).toInt() and 0xFF
                    bins[luma ushr 2]++
                    sumLuma += luma
                    totalSamples++
                    if (luma >= 245) clippedHigh++
                    if (luma <= 15) crushedLow++
                }
                x += 8
            }
            y += 8
        }

        val n = totalSamples.coerceAtLeast(1)
        val mean = sumLuma.toFloat() / (n * 255f)
        val highRatio = clippedHigh.toFloat() / n
        val lowRatio = crushedLow.toFloat() / n

        // Separate an absolute exposure target from the old step suggestion.
        // This avoids repeatedly adding the same correction on every analyzed frame.
        // The exact AE index is computed later using each lens's compensation step.
        val (evDelta, hint, evStops) = when {
            highRatio > 0.40f && mean > 0.56f ->
                Triple(-6, "Severe highlight clipping · protect highlights", -2.0f)
            highRatio > 0.28f && mean > 0.54f ->
                Triple(-5, "Strong highlight clipping · reduce exposure", -1.65f)
            highRatio > 0.17f && mean > 0.52f ->
                Triple(-4, "Highlights clipping · reduce exposure", -1.3f)
            highRatio > 0.09f && mean > 0.58f ->
                Triple(-3, "Bright highlights · reduce exposure", -0.9f)
            mean > 0.86f ->
                Triple(-5, "Very bright scene · reduce exposure", -1.65f)
            mean > 0.78f ->
                Triple(-4, "Bright scene · reduce exposure", -1.25f)
            mean > 0.70f ->
                Triple(-2, "Bright scene · slight exposure reduction", -0.7f)
            lowRatio > 0.42f && mean < 0.22f ->
                Triple(4, "Very dark scene · lift exposure", 1.25f)
            lowRatio > 0.27f && mean < 0.28f ->
                Triple(3, "Deep shadows · lift exposure", 0.9f)
            mean < 0.22f ->
                Triple(2, "Low-light scene · lift exposure", 0.65f)
            mean < 0.31f && highRatio < 0.04f ->
                Triple(1, "Dark scene · gentle exposure lift", 0.35f)
            else ->
                Triple(0, "Balanced exposure", 0f)
        }

        return bins to SceneExposureAdvice(
            meanLuma = mean,
            highlightClipRatio = highRatio,
            shadowCrushRatio = lowRatio,
            suggestedEvDelta = evDelta,
            hintLabel = hint,
            suggestedEvStops = evStops
        )
    }

    fun release() {
        runCatching { objectDetector?.close() }
        runCatching { faceDetector?.close() }
        runCatching { poseDetector?.close() }
        objectDetector = null
        faceDetector = null
        poseDetector = null
    }

    companion object {
        private const val TAG = "AIEngine"
    }
}
