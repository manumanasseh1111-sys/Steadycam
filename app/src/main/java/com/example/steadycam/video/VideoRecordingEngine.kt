package com.example.steadycam.video

import android.Manifest
import android.content.Context
import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.provider.MediaStore
import android.os.SystemClock
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import com.example.steadycam.core.PerformanceManager
import com.example.steadycam.core.RecordedVideoMetrics
import com.example.steadycam.gallery.MediaGalleryManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

enum class RecordingStatus {
    IDLE,
    RECORDING,
    PAUSED,
    FINALIZING
}

data class RecordingUiState(
    val status: RecordingStatus = RecordingStatus.IDLE,
    val durationMs: Long = 0L,
    val audioEnabled: Boolean = true,
    val resolutionLabel: String = "1080p",
    val fps: Int = 30,
    val bitrateMbps: Int = 35,
    val encoderName: String = "--"
)

/**
 * Hardware-accelerated MediaCodec (H.264/HEVC) + AAC AudioRecord + MediaMuxer
 * video recording engine receiving GL-stabilized & LUT-graded frames on its
 * input Surface with pause/resume support and A/V timestamp synchronization.
 */
class VideoRecordingEngine(
    private val context: Context,
    private val galleryManager: MediaGalleryManager,
    private val performanceManager: PerformanceManager
) {

    private val _state = MutableStateFlow(RecordingUiState())
    val state: StateFlow<RecordingUiState> = _state.asStateFlow()

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var tempOutputFile: File? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var hasAudioTrack = false
    private var muxerStarted = false

    private val muxerLock = Any()
    private val pendingSamples = mutableListOf<PendingMuxSample>()

    private val isRecordingFlag = AtomicBoolean(false)
    private val isPausedFlag = AtomicBoolean(false)

    @Volatile
    private var baseVideoTsNs: Long = -1L

    @Volatile
    private var pausedGapStartNs: Long = -1L

    @Volatile
    private var accumulatedPausedNs: Long = 0L

    @Volatile
    private var activeSegmentStartWallMs: Long = 0L

    @Volatile
    private var accumulatedDurationMs: Long = 0L

    private var audioThread: Thread? = null

    // Direct CameraX recording is used for native high-frame-rate capture.
    @Volatile
    private var cameraXRecording: Recording? = null

    @Volatile
    private var cameraXStopCallback: ((Result<Uri?>) -> Unit)? = null

    @Volatile
    private var cameraXErrorCallback: ((Throwable) -> Unit)? = null

    @Volatile
    var lastOutputVerification: RecordedVideoMetrics? = null
        private set

    @Volatile
    private var activeRequestedFps: Int = 30

    private data class PendingMuxSample(
        val isVideo: Boolean,
        val data: ByteArray,
        val info: MediaCodec.BufferInfo
    )

    fun startRecording(
        width: Int,
        height: Int,
        fps: Int,
        bitrateMbps: Int,
        useHevc: Boolean,
        wantAudio: Boolean,
        orientationHintDeg: Int,
        onSurfaceReady: (Surface) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        if (isRecordingFlag.get()) return
        lastOutputVerification = null
        activeRequestedFps = fps
        try {
            val safeW = (width / 2) * 2
            val safeH = (height / 2) * 2
            val bitrateBps = bitrateMbps * 1_000_000

            val hasMicPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            hasAudioTrack = wantAudio && hasMicPerm

            val outFile = File(context.cacheDir, "steadycam_rec_${System.currentTimeMillis()}.mp4")
            tempOutputFile = outFile

            val requestedMime = if (useHevc) {
                MediaFormat.MIMETYPE_VIDEO_HEVC
            } else {
                MediaFormat.MIMETYPE_VIDEO_AVC
            }
            val configuredEncoder = try {
                createHardwareVideoEncoder(
                    mime = requestedMime,
                    width = safeW,
                    height = safeH,
                    fps = fps,
                    requestedBitrateBps = bitrateBps
                )
            } catch (primaryError: Throwable) {
                if (requestedMime != MediaFormat.MIMETYPE_VIDEO_HEVC) throw primaryError

                // Some vendor HEVC encoders advertise a mode but reject the
                // actual surface configuration. Fall back to hardware AVC
                // rather than making the camera unable to record at all.
                Log.w(TAG, "HEVC encoder configuration failed; retrying hardware AVC", primaryError)
                try {
                    createHardwareVideoEncoder(
                        mime = MediaFormat.MIMETYPE_VIDEO_AVC,
                        width = safeW,
                        height = safeH,
                        fps = fps,
                        requestedBitrateBps = bitrateBps
                    )
                } catch (avcError: Throwable) {
                    avcError.addSuppressed(primaryError)
                    throw avcError
                }
            }
            val vEncoder = configuredEncoder.codec
            val effectiveBitrateBps = configuredEncoder.bitrateBps

            // Register ownership before creating/starting the input surface so
            // cleanup can release the codec if either operation fails.
            videoEncoder = vEncoder
            val surface = vEncoder.createInputSurface()
            inputSurface = surface
            vEncoder.start()

            val m = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint(orientationHintDeg)
            muxer = m

            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            pendingSamples.clear()

            baseVideoTsNs = -1L
            pausedGapStartNs = -1L
            accumulatedPausedNs = 0L
            accumulatedDurationMs = 0L
            activeSegmentStartWallMs = SystemClock.elapsedRealtime()

            // Mark the video pipeline active before starting the audio worker.
            // Otherwise the worker can run immediately, see isRecordingFlag=false,
            // exit, and leave the muxer waiting for an audio format forever.
            isPausedFlag.set(false)
            isRecordingFlag.set(true)
            if (hasAudioTrack) {
                runCatching { setupAndStartAudio() }
                    .onFailure { audioError ->
                        Log.w(TAG, "Audio setup failed; continuing with video-only recording.", audioError)
                        releaseAudioResources()
                        hasAudioTrack = false
                    }
            }

            performanceManager.resetRecordingCounters()
            performanceManager.setVideoStreamInfo(
                "${safeW}x${safeH}@${fps} (${configuredEncoder.codecName})",
                effectiveBitrateBps
            )

            _state.value = RecordingUiState(
                status = RecordingStatus.RECORDING,
                durationMs = 0L,
                audioEnabled = hasAudioTrack,
                resolutionLabel = if (safeW >= 3840 || safeH >= 3840) "4K" else "${minOf(safeW, safeH)}p",
                fps = fps,
                bitrateMbps = (effectiveBitrateBps / 1_000_000f).toInt(),
                encoderName = configuredEncoder.codecName
            )

            onSurfaceReady(surface)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start recording", t)
            isRecordingFlag.set(false)
            isPausedFlag.set(false)
            cleanupResources()
            _state.value = RecordingUiState(status = RecordingStatus.IDLE)
            onError(t)
        }
    }

    /**
     * Records directly from the camera's CameraX VideoCapture use case. This
     * bypasses the GL preview encoder so true 60fps frames are not limited by
     * the extra preview readback/render stage.
     */
    fun startCameraXRecording(
        videoCapture: VideoCapture<Recorder>,
        requestedFps: Int,
        requestedResolution: String,
        bitrateMbps: Int,
        wantAudio: Boolean,
        onError: (Throwable) -> Unit
    ) {
        if (isRecordingFlag.get()) return
        lastOutputVerification = null
        activeRequestedFps = requestedFps
        cameraXErrorCallback = onError

        try {
            val hasMicPermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val audioEnabled = wantAudio && hasMicPermission

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "SC_VID_${System.currentTimeMillis()}.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SteadyCamPro")
                }
            }
            val outputOptions = MediaStoreOutputOptions.Builder(
                context.contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(values).build()

            var pendingRecording = videoCapture.output.prepareRecording(context, outputOptions)
            if (audioEnabled) {
                pendingRecording = pendingRecording.withAudioEnabled()
            }

            isPausedFlag.set(false)
            isRecordingFlag.set(true)
            performanceManager.resetRecordingCounters()
            _state.value = RecordingUiState(
                status = RecordingStatus.RECORDING,
                durationMs = 0L,
                audioEnabled = audioEnabled,
                resolutionLabel = requestedResolution,
                fps = requestedFps,
                bitrateMbps = bitrateMbps,
                encoderName = "CameraX native recorder"
            )
            performanceManager.setVideoStreamInfo(
                "CameraX ${requestedResolution}@${requestedFps}",
                bitrateMbps * 1_000_000
            )

            cameraXRecording = pendingRecording.start(
                ContextCompat.getMainExecutor(context)
            ) { event ->
                when (event) {
                    is VideoRecordEvent.Status -> {
                        val durationMs = event.recordingStats.recordedDurationNanos / 1_000_000L
                        _state.value = _state.value.copy(
                            durationMs = durationMs,
                            status = if (isPausedFlag.get()) RecordingStatus.PAUSED
                            else RecordingStatus.RECORDING
                        )
                    }

                    is VideoRecordEvent.Finalize -> {
                        val outputUri = event.outputResults.outputUri
                        val result = if (
                            event.error == VideoRecordEvent.Finalize.ERROR_NONE &&
                            outputUri != Uri.EMPTY
                        ) {
                            lastOutputVerification = inspectVideoOutput(outputUri, activeRequestedFps)
                            lastOutputVerification?.let { report ->
                                Log.i(
                                    TAG,
                                    "CameraX video verified: ${report.width}x${report.height}, " +
                                        "frames=${report.frameCount}, averageFps=${report.averageFrameRate}"
                                )
                            } ?: Log.w(TAG, "CameraX video metadata could not be verified")
                            Result.success(outputUri)
                        } else {
                            val detail = event.cause?.localizedMessage
                                ?: "CameraX recorder error ${event.error}"
                            Result.failure(IllegalStateException(detail, event.cause))
                        }

                        cameraXRecording = null
                        isRecordingFlag.set(false)
                        isPausedFlag.set(false)
                        _state.value = RecordingUiState(status = RecordingStatus.IDLE)
                        val stopCallback = cameraXStopCallback
                        cameraXStopCallback = null
                        if (stopCallback != null) {
                            stopCallback.invoke(result)
                        } else {
                            result.exceptionOrNull()?.let { cameraXErrorCallback?.invoke(it) }
                        }
                        cameraXErrorCallback = null
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start CameraX direct recording", t)
            cameraXRecording = null
            cameraXStopCallback = null
            cameraXErrorCallback = null
            isRecordingFlag.set(false)
            isPausedFlag.set(false)
            _state.value = RecordingUiState(status = RecordingStatus.IDLE)
            onError(t)
        }
    }

    /**
     * Bridges a recording owned by Camera2 + MediaRecorder into the existing
     * recording state flow, timer, HUD, and output-verification UI.
     */
    fun markExternalRecordingStarted(
        width: Int,
        height: Int,
        fps: Int,
        bitrateMbps: Int,
        audioEnabled: Boolean,
        encoderName: String
    ) {
        if (isRecordingFlag.get()) return
        lastOutputVerification = null
        activeRequestedFps = fps
        isPausedFlag.set(false)
        isRecordingFlag.set(true)
        accumulatedDurationMs = 0L
        activeSegmentStartWallMs = SystemClock.elapsedRealtime()
        performanceManager.resetRecordingCounters()
        performanceManager.setVideoStreamInfo(
            "${width}x${height}@${fps} (${encoderName})",
            bitrateMbps * 1_000_000
        )
        _state.value = RecordingUiState(
            status = RecordingStatus.RECORDING,
            durationMs = 0L,
            audioEnabled = audioEnabled,
            resolutionLabel = if (maxOf(width, height) >= 3840) {
                "4K UHD"
            } else {
                "${minOf(width, height)}p"
            },
            fps = fps,
            bitrateMbps = bitrateMbps,
            encoderName = encoderName
        )
    }

    fun markExternalRecordingFinalizing() {
        if (!isRecordingFlag.get()) return
        isRecordingFlag.set(false)
        isPausedFlag.set(false)
        _state.value = _state.value.copy(status = RecordingStatus.FINALIZING)
    }

    fun completeExternalRecording(
        result: Result<Uri?>,
        onSaved: (Result<Uri?>) -> Unit
    ) {
        lastOutputVerification = result.getOrNull()?.let { uri ->
            inspectVideoOutput(uri, activeRequestedFps)
        }
        isRecordingFlag.set(false)
        isPausedFlag.set(false)
        _state.value = RecordingUiState(status = RecordingStatus.IDLE)
        onSaved(result)
    }

    private fun inspectVideoOutput(
        uri: Uri,
        requestedFps: Int
    ): RecordedVideoMetrics? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index)
                    .getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: return null

            val format = extractor.getTrackFormat(videoTrack)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            extractor.selectTrack(videoTrack)

            var frameCount = 0L
            var firstPtsUs = -1L
            var lastPtsUs = -1L
            while (true) {
                val ptsUs = extractor.sampleTime
                if (ptsUs < 0L) break
                if (firstPtsUs < 0L) firstPtsUs = ptsUs
                lastPtsUs = ptsUs
                frameCount += 1L
                if (!extractor.advance()) break
            }

            if (frameCount < 2L || firstPtsUs < 0L || lastPtsUs <= firstPtsUs) {
                null
            } else {
                RecordedVideoMetrics(
                    width = width,
                    height = height,
                    frameCount = frameCount,
                    firstPresentationTimeUs = firstPtsUs,
                    lastPresentationTimeUs = lastPtsUs,
                    requestedFps = requestedFps
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to verify finalized CameraX MP4 metadata", t)
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private data class ConfiguredVideoEncoder(
        val codec: MediaCodec,
        val codecName: String,
        val bitrateBps: Int
    )

    private fun isHardwareEncoder(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            val name = info.name.lowercase()
            !name.startsWith("omx.google.") &&
                !name.startsWith("c2.android.") &&
                !name.contains("software")
        }
    }

    private data class HardwareVideoEncoderCandidate(
        val info: MediaCodecInfo,
        val codecCapabilities: MediaCodecInfo.CodecCapabilities,
        val videoCapabilities: MediaCodecInfo.VideoCapabilities
    )

    private fun createHardwareVideoEncoder(
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
        requestedBitrateBps: Int
    ): ConfiguredVideoEncoder {
        // Build an explicitly typed candidate list. Avoid chained Sequence
        // destructuring here: Kotlin can infer the iterator as both
        // Enumeration and Iterable when Android platform types are involved.
        val candidates = mutableListOf<HardwareVideoEncoderCandidate>()
        val codecInfos: Array<MediaCodecInfo> =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos

        for (info: MediaCodecInfo in codecInfos) {
            if (!info.isEncoder || !isHardwareEncoder(info)) continue

            var mimeSupported = false
            for (supportedType: String in info.supportedTypes) {
                if (supportedType.equals(mime, ignoreCase = true)) {
                    mimeSupported = true
                    break
                }
            }
            if (!mimeSupported) continue

            val codecCaps: MediaCodecInfo.CodecCapabilities = try {
                info.getCapabilitiesForType(mime)
            } catch (_: Throwable) {
                continue
            }

            if (!codecCaps.colorFormats.contains(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
            ) {
                continue
            }

            // Android exposes this capability as nullable on some API levels.
            // Ignore codecs whose video capabilities are absent instead of
            // force-unwrapping a platform type.
            val videoCaps: MediaCodecInfo.VideoCapabilities =
                codecCaps.videoCapabilities ?: continue
            val supportsRequestedMode = runCatching {
                videoCaps.areSizeAndRateSupported(width, height, fps.toDouble()) ||
                    videoCaps.areSizeAndRateSupported(height, width, fps.toDouble())
            }.getOrDefault(false)

            if (supportsRequestedMode) {
                candidates.add(
                    HardwareVideoEncoderCandidate(
                        info = info,
                        codecCapabilities = codecCaps,
                        videoCapabilities = videoCaps
                    )
                )
            }
        }

        candidates.sortBy { candidate -> candidate.info.name }

        if (candidates.isEmpty()) {
            throw IllegalArgumentException(
                "No hardware $mime encoder advertises ${width}x${height} at $fps FPS. " +
                    "Try a lower resolution/frame rate or the other codec."
            )
        }

        val pixels = width.toLong() * height.toLong()
        val is4k = pixels >= 3840L * 2160L
        val is1080p = pixels >= 1920L * 1080L
        val isHevc = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
        val recommendedBitrateMbps = when {
            is4k && fps >= 60 -> if (isHevc) 60 else 85
            is4k -> if (isHevc) 40 else 55
            is1080p && fps >= 60 -> if (isHevc) 24 else 35
            is1080p -> if (isHevc) 16 else 24
            fps >= 60 -> if (isHevc) 14 else 20
            else -> if (isHevc) 10 else 14
        }
        val desiredBitrateBps = maxOf(
            requestedBitrateBps,
            recommendedBitrateMbps * 1_000_000
        )

        val failures = mutableListOf<String>()
        for (candidate: HardwareVideoEncoderCandidate in candidates) {
            val info: MediaCodecInfo = candidate.info
            val codecCaps: MediaCodecInfo.CodecCapabilities = candidate.codecCapabilities
            val encoderCaps: MediaCodecInfo.EncoderCapabilities? =
                codecCaps.encoderCapabilities
            val videoCaps: MediaCodecInfo.VideoCapabilities =
                candidate.videoCapabilities

            val bitrateRange = videoCaps.bitrateRange
            val effectiveBitrate = desiredBitrateBps.coerceIn(
                bitrateRange.lower,
                bitrateRange.upper
            )

            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

                // This GL camera pipeline produces standard SDR RGB frames.
                // Tag the resulting MP4 explicitly as BT.709 SDR instead of
                // allowing encoders to inherit an SD-era/default colour matrix.
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)

                // Request AVC High when this exact hardware encoder advertises it.
                // Fall back to Main/Baseline rather than forcing an unsupported profile.
                if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                    val supportedProfiles = codecCaps.profileLevels
                        .map { it.profile }
                        .toSet()
                    val avcProfile = when {
                        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh in supportedProfiles ->
                            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                        MediaCodecInfo.CodecProfileLevel.AVCProfileMain in supportedProfiles ->
                            MediaCodecInfo.CodecProfileLevel.AVCProfileMain
                        MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline in supportedProfiles ->
                            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                        else -> null
                    }
                    avcProfile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
                }

                // Prefer VBR when the hardware encoder supports it. At the
                // same average bitrate, VBR can spend more bits on complex motion
                // and fine detail instead of wasting them on easy/static frames.
                val bitrateMode = when {
                    encoderCaps?.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    ) == true -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    encoderCaps?.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    ) == true -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    else -> null
                }
                bitrateMode?.let {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, it)
                }
                // Mark this surface encoder as a real-time camera workload.
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }

            val codec: MediaCodec = try {
                MediaCodec.createByCodecName(info.name)
            } catch (t: Throwable) {
                failures.add("${info.name}: ${t.message}")
                continue
            }

            try {
                codec.configure(
                    format,
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
                return ConfiguredVideoEncoder(
                    codec = codec,
                    codecName = info.name,
                    bitrateBps = effectiveBitrate
                )
            } catch (t: Throwable) {
                failures.add("${info.name}: ${t.message}")
                runCatching { codec.release() }
            }
        }

        // Retry with a minimal surface-input format. A number of OEM codec
        // implementations report support but reject optional profile, BT.709,
        // bitrate-mode or real-time priority keys during configure(). Those
        // optional keys are quality hints, not requirements for a valid MP4.
        for (candidate: HardwareVideoEncoderCandidate in candidates) {
            val info = candidate.info
            val bitrateRange = candidate.videoCapabilities.bitrateRange
            val recommendedBps = recommendedBitrateMbps * 1_000_000
            val fallbackBitrates = listOf(
                desiredBitrateBps,
                recommendedBps,
                (recommendedBps * 3L / 4L).toInt(),
                (recommendedBps / 2)
            ).map { it.coerceIn(bitrateRange.lower, bitrateRange.upper) }
                .distinct()

            for (fallbackBitrate in fallbackBitrates) {
                val codec = try {
                    MediaCodec.createByCodecName(info.name)
                } catch (t: Throwable) {
                    failures.add("${info.name} basic create: ${t.message}")
                    break
                }

                val basicFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, fallbackBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                try {
                    codec.configure(
                        basicFormat,
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                    Log.w(
                        TAG,
                        "Using compatibility encoder format: codec=${info.name}, " +
                            "mime=$mime, size=${width}x${height}, fps=$fps, " +
                            "bitrate=${fallbackBitrate / 1_000_000f}Mbps"
                    )
                    return ConfiguredVideoEncoder(
                        codec = codec,
                        codecName = info.name,
                        bitrateBps = fallbackBitrate
                    )
                } catch (t: Throwable) {
                    failures.add(
                        "${info.name} basic @${fallbackBitrate / 1_000_000}Mbps: ${t.message}"
                    )
                    runCatching { codec.release() }
                }
            }
        }

        throw IllegalStateException(
            "Hardware encoder candidates were found, but none could configure " +
                "${width}x${height} at $fps FPS. " +
                failures.joinToString(" | ")
        )
    }

    private fun setupAndStartAudio() {
        // Audio permission can be revoked after startRecording() checked it.
        // Recheck here, immediately before constructing AudioRecord.
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            hasAudioTrack = false
            Log.i(TAG, "Microphone permission is unavailable; recording video without audio.")
            return
        }

        val sampleRate = 48000
        val channelCount = 1
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (securityException: SecurityException) {
            hasAudioTrack = false
            Log.w(TAG, "Microphone permission changed before audio capture could start.", securityException)
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            hasAudioTrack = false
            return
        }

        // Keep ownership as soon as each resource is created so a later
        // codec/configuration failure can still release the partial setup.
        audioRecord = record

        val audioFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRate,
            channelCount
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
        }

        val aEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        audioEncoder = aEncoder
        aEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aEncoder.start()

        record.startRecording()

        audioThread = Thread({
            runAudioLoop(record, aEncoder, sampleRate, minBuf)
        }, "SteadyCam-Audio").apply { start() }
    }

    private fun runAudioLoop(
        record: AudioRecord,
        encoder: MediaCodec,
        sampleRate: Int,
        chunkSize: Int
    ) {
        val pcmBuffer = ByteArray(chunkSize)
        var totalFramesWritten = 0L
        val bufferInfo = MediaCodec.BufferInfo()

        while (isRecordingFlag.get()) {
            if (isPausedFlag.get()) {
                // Drain AudioRecord lightly to prevent hardware overflow while paused without encoding
                record.read(pcmBuffer, 0, pcmBuffer.size)
                Thread.sleep(10)
                continue
            }

            val bytesRead = record.read(pcmBuffer, 0, pcmBuffer.size)
            if (bytesRead > 0) {
                val inputIdx = encoder.dequeueInputBuffer(10_000)
                if (inputIdx >= 0) {
                    val inBuf = encoder.getInputBuffer(inputIdx)
                    inBuf?.clear()
                    inBuf?.put(pcmBuffer, 0, bytesRead)
                    val ptsUs = (totalFramesWritten * 1_000_000L) / sampleRate
                    totalFramesWritten += bytesRead / 2L // 16-bit mono = 2 bytes per sample
                    encoder.queueInputBuffer(inputIdx, 0, bytesRead, ptsUs, 0)
                }
            }
            drainAudioEncoder(encoder, bufferInfo, endOfStream = false)
        }

        // Signal audio EOS
        val eosIdx = runCatching { encoder.dequeueInputBuffer(10_000) }.getOrDefault(-1)
        if (eosIdx >= 0) {
            val ptsUs = (totalFramesWritten * 1_000_000L) / sampleRate
            encoder.queueInputBuffer(eosIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        drainAudioEncoder(encoder, bufferInfo, endOfStream = true)
    }

    fun shouldEncodeFrame(): Boolean {
        return cameraXRecording == null && isRecordingFlag.get() && !isPausedFlag.get()
    }

    fun mapFramePresentationTimeNs(rawFrameTsNs: Long): Long {
        if (baseVideoTsNs < 0L) {
            baseVideoTsNs = rawFrameTsNs
        }
        if (pausedGapStartNs > 0L) {
            accumulatedPausedNs += (rawFrameTsNs - pausedGapStartNs).coerceAtLeast(0L)
            pausedGapStartNs = -1L
        }
        return (rawFrameTsNs - baseVideoTsNs - accumulatedPausedNs).coerceAtLeast(0L)
    }

    /**
     * Called on the GL thread right after swapBuffers() on the encoder surface.
     */
    fun drainEncoderFrame() {
        val encoder = videoEncoder ?: return
        drainVideoEncoder(encoder, endOfStream = false)
    }

    fun pauseRecording() {
        if (!isRecordingFlag.get() || isPausedFlag.get()) return
        cameraXRecording?.let { recording ->
            recording.pause()
            isPausedFlag.set(true)
            _state.value = _state.value.copy(status = RecordingStatus.PAUSED)
            return
        }
        isPausedFlag.set(true)
        pausedGapStartNs = SystemClock.elapsedRealtimeNanos()
        accumulatedDurationMs += (SystemClock.elapsedRealtime() - activeSegmentStartWallMs).coerceAtLeast(0L)
        _state.value = _state.value.copy(
            status = RecordingStatus.PAUSED,
            durationMs = accumulatedDurationMs
        )
    }

    fun resumeRecording() {
        if (!isRecordingFlag.get() || !isPausedFlag.get()) return
        cameraXRecording?.let { recording ->
            recording.resume()
            isPausedFlag.set(false)
            _state.value = _state.value.copy(status = RecordingStatus.RECORDING)
            return
        }
        activeSegmentStartWallMs = SystemClock.elapsedRealtime()
        isPausedFlag.set(false)
        _state.value = _state.value.copy(status = RecordingStatus.RECORDING)
    }

    fun updateDurationTick() {
        if (cameraXRecording != null) return
        if (!isRecordingFlag.get() || isPausedFlag.get()) return
        val total = accumulatedDurationMs + (SystemClock.elapsedRealtime() - activeSegmentStartWallMs)
        _state.value = _state.value.copy(durationMs = total)
    }

    fun stopRecording(
        detachSurfaceCallback: () -> Unit,
        onSaved: (Result<Uri?>) -> Unit
    ) {
        val directRecording = cameraXRecording
        if (directRecording != null) {
            if (!isRecordingFlag.compareAndSet(true, false)) return
            isPausedFlag.set(false)
            _state.value = _state.value.copy(status = RecordingStatus.FINALIZING)
            cameraXStopCallback = onSaved
            detachSurfaceCallback()
            directRecording.stop()
            return
        }

        if (!isRecordingFlag.compareAndSet(true, false)) return
        isPausedFlag.set(false)
        _state.value = _state.value.copy(status = RecordingStatus.FINALIZING)

        // Detach GL surface first so no new frames hit the encoder while draining EOS
        detachSurfaceCallback()

        Thread({
            var savedUri: Uri? = null
            var failure: Throwable? = null
            try {
                audioThread?.join(1500)
                videoEncoder?.let { ve ->
                    runCatching { ve.signalEndOfInputStream() }
                    drainVideoEncoder(ve, endOfStream = true)
                }
                synchronized(muxerLock) {
                    check(muxerStarted && videoTrackIndex >= 0) {
                        "No video frames reached the MP4 muxer. Check the camera preview and encoder surface."
                    }
                    muxer?.stop()
                    muxer?.release()
                    muxer = null
                    muxerStarted = false
                }

                val temp = tempOutputFile
                    ?.takeIf { it.exists() && it.length() > 1024L }
                    ?: error("The recorder produced an empty MP4. No video frames were encoded.")
                lastOutputVerification = inspectVideoOutput(temp, activeRequestedFps)
                lastOutputVerification?.let { report ->
                    Log.i(
                        TAG,
                        "Saved video verified: ${report.width}x${report.height}, " +
                            "frames=${report.frameCount}, averageFps=${report.averageFrameRate}"
                    )
                } ?: Log.w(TAG, "Saved video metadata could not be verified")
                savedUri = galleryManager.saveVideoFile(
                    sourceFile = temp,
                    displayName = "SC_VID_${System.currentTimeMillis()}.mp4"
                ) ?: error("The MP4 was encoded but could not be copied into the gallery.")
            } catch (t: Throwable) {
                Log.e(TAG, "Error stopping recording", t)
                failure = t
            } finally {
                cleanupResources()
                _state.value = RecordingUiState(status = RecordingStatus.IDLE)
                if (failure != null) {
                    onSaved(Result.failure(failure))
                } else {
                    onSaved(Result.success(savedUri))
                }
            }
        }, "SteadyCam-MuxerFinalize").start()
    }

    private fun drainVideoEncoder(encoder: MediaCodec, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var loops = 0
        while (loops++ < 32) {
            val outIdx = encoder.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (videoTrackIndex < 0) {
                            videoTrackIndex = muxer?.addTrack(encoder.outputFormat) ?: -1
                            maybeStartMuxerLocked()
                        }
                    }
                }
                outIdx >= 0 -> {
                    val buf = encoder.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        writeSampleSynchronized(isVideo = true, buf = buf, info = info)
                        performanceManager.onRecordingFrameEncoded()
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun drainAudioEncoder(encoder: MediaCodec, info: MediaCodec.BufferInfo, endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var loops = 0
        while (loops++ < 24) {
            val outIdx = encoder.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (audioTrackIndex < 0) {
                            audioTrackIndex = muxer?.addTrack(encoder.outputFormat) ?: -1
                            maybeStartMuxerLocked()
                        }
                    }
                }
                outIdx >= 0 -> {
                    val buf = encoder.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        writeSampleSynchronized(isVideo = false, buf = buf, info = info)
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun maybeStartMuxerLocked() {
        val ready = videoTrackIndex >= 0 && (!hasAudioTrack || audioTrackIndex >= 0)
        if (ready && !muxerStarted) {
            muxer?.start()
            muxerStarted = true
            for (sample in pendingSamples) {
                val trackIdx = if (sample.isVideo) videoTrackIndex else audioTrackIndex
                if (trackIdx >= 0) {
                    muxer?.writeSampleData(trackIdx, ByteBuffer.wrap(sample.data), sample.info)
                }
            }
            pendingSamples.clear()
        }
    }

    private fun writeSampleSynchronized(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            if (!muxerStarted) {
                if (pendingSamples.size < 180) {
                    val copy = ByteArray(info.size)
                    buf.get(copy)
                    val infoCopy = MediaCodec.BufferInfo().apply {
                        set(0, info.size, info.presentationTimeUs, info.flags)
                    }
                    pendingSamples.add(PendingMuxSample(isVideo, copy, infoCopy))
                }
                return
            }
            val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
            if (trackIdx >= 0) {
                muxer?.writeSampleData(trackIdx, buf, info)
            }
        }
    }

    /**
     * Reads the finalized MP4 sample table. The encoder's requested frame-rate
     * setting is not used as proof; the saved video timestamps determine the result.
     */
    private fun inspectVideoOutput(
        file: File,
        requestedFps: Int
    ): RecordedVideoMetrics? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index)
                    .getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: return null

            val format = extractor.getTrackFormat(videoTrack)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            extractor.selectTrack(videoTrack)

            var frameCount = 0L
            var firstPtsUs = -1L
            var lastPtsUs = -1L
            while (true) {
                val ptsUs = extractor.sampleTime
                if (ptsUs < 0L) break
                if (firstPtsUs < 0L) firstPtsUs = ptsUs
                lastPtsUs = ptsUs
                frameCount += 1L
                if (!extractor.advance()) break
            }

            if (frameCount < 2L || firstPtsUs < 0L || lastPtsUs <= firstPtsUs) {
                null
            } else {
                RecordedVideoMetrics(
                    width = width,
                    height = height,
                    frameCount = frameCount,
                    firstPresentationTimeUs = firstPtsUs,
                    lastPresentationTimeUs = lastPtsUs,
                    requestedFps = requestedFps
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to verify finalized MP4 metadata", t)
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun releaseAudioResources() {
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null

        audioThread = null
    }

    private fun cleanupResources() {
        isRecordingFlag.set(false)
        isPausedFlag.set(false)
        releaseAudioResources()

        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        synchronized(muxerLock) {
            if (muxer != null) {
                if (muxerStarted) runCatching { muxer?.stop() }
                runCatching { muxer?.release() }
                muxer = null
            }
            muxerStarted = false
            pendingSamples.clear()
        }

        tempOutputFile?.delete()
        tempOutputFile = null
    }

    companion object {
        private const val TAG = "VideoRecordingEngine"
    }
}