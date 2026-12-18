package com.example.steadycam.camera

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Range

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
        targetFps: Int,
        stabilizationMode: StabilizationMode,
        captureMode: CaptureMode
    ) {
        val extender = Camera2Interop.Extender(builder)

        val chosenFpsRange = chooseBestFpsRange(
            lens?.supportedFpsRanges.orEmpty(),
            targetFps
        )

        if (chosenFpsRange != null) {
            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                chosenFpsRange
            )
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
                if (stabilizationMode == StabilizationMode.HARDWARE_ONLY) {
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

                // Autofocus or manual focus
                if (
                    state.isAutoFocus ||
                    lens?.supportsManualFocus != true
                ) {
                    val afMode =
                        if (isVideoMode) {
                            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                        } else {
                            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                        }

                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        afMode
                    )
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

        // Never request a range that excludes the requested frame rate.
        // Prefer a fixed range, then the narrowest variable range that contains it.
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
