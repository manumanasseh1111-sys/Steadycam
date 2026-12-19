package com.example.steadycam.camera

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Range
import android.os.Build

import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.applyCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ExtendableBuilder

import com.example.steadycam.core.CaptureMode
import com.example.steadycam.core.StabilizationMode
import com.example.steadycam.core.WhiteBalancePreset

class Camera2Controller(
    private val manualControlsEngine: ManualControlsEngine
) {

    @Volatile
    private var lastTelemetryNs = 0L

    // Configure Camera2 parameters before binding the CameraX use case.
    // Pass Preview.Builder(), VideoCapture.Builder(), ImageAnalysis.Builder(), etc.
    @Suppress("DEPRECATION")
    @OptIn(ExperimentalCamera2Interop::class)
    fun <T> configureUseCaseSession(
        builder: ExtendableBuilder<T>,
        lens: CameraLensInfo?,
        // Used only for the edge-processing quality choice below. Actual
        // camera session FPS is negotiated once by CameraEngine.SessionConfig.
        targetFps: Int,
        stabilizationMode: StabilizationMode,
        captureMode: CaptureMode,
        nativeDirectVideoCapture: Boolean = false
    ) {
        val extender = Camera2Interop.Extender(builder)

        // India uses 50 Hz mains power. Prefer the camera's native 50 Hz
        // anti-banding mode to reduce indoor fluorescent/LED flicker and exposure
        // pulsing. Fall back to AUTO when the HAL does not advertise 50 Hz.
        val antibandingModes = lens?.supportedAntibandingModes.orEmpty()
        val antibandingMode = when {
            antibandingModes.contains(CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ) ->
                CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
            antibandingModes.contains(CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO) ->
                CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
            else -> null
        }
        antibandingMode?.let {
            extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, it)
        }

        // Keep autofocus in the appropriate continuous mode for moving video
        // subjects or still-photo composition, using only modes exposed by HAL.
        val afModes = lens?.supportedAfModes.orEmpty()
        val preferredAfMode = if (captureMode == CaptureMode.VIDEO) {
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        } else {
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        }
        val chosenAfMode = when {
            afModes.contains(preferredAfMode) -> preferredAfMode
            afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) ->
                CameraMetadata.CONTROL_AF_MODE_AUTO
            else -> null
        }
        chosenAfMode?.let {
            extender.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, it)
        }

        val availableEdgeModes = lens?.supportedEdgeModes.orEmpty()
        val requestedEdgeMode = if (
            captureMode == CaptureMode.VIDEO && targetFps < 60
        ) {
            CameraMetadata.EDGE_MODE_HIGH_QUALITY
        } else {
            CameraMetadata.EDGE_MODE_FAST
        }
        val chosenEdgeMode = when {
            availableEdgeModes.contains(requestedEdgeMode) -> requestedEdgeMode
            availableEdgeModes.contains(CameraMetadata.EDGE_MODE_FAST) ->
                CameraMetadata.EDGE_MODE_FAST
            else -> null
        }
        chosenEdgeMode?.let {
            extender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, it)
        }

        // FAST noise reduction avoids smearing fine detail in the live video
        // path. Full-quality JPEG stills use their own quality request below.
        val noiseModes = lens?.supportedNoiseReductionModes.orEmpty()
        val chosenNoiseMode = when {
            noiseModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) ->
                CameraMetadata.NOISE_REDUCTION_MODE_FAST
            noiseModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) ->
                CameraMetadata.NOISE_REDUCTION_MODE_OFF
            else -> null
        }
        chosenNoiseMode?.let {
            extender.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, it)
        }

        // Tell the HAL this repeating stream is feeding a video recording.
        // Vendor camera pipelines can use a different ISP/timing path for video.
        if (captureMode == CaptureMode.VIDEO) {
            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_CAPTURE_INTENT,
                CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
            )
        }

        if (lens?.supportsOis == true) {
            val oisMode =
                if (stabilizationMode != StabilizationMode.OFF) {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                } else {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                }

            extender.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                oisMode
            )
        }

        if (lens?.supportsDeviceEis == true) {
            val eisMode =
                if (
                    stabilizationMode == StabilizationMode.HARDWARE_ONLY ||
                    (nativeDirectVideoCapture && stabilizationMode != StabilizationMode.OFF)
                ) {
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                } else {
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                }

            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                eisMode
            )
        }

        extender.setSessionCaptureCallback(
            object : CameraCaptureSession.CaptureCallback() {

                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val now = System.nanoTime()

                    if (now - lastTelemetryNs < 100_000_000L) {
                        return
                    }

                    lastTelemetryNs = now

                    manualControlsEngine.updateLiveTelemetry(
                        LiveCameraTelemetry(
                            liveIso = result.get(
                                CaptureResult.SENSOR_SENSITIVITY
                            ),
                            liveExposureTimeNs = result.get(
                                CaptureResult.SENSOR_EXPOSURE_TIME
                            ),
                            liveFocusDiopters = result.get(
                                CaptureResult.LENS_FOCUS_DISTANCE
                            ),
                            liveFrameDurationNs = result.get(
                                CaptureResult.SENSOR_FRAME_DURATION
                            ),
                            liveExposureCompensationIndex = result.get(
                                CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION
                            ),
                            updatedAtElapsedMs = android.os.SystemClock.elapsedRealtime(),
                            afStateLabel = mapAfState(
                                result.get(CaptureResult.CONTROL_AF_STATE)
                            ),
                            aeStateLabel = mapAeState(
                                result.get(CaptureResult.CONTROL_AE_STATE)
                            )
                        )
                    )
                }
            }
        )
    }

    /**
     * Requests the camera's strongest advertised still-photo processing while
     * keeping the video/preview stream configured for stable frame delivery.
     */
    @Suppress("DEPRECATION")
    @OptIn(ExperimentalCamera2Interop::class)
    fun configureImageCaptureQuality(
        builder: androidx.camera.core.ImageCapture.Builder,
        lens: CameraLensInfo?,
        maximumResolutionMode: Boolean = false,
        exposureState: ManualControlsState? = null
    ) {
        val extender = Camera2Interop.Extender(builder)

        // Carry the current exposure mode into the still-capture request as well
        // as the repeating preview request. This prevents a stale AE lock/manual
        // state from producing a still that does not match the live exposure.
        exposureState?.let { state ->
            if (state.isAutoExposure || lens?.supportsManualSensor != true) {
                extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_LOCK,
                    state.aeLocked
                )
                // Exposure compensation itself remains a live CameraControl value;
                // do not freeze an old EV index into this use case's builder.
            } else {
                extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_MODE,
                    CameraMetadata.CONTROL_AE_MODE_OFF
                )
                extender.setCaptureRequestOption(
                    CaptureRequest.SENSOR_SENSITIVITY,
                    state.manualIso
                )
                extender.setCaptureRequestOption(
                    CaptureRequest.SENSOR_EXPOSURE_TIME,
                    state.manualShutterNs
                )
            }
        }

        // Android 12+ exposes a separate maximum-resolution sensor pixel mode
        // on some devices. CameraX's RAW+JPEG path is required to select it.
        if (maximumResolutionMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            extender.setCaptureRequestOption(
                CaptureRequest.SENSOR_PIXEL_MODE,
                CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
            )
        }
        val edgeModes = lens?.supportedEdgeModes.orEmpty()
        val noiseModes = lens?.supportedNoiseReductionModes.orEmpty()

        val edgeMode = when {
            edgeModes.contains(CameraMetadata.EDGE_MODE_HIGH_QUALITY) ->
                CameraMetadata.EDGE_MODE_HIGH_QUALITY
            edgeModes.contains(CameraMetadata.EDGE_MODE_FAST) ->
                CameraMetadata.EDGE_MODE_FAST
            else -> null
        }
        edgeMode?.let {
            extender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, it)
        }

        // Do not force HIGH_QUALITY noise reduction: some phone ISPs achieve
        // that by smoothing fine detail. Prefer FAST when it is available.
        val noiseMode = when {
            noiseModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) ->
                CameraMetadata.NOISE_REDUCTION_MODE_FAST
            noiseModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) ->
                CameraMetadata.NOISE_REDUCTION_MODE_OFF
            else -> null
        }
        noiseMode?.let {
            extender.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, it)
        }
        extender.setCaptureRequestOption(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
        )
    }

    // Apply manual camera controls to the active camera.
    @OptIn(ExperimentalCamera2Interop::class)
    suspend fun applyLiveManualControls(
        camera: Camera,
        state: ManualControlsState,
        isVideoMode: Boolean
    ) {
        val lens = state.activeLens

        runCatching {
            camera.cameraControl.applyCamera2Interop {

                // Keep Camera2's individual AE controls active. CONTROL_AE_MODE
                // is ignored unless the overall control mode is AUTO.
                setCaptureRequestOption(
                    CaptureRequest.CONTROL_MODE,
                    CameraMetadata.CONTROL_MODE_AUTO
                )

                // ISO and shutter speed
                if (
                    state.isAutoExposure ||
                    lens?.supportsManualSensor != true
                ) {
                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AE_MODE,
                        CameraMetadata.CONTROL_AE_MODE_ON
                    )

                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AE_LOCK,
                        state.aeLocked
                    )
                } else {
                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AE_MODE,
                        CameraMetadata.CONTROL_AE_MODE_OFF
                    )

                    setCaptureRequestOption(
                        CaptureRequest.SENSOR_SENSITIVITY,
                        state.manualIso
                    )

                    setCaptureRequestOption(
                        CaptureRequest.SENSOR_EXPOSURE_TIME,
                        state.manualShutterNs
                    )
                }

                // Keep the live AF mode within the modes advertised by this lens.
                if (
                    state.isAutoFocus ||
                    lens?.supportsManualFocus != true
                ) {
                    val supportedAfModes = lens?.supportedAfModes.orEmpty()
                    val preferredAfMode = if (isVideoMode) {
                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    } else {
                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    }
                    val autoAfMode = when {
                        supportedAfModes.contains(preferredAfMode) -> preferredAfMode
                        supportedAfModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) ->
                            CameraMetadata.CONTROL_AF_MODE_AUTO
                        supportedAfModes.contains(CameraMetadata.CONTROL_AF_MODE_EDOF) ->
                            CameraMetadata.CONTROL_AF_MODE_EDOF
                        else -> null
                    }
                    autoAfMode?.let {
                        setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, it)
                    }
                } else {
                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CameraMetadata.CONTROL_AF_MODE_OFF
                    )
                    setCaptureRequestOption(
                        CaptureRequest.LENS_FOCUS_DISTANCE,
                        state.manualFocusDiopters
                    )
                }

                // White balance
                val preset = state.whiteBalancePreset

                if (
                    preset == WhiteBalancePreset.MANUAL &&
                    lens?.supportsManualPostProcessing == true
                ) {
                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AWB_MODE,
                        CameraMetadata.CONTROL_AWB_MODE_OFF
                    )

                    setCaptureRequestOption(
                        CaptureRequest.COLOR_CORRECTION_MODE,
                        CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                    )

                    setCaptureRequestOption(
                        CaptureRequest.COLOR_CORRECTION_GAINS,
                        ManualControlsEngine.kelvinToRggbGains(
                            state.manualKelvin,
                            state.manualTint
                        )
                    )
                } else {
                    val targetMode =
                        preset.awbMode
                            ?: CameraMetadata.CONTROL_AWB_MODE_AUTO

                    val chosenMode =
                        if (
                            lens != null &&
                            lens.supportedAwbModes.contains(targetMode)
                        ) {
                            targetMode
                        } else {
                            CameraMetadata.CONTROL_AWB_MODE_AUTO
                        }

                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AWB_MODE,
                        chosenMode
                    )
                }
            }
        }.onFailure {
            it.printStackTrace()
        }
    }

    fun chooseBestFpsRange(
        supported: List<Range<Int>>,
        targetFps: Int
    ): Range<Int>? {

        if (supported.isEmpty()) return null

        // For 60 FPS, only request a fixed 60-60 AE range. A 30-60 range
        // lets auto exposure drop to 30 FPS in dim scenes, despite a 60 FPS UI label.
        if (targetFps >= 60) {
            return supported.firstOrNull {
                it.lower == 60 && it.upper == 60
            }
        }

        // At 30 FPS, prefer a fixed range; otherwise choose the narrowest
        // supported range that contains 30.
        val compatible = supported.filter {
            it.lower <= targetFps && it.upper >= targetFps
        }
        compatible.firstOrNull {
            it.lower == targetFps && it.upper == targetFps
        }?.let {
            return it
        }

        return compatible.minByOrNull {
            it.upper - it.lower
        }
    }

    private fun mapAfState(state: Int?): String {
        return when (state) {
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ->
                "AF LOCK"

            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ->
                "CAF OK"

            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN ->
                "FOCUSING"

            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED ->
                "UNFOCUSED"

            CaptureResult.CONTROL_AF_STATE_INACTIVE ->
                "MF"

            else -> "AF"
        }
    }

    private fun mapAeState(state: Int?): String {
        return when (state) {
            CaptureResult.CONTROL_AE_STATE_CONVERGED ->
                "AE OK"

            CaptureResult.CONTROL_AE_STATE_LOCKED ->
                "AE LOCK"

            CaptureResult.CONTROL_AE_STATE_SEARCHING ->
                "METERING"

            CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ->
                "LOW LIGHT"

            else -> "AE"
        }
    }
}
