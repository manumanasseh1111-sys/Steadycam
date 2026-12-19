package com.example.steadycam.camera

import android.hardware.camera2.params.RggbChannelVector
import com.example.steadycam.core.WhiteBalancePreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

data class LiveCameraTelemetry(
    val liveIso: Int? = null,
    val liveExposureTimeNs: Long? = null,
    val liveFocusDiopters: Float? = null,
    val liveFrameDurationNs: Long? = null,
    val liveExposureCompensationIndex: Int? = null,
    val updatedAtElapsedMs: Long = 0L,
    val afStateLabel: String = "AF",
    val aeStateLabel: String = "AE"
)

data class ManualControlsState(
    val activeLens: CameraLensInfo? = null,
    val isAutoExposure: Boolean = true,
    val manualIso: Int = 200,
    val manualShutterNs: Long = 16_666_667L, // 1/60s
    val evIndex: Int = 0,
    val aeLocked: Boolean = false,
    val isAutoFocus: Boolean = true,
    val manualFocusDiopters: Float = 0f,
    val whiteBalancePreset: WhiteBalancePreset = WhiteBalancePreset.AUTO,
    val manualKelvin: Int = 5500,
    val manualTint: Float = 0f,
    val zoomRatio: Float = 1.0f,
    val torchEnabled: Boolean = false,
    val flashMode: Int = 2, // ImageCapture.FLASH_MODE_OFF = 2
    val telemetry: LiveCameraTelemetry = LiveCameraTelemetry()
)

/**
 * Visible zoom presets use optical-equivalent magnification. When the device
 * exposes separate wide / ultra-wide / tele cameras, their focal factor is
 * combined with the active CameraX digital zoom ratio.
 */
object CameraZoomPresets {
    val ratios: List<Float> = listOf(0.6f, 1.0f, 1.5f, 2.0f, 2.5f)

    fun presetAt(index: Int): Float = ratios[index.coerceIn(ratios.indices)]

    fun nearestIndex(ratio: Float): Int =
        ratios.indices.minByOrNull { abs(ratios[it] - ratio) } ?: 1

    fun opticalFactor(lens: CameraLensInfo?): Float =
        opticalFactorForLens(lens?.opticalZoomFactor, lens?.label.orEmpty())

    fun opticalFactorForLens(metadataFactor: Float?, label: String): Float =
        metadataFactor
            ?.takeIf { it.isFinite() && it in 0.1f..10f }
            ?: opticalFactorFromLabel(label)

    fun opticalFactorFromLabel(label: String): Float {
        val match = Regex("""(?i)(\d+(?:\.\d+)?)x""").find(label) ?: return 1f
        return match.groupValues[1].toFloatOrNull()
            ?.takeIf { it.isFinite() && it > 0f }
            ?: 1f
    }

    /**
     * Rear-camera preset routing. The OnePlus 9R exposes main/auxiliary modules
     * as separate camera IDs, so normal zoom presets should use the main module
     * (OIS + highest available photo resolution) and apply digital zoom there.
     */
    fun bestMainRearLens(lenses: List<CameraLensInfo>): CameraLensInfo? {
        val rear = lenses.filterNot { it.isFront }
        val standaloneRear = rear.filter { it.physicalCameraId == null }
        val candidates = standaloneRear.ifEmpty { rear }
        fun maximumPhotoPixels(lens: CameraLensInfo): Long = maxOf(
            lens.maximumResolutionPhotoSizes.maxOfOrNull {
                it.width.toLong() * it.height.toLong()
            } ?: 0L,
            lens.supportedPhotoSizes.maxOfOrNull {
                it.width.toLong() * it.height.toLong()
            } ?: 0L
        )
        return candidates.maxWithOrNull(Comparator { first, second ->
            val priority = compareMainRearLensPriority(
                first.supportsOis,
                maximumPhotoPixels(first),
                second.supportsOis,
                maximumPhotoPixels(second)
            )
            if (priority != 0) {
                priority
            } else {
                first.supportsUltraHighResolutionSensor.compareTo(
                    second.supportsUltraHighResolutionSensor
                )
            }
        })
    }

    fun compareMainRearLensPriority(
        firstSupportsOis: Boolean,
        firstPhotoPixels: Long,
        secondSupportsOis: Boolean,
        secondPhotoPixels: Long
    ): Int {
        val stabilizationPriority = firstSupportsOis.compareTo(secondSupportsOis)
        return if (stabilizationPriority != 0) {
            stabilizationPriority
        } else {
            firstPhotoPixels.compareTo(secondPhotoPixels)
        }
    }

    fun isUltraWideRouteRequest(
        requestedLogicalZoomRatio: Float?,
        preferredOpticalFactor: Float,
        preferredLensSupportsOis: Boolean
    ): Boolean {
        val requested = requestedLogicalZoomRatio?.takeIf {
            it.isFinite() && it > 0f
        }
        return when {
            requested != null -> requested < 0.8f
            preferredLensSupportsOis -> false
            else -> preferredOpticalFactor <= 0.8f
        }
    }

    fun bestLensForPreset(lenses: List<CameraLensInfo>, requestedRatio: Float): CameraLensInfo? {
        // 1x and above presets are digital crops from the main rear camera.
        // Do not let a mislabeled auxiliary camera become the "best" route
        // merely because its reported optical factor sorts below the request.
        if (requestedRatio >= 0.8f) return bestMainRearLens(lenses)

        val rear = lenses.filterNot { it.isFront }
        val compatibleOpticalLenses = rear.filter {
            opticalFactor(it) <= requestedRatio + 0.01f
        }
        if (compatibleOpticalLenses.isEmpty()) return null
        return compatibleOpticalLenses.maxWithOrNull(
            compareBy<CameraLensInfo> { opticalFactor(it) }
                .thenBy { if (it.physicalCameraId != null) 1 else 0 }
        )
    }
}

/**
 * Manages manual photography/cinematography controls and validates all parameters
 * against the active camera lens's real hardware CameraCharacteristics.
 */
class ManualControlsEngine {

    private val _state = MutableStateFlow(ManualControlsState())
    val state: StateFlow<ManualControlsState> = _state.asStateFlow()

    val shutterPresetsNs = listOf(
        1_000_000_000L / 24L,   // 1/24
        1_000_000_000L / 48L,   // 1/48 (180° shutter for 24fps)
        1_000_000_000L / 50L,   // 1/50
        1_000_000_000L / 60L,   // 1/60
        1_000_000_000L / 100L,  // 1/100
        1_000_000_000L / 120L,  // 1/120 (180° shutter for 60fps)
        1_000_000_000L / 250L,  // 1/250
        1_000_000_000L / 500L,  // 1/500
        1_000_000_000L / 1000L, // 1/1000
        1_000_000_000L / 2000L  // 1/2000
    )

    fun onLensSelected(lens: CameraLensInfo) {
        val current = _state.value
        val clampedIso = lens.isoRange?.let { current.manualIso.coerceIn(it.lower, it.upper) }
            ?: current.manualIso
        val clampedExp = lens.exposureTimeRangeNs?.let { current.manualShutterNs.coerceIn(it.lower, it.upper) }
            ?: current.manualShutterNs
        val clampedEv = current.evIndex.coerceIn(lens.aeCompensationRange.lower, lens.aeCompensationRange.upper)
        val clampedFocus = if (lens.supportsManualFocus) {
            current.manualFocusDiopters.coerceIn(0f, lens.minFocusDistanceDiopters)
        } else 0f

        _state.value = current.copy(
            activeLens = lens,
            isAutoExposure = if (!lens.supportsManualSensor) true else current.isAutoExposure,
            isAutoFocus = if (!lens.supportsManualFocus) true else current.isAutoFocus,
            manualIso = clampedIso,
            manualShutterNs = clampedExp,
            evIndex = clampedEv,
            manualFocusDiopters = clampedFocus,
            zoomRatio = 1.0f,
            torchEnabled = false
        )
    }

    fun update(transform: (ManualControlsState) -> ManualControlsState) {
        val next = transform(_state.value)
        val lens = next.activeLens
        val clamped = if (lens != null) {
            next.copy(
                manualIso = lens.isoRange?.let { next.manualIso.coerceIn(it.lower, it.upper) } ?: next.manualIso,
                manualShutterNs = lens.exposureTimeRangeNs?.let { next.manualShutterNs.coerceIn(it.lower, it.upper) }
                    ?: next.manualShutterNs,
                evIndex = next.evIndex.coerceIn(lens.aeCompensationRange.lower, lens.aeCompensationRange.upper),
                manualFocusDiopters = next.manualFocusDiopters.coerceIn(
                    0f,
                    lens.minFocusDistanceDiopters.coerceAtLeast(0f)
                ),
                zoomRatio = next.zoomRatio.coerceIn(0.1f, (lens.maxZoomRatio * CameraZoomPresets.opticalFactor(lens)).coerceAtLeast(1f))
            )
        } else next
        _state.value = clamped
    }

    fun updateLiveTelemetry(telemetry: LiveCameraTelemetry) {
        _state.value = _state.value.copy(telemetry = telemetry)
    }

    companion object {
        fun formatShutterSpeed(ns: Long): String {
            if (ns <= 0L) return "--"
            val sec = ns / 1_000_000_000.0
            return if (sec >= 0.5) {
                String.format("%.1fs", sec)
            } else {
                val denom = (1_000_000_000.0 / ns).toInt().coerceAtLeast(1)
                "1/$denom"
            }
        }

        /**
         * Converts correlated color temperature (2000K-10000K) and green/magenta tint (-50..+50)
         * into Camera2 RGGB white-balance channel gains normalized around 1.0..4.0.
         * Based on Tanner Helland blackbody approximation inverted for sensor gain compensation.
         */
        fun kelvinToRggbGains(kelvin: Int, tint: Float = 0f): RggbChannelVector {
            val g = kelvinToRggbArray(kelvin, tint)
            return RggbChannelVector(g[0], g[1], g[2], g[3])
        }

        fun kelvinToRggbArray(kelvin: Int, tint: Float = 0f): FloatArray {
            val temp = kelvin.coerceIn(2000, 10000) / 100.0
            val rLight = if (temp <= 66.0) 255.0 else (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(1.0, 255.0)
            val gLight = if (temp <= 66.0) {
                (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(1.0, 255.0)
            } else {
                (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(1.0, 255.0)
            }
            val bLight = when {
                temp >= 66.0 -> 255.0
                temp <= 19.0 -> 1.0
                else -> (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(1.0, 255.0)
            }

            // Camera gain compensates illuminant color: warmer scene -> lower red gain / higher blue gain,
            // while setting higher Kelvin in camera UI warms the output image (boosting R vs B).
            val targetR = (rLight / gLight).toFloat()
            val targetB = (bLight / gLight).toFloat()
            val rGain = (1.9f / targetR.coerceAtLeast(0.25f)).coerceIn(0.5f, 4.5f)
            val bGain = (1.6f / targetB.coerceAtLeast(0.25f)).coerceIn(0.5f, 4.5f)
            val tintScale = (1f - tint.coerceIn(-50f, 50f) / 150f).coerceIn(0.6f, 1.4f)

            // Normalize so minimum channel is >= 1.0f (Camera2 HAL requirement on many Qualcomm ISP pipelines)
            val minG = minOf(rGain, tintScale, bGain).coerceAtLeast(0.2f)
            return floatArrayOf(
                (rGain / minG).coerceIn(1f, 8f),
                (tintScale / minG).coerceIn(1f, 8f),
                (tintScale / minG).coerceIn(1f, 8f),
                (bGain / minG).coerceIn(1f, 8f)
            )
        }
    }
}
