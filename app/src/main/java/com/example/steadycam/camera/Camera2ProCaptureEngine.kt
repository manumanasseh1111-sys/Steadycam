package com.example.steadycam.camera

import android.annotation.SuppressLint
import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.example.steadycam.gallery.MediaGalleryManager
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

data class NativeJpegCapture(val uri: Uri, val width: Int, val height: Int)

data class Native48MpCaptureConfig(
    val cameraId: String,
    val size: Size,
    val maximumResolutionPixelMode: Boolean
)

/**
 * Direct Camera2 paths for 48MP JPEG and 60fps video.
 * CameraX remains responsible for normal photos and 30fps video.
 */
class Camera2ProCaptureEngine(
    context: Context,
    private val galleryManager: MediaGalleryManager
) {
    private val appContext = context.applicationContext
    private val cameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private val busy = AtomicBoolean(false)
    private val videoStartFailureSent = AtomicBoolean(false)
    private val videoStopRequested = AtomicBoolean(false)

    @Volatile private var workerThread: HandlerThread? = null
    @Volatile private var workerHandler: Handler? = null
    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var captureSession: CameraCaptureSession? = null
    @Volatile private var imageReader: ImageReader? = null
    @Volatile private var mediaRecorder: MediaRecorder? = null
    @Volatile private var outputDescriptor: android.os.ParcelFileDescriptor? = null
    @Volatile private var pendingVideoUri: Uri? = null
    @Volatile private var temporaryVideoFile: File? = null
    @Volatile private var videoRecording = false
    @Volatile private var videoPaused = false

    val isRecording: Boolean get() = videoRecording
    val isPaused: Boolean get() = videoPaused

    @SuppressLint("MissingPermission")
    fun capture48Mp(
        cameraId: String,
        outputSize: Size,
        maximumResolutionPixelMode: Boolean,
        jpegOrientationDegrees: Int,
        onComplete: (Result<NativeJpegCapture>) -> Unit
    ) {
        if (!busy.compareAndSet(false, true)) {
            onComplete(Result.failure(IllegalStateException("Camera is busy with another native capture.")))
            return
        }

        val finished = AtomicBoolean(false)
        val handler = startWorker("SteadyCam-Camera2-Photo")

        fun finish(result: Result<NativeJpegCapture>) {
            if (!finished.compareAndSet(false, true)) return
            closeCameraResources()
            closeWorker()
            busy.set(false)
            mainExecutor.execute { onComplete(result) }
        }

        try {
            if (!hasCameraPermission()) {
                finish(Result.failure(SecurityException("Camera permission is not granted.")))
                return
            }

            val requestedPixels = outputSize.width.toLong() * outputSize.height.toLong()
            if (requestedPixels < MIN_48MP_PIXELS) {
                finish(Result.failure(IllegalArgumentException(
                    "The selected Camera2 JPEG stream is not a 48 MP output."
                )))
                return
            }
            if (maximumResolutionPixelMode && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                finish(Result.failure(UnsupportedOperationException(
                    "Maximum-resolution sensor pixel mode requires Android 12 or newer."
                )))
                return
            }

            val reader = ImageReader.newInstance(
                outputSize.width, outputSize.height, ImageFormat.JPEG, 2
            )
            imageReader = reader
            reader.setOnImageAvailableListener({ source ->
                val image = runCatching { source.acquireNextImage() }.getOrNull()
                    ?: return@setOnImageAvailableListener
                val result: Result<NativeJpegCapture> = try {
                    val width = image.width
                    val height = image.height
                    val buffer = image.planes.firstOrNull()?.buffer
                        ?: error("Camera returned an empty JPEG image.")
                    val jpegBytes = ByteArray(buffer.remaining())
                    buffer.get(jpegBytes)

                    val actualPixels = width.toLong() * height.toLong()
                    if (actualPixels < MIN_48MP_PIXELS) {
                        error(
                            "Camera HAL returned ${width}x${height} " +
                                "(${actualPixels / 1_000_000.0} MP), not a 48 MP frame."
                        )
                    }

                    val timestamp = System.currentTimeMillis()
                    val uri = galleryManager.savePhotoJpegBytes(
                        jpegBytes = jpegBytes,
                        displayName = "SC_ORIG_$timestamp.jpg",
                        orientationDegrees = normalizeOrientation(jpegOrientationDegrees)
                    ) ?: error("Unable to save the full-resolution JPEG to the gallery.")
                    Result.success(NativeJpegCapture(uri, width, height))
                } catch (t: Throwable) {
                    Log.e(TAG, "Native 48MP JPEG read/save failed", t)
                    Result.failure(t)
                } finally {
                    image.close()
                }
                finish(result)
            }, handler)

            handler.postDelayed({
                finish(Result.failure(
                    TimeoutException("Camera2 did not return a full-resolution JPEG within 15 seconds.")
                ))
            }, CAPTURE_START_TIMEOUT_MS)

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (finished.get()) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    try {
                        createStillCaptureSession(
                            device = device,
                            surface = reader.surface,
                            maximumResolutionPixelMode = maximumResolutionPixelMode,
                            handler = handler,
                            callback = object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    if (finished.get()) {
                                        session.close()
                                        return
                                    }
                                    captureSession = session
                                    try {
                                        val characteristics =
                                            cameraManager.getCameraCharacteristics(cameraId)
                                        val request = device.createCaptureRequest(
                                            CameraDevice.TEMPLATE_STILL_CAPTURE
                                        ).apply {
                                            addTarget(reader.surface)
                                            set(
                                                CaptureRequest.CONTROL_CAPTURE_INTENT,
                                                CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
                                            )
                                            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                                            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                                            set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                                            set(
                                                CaptureRequest.JPEG_ORIENTATION,
                                                normalizeOrientation(jpegOrientationDegrees)
                                            )

                                            if (maximumResolutionPixelMode &&
                                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                                            ) {
                                                set(
                                                    CaptureRequest.SENSOR_PIXEL_MODE,
                                                    CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
                                                )
                                            }

                                            val afModes = characteristics.get(
                                                CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
                                            ) ?: intArrayOf()
                                            if (afModes.contains(
                                                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                                )
                                            ) {
                                                set(
                                                    CaptureRequest.CONTROL_AF_MODE,
                                                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                                )
                                            }

                                            val antibanding = characteristics.get(
                                                CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES
                                            ) ?: intArrayOf()
                                            if (antibanding.contains(
                                                    CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                                                )
                                            ) {
                                                set(
                                                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                                                    CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                                                )
                                            }

                                            val oisModes = characteristics.get(
                                                CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
                                            ) ?: intArrayOf()
                                            if (oisModes.contains(
                                                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                                                )
                                            ) {
                                                set(
                                                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                                                )
                                            }
                                        }

                                        session.capture(
                                            request.build(),
                                            object : CameraCaptureSession.CaptureCallback() {
                                                override fun onCaptureFailed(
                                                    session: CameraCaptureSession,
                                                    request: CaptureRequest,
                                                    failure: CaptureFailure
                                                ) {
                                                    finish(Result.failure(
                                                        IllegalStateException(
                                                            "Camera2 still capture failed with reason ${failure.reason}."
                                                        )
                                                    ))
                                                }
                                            },
                                            handler
                                        )
                                    } catch (t: Throwable) {
                                        finish(Result.failure(t))
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    finish(Result.failure(
                                        IllegalStateException(
                                            "Camera2 could not configure the full-resolution JPEG output."
                                        )
                                    ))
                                }
                            }
                        )
                    } catch (t: Throwable) {
                        finish(Result.failure(t))
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    finish(Result.failure(IllegalStateException("Camera disconnected during 48MP capture.")))
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    finish(Result.failure(IllegalStateException("Camera2 open failed with error $error.")))
                }
            }, handler)
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to start native 48MP capture", t)
            finish(Result.failure(t))
        }
    }

    /**
     * Android 12 maximum-resolution JPEG streams must be explicitly associated
     * with SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION in OutputConfiguration.
     * Setting the pixel mode only on CaptureRequest is not sufficient.
     */
    @SuppressLint("MissingPermission")
    private fun createStillCaptureSession(
        device: CameraDevice,
        surface: Surface,
        maximumResolutionPixelMode: Boolean,
        handler: Handler,
        callback: CameraCaptureSession.StateCallback
    ) {
        if (maximumResolutionPixelMode) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                throw UnsupportedOperationException(
                    "Maximum-resolution JPEG requires Android 12 or newer."
                )
            }
            createMaximumResolutionCaptureSession(device, surface, handler, callback)
        } else {
            device.createCaptureSession(
                listOf(surface),
                callback,
                handler
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun createMaximumResolutionCaptureSession(
        device: CameraDevice,
        surface: Surface,
        handler: Handler,
        callback: CameraCaptureSession.StateCallback
    ) {
        val output = OutputConfiguration(surface).apply {
            addSensorPixelModeUsed(
                CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
            )
        }
        val configuration = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(output),
            Executor { command -> handler.post(command) },
            callback
        )
        device.createCaptureSession(configuration)
    }

    fun start60FpsRecording(
        cameraId: String,
        videoSize: Size,
        previewSurface: Surface?,
        fpsRange: Range<Int>,
        orientationHintDegrees: Int,
        bitrateMbps: Int,
        useHevc: Boolean,
        wantAudio: Boolean,
        onStarted: (audioEnabled: Boolean, encoderName: String, previewAttached: Boolean) -> Unit,
        onError: (Throwable) -> Unit
    ) = startNativeVideoRecording(
        cameraId = cameraId,
        videoSize = videoSize,
        targetFps = 60,
        previewSurface = previewSurface,
        fpsRange = fpsRange,
        orientationHintDegrees = orientationHintDegrees,
        bitrateMbps = bitrateMbps,
        useHevc = useHevc,
        wantAudio = wantAudio,
        onStarted = onStarted,
        onError = onError
    )

    @SuppressLint("MissingPermission")
    fun startNativeVideoRecording(
        cameraId: String,
        videoSize: Size,
        targetFps: Int,
        previewSurface: Surface?,
        fpsRange: Range<Int>,
        orientationHintDegrees: Int,
        bitrateMbps: Int,
        useHevc: Boolean,
        wantAudio: Boolean,
        onStarted: (audioEnabled: Boolean, encoderName: String, previewAttached: Boolean) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        require(targetFps in 1..60) { "Native recorder supports target FPS values from 1 to 60." }
        if (!busy.compareAndSet(false, true)) {
            onError(IllegalStateException("Camera is busy with another native capture."))
            return
        }
        videoStartFailureSent.set(false)
        videoStopRequested.set(false)
        val handler = startWorker("SteadyCam-Camera2-Video")
        val audioEnabled = wantAudio &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

        handler.post {
            try {
                if (!hasCameraPermission()) {
                    failVideoStart(SecurityException("Camera permission is not granted."), onError)
                    return@post
                }

                val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                val advertisedRanges = characteristics.get(
                    CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                )?.toList().orEmpty()
                val streamMap = characteristics.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                ) ?: error("Camera2 did not expose a stream configuration map.")
                val highSpeedRanges = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    runCatching {
                        streamMap.getHighSpeedVideoFpsRangesFor(videoSize).toList()
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                val constrainedHighSpeedRange = if (targetFps >= 60) {
                    highSpeedRanges.firstOrNull {
                        it.lower <= targetFps && it.upper >= targetFps
                    }
                } else null
                val regularRangeValid = fpsRange in advertisedRanges &&
                    fpsRange.lower <= targetFps && fpsRange.upper >= targetFps
                if (!regularRangeValid && constrainedHighSpeedRange == null) {
                    error("The selected camera does not advertise a regular or constrained high-speed range that includes $targetFps FPS.")
                }
                val sessionFpsRange = constrainedHighSpeedRange ?: fpsRange
                val usesConstrainedHighSpeedSession = constrainedHighSpeedRange != null
                val recorderSizes =
                    streamMap.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
                if (recorderSizes.none {
                        it.width == videoSize.width && it.height == videoSize.height
                    }
                ) {
                    error("The requested ${videoSize.width}x${videoSize.height} size is not a MediaRecorder Camera2 output.")
                }
                val minFrameDurationNs = runCatching {
                    streamMap.getOutputMinFrameDuration(MediaRecorder::class.java, videoSize)
                }.getOrDefault(Long.MAX_VALUE)
                if (!usesConstrainedHighSpeedSession &&
                    minFrameDurationNs > 0L &&
                    minFrameDurationNs > (1_000_000_000L / targetFps)
                ) {
                    error(
                        "Camera2 reports a ${minFrameDurationNs / 1_000_000.0} ms frame duration " +
                            "for this output, which cannot sustain $targetFps FPS."
                    )
                }

                prepareVideoOutput()
                val descriptor = outputDescriptor
                val temporaryFile = temporaryVideoFile
                if (descriptor == null && temporaryFile == null) {
                    error("Unable to create a video output destination.")
                }

                val recorder = MediaRecorder()
                mediaRecorder = recorder
                if (audioEnabled) {
                    recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                }
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                val actualHevc = useHevc && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                recorder.setVideoEncoder(
                    if (actualHevc) MediaRecorder.VideoEncoder.HEVC
                    else MediaRecorder.VideoEncoder.H264
                )
                if (audioEnabled) {
                    recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    recorder.setAudioChannels(1)
                    recorder.setAudioSamplingRate(48_000)
                    recorder.setAudioEncodingBitRate(128_000)
                }

                recorder.setVideoSize(videoSize.width, videoSize.height)
                recorder.setVideoFrameRate(targetFps)

                val isUhd = maxOf(videoSize.width, videoSize.height) >= 3840 &&
                    minOf(videoSize.width, videoSize.height) >= 2160
                val is1080p = maxOf(videoSize.width, videoSize.height) >= 1920 &&
                    minOf(videoSize.width, videoSize.height) >= 1080
                val recommendedBitrate = when {
                    isUhd && actualHevc -> 60
                    isUhd -> 85
                    is1080p && actualHevc -> 24
                    is1080p -> 35
                    actualHevc -> 14
                    else -> 20
                }
                recorder.setVideoEncodingBitRate(
                    maxOf(bitrateMbps, recommendedBitrate) * 1_000_000
                )
                recorder.setOrientationHint(normalizeOrientation(orientationHintDegrees))
                if (descriptor != null) {
                    recorder.setOutputFile(descriptor.fileDescriptor)
                } else {
                    recorder.setOutputFile(temporaryFile!!.absolutePath)
                }
                recorder.prepare()

                cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        cameraDevice = device
                        configureVideoSession(
                            device = device,
                            recorderSurface = recorder.surface,
                            previewSurface = previewSurface?.takeIf { it.isValid },
                            fpsRange = sessionFpsRange,
                            constrainedHighSpeed = usesConstrainedHighSpeedSession,
                            characteristics = characteristics,
                            recorder = recorder,
                            audioEnabled = audioEnabled,
                            encoderName = if (actualHevc) {
                                "Camera2 + MediaRecorder HEVC"
                            } else {
                                "Camera2 + MediaRecorder AVC"
                            },
                            onStarted = onStarted,
                            onError = onError
                        )
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        failVideoStart(
                            IllegalStateException("Camera disconnected before $targetFps FPS recording started."),
                            onError
                        )
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        failVideoStart(
                            IllegalStateException("Camera2 open failed with error $error."),
                            onError
                        )
                    }
                }, handler)
            } catch (t: Throwable) {
                Log.e(TAG, "Native $targetFps fps recording setup failed", t)
                failVideoStart(t, onError)
            }
        }
        handler.postDelayed({
            if (!videoRecording && !videoStartFailureSent.get()) {
                failVideoStart(
                    TimeoutException("Camera2 could not start the $targetFps FPS recording session within 15 seconds."),
                    onError
                )
            }
        }, CAPTURE_START_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    private fun configureVideoSession(
        device: CameraDevice,
        recorderSurface: Surface,
        previewSurface: Surface?,
        fpsRange: Range<Int>,
        constrainedHighSpeed: Boolean,
        characteristics: CameraCharacteristics,
        recorder: MediaRecorder,
        audioEnabled: Boolean,
        encoderName: String,
        onStarted: (Boolean, String, Boolean) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        val handler = workerHandler ?: run {
            failVideoStart(IllegalStateException("Camera2 worker thread stopped."), onError)
            return
        }
        val includePreview = previewSurface != null
        val outputs = mutableListOf(recorderSurface)
        if (includePreview) outputs.add(previewSurface!!)

        try {
            createCamera2RecordingSession(
                device,
                outputs,
                fpsRange,
                constrainedHighSpeed,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(recorderSurface)
                                if (includePreview) addTarget(previewSurface!!)
                                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                                set(
                                    CaptureRequest.CONTROL_CAPTURE_INTENT,
                                    CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
                                )
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)

                                // Constrained high-speed sessions accept a narrower set of
                                // request keys. Keep their request minimal; normal sessions get
                                // the additional AF, anti-banding, stabilization and ISP hints.
                                if (!constrainedHighSpeed) {
                                    val afModes = characteristics.get(
                                        CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
                                    ) ?: intArrayOf()
                                    if (afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                                        set(
                                            CaptureRequest.CONTROL_AF_MODE,
                                            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                        )
                                    }

                                    val antibanding = characteristics.get(
                                        CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES
                                    ) ?: intArrayOf()
                                    if (antibanding.contains(CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ)) {
                                        set(
                                            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                                            CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                                        )
                                    }

                                    val oisModes = characteristics.get(
                                        CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
                                    ) ?: intArrayOf()
                                    val oisEnabled = oisModes.contains(
                                        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                                    )
                                    if (oisEnabled) {
                                        set(
                                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                                        )
                                        set(
                                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                                        )
                                    } else {
                                        val eisModes = characteristics.get(
                                            CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
                                        ) ?: intArrayOf()
                                        if (eisModes.contains(
                                                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                            )
                                        ) {
                                            set(
                                                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                            )
                                        }
                                    }

                                    val edgeModes = characteristics.get(
                                        CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES
                                    ) ?: intArrayOf()
                                    if (edgeModes.contains(CameraMetadata.EDGE_MODE_FAST)) {
                                        set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
                                    }
                                    val noiseModes = characteristics.get(
                                        CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
                                    ) ?: intArrayOf()
                                    if (noiseModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST)) {
                                        set(
                                            CaptureRequest.NOISE_REDUCTION_MODE,
                                            CameraMetadata.NOISE_REDUCTION_MODE_FAST
                                        )
                                    }
                                }
                            }

                            if (constrainedHighSpeed) {
                                val highSpeedSession = session as? android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
                                    ?: error("Camera2 did not return a constrained high-speed session.")
                                val burst = highSpeedSession.createHighSpeedRequestList(request.build())
                                highSpeedSession.setRepeatingBurst(burst, null, handler)
                            } else {
                                session.setRepeatingRequest(request.build(), null, handler)
                            }
                            recorder.start()
                            videoRecording = true
                            videoPaused = false
                            mainExecutor.execute {
                                onStarted(audioEnabled, encoderName, includePreview)
                            }
                        } catch (t: Throwable) {
                            if (includePreview) {
                                Log.w(TAG, "Preview + recorder session failed; retrying without preview.", t)
                                runCatching { session.close() }
                                captureSession = null
                                configureVideoSession(
                                    device, recorderSurface, null, fpsRange, constrainedHighSpeed,
                                    characteristics, recorder, audioEnabled, encoderName,
                                    onStarted, onError
                                )
                            } else {
                                failVideoStart(t, onError)
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runCatching { session.close() }
                        if (includePreview) {
                            Log.w(TAG, "Camera2 rejected preview + recorder outputs; retrying recorder-only.")
                            captureSession = null
                            configureVideoSession(
                                device, recorderSurface, null, fpsRange, constrainedHighSpeed,
                                characteristics, recorder, audioEnabled, encoderName,
                                onStarted, onError
                            )
                        } else {
                            failVideoStart(
                                IllegalStateException("Camera2 could not configure the requested video recording session (${fpsRange.lower}-${fpsRange.upper} FPS)."),
                                onError
                            )
                        }
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            if (includePreview) {
                Log.w(TAG, "Unable to configure preview with 60fps recorder; retrying recorder-only.", t)
                configureVideoSession(
                    device, recorderSurface, null, fpsRange, constrainedHighSpeed,
                    characteristics, recorder, audioEnabled, encoderName,
                    onStarted, onError
                )
            } else {
                failVideoStart(t, onError)
            }
        }
    }

    /**
     * Set 60 FPS as a session parameter before configuring outputs on Android 9+.
     * Camera2 documents AE target FPS as a session parameter and notes that the
     * slowest configured output stream limits the actual frame rate.
     */
    @SuppressLint("MissingPermission")
    private fun createCamera2RecordingSession(
        device: CameraDevice,
        surfaces: List<Surface>,
        fpsRange: Range<Int>,
        constrainedHighSpeed: Boolean,
        callback: CameraCaptureSession.StateCallback,
        handler: Handler
    ) {
        if (constrainedHighSpeed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.createConstrainedHighSpeedCaptureSession(surfaces, callback, handler)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val sessionParameters = device.createCaptureRequest(
                CameraDevice.TEMPLATE_RECORD
            ).apply {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }.build()
            val sessionConfiguration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                surfaces.map { OutputConfiguration(it) },
                Executor { command -> handler.post(command) },
                callback
            )
            sessionConfiguration.setSessionParameters(sessionParameters)
            device.createCaptureSession(sessionConfiguration)
        } else {
            device.createCaptureSession(surfaces, callback, handler)
        }
    }

    private fun prepareVideoOutput() {
        val resolver = appContext.contentResolver
        val displayName = "SC_VID_${System.currentTimeMillis()}.mp4"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SteadyCamPro")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Unable to create the MP4 gallery item.")
            pendingVideoUri = uri
            outputDescriptor = resolver.openFileDescriptor(uri, "w")
                ?: error("Unable to open the MP4 gallery item.")
        } else {
            temporaryVideoFile = File(appContext.cacheDir, displayName)
        }
    }

    fun pauseRecording(onComplete: (Result<Unit>) -> Unit) {
        val handler = workerHandler
        if (!videoRecording || videoPaused || handler == null) {
            onComplete(Result.failure(IllegalStateException("No active native recording to pause.")))
            return
        }
        handler.post {
            val result = runCatching {
                mediaRecorder?.pause() ?: error("MediaRecorder is unavailable.")
                videoPaused = true
            }
            mainExecutor.execute { onComplete(result) }
        }
    }

    fun resumeRecording(onComplete: (Result<Unit>) -> Unit) {
        val handler = workerHandler
        if (!videoRecording || !videoPaused || handler == null) {
            onComplete(Result.failure(IllegalStateException("No paused native recording to resume.")))
            return
        }
        handler.post {
            val result = runCatching {
                mediaRecorder?.resume() ?: error("MediaRecorder is unavailable.")
                videoPaused = false
            }
            mainExecutor.execute { onComplete(result) }
        }
    }

    fun stop60FpsRecording(onComplete: (Result<Uri?>) -> Unit) =
        stopNativeVideoRecording(onComplete)

    fun stopNativeVideoRecording(onComplete: (Result<Uri?>) -> Unit) {
        val handler = workerHandler
        if (handler == null || !videoRecording) {
            onComplete(Result.failure(IllegalStateException("No active native video recording.")))
            return
        }
        if (!videoStopRequested.compareAndSet(false, true)) {
            onComplete(Result.failure(IllegalStateException("Native recording is already finalizing.")))
            return
        }

        handler.post {
            var failure: Throwable? = null
            var savedUri: Uri? = null
            val insertedUri = pendingVideoUri
            try {
                runCatching { captureSession?.stopRepeating() }
                runCatching { captureSession?.abortCaptures() }
                mediaRecorder?.stop()

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (insertedUri != null) {
                        val values = ContentValues().apply {
                            put(MediaStore.Video.Media.IS_PENDING, 0)
                        }
                        appContext.contentResolver.update(insertedUri, values, null, null)
                        savedUri = insertedUri
                    }
                } else {
                    val file = temporaryVideoFile
                    if (file != null && file.exists() && file.length() > 1024L) {
                        savedUri = galleryManager.saveVideoFile(
                            file, "SC_VID_${System.currentTimeMillis()}.mp4"
                        )
                    }
                }
            } catch (t: Throwable) {
                failure = t
                Log.e(TAG, "Native Camera2 recording finalization failed", t)
            } finally {
                videoRecording = false
                videoPaused = false
                releaseVideoResources()
                closeCameraResources()
                closeWorker()
                busy.set(false)
                videoStopRequested.set(false)
            }

            val finalResult: Result<Uri?> = when {
                failure != null -> {
                    insertedUri?.let {
                        runCatching { appContext.contentResolver.delete(it, null, null) }
                    }
                    Result.failure(failure!!)
                }
                savedUri == null ->
                    Result.failure(IllegalStateException("The native MP4 was empty or could not be saved."))
                else -> Result.success(savedUri)
            }
            mainExecutor.execute { onComplete(finalResult) }
        }
    }

    private fun failVideoStart(error: Throwable, onError: (Throwable) -> Unit) {
        if (!videoStartFailureSent.compareAndSet(false, true)) return
        Log.e(TAG, "Native Camera2 video start failed", error)
        videoRecording = false
        videoPaused = false
        videoStopRequested.set(false)
        val failedUri = pendingVideoUri
        releaseVideoResources()
        closeCameraResources()
        failedUri?.let {
            runCatching { appContext.contentResolver.delete(it, null, null) }
        }
        closeWorker()
        busy.set(false)
        mainExecutor.execute { onError(error) }
    }

    private fun releaseVideoResources() {
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        runCatching { outputDescriptor?.close() }
        outputDescriptor = null
        temporaryVideoFile?.delete()
        temporaryVideoFile = null
        pendingVideoUri = null
    }

    private fun closeCameraResources() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    private fun startWorker(name: String): Handler {
        val thread = HandlerThread(name).apply { start() }
        workerThread = thread
        return Handler(thread.looper).also { workerHandler = it }
    }

    private fun closeWorker() {
        workerHandler = null
        workerThread?.quitSafely()
        workerThread = null
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    private fun normalizeOrientation(degrees: Int): Int =
        ((degrees % 360) + 360) % 360

    fun release() {
        if (videoRecording) {
            if (!videoStopRequested.get()) {
                stop60FpsRecording { result ->
                    result.exceptionOrNull()?.let {
                        Log.w(TAG, "Recording cleanup after release failed", it)
                    }
                }
            }
            return
        }
        closeCameraResources()
        releaseVideoResources()
        closeWorker()
        busy.set(false)
    }

    companion object {
        private const val TAG = "Camera2ProCaptureEngine"
        private const val MIN_48MP_PIXELS = 44_000_000L
        private const val MAX_60FPS_FRAME_DURATION_NS = 16_700_000L
        private const val CAPTURE_START_TIMEOUT_MS = 15_000L
    }
}
