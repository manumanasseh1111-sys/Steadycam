package com.example.steadycam.ui

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import com.example.steadycam.R
import com.example.steadycam.camera.CameraLensInfo
import com.example.steadycam.camera.DeviceCapabilityReport
import com.example.steadycam.core.CameraSettingsManager
import com.example.steadycam.core.PerformanceProfile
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
        onRebindRequested: () -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_settings_sheet, null)
        val current = settingsManager.state.value

        val rgRes = view.findViewById<RadioGroup>(R.id.rgResolution)
        val rb4k = view.findViewById<RadioButton>(R.id.rb4k)
        val rb1080 = view.findViewById<RadioButton>(R.id.rb1080p)
        val rb720 = view.findViewById<RadioButton>(R.id.rb720p)

        val can4k = activeLens?.supports4k == true &&
            (report?.encoder?.avcSupports4k30 == true || report?.encoder?.hevcSupports4k60 == true)
        rb4k.text = if (can4k) "4K UHD" else "4K (Fallback)"

        when (current.resolution) {
            VideoResolutionOption.UHD_4K -> rb4k.isChecked = true
            VideoResolutionOption.FHD_1080P -> rb1080.isChecked = true
            VideoResolutionOption.HD_720P -> rb720.isChecked = true
        }

        val rgFps = view.findViewById<RadioGroup>(R.id.rgFps)
        val rb30 = view.findViewById<RadioButton>(R.id.rb30fps)
        val rb60 = view.findViewById<RadioButton>(R.id.rb60fps)
        val can60 = activeLens?.supports60Fps == true
        rb60.text = if (can60) "60 FPS" else "60 FPS (Unavail)"
        rb60.isEnabled = can60
        if (current.targetFps == 60 && can60) rb60.isChecked = true else rb30.isChecked = true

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
        tvReport.text = buildHardwareSummary(report, activeLens)

        AlertDialog.Builder(context)
            .setView(view)
            .setPositiveButton("Apply") { _, _ ->
                val newRes = when (rgRes.checkedRadioButtonId) {
                    R.id.rb4k -> VideoResolutionOption.UHD_4K
                    R.id.rb720p -> VideoResolutionOption.HD_720P
                    else -> VideoResolutionOption.FHD_1080P
                }
                val newFps = if (rgFps.checkedRadioButtonId == R.id.rb60fps && can60) 60 else 30
                val newBitrate = minMbps + seekBitrate.progress
                val newPerf = when (rgPerf.checkedRadioButtonId) {
                    R.id.rbPerfFast -> PerformanceProfile.PERFORMANCE
                    R.id.rbPerfCinematic -> PerformanceProfile.CINEMATIC
                    R.id.rbPerfMax -> PerformanceProfile.MAXIMUM_QUALITY
                    else -> PerformanceProfile.BALANCED
                }

                val needsRebind = newRes != current.resolution || newFps != current.targetFps
                settingsManager.update {
                    it.copy(
                        resolution = newRes,
                        targetFps = newFps,
                        videoBitrateMbps = newBitrate,
                        useHevc = switchHevc.isChecked,
                        recordAudio = switchAudio.isChecked,
                        performanceProfile = newPerf
                    )
                }
                if (needsRebind) onRebindRequested()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildHardwareSummary(
        report: DeviceCapabilityReport?,
        lens: CameraLensInfo?
    ): String {
        if (report == null) return "Detecting device capabilities..."
        return buildString {
            appendLine("Device: ${report.deviceModel}")
            appendLine("SoC: ${report.hardwareSoC} | RAM: ${report.totalRamMb} MB | GLES ${report.glEsVersion}")
            appendLine("Sensors: Gyro=${report.sensors.hasGyroscope}, Accel=${report.sensors.hasAccelerometer}")
            appendLine("Encoders: AVC 4K30=${report.encoder.avcSupports4k30}, 4K60=${report.encoder.avcSupports4k60}, HEVC 4K60=${report.encoder.hevcSupports4k60}")
            if (lens != null) {
                appendLine("Active Camera [${lens.label}] HW=${lens.hardwareLevelLabel}")
                appendLine("  ManualSensor=${lens.supportsManualSensor}, ManualWB=${lens.supportsManualPostProcessing}, MF=${lens.supportsManualFocus}")
                appendLine("  OIS=${lens.supportsOis}, DeviceEIS=${lens.supportsDeviceEis}, 4K=${lens.supports4k}, 60fps=${lens.supports60Fps}")
                appendLine("  ISO=${lens.isoRange}, ExpNs=${lens.exposureTimeRangeNs}")
            }
        }.trim()
    }
}
