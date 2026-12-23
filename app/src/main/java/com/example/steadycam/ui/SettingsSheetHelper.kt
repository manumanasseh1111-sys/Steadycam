package com.example.steadycam.ui

import com.example.steadycam.core.CaptureOutputValidation

import android.app.AlertDialog
import android.content.Context
import android.util.Size
import android.util.Range
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.example.steadycam.R
import com.example.steadycam.camera.CameraLensInfo
import com.example.steadycam.camera.DeviceCapabilityReport
import com.example.steadycam.core.CameraSettingsManager
import com.example.steadycam.core.CaptureMode
import com.example.steadycam.core.PerformanceProfile
import com.example.steadycam.core.PhotoResolutionOption
import com.example.steadycam.core.VideoResolutionOption
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Presents the Camera/Video/Performance settings dialog and real hardware
 * capability report detected from Camera2, MediaCodec, Sensors, and OpenGL ES.
 */
object SettingsSheetHelper {

    fun show(
        context: Context,
        settingsManager: CameraSettingsManager,
        activeLens: CameraLensInfo?,
        report: DeviceCapabilityReport?,
        actualPreviewResolution: Size?,
        negotiatedFrameRateRange: Range<Int>?,
        maximumResolutionJpegAvailable: Boolean,
        fullSensorRawJpegAvailable: Boolean,
        onRebindRequested: () -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_settings_sheet, null)
        val current = settingsManager.state.value

        val groupPhoto = view.findViewById<LinearLayout>(R.id.groupPhotoSettings)
        val groupVideo = view.findViewById<LinearLayout>(R.id.groupVideoSettings)
        val rgSettingsMode = view.findViewById<RadioGroup>(R.id.rgSettingsMode)
        val rbSettingsPhoto = view.findViewById<RadioButton>(R.id.rbSettingsPhoto)
        val rbSettingsVideo = view.findViewById<RadioButton>(R.id.rbSettingsVideo)

        fun showSettingsTab(photo: Boolean) {
            groupPhoto.visibility = if (photo) android.view.View.VISIBLE else android.view.View.GONE
            groupVideo.visibility = if (photo) android.view.View.GONE else android.view.View.VISIBLE
        }

        if (current.captureMode == CaptureMode.PHOTO) {
            rbSettingsPhoto.isChecked = true
        } else {
            rbSettingsVideo.isChecked = true
        }
        showSettingsTab(current.captureMode == CaptureMode.PHOTO)
        rgSettingsMode.setOnCheckedChangeListener { _, checkedId ->
            showSettingsTab(checkedId == R.id.rbSettingsPhoto)
        }

        val rb12mp = view.findViewById<RadioButton>(R.id.rb12mp)
        val rb48mp = view.findViewById<RadioButton>(R.id.rb48mp)
        val photoSizes = activeLens?.supportedPhotoSizes.orEmpty()
        val supports12mp = photoSizes.any {
            val area = it.width.toLong() * it.height
            area in 9_000_000L..16_000_000L
        }
        val largestPhotoSize = photoSizes.maxByOrNull { it.width.toLong() * it.height }
        val standardJpeg48 = largestPhotoSize?.let {
            CaptureOutputValidation.is48Mp(it.width, it.height)
        } == true
        val maxPixelMode48 = activeLens?.maximumResolutionPhotoSizes.orEmpty().any {
            CaptureOutputValidation.is48Mp(it.width, it.height)
        }
        val supports48mp = activeLens?.isFront != true && (standardJpeg48 || maximumResolutionJpegAvailable)

        rb12mp.text = if (supports12mp) "12 MP" else "Max available"
        rb12mp.isEnabled = photoSizes.isNotEmpty()
        rb48mp.text = when {
            maximumResolutionJpegAvailable -> "48 MP (Native Camera2 JPEG)"
            standardJpeg48 -> "48 MP (Camera2 JPEG)"
            maxPixelMode48 -> "48 MP (Unavailable: JPEG session unsupported)"
            else -> "48 MP (Unavailable)"
        }
        // A full-resolution JPEG is sufficient for the 48 MP photo option.
        // RAW+JPEG is an optional extra, never a prerequisite for JPEG capture.
        rb48mp.isEnabled = supports48mp
        if (current.photoResolution == PhotoResolutionOption.MP_48 && supports48mp) {
            rb48mp.isChecked = true
        } else {
            rb12mp.isChecked = true
        }

        val rgRes = view.findViewById<RadioGroup>(R.id.rgResolution)
        val rb4k = view.findViewById<RadioButton>(R.id.rb4k)
        val rb1080 = view.findViewById<RadioButton>(R.id.rb1080p)
        val rb720 = view.findViewById<RadioButton>(R.id.rb720p)
        // Prefer a direct Camera2 recorder stream when one exists. If the HAL
        // exposes 60 FPS only for the CameraX SurfaceTexture preview, SteadyCam
        // can encode those frames through its GL/MediaCodec path instead.
        val recorder60Sizes = activeLens?.supported60FpsRecordingSizes.orEmpty()
        val preview60Sizes = activeLens?.supported60FpsSizes.orEmpty()
        val useCameraX60Fallback = recorder60Sizes.isEmpty() && preview60Sizes.isNotEmpty()
        val camera60Sizes = if (recorder60Sizes.isNotEmpty()) recorder60Sizes else preview60Sizes

        val encoderCan4k = when {
            current.targetFps >= 60 ->
                report?.encoder?.hevcSupports4k60 == true ||
                    report?.encoder?.avcSupports4k60 == true
            else ->
                report?.encoder?.hevcSupports4k30 == true ||
                    report?.encoder?.avcSupports4k30 == true
        }
        val cameraCan4kAtSelectedFps = if (current.targetFps >= 60) {
            camera60Sizes.any {
                maxOf(it.width, it.height) >= 3840 &&
                    minOf(it.width, it.height) >= 2160
            }
        } else {
            activeLens?.supports4k == true
        }
        val can4k = cameraCan4kAtSelectedFps && encoderCan4k
        rb4k.text = when {
            can4k -> "4K UHD"
            current.targetFps >= 60 -> "4K (60 FPS unavailable)"
            else -> "4K (Unavailable)"
        }
        rb4k.isEnabled = can4k

        when (current.resolution) {
            VideoResolutionOption.UHD_4K -> {
                if (can4k) rb4k.isChecked = true else rb1080.isChecked = true
            }
            VideoResolutionOption.FHD_1080P -> rb1080.isChecked = true
            VideoResolutionOption.HD_720P -> rb720.isChecked = true
        }

        val rgFps = view.findViewById<RadioGroup>(R.id.rgFps)
        val rb30 = view.findViewById<RadioButton>(R.id.rb30fps)
        val rb60 = view.findViewById<RadioButton>(R.id.rb60fps)
        // Keep the camera-advertised 60 FPS sizes even if the currently
        // selected codec's capability report is incomplete. At Apply time we
        // prefer a codec that explicitly supports the chosen stream.
        val sixtyFpsSizes = camera60Sizes
        val any60Fps = sixtyFpsSizes.isNotEmpty()
        val selectedResolution = current.resolution
        val requestedSize = Size(selectedResolution.width, selectedResolution.height)
        val can60AtCurrentResolution = sixtyFpsSizes.any {
            (it.width == requestedSize.width && it.height == requestedSize.height) ||
                (it.width == requestedSize.height && it.height == requestedSize.width)
        }

        val hasFixed60AeRange = activeLens?.supportedFpsRanges.orEmpty().any {
            it.lower == 60 && it.upper == 60
        }
        val hasAdaptive60AeRange = activeLens?.supportedFpsRanges.orEmpty().any {
            it.lower <= 60 && it.upper >= 60 && (it.lower != 60 || it.upper != 60)
        }
        val constrainedSessionHas60 = activeLens?.constrainedHighSpeedVideoModes.orEmpty().any { mode ->
            val rangeText = mode.substringAfter('@').substringBefore("fps")
            val limits = rangeText.split('-').mapNotNull { it.toIntOrNull() }
            limits.size == 2 && limits[0] <= 60 && limits[1] >= 60
        }
        val hasNativeAe60Range = hasFixed60AeRange || hasAdaptive60AeRange
        rb60.text = if (can60AtCurrentResolution) {
            "60 FPS"
        } else {
            "60 FPS (auto-select supported resolution)"
        }
        // Let the user request 60 FPS even when this device's vendor HAL does
        // not publish every capability through Camera2 metadata. Recording
        // startup verifies the actual session and never labels 30 FPS as 60.
        rb60.isEnabled = true
        if (current.targetFps == 60 && rb60.isEnabled) rb60.isChecked = true else rb30.isChecked = true

        val switchHevc = view.findViewById<SwitchMaterial>(R.id.switchHevc)
        switchHevc.isEnabled = report?.encoder?.hevcSupported == true
        switchHevc.isChecked = current.useHevc && switchHevc.isEnabled

        val tvBitrate = view.findViewById<TextView>(R.id.tvBitrateSetting)
        val seekBitrate = view.findViewById<SeekBar>(R.id.seekBitrate)
        val minMbps = 15
        seekBitrate.max = 85 // 15 .. 100 Mbps
        seekBitrate.progress = (current.videoBitrateMbps - minMbps).coerceIn(0, 85)
        tvBitrate.text = "Video Bitrate: ${minMbps + seekBitrate.progress} Mbps"
        seekBitrate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tvBitrate.text = "Video Bitrate: ${minMbps + progress} Mbps"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        val switchAudio = view.findViewById<SwitchMaterial>(R.id.switchAudio)
        switchAudio.isChecked = current.recordAudio

        val rgPerf = view.findViewById<RadioGroup>(R.id.rgPerfProfile)
        when (current.performanceProfile) {
            PerformanceProfile.PERFORMANCE -> view.findViewById<RadioButton>(R.id.rbPerfFast).isChecked = true
            PerformanceProfile.BALANCED -> view.findViewById<RadioButton>(R.id.rbPerfBalanced).isChecked = true
            PerformanceProfile.CINEMATIC -> view.findViewById<RadioButton>(R.id.rbPerfCinematic).isChecked = true
            PerformanceProfile.MAXIMUM_QUALITY -> view.findViewById<RadioButton>(R.id.rbPerfMax).isChecked = true
        }

        val tvReport = view.findViewById<TextView>(R.id.tvHardwareReport)
        tvReport.text = buildHardwareSummary(
            report,
            activeLens,
            actualPreviewResolution,
            negotiatedFrameRateRange,
            maximumResolutionJpegAvailable,
            fullSensorRawJpegAvailable
        )

        val dialog = AlertDialog.Builder(context)
            .setView(view)
            .setPositiveButton("Apply") { _, _ ->
                val newPerf = when (rgPerf.checkedRadioButtonId) {
                    R.id.rbPerfFast -> PerformanceProfile.PERFORMANCE
                    R.id.rbPerfCinematic -> PerformanceProfile.CINEMATIC
                    R.id.rbPerfMax -> PerformanceProfile.MAXIMUM_QUALITY
                    else -> PerformanceProfile.BALANCED
                }

                val photoTabSelected =
                    rgSettingsMode.checkedRadioButtonId == R.id.rbSettingsPhoto
                if (photoTabSelected) {
                    val selectedPhotoResolution =
                        if (rb48mp.isChecked && supports48mp) {
                            PhotoResolutionOption.MP_48
                        } else {
                            PhotoResolutionOption.MP_12
                        }
                    val needsPhotoRebind = selectedPhotoResolution != current.photoResolution
                    settingsManager.update {
                        it.copy(
                            photoResolution = selectedPhotoResolution,
                            performanceProfile = newPerf
                        )
                    }
                    if (needsPhotoRebind && current.captureMode == CaptureMode.PHOTO) {
                        onRebindRequested()
                    }
                } else {
                val requestedRes = when (rgRes.checkedRadioButtonId) {
                    R.id.rb4k -> VideoResolutionOption.UHD_4K
                    R.id.rb720p -> VideoResolutionOption.HD_720P
                    else -> VideoResolutionOption.FHD_1080P
                }
                var newRes = requestedRes
                val wants60 = rgFps.checkedRadioButtonId == R.id.rb60fps
                val newFps = if (wants60) 60 else 30

                if (wants60 && !can60AtCurrentResolution) {
                    val targetArea = newRes.width.toLong() * newRes.height
                    val best60Size = sixtyFpsSizes
                        .filter { it.width.toLong() * it.height <= targetArea }
                        .maxByOrNull { it.width.toLong() * it.height }
                        ?: sixtyFpsSizes.minByOrNull { it.width.toLong() * it.height }

                    if (best60Size != null) {
                        val bestArea = best60Size.width.toLong() * best60Size.height
                        newRes = when {
                            bestArea >= 3840L * 2160L -> VideoResolutionOption.UHD_4K
                            bestArea >= 1920L * 1080L -> VideoResolutionOption.FHD_1080P
                            else -> VideoResolutionOption.HD_720P
                        }
                    }
                }
                val newBitrate = minMbps + seekBitrate.progress
                val selectedArea = newRes.width.toLong() * newRes.height
                val selectedIs4k = selectedArea >= 3840L * 2160L
                val selectedIs1080p = selectedArea >= 1920L * 1080L
                val hevcSupportsSelected = if (newFps >= 60) {
                    when {
                        selectedIs4k -> report?.encoder?.hevcSupports4k60 == true
                        selectedIs1080p -> report?.encoder?.hevcSupports1080p60 == true
                        else -> report?.encoder?.hevcSupports720p60 == true
                    }
                } else {
                    when {
                        selectedIs4k -> report?.encoder?.hevcSupports4k30 == true
                        selectedIs1080p -> report?.encoder?.hevcSupports1080p30 == true
                        else -> report?.encoder?.hevcSupports720p30 == true
                    }
                }
                val avcSupportsSelected = if (newFps >= 60) {
                    when {
                        selectedIs4k -> report?.encoder?.avcSupports4k60 == true
                        selectedIs1080p -> report?.encoder?.avcSupports1080p60 == true
                        else -> report?.encoder?.avcSupports720p60 == true
                    }
                } else {
                    when {
                        selectedIs4k -> report?.encoder?.avcSupports4k30 == true
                        selectedIs1080p -> report?.encoder?.avcSupports1080p30 == true
                        else -> report?.encoder?.avcSupports720p30 == true
                    }
                }
                val newUseHevc = when {
                    !switchHevc.isChecked -> false
                    hevcSupportsSelected -> true
                    avcSupportsSelected -> false
                    else -> switchHevc.isChecked
                }
                val needsRebind = newRes != current.resolution || newFps != current.targetFps
                settingsManager.update {
                    it.copy(
                        resolution = newRes,
                        targetFps = newFps,
                        videoBitrateMbps = newBitrate,
                        useHevc = newUseHevc,
                        recordAudio = switchAudio.isChecked,
                        performanceProfile = newPerf
                    )
                }
                if (wants60 && newRes != requestedRes) {
                    Toast.makeText(
                        context,
                        "Resolution adjusted to a stream size supported at 60 FPS.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                if (needsRebind) onRebindRequested()
                }
            }
            .setNegativeButton("Cancel", null)
            .create()

        // Give the ScrollView a bounded viewport on portrait phones; otherwise
        // AlertDialog can measure the custom view to the full content height and
        // clip lower controls such as the hardware report and remaining options.
        val dialogWidth = (context.resources.displayMetrics.widthPixels * 0.94f).toInt()
        val dialogHeight = (context.resources.displayMetrics.heightPixels * 0.82f).toInt()
        dialog.setOnShowListener {
            dialog.window?.setLayout(dialogWidth, dialogHeight)
        }
        dialog.show()
    }

    private fun resolveRequestedStreamSize(
        lens: CameraLensInfo?,
        requested: Size
    ): Size? {
        val supported = lens?.supportedVideoSizes.orEmpty()
        if (supported.isEmpty()) return null

        return supported.firstOrNull {
            it.width == requested.width && it.height == requested.height
        } ?: supported
            .filter {
                it.width <= requested.width && it.height <= requested.height
            }
            .maxByOrNull {
                it.width.toLong() * it.height
            } ?: supported.minByOrNull {
                kotlin.math.abs(
                    it.width.toLong() * it.height -
                        requested.width.toLong() * requested.height
                )
            }
    }

    private fun buildHardwareSummary(
        report: DeviceCapabilityReport?,
        lens: CameraLensInfo?,
        actualPreviewResolution: Size?,
        negotiatedFrameRateRange: Range<Int>?,
        maximumResolutionJpegAvailable: Boolean,
        fullSensorRawJpegAvailable: Boolean
    ): String {
        if (report == null) return "Detecting device capabilities..."
        return buildString {
            appendLine("Device: ${report.deviceModel}")
            appendLine("SoC: ${report.hardwareSoC} | RAM: ${report.totalRamMb} MB | GLES ${report.glEsVersion}")
            val gyroDetected = report.sensors.hasGyroscope || report.sensors.hasUncalibratedGyro
            val rotationVectorDetected =
                report.sensors.hasGameRotationVector || report.sensors.hasRotationVector
            appendLine(
                "Sensors: Gyro=${gyroDetected} (uncalibrated=${report.sensors.hasUncalibratedGyro}), " +
                    "Accel=${report.sensors.hasAccelerometer}, RotationVector=${rotationVectorDetected}"
            )
            appendLine("Encoders: AVC 4K30=${report.encoder.avcSupports4k30}, 4K60=${report.encoder.avcSupports4k60}, 1080p60=${report.encoder.avcSupports1080p60}, 720p60=${report.encoder.avcSupports720p60}")
            appendLine("          HEVC 4K30=${report.encoder.hevcSupports4k30}, 4K60=${report.encoder.hevcSupports4k60}, 1080p60=${report.encoder.hevcSupports1080p60}, 720p60=${report.encoder.hevcSupports720p60}")
            appendLine("Negotiated CameraX preview stream=${actualPreviewResolution?.let { "${it.width}x${it.height}" } ?: "not bound"}")
            appendLine("Selected CameraX session FPS range=${negotiatedFrameRateRange?.let { "${it.lower}-${it.upper}" } ?: "unknown"}")
            if (lens != null) {
                appendLine("Active Camera [${lens.label}] HW=${lens.hardwareLevelLabel}")
                appendLine("  ManualSensor=${lens.supportsManualSensor}, ManualWB=${lens.supportsManualPostProcessing}, MF=${lens.supportsManualFocus}")
                appendLine("  OIS=${lens.supportsOis}, DeviceEIS=${lens.supportsDeviceEis}, 4K=${lens.supports4k}, 60fps=${lens.supports60Fps}")
                appendLine("  Native Camera2 48 MP JPEG=${maximumResolutionJpegAvailable}, RAW=${lens.supportsRawCapture}, CameraX RAW+JPEG=${fullSensorRawJpegAvailable}")
                appendLine("  AF modes=${lens.supportedAfModes}, AE anti-banding=${lens.supportedAntibandingModes}")
                appendLine("  Edge modes=${lens.supportedEdgeModes}, Noise reduction modes=${lens.supportedNoiseReductionModes}")
                val has60AeRange = lens.supportedFpsRanges.any {
                    it.lower <= 60 && it.upper >= 60
                }
                val hasFixed60AeRange = lens.supportedFpsRanges.any {
                    it.lower == 60 && it.upper == 60
                }
                val fpsAvailabilityDetail = when {
                    !has60AeRange -> "Camera2 does not expose an AE range that includes 60 FPS"
                    !hasFixed60AeRange -> "Adaptive 60 FPS range exposed; AE may lower FPS in dim scenes"
                    lens.supported60FpsRecordingSizes.isNotEmpty() ->
                        "Camera2 MediaRecorder output streams exposed; fixed or adaptive 60 FPS AE range will be selected"
                    lens.supported60FpsSizes.isEmpty() -> "No 60 FPS preview or recorder stream passed frame-duration checks"
                    else -> "60 FPS preview stream sizes listed below"
                }
                appendLine("  60 FPS status: $fpsAvailabilityDetail")
                appendLine("  AE FPS ranges=${lens.supportedFpsRanges}")
                appendLine("  60 FPS preview stream sizes=${lens.supported60FpsSizes.joinToString { "${it.width}x${it.height}" }}")
                appendLine("  60 FPS recorder stream sizes=${lens.supported60FpsRecordingSizes.joinToString { "${it.width}x${it.height}" }}")
                appendLine("  Constrained high-speed modes=${lens.constrainedHighSpeedVideoModes.joinToString()}")
                appendLine("  JPEG sizes=${lens.supportedPhotoSizes.joinToString { size ->
                    val mp = size.width.toLong() * size.height / 1_000_000.0
                    String.format(java.util.Locale.US, "%.1fMP(%dx%d)", mp, size.width, size.height)
                }}")
                appendLine("  Maximum-resolution JPEG sizes=${lens.maximumResolutionPhotoSizes.joinToString { size ->
                    val mp = size.width.toLong() * size.height / 1_000_000.0
                    String.format(java.util.Locale.US, "%.1fMP(%dx%d)", mp, size.width, size.height)
                }}")
                appendLine("  ISO=${lens.isoRange}, ExpNs=${lens.exposureTimeRangeNs}")
            }
        }.trim()
    }
}
