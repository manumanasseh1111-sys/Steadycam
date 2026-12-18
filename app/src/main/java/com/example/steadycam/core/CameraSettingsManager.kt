package com.example.steadycam.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CaptureMode { PHOTO, VIDEO }

enum class StabilizationMode(val label: String, val description: String) {
    OFF("Off", "Raw sensor feed with no EIS or horizon correction"),
    HARDWARE_ONLY("OIS / Device EIS", "Uses camera hardware OIS & Camera2 EIS when available"),
    GYRO_CINEMATIC("Gyro EIS", "Sensor-fused gyroscope smoothing + dynamic crop compensation"),
    HORIZON_LEVEL("Horizon Level", "Gravity-aware roll leveling up to ±45° with edge-safe crop compensation"),
    HORIZON_LOCK("Horizon Lock 360°", "Full 360° roll correction at native 1.0x; uncaptured corners stay black instead of duplicating image content")
}

enum class VideoResolutionOption(val width: Int, val height: Int, val label: String) {
    UHD_4K(3840, 2160, "4K UHD"),
    FHD_1080P(1920, 1080, "1080p FHD"),
    HD_720P(1280, 720, "720p HD")
}

enum class PhotoResolutionOption(val targetMegapixels: Long) {
    MP_12(12_000_000L),
    MP_48(48_000_000L)
}

enum class WhiteBalancePreset(val label: String, val kelvin: Int, val awbMode: Int?) {
    AUTO("Auto", 5500, 1), // CONTROL_AWB_MODE_AUTO
    DAYLIGHT("Daylight", 5600, 5), // CONTROL_AWB_MODE_DAYLIGHT
    CLOUDY("Cloudy", 6500, 6), // CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
    SHADE("Shade", 7500, 8), // CONTROL_AWB_MODE_SHADE
    TUNGSTEN("Tungsten", 3200, 2), // CONTROL_AWB_MODE_INCANDESCENT
    FLUORESCENT("Fluorescent", 4200, 3), // CONTROL_AWB_MODE_FLUORESCENT
    MANUAL("Manual K", 5200, 0) // CONTROL_AWB_MODE_OFF -> RGB Gains
}

data class CameraSettingsState(
    val captureMode: CaptureMode = CaptureMode.VIDEO,
    val resolution: VideoResolutionOption = VideoResolutionOption.FHD_1080P,
    val photoResolution: PhotoResolutionOption = PhotoResolutionOption.MP_12,
    val targetFps: Int = 30,
    val videoBitrateMbps: Int = 35,
    val recordAudio: Boolean = true,
    val useHevc: Boolean = false,
    val stabilizationMode: StabilizationMode = StabilizationMode.GYRO_CINEMATIC,
    val stabilizationStrength: Float = 0.75f,
    val aiTrackingEnabled: Boolean = true,
    val aiPhotoEnhanceEnabled: Boolean = true,
    val liveVideoEnhancementEnabled: Boolean = true,
    val aiAutoExposureAssist: Boolean = true,
    val showGrid: Boolean = true,
    val showHorizonIndicator: Boolean = true,
    val showHistogram: Boolean = false,
    val showDevPerfHud: Boolean = false,
    val performanceProfile: PerformanceProfile = PerformanceProfile.BALANCED,
    val selectedLutId: String = "none",
    val beforeAfterCompare: Boolean = false,
    val beforeAfterSplit: Float = 0.5f
)

/**
 * Persists user camera preferences and exposes reactive state to all engines & UI layers.
 */
class CameraSettingsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("steadycam_pro_prefs", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(loadInitial())
    val state: StateFlow<CameraSettingsState> = _state.asStateFlow()

    private fun loadInitial(): CameraSettingsState {
        // Version 2 enables exposure assistance by default for existing installs.
        // The user can still switch it off; subsequent launches respect that choice.
        if (!prefs.getBoolean("photo_exposure_assist_v2_migrated", false)) {
            prefs.edit()
                .putBoolean("ai_ae_assist", true)
                .putBoolean("photo_exposure_assist_v2_migrated", true)
                .apply()
        }

        val resName = prefs.getString("resolution", VideoResolutionOption.FHD_1080P.name)
        val stabName = prefs.getString("stabilization_mode", StabilizationMode.GYRO_CINEMATIC.name)
        val profName = prefs.getString("perf_profile", PerformanceProfile.BALANCED.name)
        return CameraSettingsState(
            captureMode = CaptureMode.entries.firstOrNull {
                it.name == prefs.getString("capture_mode", CaptureMode.VIDEO.name)
            } ?: CaptureMode.VIDEO,
            resolution = VideoResolutionOption.entries.firstOrNull { it.name == resName }
                ?: VideoResolutionOption.FHD_1080P,
            photoResolution = PhotoResolutionOption.entries.firstOrNull {
                it.name == prefs.getString("photo_resolution", PhotoResolutionOption.MP_12.name)
            } ?: PhotoResolutionOption.MP_12,
            targetFps = prefs.getInt("target_fps", 30),
            videoBitrateMbps = prefs.getInt("video_bitrate_mbps", 35),
            recordAudio = prefs.getBoolean("record_audio", true),
            useHevc = prefs.getBoolean("use_hevc", false),
            stabilizationMode = StabilizationMode.entries.firstOrNull { it.name == stabName }
                ?: StabilizationMode.GYRO_CINEMATIC,
            stabilizationStrength = prefs.getFloat("stabilization_strength", 0.75f),
            aiTrackingEnabled = prefs.getBoolean("ai_tracking", true),
            aiPhotoEnhanceEnabled = prefs.getBoolean("ai_enhance", true),
            liveVideoEnhancementEnabled = prefs.getBoolean("live_video_enhance", true),
            aiAutoExposureAssist = prefs.getBoolean("ai_ae_assist", true),
            showGrid = prefs.getBoolean("show_grid", true),
            showHorizonIndicator = prefs.getBoolean("show_horizon", true),
            showHistogram = prefs.getBoolean("show_histogram", false),
            showDevPerfHud = prefs.getBoolean("show_dev_hud", false),
            performanceProfile = PerformanceProfile.entries.firstOrNull { it.name == profName }
                ?: PerformanceProfile.BALANCED,
            selectedLutId = prefs.getString("selected_lut", "none") ?: "none"
        )
    }

    fun update(transform: (CameraSettingsState) -> CameraSettingsState) {
        val updated = transform(_state.value)
        _state.value = updated
        persist(updated)
    }

    private fun persist(s: CameraSettingsState) {
        prefs.edit()
            .putString("capture_mode", s.captureMode.name)
            .putString("resolution", s.resolution.name)
            .putString("photo_resolution", s.photoResolution.name)
            .putInt("target_fps", s.targetFps)
            .putInt("video_bitrate_mbps", s.videoBitrateMbps)
            .putBoolean("record_audio", s.recordAudio)
            .putBoolean("use_hevc", s.useHevc)
            .putString("stabilization_mode", s.stabilizationMode.name)
            .putFloat("stabilization_strength", s.stabilizationStrength)
            .putBoolean("ai_tracking", s.aiTrackingEnabled)
            .putBoolean("ai_enhance", s.aiPhotoEnhanceEnabled)
            .putBoolean("live_video_enhance", s.liveVideoEnhancementEnabled)
            .putBoolean("ai_ae_assist", s.aiAutoExposureAssist)
            .putBoolean("show_grid", s.showGrid)
            .putBoolean("show_horizon", s.showHorizonIndicator)
            .putBoolean("show_histogram", s.showHistogram)
            .putBoolean("show_dev_hud", s.showDevPerfHud)
            .putString("perf_profile", s.performanceProfile.name)
            .putString("selected_lut", s.selectedLutId)
            .apply()
    }
}
