package com.example.steadycam.camera

import android.util.Range
import android.util.Rational
import android.util.Size

data class CameraLensInfo(
    /** Unique selection key: standalone camera ID, or physical camera ID for a hidden module. */
    val cameraId: String,
    /** CameraX logical camera that owns this lens. Equals cameraId for standalone cameras. */
    val logicalCameraId: String = cameraId,
    /** Non-null when this lens is selected as a physical member of a logical multi-camera. */
    val physicalCameraId: String? = null,
    /** Approximate 35mm-equivalent focal length, used to compare lenses with different sensor sizes. */
    val equivalentFocalLength35mm: Float? = null,
    /** Optical-equivalent zoom relative to the main rear wide camera. */
    val opticalZoomFactor: Float? = null,
    val label: String,
    val lensFacing: Int,
    val isFront: Boolean,
    val sensorOrientationDeg: Int,
    val focalLengthsMm: FloatArray,
    val hardwareLevelLabel: String,
    val supportsManualSensor: Boolean,
    val supportsManualPostProcessing: Boolean,
    val supportsReadSensorSettings: Boolean,
    val supportsRawCapture: Boolean,
    val supportsUltraHighResolutionSensor: Boolean = false,
    val supportsOis: Boolean,
    val supportsDeviceEis: Boolean,
    val supportsManualFocus: Boolean,
    val minFocusDistanceDiopters: Float,
    val isoRange: Range<Int>?,
    val exposureTimeRangeNs: Range<Long>?,
    val aeCompensationRange: Range<Int>,
    val aeCompensationStep: Rational,
    val supportedAwbModes: List<Int>,
    val supportedAfModes: List<Int> = emptyList(),
    val supportedAntibandingModes: List<Int> = emptyList(),
    val supportedEdgeModes: List<Int>,
    val supportedNoiseReductionModes: List<Int>,
    val supportedFpsRanges: List<Range<Int>>,
    /** SurfaceTexture output sizes whose advertised AE ranges and stream timing allow 60 fps. */
    val supported60FpsSizes: List<Size>,
    /** MediaRecorder-compatible stream sizes whose advertised timing permits 60 fps. */
    val supported60FpsRecordingSizes: List<Size> = emptyList(),
    val supportedVideoSizes: List<Size>,
    val supportedPhotoSizes: List<Size>,
    /** JPEG sizes exposed only in SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION, if available. */
    val maximumResolutionPhotoSizes: List<Size> = emptyList(),
    val maxZoomRatio: Float,
    val supports4k: Boolean,
    val supports60Fps: Boolean,
    val supports4k60Fps: Boolean,
    /** High-speed constrained-session combinations reported by Camera2, e.g. 1920x1080@60-120fps. */
    val constrainedHighSpeedVideoModes: List<String> = emptyList(),
    /** MediaRecorder outputs whose minimum frame duration permits normal 30 FPS video. */
    val supported30FpsRecordingSizes: List<Size> = emptyList()
)

data class EncoderCapabilityReport(
    val avcSupported: Boolean,
    val hevcSupported: Boolean,
    val avcMaxSize: Size?,
    val hevcMaxSize: Size?,
    val avcMaxBitrateBps: Int,
    val hevcMaxBitrateBps: Int,
    val avcSupports4k30: Boolean,
    val avcSupports4k60: Boolean,
    val hevcSupports4k60: Boolean,
    val avcSupports1080p60: Boolean,
    val hevcSupports1080p60: Boolean = false,
    val hevcSupports4k30: Boolean = false,
    val avcSupports720p60: Boolean = false,
    val hevcSupports720p60: Boolean = false,
    val avcHardwareAccelerated: Boolean = false,
    val hevcHardwareAccelerated: Boolean = false,
    val avc4k60EncoderName: String? = null,
    val hevc4k60EncoderName: String? = null
)

data class SensorCapabilityReport(
    val hasGyroscope: Boolean,
    val hasUncalibratedGyro: Boolean,
    val hasAccelerometer: Boolean,
    val hasGameRotationVector: Boolean,
    val hasRotationVector: Boolean,
    val gyroName: String?,
    val accelName: String?
)

data class DeviceCapabilityReport(
    val deviceModel: String,
    val hardwareSoC: String,
    val totalRamMb: Long,
    val glEsVersion: String,
    val lenses: List<CameraLensInfo>,
    val encoder: EncoderCapabilityReport,
    val sensors: SensorCapabilityReport
)
