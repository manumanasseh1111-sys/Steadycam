package com.example.steadycam.camera

import android.annotation.SuppressLint
import android.Manifest
import android.content.pm.PackageManager
import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import android.util.Range
import android.util.Rational
import android.util.Size

/**
 * Inspects actual Camera2 characteristics, MediaCodec hardware encoders,
 * motion sensors, and OpenGL ES capabilities on the running device.
 */
class CameraCapabilitiesDetector(private val context: Context) {

    fun detectAll(): DeviceCapabilityReport {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val glEsVersion = am.deviceConfigurationInfo.glEsVersion

        val lenses = detectCameraLenses()
        val encoder = detectEncoderCapabilities()
        val sensors = detectSensors()

        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL} (${Build.HARDWARE})"
        } else {
            Build.HARDWARE
        }

        return DeviceCapabilityReport(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            hardwareSoC = soc,
            totalRamMb = totalRamMb,
            glEsVersion = glEsVersion,
            lenses = lenses,
            encoder = encoder,
            sensors = sensors
        )
    }

    @SuppressLint("MissingPermission")
    private fun detectCameraLenses(): List<CameraLensInfo> {
        // Lens enumeration uses CameraManager APIs protected by CAMERA permission.
        // The app can reach this during startup before the permission dialog has
        // been accepted, so return an empty capability list until it is granted.
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val result = mutableListOf<CameraLensInfo>()
        val logicalPhysicalPairs = mutableListOf<Pair<String, String>>()
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return emptyList()

        // Establish the main rear camera reference using 35mm-equivalent focal
        // length when available. Raw focal lengths alone are not comparable across
        // sensors with different physical sizes.
        val rearPrimaryEntry = ids.firstNotNullOfOrNull { id ->
            runCatching {
                val chars = manager.getCameraCharacteristics(id)
                val capabilities =
                    chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                val isLogicalRear = chars.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    capabilities.contains(
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
                    )
                if (isLogicalRear) id to chars else null
            }.getOrNull()
        } ?: ids.firstNotNullOfOrNull { id ->
            runCatching {
                val chars = manager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
                ) id to chars else null
            }.getOrNull()
        }
        val rearPrimaryId = rearPrimaryEntry?.first
        val rearPrimaryCharacteristics = rearPrimaryEntry?.second
        val rearFocalPrimary = rearPrimaryCharacteristics
            ?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: 4.7f
        val rearEquivalentPrimary =
            rearPrimaryCharacteristics?.let(::equivalentFocalLength35mm)

        for (id in ids) {
            runCatching {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                    ?: CameraCharacteristics.LENS_FACING_BACK
                val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT
                val sensorOrientationDeg =
                    chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
                ) {
                    runCatching { chars.physicalCameraIds }
                        .getOrDefault(emptySet())
                        .forEach { physicalId -> logicalPhysicalPairs += id to physicalId }
                }
                val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
                val hwLabel = when (hwLevel) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                    else -> "LEGACY"
                }

                val supportsManualSensor =
                    caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
                val supportsManualPost =
                    caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
                val supportsReadSettings =
                    caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS)
                val supportsRawCapture =
                    caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                val supportsUltraHighResolutionSensor =
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        caps.contains(
                            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR
                        )

                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?: intArrayOf()
                val supportsOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

                val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    ?: intArrayOf()
                val supportsDeviceEis = eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)

                val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val supportsManualFocus = minFocus > 0f && supportsManualSensor

                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
                val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)

                val awbModes = (
                    chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
                ).toList()
                val afModes = (
                    chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
                ).toList()
                val antibandingModes = (
                    chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
                        ?: intArrayOf()
                ).toList()
                val edgeModes = (
                    chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
                ).toList()
                val noiseReductionModes = (
                    chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                        ?: intArrayOf()
                ).toList()
                val fpsRanges = (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()).toList()

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val surfaceTextureSizes = runCatching {
                    map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                }.getOrDefault(emptyList())
                // SteadyCam's camera input is a CameraX Preview Surface backed by
                // SurfaceTexture. MediaRecorder-only sizes cannot be used by this GL path.
                val videoSizes = surfaceTextureSizes.distinct()

                // A normal Camera2 capture session may advertise either a fixed
                // 60-60 FPS range or an adaptive range such as 30-60 FPS. The latter
                // can reach 60 FPS in adequate light, but AE may reduce the rate in
                // dim scenes. CameraX SessionConfig performs the final exact
                // use-case-combination check before the session is bound.
                val has60FpsAeRange = fpsRanges.any {
                    it.lower <= 60 && it.upper >= 60
                }
                // Only PRIVATE/SurfaceTexture sizes belong to SteadyCam's
                // CameraX -> OpenGL -> MediaCodec path. Keep stream sizes whose
                // minimum frame duration is compatible with 60 FPS. A zero duration
                // is vendor-reported as unknown on some HALs; retain it here and
                // let CameraX's per-SessionConfig query make the final decision.
                val supported60FpsSizes = if (
                    has60FpsAeRange && map != null && surfaceTextureSizes.isNotEmpty()
                ) {
                    surfaceTextureSizes.filter { size ->
                        val minFrameDurationNs = runCatching {
                            map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
                        }.getOrDefault(Long.MAX_VALUE)
                        minFrameDurationNs == 0L || minFrameDurationNs <= 16_700_000L
                    }
                } else {
                    emptyList()
                }

                // Direct CameraX VideoCapture uses a recorder-compatible camera output.
                // Some OEMs report its stream timings differently from SurfaceTexture preview.
                val mediaRecorderSizes = runCatching {
                    map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
                }.getOrDefault(emptyList())
                val regular60FpsRecorderSizes = if (
                    has60FpsAeRange && map != null && mediaRecorderSizes.isNotEmpty()
                ) {
                    mediaRecorderSizes.filter { size ->
                        val minFrameDurationNs = runCatching {
                            map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
                        }.getOrDefault(Long.MAX_VALUE)
                        minFrameDurationNs == 0L || minFrameDurationNs <= 16_700_000L
                    }
                } else {
                    emptyList()
                }
                // Constrained high-speed sessions have a separate, authoritative
                // size/FPS table. Several vendor HALs (including some OnePlus builds)
                // omit these modes from getOutputSizes(MediaRecorder::class.java),
                // even though Camera2 accepts a recorder surface in the constrained
                // high-speed session. Do not intersect the high-speed list with the
                // regular MediaRecorder list or valid 4K60 modes disappear before
                // Camera2 gets a chance to configure and validate them.
                val constrained60FpsRecorderSizes = if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && map != null
                ) {
                    map.highSpeedVideoSizes.filter { size ->
                        map.getHighSpeedVideoFpsRangesFor(size).any { range ->
                            range.lower <= 60 && range.upper >= 60
                        }
                    }
                } else {
                    emptyList()
                }
                val supported60FpsRecordingSizes =
                    (regular60FpsRecorderSizes + constrained60FpsRecorderSizes).distinct()
                val has30FpsAeRange = fpsRanges.any {
                    it.lower <= 30 && it.upper >= 30
                }
                val supported30FpsRecordingSizes = if (
                    has30FpsAeRange && map != null && mediaRecorderSizes.isNotEmpty()
                ) {
                    mediaRecorderSizes.filter { size ->
                        val minFrameDurationNs = runCatching {
                            map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
                        }.getOrDefault(Long.MAX_VALUE)
                        minFrameDurationNs == 0L || minFrameDurationNs <= 33_333_333L
                    }
                } else {
                    emptyList()
                }
                val regularPhotoSizes = runCatching {
                    map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                }.getOrDefault(emptyList())
                // Camera2 exposes additional slow high-resolution JPEG streams separately
                // on devices that support them. Include these for full-resolution stills.
                val highResolutionPhotoSizes = runCatching {
                    map?.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                }.getOrDefault(emptyList())
                val photoSizes = (regularPhotoSizes + highResolutionPhotoSizes)
                    .distinct()
                    .sortedBy { it.width.toLong() * it.height.toLong() }

                val maximumResolutionPhotoSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        val maximumResolutionMap = chars.get(
                            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION
                        )
                        val normalMaximum = maximumResolutionMap
                            ?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                        val slowMaximum = maximumResolutionMap
                            ?.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                        (normalMaximum + slowMaximum).distinct()
                            .sortedBy { it.width.toLong() * it.height.toLong() }
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }

                val constrainedHighSpeedModes = runCatching {
                    map?.highSpeedVideoSizes.orEmpty().flatMap { size ->
                        map?.getHighSpeedVideoFpsRangesFor(size).orEmpty().map { fpsRange ->
                            "${size.width}x${size.height}@${fpsRange.lower}-${fpsRange.upper}fps"
                        }
                    }
                }.getOrDefault(emptyList())

                val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?: floatArrayOf(rearFocalPrimary)

                // Camera stream dimensions may be landscape- or portrait-oriented.
                val supports4k = videoSizes.any {
                    maxOf(it.width, it.height) >= 3840 &&
                        minOf(it.width, it.height) >= 2160
                }
                val supports60Fps =
                    supported60FpsSizes.isNotEmpty() || supported60FpsRecordingSizes.isNotEmpty()
                val supports4k60 =
                    (supported60FpsSizes + supported60FpsRecordingSizes).any {
                        maxOf(it.width, it.height) >= 3840 &&
                            minOf(it.width, it.height) >= 2160
                    }

                val equivalentFocal = equivalentFocalLength35mm(chars)
                val rawFocal = focalLengths.firstOrNull() ?: rearFocalPrimary
                val opticalFactor = when {
                    equivalentFocal != null && rearEquivalentPrimary != null &&
                        rearEquivalentPrimary > 0f ->
                        equivalentFocal / rearEquivalentPrimary
                    rawFocal > 0f && rearFocalPrimary > 0f ->
                        rawFocal / rearFocalPrimary
                    else -> 1f
                }.takeIf { it.isFinite() && it > 0f } ?: 1f

                val label = if (isFront) {
                    "Front (${id})"
                } else {
                    when {
                        opticalFactor < 0.78f -> String.format(
                            java.util.Locale.US, "%.1fx Ultra-Wide (%s)", opticalFactor, id
                        )
                        opticalFactor > 1.55f -> String.format(
                            java.util.Locale.US, "%.1fx Tele (%s)", opticalFactor, id
                        )
                        id == rearPrimaryId -> "1x Wide (${id})"
                        else -> "Rear (${id})"
                    }
                }

                result += CameraLensInfo(
                    cameraId = id,
                    logicalCameraId = id,
                    equivalentFocalLength35mm = equivalentFocal,
                    opticalZoomFactor = opticalFactor,
                    label = label,
                    lensFacing = facing,
                    isFront = isFront,
                    sensorOrientationDeg = sensorOrientationDeg,
                    focalLengthsMm = focalLengths,
                    hardwareLevelLabel = hwLabel,
                    supportsManualSensor = supportsManualSensor,
                    supportsManualPostProcessing = supportsManualPost,
                    supportsReadSensorSettings = supportsReadSettings,
                    supportsRawCapture = supportsRawCapture,
                    supportsUltraHighResolutionSensor = supportsUltraHighResolutionSensor,
                    supportsOis = supportsOis,
                    supportsDeviceEis = supportsDeviceEis,
                    supportsManualFocus = supportsManualFocus,
                    minFocusDistanceDiopters = minFocus,
                    isoRange = isoRange,
                    exposureTimeRangeNs = expRange,
                    aeCompensationRange = aeRange,
                    aeCompensationStep = aeStep,
                    supportedAwbModes = awbModes,
                    supportedAfModes = afModes,
                    supportedAntibandingModes = antibandingModes,
                    supportedEdgeModes = edgeModes,
                    supportedNoiseReductionModes = noiseReductionModes,
                    supportedFpsRanges = fpsRanges,
                    supported60FpsSizes = supported60FpsSizes,
                    supported60FpsRecordingSizes = supported60FpsRecordingSizes,
                    supported30FpsRecordingSizes = supported30FpsRecordingSizes,
                    supportedVideoSizes = videoSizes,
                    supportedPhotoSizes = photoSizes,
                    maximumResolutionPhotoSizes = maximumResolutionPhotoSizes,
                    maxZoomRatio = maxZoom,
                    supports4k = supports4k,
                    supports60Fps = supports60Fps,
                    supports4k60Fps = supports4k60,
                    constrainedHighSpeedVideoModes = constrainedHighSpeedModes
                )
            }
        }

        // Expose physical members of a logical rear camera as selectable CameraX
        // lenses. CameraX then binds the logical camera with setPhysicalCameraId(),
        // avoiding unsupported private/OEM camera APIs.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            logicalPhysicalPairs.distinct().forEach { (logicalId, physicalId) ->
                val logicalLens = result.firstOrNull { it.cameraId == logicalId }
                    ?: return@forEach
                val physicalLens = runCatching {
                    val physicalChars = manager.getCameraCharacteristics(physicalId)
                    val facing = physicalChars.get(CameraCharacteristics.LENS_FACING)
                        ?: logicalLens.lensFacing
                    if (facing != CameraCharacteristics.LENS_FACING_BACK) {
                        return@runCatching null
                    }

                    val physicalFocalLengths =
                        physicalChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val physicalEquivalent = equivalentFocalLength35mm(physicalChars)
                    val logicalEquivalent = logicalLens.equivalentFocalLength35mm
                    val rawPhysicalFocal = physicalFocalLengths?.firstOrNull()
                    val rawLogicalFocal = logicalLens.focalLengthsMm.firstOrNull()
                    val relativeFocal = when {
                        physicalEquivalent != null && logicalEquivalent != null &&
                            logicalEquivalent > 0f ->
                            physicalEquivalent / logicalEquivalent
                        rawPhysicalFocal != null && rawLogicalFocal != null && rawLogicalFocal > 0f ->
                            rawPhysicalFocal / rawLogicalFocal
                        else -> Float.NaN
                    }

                    // Expose distinct physical rear modules, not just the ultra-wide.
                    // The main module remains represented by its logical parent; physical
                    // modules materially wider or longer than that parent become selectable.
                    if (!relativeFocal.isFinite() || relativeFocal <= 0f ||
                        (relativeFocal >= 0.85f && relativeFocal <= 1.15f)
                    ) {
                        return@runCatching null
                    }

                    val lensLabel = if (relativeFocal < 0.85f) "Ultra-Wide" else "Tele"
                    val label = String.format(
                        java.util.Locale.US,
                        "%.1fx %s (%s)",
                        relativeFocal,
                        lensLabel,
                        physicalId
                    )
                    logicalLens.copy(
                        cameraId = "$logicalId@$physicalId",
                        logicalCameraId = logicalId,
                        physicalCameraId = physicalId,
                        equivalentFocalLength35mm = physicalEquivalent,
                        opticalZoomFactor = relativeFocal,
                        focalLengthsMm = physicalFocalLengths ?: logicalLens.focalLengthsMm,
                        label = label
                    )
                }.getOrNull()

                if (physicalLens != null) {
                    // Keep both routes: some CameraX implementations expose this
                    // module as an independently selectable camera, while others
                    // require selecting it through its logical parent.
                    result.removeAll { it.cameraId == physicalLens.cameraId }
                    result += physicalLens
                }
            }
        }
        return result
    }

    private fun equivalentFocalLength35mm(
        characteristics: android.hardware.camera2.CameraCharacteristics
    ): Float? {
        val focalLength = characteristics
            .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()
            ?: return null
        val sensorSize = characteristics
            .get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            ?: return null
        val sensorDiagonal = kotlin.math.sqrt(
            sensorSize.width.toDouble() * sensorSize.width +
                sensorSize.height.toDouble() * sensorSize.height
        ).toFloat()
        if (sensorDiagonal <= 0f) return null
        return focalLength * 43.266615f / sensorDiagonal
    }

    private data class HardwareVideoEncoder(
        val info: MediaCodecInfo,
        val capabilities: MediaCodecInfo.VideoCapabilities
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

    private fun videoEncoderCandidates(mime: String): List<HardwareVideoEncoder> {
        return MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .asSequence()
            .filter { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    isHardwareEncoder(info)
            }
            .mapNotNull { info ->
                val caps: MediaCodecInfo.CodecCapabilities =
                    runCatching { info.getCapabilitiesForType(mime) }
                        .getOrNull() ?: return@mapNotNull null

                // videoCapabilities is nullable in Android's platform API.
                // A codec without it cannot encode a sized video stream, so skip it.
                val videoCaps: MediaCodecInfo.VideoCapabilities =
                    caps.videoCapabilities ?: return@mapNotNull null

                if (!caps.colorFormats.contains(
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                ) {
                    null
                } else {
                    HardwareVideoEncoder(info, videoCaps)
                }
            }
            .sortedBy { it.info.name }
            .toList()
    }

    private fun encoderForMode(
        candidates: List<HardwareVideoEncoder>,
        width: Int,
        height: Int,
        fps: Double
    ): HardwareVideoEncoder? {
        return candidates.firstOrNull { candidate ->
            runCatching {
                candidate.capabilities.areSizeAndRateSupported(width, height, fps) ||
                    candidate.capabilities.areSizeAndRateSupported(height, width, fps)
            }.getOrDefault(false)
        }
    }

    private fun detectEncoderCapabilities(): EncoderCapabilityReport {
        // Report only hardware encoders here. A software codec claiming 4K60
        // support is not a useful guarantee for a live camera/GL pipeline.
        val avcCandidates = videoEncoderCandidates(MediaFormat.MIMETYPE_VIDEO_AVC)
        val hevcCandidates = videoEncoderCandidates(MediaFormat.MIMETYPE_VIDEO_HEVC)
        val avcBest = avcCandidates.firstOrNull()
        val hevcBest = hevcCandidates.firstOrNull()

        val avc4k30 = encoderForMode(avcCandidates, 3840, 2160, 30.0)
        val avc4k60 = encoderForMode(avcCandidates, 3840, 2160, 60.0)
        val hevc4k30 = encoderForMode(hevcCandidates, 3840, 2160, 30.0)
        val hevc4k60 = encoderForMode(hevcCandidates, 3840, 2160, 60.0)

        return EncoderCapabilityReport(
            avcSupported = avcBest != null,
            hevcSupported = hevcBest != null,
            avcMaxSize = avcBest?.let {
                Size(it.capabilities.supportedWidths.upper, it.capabilities.supportedHeights.upper)
            },
            hevcMaxSize = hevcBest?.let {
                Size(it.capabilities.supportedWidths.upper, it.capabilities.supportedHeights.upper)
            },
            avcMaxBitrateBps = avcBest?.capabilities?.bitrateRange?.upper ?: 0,
            hevcMaxBitrateBps = hevcBest?.capabilities?.bitrateRange?.upper ?: 0,
            avcSupports4k30 = avc4k30 != null,
            avcSupports4k60 = avc4k60 != null,
            hevcSupports4k60 = hevc4k60 != null,
            avcSupports1080p60 = encoderForMode(avcCandidates, 1920, 1080, 60.0) != null,
            hevcSupports1080p60 = encoderForMode(hevcCandidates, 1920, 1080, 60.0) != null,
            hevcSupports4k30 = hevc4k30 != null,
            avcSupports720p60 = encoderForMode(avcCandidates, 1280, 720, 60.0) != null,
            hevcSupports720p60 = encoderForMode(hevcCandidates, 1280, 720, 60.0) != null,
            avcHardwareAccelerated = avcBest != null,
            hevcHardwareAccelerated = hevcBest != null,
            avc4k60EncoderName = avc4k60?.info?.name,
            hevc4k60EncoderName = hevc4k60?.info?.name
        )
    }

    private fun detectSensors(): SensorCapabilityReport {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val uncalGyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gameRot = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        return SensorCapabilityReport(
            hasGyroscope = gyro != null,
            hasUncalibratedGyro = uncalGyro != null,
            hasAccelerometer = accel != null,
            hasGameRotationVector = gameRot != null,
            hasRotationVector = rot != null,
            gyroName = gyro?.name ?: uncalGyro?.name,
            accelName = accel?.name
        )
    }
}
