package com.example.steadycam.camera

import android.content.Context
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.cameraId
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.UseCase
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.steadycam.core.CameraSettingsState
import com.example.steadycam.core.CaptureMode
import com.example.steadycam.core.SteadyCamEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCamera2Interop::class, ExperimentalZeroShutterLag::class)
class CameraEngine(
    private val context: Context,
    private val capabilitiesDetector: CameraCapabilitiesDetector,
    private val manualControlsEngine: ManualControlsEngine,
    private val camera2Controller: Camera2Controller
) {

    private val cameraScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // Keep Camera2 AE-mode changes and CameraX EV requests in a single ordered path.
    private val liveControlsMutex = Mutex()
    // CameraX allows only one outstanding EV request; wait for convergence before the next.
    private var exposureRequestPending = false

    private val _capabilityReport =
        MutableStateFlow<DeviceCapabilityReport?>(null)

    val capabilityReport: StateFlow<DeviceCapabilityReport?> =
        _capabilityReport.asStateFlow()

    private val _activeCameraId =
        MutableStateFlow<String?>(null)

    val activeCameraId: StateFlow<String?> =
        _activeCameraId.asStateFlow()

    private val _events =
        MutableSharedFlow<SteadyCamEvent>(extraBufferCapacity = 16)

    val events: SharedFlow<SteadyCamEvent> =
        _events.asSharedFlow()

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null

    // Normal rear zoom presets are relative to the selected main sensor, even
    // if an OEM reports a misleading intrinsic ratio for a standalone camera ID.
    private var zoomOpticalFactorOverride: Float? = null

    @Volatile
    private var negotiatedFrameRateRange: Range<Int>? = null

    /** CameraX's negotiated repeating-session frame rate, if reported. */
    fun getNegotiatedFrameRateRange(): Range<Int>? = negotiatedFrameRateRange

    // Keep a reference to the live Preview so the surface can be attached
    // even if the PreviewView is created after the camera is bound.
    private var preview: Preview? = null

    var imageCapture: ImageCapture? = null
        private set

    /** Non-null only when a direct 60fps CameraX Recorder session was successfully bound. */
    private var directVideoCaptureUseCase: VideoCapture<Recorder>? = null
        private set

    @Volatile
    private var directVideoCapture60Ready = false

    fun isDirectVideoCapture60Ready(): Boolean = directVideoCapture60Ready

    fun getVideoCapture(): VideoCapture<Recorder>? =
        directVideoCaptureUseCase.takeIf { directVideoCapture60Ready }

    private var surfaceProvider: Preview.SurfaceProvider? = null
    private var analyzer: ImageAnalysis.Analyzer? = null

    private val analysisExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "SteadyCam-AI-Analysis").apply {
                priority = Thread.NORM_PRIORITY
            }
        }

    val captureExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "SteadyCam-Photo-Capture")
        }

    private var lastLifecycleOwner: LifecycleOwner? = null
    private var lastSettings: CameraSettingsState? = null
    private var rebindAttempts = 0

    @Volatile
    private var maximumResolutionJpegAvailable = false

    @Volatile
    private var fullSensorRawJpegAvailable = false

    @Volatile
    private var fullSensorRawJpegCaptureEnabled = false

    fun isMaximumResolutionJpegAvailable(): Boolean = maximumResolutionJpegAvailable

    fun isFullSensorRawJpegAvailable(): Boolean = fullSensorRawJpegAvailable

    fun isFullSensorRawJpegCaptureEnabled(): Boolean = fullSensorRawJpegCaptureEnabled

    private fun usesMaximumResolutionJpeg(
        lens: CameraLensInfo?,
        settings: CameraSettingsState
    ): Boolean {
        val activeLens = lens ?: return false
        if (settings.captureMode != CaptureMode.PHOTO ||
            settings.photoResolution != com.example.steadycam.core.PhotoResolutionOption.MP_48
        ) return false
        if (activeLens.isFront || !activeLens.supportsUltraHighResolutionSensor) return false
        return activeLens.maximumResolutionPhotoSizes.any {
            it.width.toLong() * it.height >= MIN_48MP_PIXELS
        }
    }

    fun initializeCapabilities(): DeviceCapabilityReport {
        val report = capabilitiesDetector.detectAll()
        _capabilityReport.value = report

        if (_activeCameraId.value == null) {
            val defaultLens =
                report.lenses.firstOrNull { !it.isFront }
                    ?: report.lenses.firstOrNull()

            if (defaultLens != null) {
                _activeCameraId.value = defaultLens.cameraId
                manualControlsEngine.onLensSelected(defaultLens)
            }
        }

        return report
    }

    /**
     * CameraX exposes optical lens information independently from raw Camera2
     * characteristics. Prefer its intrinsic zoom ratios when meaningful, and
     * retain both standalone and logical/physical routes for an ultra-wide.
     */
    private fun enrichCapabilityReportFromCameraX(provider: ProcessCameraProvider) {
        val report = _capabilityReport.value ?: return
        val merged = report.lenses.toMutableList()
        val cameraInfos = runCatching { provider.availableCameraInfos }
            .getOrElse { error ->
                Log.w(TAG, "Unable to enumerate CameraX cameras", error)
                return
            }

        for (cameraInfo in cameraInfos) {
            val isRear = runCatching {
                cameraInfo.lensFacing == CameraSelector.LENS_FACING_BACK
            }.getOrDefault(false)
            if (!isRear) continue

            val logicalId = runCatching { cameraInfo.cameraId }.getOrNull()
                ?: continue
            val baseIndex = merged.indexOfFirst {
                it.cameraId == logicalId && it.physicalCameraId == null
            }
            if (baseIndex < 0) {
                Log.w(TAG, "CameraX rear camera " + logicalId + " has no matching Camera2 capability entry")
                continue
            }

            val base = merged[baseIndex]
            val cameraXRatio = runCatching { cameraInfo.intrinsicZoomRatio }.getOrNull()
            val usableCameraXRatio = cameraXRatio?.takeIf {
                it.isFinite() && it in 0.1f..10f && kotlin.math.abs(it - 1f) > 0.02f
            }
            val baseRatio = usableCameraXRatio
                ?: base.opticalZoomFactor
                ?: CameraZoomPresets.opticalFactorFromLabel(base.label)
            val baseLabel = when {
                baseRatio < 0.85f -> String.format(
                    java.util.Locale.US, "%.1fx Ultra-Wide (%s)", baseRatio, logicalId
                )
                baseRatio > 1.55f -> String.format(
                    java.util.Locale.US, "%.1fx Tele (%s)", baseRatio, logicalId
                )
                base.label.contains("Wide", ignoreCase = true) -> base.label
                else -> "Rear (" + logicalId + ")"
            }
            merged[baseIndex] = base.copy(
                logicalCameraId = logicalId,
                opticalZoomFactor = baseRatio,
                label = baseLabel
            )

            val physicalInfos = runCatching { cameraInfo.physicalCameraInfos }
                .getOrDefault(emptySet())
            for (physicalInfo in physicalInfos) {
                val physicalId = runCatching { physicalInfo.cameraId }.getOrNull()
                    ?: continue
                val physicalRatio = runCatching { physicalInfo.intrinsicZoomRatio }.getOrNull()
                    ?: continue
                // Keep both auxiliary ends of the optical range. Values near 1x
                // describe the parent/main module and are not duplicated as chips.
                val isAuxiliaryLens = physicalRatio.isFinite() &&
                    (physicalRatio in 0.1f..0.85f || physicalRatio in 1.15f..10f)
                if (!isAuxiliaryLens) continue

                val parent = merged.firstOrNull {
                    it.cameraId == logicalId && it.physicalCameraId == null
                } ?: continue
                val selectionKey = logicalId + "@" + physicalId
                val lensLabel = if (physicalRatio < 0.85f) "Ultra-Wide" else "Tele"
                val physicalLabel = String.format(
                    java.util.Locale.US,
                    "%.1fx %s (%s)",
                    physicalRatio,
                    lensLabel,
                    physicalId
                )
                val physicalLens = parent.copy(
                    cameraId = selectionKey,
                    logicalCameraId = logicalId,
                    physicalCameraId = physicalId,
                    equivalentFocalLength35mm = parent.equivalentFocalLength35mm
                        ?.let { it * physicalRatio / baseRatio.coerceAtLeast(0.1f) },
                    opticalZoomFactor = physicalRatio,
                    label = physicalLabel
                )
                val existingIndex = merged.indexOfFirst { it.cameraId == selectionKey }
                if (existingIndex >= 0) merged[existingIndex] = physicalLens
                else merged += physicalLens
            }

            val physicalIds = physicalInfos.mapNotNull { info ->
                runCatching { info.cameraId }.getOrNull()
            }
            Log.i(
                TAG,
                "CameraX rear lens id=" + logicalId + " intrinsic=" + cameraXRatio +
                    " physical=" + physicalIds
            )
        }

        val finalLenses = merged.distinctBy { it.cameraId }
        val oldById = report.lenses.associateBy { it.cameraId }
        val lensMapChanged = finalLenses.size != report.lenses.size ||
            finalLenses.any { lens ->
                val old = oldById[lens.cameraId]
                old == null ||
                    old.logicalCameraId != lens.logicalCameraId ||
                    old.physicalCameraId != lens.physicalCameraId ||
                    old.opticalZoomFactor != lens.opticalZoomFactor ||
                    old.label != lens.label
            }
        if (lensMapChanged) {
            _capabilityReport.value = report.copy(lenses = finalLenses)
            val rearSummary = finalLenses.filterNot { it.isFront }.joinToString {
                it.cameraId + "=" + CameraZoomPresets.opticalFactor(it) + "x" +
                    (it.physicalCameraId?.let { id -> " physical:" + id } ?: "")
            }
            Log.i(TAG, "CameraX lens map: " + rearSummary)
        }
    }

    private fun cameraXSupportsLens(
        provider: ProcessCameraProvider,
        lens: CameraLensInfo
    ): Boolean {
        val parentInfo = runCatching {
            provider.availableCameraInfos.firstOrNull { info ->
                info.cameraId == lens.logicalCameraId &&
                    info.lensFacing == CameraSelector.LENS_FACING_BACK
            }
        }.getOrNull() ?: return false

        if (lens.physicalCameraId != null) {
            val physicalIds = runCatching {
                parentInfo.physicalCameraInfos.mapNotNull { info ->
                    runCatching { info.cameraId }.getOrNull()
                }.toSet()
            }.getOrDefault(emptySet())
            if (lens.physicalCameraId !in physicalIds) return false
        }

        return runCatching { provider.hasCamera(buildSelectorForLens(lens)) }
            .getOrDefault(false)
    }

    private fun resolveCameraXLens(
        provider: ProcessCameraProvider,
        preferred: CameraLensInfo,
        requestedLogicalZoomRatio: Float?
    ): CameraLensInfo? {
        val reportLenses = _capabilityReport.value?.lenses.orEmpty()
        val requestedWideFactor = requestedLogicalZoomRatio
            ?.takeIf { it.isFinite() && it in 0.1f..0.8f }
        // An explicit 1x-2.5x request must stay on the selected main-camera
        // route even if this OEM reports a bad intrinsic optical factor for
        // that camera ID. OIS is the main-rear signal when no ratio is passed.
        val isExplicitNormalZoom = requestedLogicalZoomRatio
            ?.let { it.isFinite() && it >= 0.8f } == true
        val preferredFactor = requestedWideFactor
            ?: if (isExplicitNormalZoom || preferred.supportsOis) {
                1.0f
            } else {
                CameraZoomPresets.opticalFactor(preferred)
            }
        val needsUltraWide = CameraZoomPresets.isUltraWideRouteRequest(
            requestedLogicalZoomRatio,
            preferredFactor,
            preferred.supportsOis
        )
        val candidates = if (needsUltraWide) {
            reportLenses.filter {
                !it.isFront && CameraZoomPresets.opticalFactor(it) <= 0.8f
            }
        } else {
            listOf(preferred)
        }

        val ordered = candidates.distinctBy { it.cameraId }.sortedWith(
            compareBy<CameraLensInfo> { if (it.cameraId == preferred.cameraId) 0 else 1 }
                .thenBy { kotlin.math.abs(CameraZoomPresets.opticalFactor(it) - preferredFactor) }
        )
        val dedicatedUltraWide = ordered.firstOrNull { lens ->
            val supported = cameraXSupportsLens(provider, lens)
            Log.i(
                TAG,
                "CameraX route candidate id=" + lens.cameraId +
                    ", logical=" + lens.logicalCameraId +
                    ", physical=" + (lens.physicalCameraId ?: "none") +
                    ", optical=" + CameraZoomPresets.opticalFactor(lens) +
                    ", supported=" + supported
            )
            supported
        }
        if (dedicatedUltraWide != null || !needsUltraWide) return dedicatedUltraWide

        // Some OEMs expose the ultra-wide only through the logical camera's
        // native zoom range, not as a separate CameraX camera or physical ID.
        // Accept that route only when CameraX itself reports it can reach the
        // requested zoom. This avoids pretending a clamped 1x main camera is 0.6x.
        val logicalRearCandidates = reportLenses
            .filter { !it.isFront && it.physicalCameraId == null }
            .distinctBy { it.logicalCameraId }
            .sortedBy { if (it.logicalCameraId == preferred.logicalCameraId) 0 else 1 }

        for (lens in logicalRearCandidates) {
            if (!cameraXSupportsLens(provider, lens)) continue
            val cameraInfo = runCatching {
                provider.getCameraInfo(buildSelectorForLens(lens))
            }.getOrNull() ?: continue
            val minimumZoom = runCatching {
                cameraInfo.zoomState.value?.minZoomRatio
            }.getOrNull() ?: continue

            Log.i(
                TAG,
                "CameraX logical wide fallback id=" + lens.logicalCameraId +
                    ", minZoom=" + minimumZoom +
                    ", requested=" + preferredFactor
            )
            if (minimumZoom <= preferredFactor + 0.02f) {
                return lens
            }
        }

        return null
    }

    // FIX: also attach the provider to the already-bound Preview.
    fun setSurfaceProvider(provider: Preview.SurfaceProvider) {
        surfaceProvider = provider
        preview?.setSurfaceProvider(provider)
    }

    fun setImageAnalyzer(imageAnalyzer: ImageAnalysis.Analyzer) {
        analyzer = imageAnalyzer
    }

    fun getActiveLens(): CameraLensInfo? {
        val id = _activeCameraId.value ?: return null

        return _capabilityReport.value
            ?.lenses
            ?.firstOrNull { it.cameraId == id }
    }

    fun getBoundCamera(): Camera? = boundCamera

    /** Actual negotiated CameraX preview stream dimensions, not the requested preset. */
    fun getBoundPreviewResolution(): Size? = preview?.resolutionInfo?.resolution

    fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        settings: CameraSettingsState,
        targetCameraId: String? = _activeCameraId.value,
        initialLogicalZoomRatio: Float? = null,
        opticalZoomFactorOverride: Float? = null
    ) {
        lastLifecycleOwner = lifecycleOwner
        lastSettings = settings

        val previousZoomOpticalFactorOverride = zoomOpticalFactorOverride
        if (opticalZoomFactorOverride != null) {
            zoomOpticalFactorOverride = opticalZoomFactorOverride
        } else if (targetCameraId != _activeCameraId.value ||
            (initialLogicalZoomRatio != null && initialLogicalZoomRatio <= 0.8f)
        ) {
            // Camera changes and explicit ultra-wide requests restore native
            // lens metadata instead of carrying the main-camera override over.
            zoomOpticalFactorOverride = null
        }

        val report =
            _capabilityReport.value ?: initializeCapabilities()

        // A caller that explicitly requests a lens must get that exact
        // physical/logical route. Falling back to the main camera here made a
        // failed 0.6x switch look successful while keeping the 1x sensor active.
        val chosenLens = if (targetCameraId != null) {
            report.lenses.firstOrNull { it.cameraId == targetCameraId }
        } else {
            report.lenses.firstOrNull { !it.isFront }
                ?: report.lenses.firstOrNull()
        }

        if (targetCameraId != null && chosenLens == null) {
            _events.tryEmit(
                SteadyCamEvent.Error(
                    "Requested Camera Unavailable",
                    "The requested lens is not exposed by this device. The active camera was not silently changed.",
                    false
                )
            )
            return
        }

        if (chosenLens == null) {
            _events.tryEmit(
                SteadyCamEvent.Error(
                    "No Camera Found",
                    "Device reported 0 usable cameras.",
                    false
                )
            )
            return
        }

        val previousActiveCameraId = _activeCameraId.value
        val previousManualControls = manualControlsEngine.state.value

        _activeCameraId.value = chosenLens.cameraId
        Log.i(
            TAG,
            "Binding lens=${chosenLens.label}, logical=${chosenLens.logicalCameraId}, " +
                "physical=${chosenLens.physicalCameraId ?: "none"}, " +
                "opticalFactor=${CameraZoomPresets.opticalFactor(chosenLens)}"
        )
        manualControlsEngine.onLensSelected(chosenLens)
        val initialZoom = initialLogicalZoomRatio ?: CameraZoomPresets.opticalFactor(chosenLens)
        manualControlsEngine.update { it.copy(zoomRatio = initialZoom) }

        val providerFuture =
            ProcessCameraProvider.getInstance(context)

        providerFuture.addListener({
            runCatching {
                val provider = providerFuture.get()
                cameraProvider = provider

                // Refresh optical lens metadata from CameraX before binding. This
                // catches both independently exposed ultra-wide cameras and
                // physical members of a logical multi-camera.
                enrichCapabilityReportFromCameraX(provider)
                val resolvedLens = resolveCameraXLens(
                    provider,
                    chosenLens,
                    initialLogicalZoomRatio
                )
                if (resolvedLens == null) {
                    _activeCameraId.value = previousActiveCameraId
                    manualControlsEngine.update { previousManualControls }
                    zoomOpticalFactorOverride = previousZoomOpticalFactorOverride
                    val requestedFactor = initialLogicalZoomRatio
                        ?: CameraZoomPresets.opticalFactor(chosenLens)
                    val requestedIsUltraWide = requestedFactor <= 0.8f
                    val cameraXIds = runCatching {
                        provider.availableCameraInfos.mapNotNull { info ->
                            runCatching { info.cameraId }.getOrNull()
                        }.joinToString()
                    }.getOrDefault("unavailable")
                    val failureTitle = if (requestedIsUltraWide) {
                        "Ultra-Wide Camera Unavailable"
                    } else {
                        "Rear Camera Route Unavailable"
                    }
                    val failureMessage =
                        "CameraX could not select ${chosenLens.label} " +
                            "(camera ID ${chosenLens.cameraId}, logical ${chosenLens.logicalCameraId}). " +
                            "CameraX exposed IDs: $cameraXIds. The previous camera remains active."
                    Log.e(TAG, failureMessage)
                    _events.tryEmit(
                        SteadyCamEvent.Error(
                            failureTitle,
                            failureMessage,
                            false
                        )
                    )
                } else {
                    val resolvedZoom = initialLogicalZoomRatio
                        ?: CameraZoomPresets.opticalFactor(resolvedLens)
                    if (resolvedLens.cameraId != chosenLens.cameraId) {
                        Log.w(
                            TAG,
                            "Using alternate CameraX ultra-wide route " + resolvedLens.cameraId +
                                " instead of " + chosenLens.cameraId
                        )
                        _activeCameraId.value = resolvedLens.cameraId
                        manualControlsEngine.onLensSelected(resolvedLens)
                    } else {
                        // CameraX may enrich the same camera ID with a measured
                        // intrinsic optical ratio. Keep ManualControlsState in sync
                        // without resetting exposure, white balance or focus controls.
                        manualControlsEngine.update {
                            it.copy(activeLens = resolvedLens)
                        }
                    }
                    manualControlsEngine.update { it.copy(zoomRatio = resolvedZoom) }

                    bindUseCasesInternal(
                        provider,
                        lifecycleOwner,
                        resolvedLens,
                        settings
                    )
                    rebindAttempts = 0
                }
            }.onFailure { err ->
                Log.e(TAG, "Failed to obtain or bind CameraProvider", err)
                zoomOpticalFactorOverride = previousZoomOpticalFactorOverride

                _events.tryEmit(
                    SteadyCamEvent.Error(
                        "Camera Startup Error",
                        err.localizedMessage
                            ?: "Unable to initialize camera session."
                    )
                )
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun bindUseCasesInternal(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        lens: CameraLensInfo,
        settings: CameraSettingsState
    ) {
        val selector = buildSelectorForLens(lens)

        val requestedVideoSize =
            resolvePreviewOrRecordingSize(lens, settings)

        val targetLongSide = maxOf(requestedVideoSize.width, requestedVideoSize.height)
        val targetShortSide = minOf(requestedVideoSize.width, requestedVideoSize.height)
        val has60RecorderStreamForSelection = lens.supported60FpsRecordingSizes.any {
            maxOf(it.width, it.height) >= targetLongSide &&
                minOf(it.width, it.height) >= targetShortSide
        }
        val direct60RecorderCandidate =
            settings.captureMode == CaptureMode.VIDEO &&
                settings.targetFps >= 60 &&
                has60RecorderStreamForSelection

        // The direct UHD60 recorder uses a lighter preview stream. The saved
        // recording remains UHD because VideoCapture owns the recorder surface.
        val previewTargetSize = if (
            direct60RecorderCandidate && targetLongSide >= 3840
        ) Size(1920, 1080) else requestedVideoSize

        val previewResSelector =
            ResolutionSelector.Builder()
                // Video should prefer a true 16:9 camera stream. The ResolutionSelector
                // default is 4:3, which can make a nominal 4K request resolve to a
                // smaller or differently-shaped stream on some devices.
                .setAspectRatioStrategy(
                    AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                )
                .setResolutionStrategy(
                    ResolutionStrategy(
                        previewTargetSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()

        val previewBuilder =
            Preview.Builder()
                .setResolutionSelector(previewResSelector)

        // Frame rate is selected after all use cases are assembled below.
        // CameraX 1.5+ can validate the exact use-case combination through
        // SessionConfig; a per-Preview hint alone can claim an unsupported mode.

        camera2Controller.configureUseCaseSession(
            builder = previewBuilder,
            lens = lens,
            targetFps = settings.targetFps,
            stabilizationMode = settings.stabilizationMode,
            captureMode = settings.captureMode,
            nativeDirectVideoCapture = direct60RecorderCandidate
        )

        // FIX: attach the surface provider and keep a reference to the Preview.
        val newPreview = previewBuilder.build().also { p ->
            surfaceProvider?.let { p.setSurfaceProvider(it) }
        }
        preview = newPreview

        val newVideoCapture = if (direct60RecorderCandidate) {
            val quality = when (settings.resolution) {
                com.example.steadycam.core.VideoResolutionOption.UHD_4K -> Quality.UHD
                com.example.steadycam.core.VideoResolutionOption.FHD_1080P -> Quality.FHD
                com.example.steadycam.core.VideoResolutionOption.HD_720P -> Quality.HD
            }
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(quality))
                .build()
            val videoBuilder = VideoCapture.Builder(recorder)
                .setTargetFrameRate(Range(60, 60))
            camera2Controller.configureUseCaseSession(
                builder = videoBuilder,
                lens = lens,
                targetFps = 60,
                stabilizationMode = settings.stabilizationMode,
                captureMode = CaptureMode.VIDEO,
                nativeDirectVideoCapture = true
            )
            videoBuilder.build()
        } else {
            null
        }
        directVideoCaptureUseCase = newVideoCapture
        directVideoCapture60Ready = false

        // Maximum-resolution JPEG is independent of RAW support. Some devices
        // expose the full-resolution JPEG stream but do not expose a compatible
        // CameraX RAW+JPEG pair. Do not make the 48 MP JPEG option depend on RAW.
        val hasMaximumResolution48 = !lens.isFront &&
            lens.supportsUltraHighResolutionSensor &&
            lens.maximumResolutionPhotoSizes.any {
                it.width.toLong() * it.height >= MIN_48MP_PIXELS
            }
        val cameraXImageCapabilities = if (hasMaximumResolution48) {
            runCatching {
                ImageCapture.getImageCaptureCapabilities(provider.getCameraInfo(selector))
            }.getOrNull()
        } else {
            null
        }
        val cameraXSupportsRawJpeg = cameraXImageCapabilities
            ?.supportedOutputFormats
            ?.contains(ImageCapture.OUTPUT_FORMAT_RAW_JPEG) == true
        val cameraXSupportsUltraHighResolution = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            cameraXImageCapabilities?.isUltraHighResolutionSensorSupported == true

        // CameraX 1.8 selects the maximum-resolution stream map and sensor pixel
        // mode itself. A JPEG-only still must not depend on a RAW+JPEG capability.
        maximumResolutionJpegAvailable =
            hasMaximumResolution48 && cameraXSupportsUltraHighResolution
        fullSensorRawJpegAvailable = cameraXSupportsRawJpeg
        val useMaximumResolutionJpeg =
            usesMaximumResolutionJpeg(lens, settings) && maximumResolutionJpegAvailable
        val useFullSensorRawJpeg = false
        fullSensorRawJpegCaptureEnabled = false

        // ImageCapture is not needed while recording video. Keeping the
        // still-capture stream bound can restrict the camera's available
        // repeating frame rate on some devices. Bind it only in PHOTO mode.
        val capture = if (settings.captureMode == CaptureMode.PHOTO) {
            val stillControls = manualControlsEngine.state.value
            val stillFlashMode = when (stillControls.flashMode) {
                ImageCapture.FLASH_MODE_OFF,
                ImageCapture.FLASH_MODE_AUTO,
                ImageCapture.FLASH_MODE_ON -> stillControls.flashMode
                else -> ImageCapture.FLASH_MODE_OFF
            }
            // ZSL uses a rolling buffer of already-captured frames, removing most
            // shutter latency without switching to the lower-quality latency mode.
            // CameraX requires flash OFF and a compatible camera reprocessing path.
            val zeroShutterLagSupported = !useMaximumResolutionJpeg &&
                stillFlashMode == ImageCapture.FLASH_MODE_OFF &&
                runCatching {
                    provider.getCameraInfo(selector).isZslSupported()
                }.getOrDefault(false)

            val captureMode = if (zeroShutterLagSupported) {
                ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
            } else {
                ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
            }
            Log.i(
                TAG,
                "Still capture mode=${if (zeroShutterLagSupported) "ZERO_SHUTTER_LAG" else "MINIMIZE_LATENCY"} " +
                    "flash=$stillFlashMode"
            )

            val captureBuilder = ImageCapture.Builder()
                .setCaptureMode(captureMode)
                .setFlashMode(stillFlashMode)
                .setJpegQuality(98)

            // JPEG-only maximum-resolution mode. CameraX performs the
            // matching sensor-pixel-mode and stream-map configuration.
            if (useMaximumResolutionJpeg) {
                captureBuilder.setUltraHighResolutionSensorEnabled(true)
            }
            camera2Controller.configureImageCaptureQuality(
                builder = captureBuilder,
                lens = lens,
                maximumResolutionMode = false,
                exposureState = manualControlsEngine.state.value
            )

            if (useMaximumResolutionJpeg) {
                captureBuilder.setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAllowedResolutionMode(
                            ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE
                        )
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build()
                )
            } else {
                resolvePhotoCaptureSize(lens, settings)?.let { photoSize ->
                    val photoSelector = ResolutionSelector.Builder()
                        .setAllowedResolutionMode(
                            if (settings.photoResolution ==
                                com.example.steadycam.core.PhotoResolutionOption.MP_48
                            ) {
                                ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE
                            } else {
                                ResolutionSelector.PREFER_CAPTURE_RATE_OVER_HIGHER_RESOLUTION
                            }
                        )
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                photoSize,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()
                    captureBuilder.setResolutionSelector(photoSelector)
                }
            }
            captureBuilder.build()
        } else {
            fullSensorRawJpegCaptureEnabled = false
            null
        }
        imageCapture = capture

        // Full-resolution photo and high-frame-rate video sessions keep their
        // sensor/ISP bandwidth for capture. For 4K30, however, retain a tiny
        // 320x180 Y-plane stream so the scene-exposure controller can keep working.
        // Main AI detections are disabled for that mode; only the cheap luminance
        // meter runs, avoiding ML Kit inference competing with the 4K encoder.
        val highFrameRateVideo =
            settings.captureMode == CaptureMode.VIDEO && settings.targetFps >= 60
        val fullResolutionPhoto =
            settings.captureMode == CaptureMode.PHOTO &&
                settings.photoResolution == com.example.steadycam.core.PhotoResolutionOption.MP_48
        val highResolutionVideo =
            settings.captureMode == CaptureMode.VIDEO &&
                requestedVideoSize.width.toLong() * requestedVideoSize.height >= 3840L * 2160L
        val needsAnalysis =
            settings.aiTrackingEnabled || settings.aiAutoExposureAssist || settings.showHistogram
        val useLightweight4kExposureMeter =
            highResolutionVideo && settings.aiAutoExposureAssist
        val bindAnalysis = needsAnalysis &&
            !highFrameRateVideo &&
            !fullResolutionPhoto &&
            (!highResolutionVideo || useLightweight4kExposureMeter)
        val imageAnalysis = if (bindAnalysis) {
            val analysisRes = if (highResolutionVideo) Size(320, 180) else Size(640, 480)
            val analysisSelector =
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                    )
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            analysisRes,
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

            ImageAnalysis.Builder()
                .setResolutionSelector(analysisSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
                .also { analysis ->
                    analyzer?.let { analysis.setAnalyzer(analysisExecutor, it) }
                }
        } else {
            null
        }

        provider.unbindAll()

        val activeUseCases = mutableListOf<UseCase>(newPreview)
        imageAnalysis?.let { activeUseCases.add(it) }
        capture?.let { activeUseCases.add(it) }
        newVideoCapture?.let { activeUseCases.add(it) }

        // Ask CameraX which frame-rate ranges are actually supported by this
        // exact combination (preview + capture/analysis), rather than relying
        // only on a camera-wide AE range. This is important for 4K60, where
        // the sensor may support 60 FPS but not with every stream combination.
        val baseSessionConfig = SessionConfig.Builder(
            *activeUseCases.toTypedArray()
        ).build()
        val cameraInfo = provider.getCameraInfo(selector)
        var supportedSessionRanges = runCatching {
            cameraInfo.getSupportedFrameRateRanges(baseSessionConfig)
        }.getOrDefault(emptySet())

        // If the recorder + preview combination cannot actually run at 60, remove
        // the recorder use case and retain the existing GL route. No 30fps session
        // is allowed to masquerade as a 60fps recording pipeline.
        if (newVideoCapture != null &&
            supportedSessionRanges.none { it.lower <= 60 && it.upper >= 60 }
        ) {
            activeUseCases.remove(newVideoCapture)
            directVideoCaptureUseCase = null
            val previewOnlyConfig = SessionConfig.Builder(
                *activeUseCases.toTypedArray()
            ).build()
            supportedSessionRanges = runCatching {
                cameraInfo.getSupportedFrameRateRanges(previewOnlyConfig)
            }.getOrDefault(emptySet())
        }

        // Photo mode does not inherit a previously selected video frame rate.
        // Keep the camera preview/session at 30 FPS while still photography is active.
        val sessionTargetFps = if (settings.captureMode == CaptureMode.VIDEO) {
            settings.targetFps
        } else {
            30
        }
        val exactRequestedRange = supportedSessionRanges.firstOrNull {
            it.lower == sessionTargetFps && it.upper == sessionTargetFps
        }
        // Some Camera2 devices expose 30-60 rather than a fixed 60-60 AE range.
        // Prefer fixed 60 when available, otherwise use the narrowest range that
        // includes 60 so the HAL can reach 60 FPS when exposure permits.
        val adaptiveRequestedRange = if (sessionTargetFps >= 60) {
            supportedSessionRanges
                .filter { it.lower <= 60 && it.upper >= 60 }
                .minByOrNull { it.upper - it.lower }
        } else {
            null
        }
        val requestedRange = exactRequestedRange ?: adaptiveRequestedRange
        val fallbackRange = supportedSessionRanges.firstOrNull {
            it.lower == 30 && it.upper == 30
        } ?: supportedSessionRanges.firstOrNull {
            it.lower <= 30 && it.upper >= 30
        } ?: supportedSessionRanges.firstOrNull()

        val selectedRange = requestedRange ?: fallbackRange
        negotiatedFrameRateRange = selectedRange

        if (settings.captureMode == CaptureMode.VIDEO &&
            sessionTargetFps >= 60 && requestedRange == null
        ) {
            _events.tryEmit(
                SteadyCamEvent.Warning(
                    "60 FPS is not supported with the selected camera stream combination. Using the closest supported frame rate."
                )
            )
        }

        val camera = try {
            if (selectedRange != null) {
                val sessionConfig = SessionConfig.Builder(
                    *activeUseCases.toTypedArray()
                ).setFrameRateRange(selectedRange).build()
                provider.bindToLifecycle(lifecycleOwner, selector, sessionConfig)
            } else {
                // Defensive fallback for unusual CameraX implementations that
                // cannot report a supported range for this configuration.
                provider.bindToLifecycle(
                    lifecycleOwner,
                    selector,
                    *activeUseCases.toTypedArray()
                )
            }
        } catch (bindError: Exception) {
            // Some camera HALs cannot combine a 4K preview with even a tiny YUV
            // analysis output. Preserve 4K recording first, then fall back to the
            // camera's native AE rather than failing the entire camera session.
            if (!highResolutionVideo || imageAnalysis == null) throw bindError

            Log.w(
                TAG,
                "4K + lightweight exposure analysis is unsupported; rebinding without analysis",
                bindError
            )
            activeUseCases.remove(imageAnalysis)
            val fallbackConfig = SessionConfig.Builder(
                *activeUseCases.toTypedArray()
            ).build()
            val fallbackRanges = runCatching {
                cameraInfo.getSupportedFrameRateRanges(fallbackConfig)
            }.getOrDefault(emptySet())
            val safeRange = fallbackRanges.firstOrNull {
                it.lower == sessionTargetFps && it.upper == sessionTargetFps
            } ?: fallbackRanges.firstOrNull {
                it.lower <= sessionTargetFps && it.upper >= sessionTargetFps
            } ?: fallbackRanges.firstOrNull()
            negotiatedFrameRateRange = safeRange
            _events.tryEmit(
                SteadyCamEvent.Warning(
                    "This camera cannot combine 4K with AI metering. 4K is preserved; native auto exposure remains active."
                )
            )
            if (safeRange != null) {
                val safeConfig = SessionConfig.Builder(
                    *activeUseCases.toTypedArray()
                ).setFrameRateRange(safeRange).build()
                provider.bindToLifecycle(lifecycleOwner, selector, safeConfig)
            } else {
                provider.bindToLifecycle(
                    lifecycleOwner,
                    selector,
                    *activeUseCases.toTypedArray()
                )
            }
        }

        boundCamera = camera
        directVideoCapture60Ready = directVideoCaptureUseCase != null &&
            selectedRange?.let { it.lower <= 60 && it.upper >= 60 } == true

        camera.cameraInfo.cameraState.observe(lifecycleOwner) { camState ->
            val err = camState.error

            if (err != null) {
                handleCameraStateError(err)
            }
        }

        applyManualControlsNow(settings)
    }

    private fun handleCameraStateError(err: CameraState.StateError) {
        val codeName = when (err.code) {
            CameraState.ERROR_CAMERA_IN_USE ->
                "Camera in use by another app"

            CameraState.ERROR_MAX_CAMERAS_IN_USE ->
                "Too many open cameras"

            CameraState.ERROR_OTHER_RECOVERABLE_ERROR ->
                "Recoverable camera interruption"

            CameraState.ERROR_STREAM_CONFIG ->
                "Unsupported stream configuration"

            CameraState.ERROR_CAMERA_DISABLED ->
                "Camera disabled by device policy"

            CameraState.ERROR_CAMERA_FATAL_ERROR ->
                "Hardware camera error"

            CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED ->
                "Camera blocked by Do Not Disturb"

            else -> "Camera error (${err.code})"
        }

        Log.w(TAG, "CameraState error: $codeName, type=${err.type}")

        if (
            err.type == CameraState.ErrorType.RECOVERABLE &&
            rebindAttempts < 2
        ) {
            rebindAttempts++

            _events.tryEmit(
                SteadyCamEvent.Warning(
                    "$codeName - attempting recovery..."
                )
            )

            val owner = lastLifecycleOwner
            val settings = lastSettings

            if (owner != null && settings != null) {
                bindCamera(owner, settings, _activeCameraId.value)
            }
        } else {
            _events.tryEmit(
                SteadyCamEvent.Error(
                    "Camera Interrupted",
                    codeName,
                    recoverable = true
                )
            )
        }
    }

    fun switchFrontBack(
        lifecycleOwner: LifecycleOwner,
        settings: CameraSettingsState
    ) {
        val lenses = _capabilityReport.value?.lenses.orEmpty()
        val current = getActiveLens()

        val target =
            if (current?.isFront == true) {
                lenses.firstOrNull { !it.isFront }
            } else {
                lenses.firstOrNull { it.isFront }
            }

        if (target != null) {
            bindCamera(lifecycleOwner, settings, target.cameraId)
        } else {
            _events.tryEmit(
                SteadyCamEvent.Warning(
                    "Alternate camera lens unavailable"
                )
            )
        }
    }

    fun selectLens(
        cameraId: String,
        lifecycleOwner: LifecycleOwner,
        settings: CameraSettingsState,
        initialLogicalZoomRatio: Float? = null,
        opticalZoomFactorOverride: Float? = null
    ) {
        if (cameraId == _activeCameraId.value) {
            opticalZoomFactorOverride?.let { zoomOpticalFactorOverride = it }
            initialLogicalZoomRatio?.let { setZoomRatio(it) }
            return
        }

        bindCamera(
            lifecycleOwner,
            settings,
            cameraId,
            initialLogicalZoomRatio,
            opticalZoomFactorOverride
        )
    }

    fun applyManualControlsNow(settings: CameraSettingsState) {
        val cam = boundCamera ?: return
        val isVideo = settings.captureMode == CaptureMode.VIDEO

        // Do not race Camera2 AE_MODE/AE_LOCK updates against CameraX's EV request.
        // Observe CameraX's future so the app verifies that the repeating preview
        // reached the requested exposure instead of merely changing a UI value.
        cameraScope.launch {
            liveControlsMutex.withLock {
                val state = manualControlsEngine.state.value
                runCatching {
                    camera2Controller.applyLiveManualControls(cam, state, isVideo)
                    if (state.isAutoExposure) {
                        requestExposureCompensation(cam, state.evIndex, "manual controls")
                    }
                }.onFailure { error ->
                    Log.e(TAG, "Failed to apply live camera controls", error)
                }
            }
        }

        val state = manualControlsEngine.state.value
        val zoom = mapLogicalZoomToCamera(cam, state.zoomRatio)
        if (kotlin.math.abs(zoom.second - state.zoomRatio) > 0.001f) {
            manualControlsEngine.update { it.copy(zoomRatio = zoom.second) }
        }
        cam.cameraControl.setZoomRatio(zoom.first)
        cam.cameraControl.enableTorch(state.torchEnabled)

        val stillFlashMode = when (state.flashMode) {
            ImageCapture.FLASH_MODE_OFF,
            ImageCapture.FLASH_MODE_AUTO,
            ImageCapture.FLASH_MODE_ON -> state.flashMode
            else -> ImageCapture.FLASH_MODE_OFF
        }
        imageCapture?.flashMode = stillFlashMode
    }

    /**
     * Apply EV only, without rewriting unrelated AF/AWB/AE interop options.
     * AI metering and the EV slider use this path while the preview is adapting.
     */
    fun applyExposureCompensationIndex(index: Int) {
        val cam = boundCamera ?: return
        cameraScope.launch {
            liveControlsMutex.withLock {
                if (!manualControlsEngine.state.value.isAutoExposure) {
                    Log.d(TAG, "Ignoring EV request while manual sensor exposure is active")
                    return@withLock
                }
                requestExposureCompensation(cam, index, "EV-only")
            }
        }
    }

    private fun requestExposureCompensation(
        cam: Camera,
        requestedIndex: Int,
        source: String
    ) {
        val exposureState = cam.cameraInfo.exposureState
        val range = exposureState.exposureCompensationRange
        val appliedIndex = requestedIndex.coerceIn(range.lower, range.upper)

        if (appliedIndex != requestedIndex) {
            Log.w(
                TAG,
                "AE EV request clamped by CameraX range $range: $requestedIndex -> $appliedIndex"
            )
            manualControlsEngine.update { it.copy(evIndex = appliedIndex) }
        }

        if (exposureRequestPending) {
            Log.d(TAG, "Deferring EV request ($source); previous target is still converging")
            return
        }

        val future = runCatching {
            cam.cameraControl.setExposureCompensationIndex(appliedIndex)
        }.getOrElse { error ->
            Log.e(TAG, "Unable to submit AE EV request ($source)", error)
            return
        }
        exposureRequestPending = true

        future.addListener({
            try {
                runCatching { future.get() }
                    .onSuccess { reachedIndex ->
                        val live = cam.cameraInfo.exposureState
                        Log.i(
                            TAG,
                            "AE EV reached: source=$source requested=$appliedIndex " +
                                "reached=$reachedIndex current=${live.exposureCompensationIndex} " +
                                "range=${live.exposureCompensationRange}"
                        )
                    }
                    .onFailure { error ->
                        Log.w(
                            TAG,
                            "AE EV request did not complete: source=$source target=$appliedIndex",
                            error
                        )
                    }
            } finally {
                exposureRequestPending = false
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * [ratio] is the visible optical-equivalent zoom, not CameraX's per-lens
     * digital zoom. Returns the ratio that the current camera can really reach.
     */
    fun setZoomRatio(
        ratio: Float,
        opticalZoomFactorOverride: Float? = null
    ): Float {
        opticalZoomFactorOverride?.let { zoomOpticalFactorOverride = it }
        val cam = boundCamera ?: return manualControlsEngine.state.value.zoomRatio
        val zoom = mapLogicalZoomToCamera(cam, ratio)
        manualControlsEngine.update { it.copy(zoomRatio = zoom.second) }
        cam.cameraControl.setZoomRatio(zoom.first)
        return zoom.second
    }

    private fun mapLogicalZoomToCamera(camera: Camera, logicalRatio: Float): Pair<Float, Float> {
        val opticalFactor = (zoomOpticalFactorOverride
            ?: CameraZoomPresets.opticalFactor(getActiveLens())).coerceAtLeast(0.1f)
        val zoomState = camera.cameraInfo.zoomState.value
        val minimum = (zoomState?.minZoomRatio ?: 1f).coerceAtLeast(0.1f)
        val maximum = (zoomState?.maxZoomRatio
            ?: getActiveLens()?.maxZoomRatio
            ?: 8f).coerceAtLeast(minimum)
        val hardwareRatio = (logicalRatio / opticalFactor).coerceIn(minimum, maximum)
        return hardwareRatio to (hardwareRatio * opticalFactor)
    }

    /**
     * Gives auto-exposure time to converge before a still is captured.
     * The timeout is bounded so an OEM that never reports AE_CONVERGED cannot
     * block the shutter indefinitely. Manual exposure is already deterministic.
     */
    fun runWhenExposureSettled(
        maxWaitMs: Long = 180L,
        onReady: () -> Unit
    ) {
        if (!manualControlsEngine.state.value.isAutoExposure) {
            onReady()
            return
        }

        val now = android.os.SystemClock.elapsedRealtime()
        val current = manualControlsEngine.state.value.telemetry
        val currentIsFresh = current.updatedAtElapsedMs > 0L &&
            now - current.updatedAtElapsedMs <= 300L
        val currentIsSettled = current.aeStateLabel == "AE OK" ||
            current.aeStateLabel == "AE LOCK" ||
            current.aeStateLabel == "LOW LIGHT"

        // In the common case AE is already converged before the shutter press.
        // Do not add a fixed wait in that case: it defeats zero-shutter-lag capture.
        if (currentIsFresh && currentIsSettled) {
            onReady()
            return
        }

        cameraScope.launch {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            while (android.os.SystemClock.elapsedRealtime() - startedAt < maxWaitMs) {
                val telemetry = manualControlsEngine.state.value.telemetry
                val hasFreshResult = telemetry.updatedAtElapsedMs >= startedAt
                val aeSettled = telemetry.aeStateLabel == "AE OK" ||
                    telemetry.aeStateLabel == "AE LOCK" ||
                    telemetry.aeStateLabel == "LOW LIGHT"
                if (hasFreshResult && aeSettled) break
                delay(30L)
            }
            onReady()
        }
    }

    fun triggerFocusAndMetering(
        normalizedX: Float,
        normalizedY: Float,
        lockFocus: Boolean = false,
        onFocusResult: ((Boolean) -> Unit)? = null
    ) {
        val cam = boundCamera
        val activePreview = preview
        if (cam == null || activePreview == null) {
            onFocusResult?.invoke(false)
            return
        }

        if (!manualControlsEngine.state.value.isAutoFocus) {
            manualControlsEngine.update {
                it.copy(isAutoFocus = true)
            }
            lastSettings?.let { applyManualControlsNow(it) }
        }

        // Include Preview so CameraX converts the normalized point using the
        // actual bound preview aspect ratio instead of treating it as square.
        val factory: MeteringPointFactory =
            SurfaceOrientedMeteringPointFactory(1f, 1f, activePreview)
        val point = factory.createPoint(
            normalizedX.coerceIn(0.01f, 0.99f),
            normalizedY.coerceIn(0.01f, 0.99f),
            0.12f
        )

        val actionBuilder = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        )
        if (!lockFocus) {
            // Lock the requested point briefly, then let continuous AF resume.
            actionBuilder.setAutoCancelDuration(2, TimeUnit.SECONDS)
        } else {
            actionBuilder.disableAutoCancel()
        }

        val action = actionBuilder.build()
        if (!cam.cameraInfo.isFocusMeteringSupported(action)) {
            Log.w(TAG, "Tap-to-focus is not supported by the active camera")
            onFocusResult?.invoke(false)
            return
        }

        val focusFuture = runCatching {
            cam.cameraControl.startFocusAndMetering(action)
        }.getOrElse { error ->
            Log.w(TAG, "Unable to start tap-to-focus", error)
            onFocusResult?.invoke(false)
            return
        }

        focusFuture.addListener({
            val successful = runCatching {
                focusFuture.get().isFocusSuccessful &&
                    getActiveLens()?.supportedAfModes?.isNotEmpty() == true
            }.getOrElse { error ->
                Log.w(TAG, "Tap-to-focus did not complete successfully", error)
                false
            }
            Log.d(TAG, "Tap-to-focus completed: success=$successful")
            onFocusResult?.invoke(successful)
        }, ContextCompat.getMainExecutor(context))
    }

    fun resolvePreviewOrRecordingSize(
        lens: CameraLensInfo?,
        settings: CameraSettingsState
    ): Size {
        val target = Size(
            settings.resolution.width,
            settings.resolution.height
        )
        val targetLong = maxOf(target.width, target.height)
        val targetShort = minOf(target.width, target.height)

        val allSupported = lens?.supportedVideoSizes.orEmpty()
        val sixtyFpsOnly = settings.captureMode == CaptureMode.VIDEO &&
            settings.targetFps >= 60
        val supported = if (sixtyFpsOnly) {
            val recorderSizes = lens?.supported60FpsRecordingSizes.orEmpty()
            if (recorderSizes.isNotEmpty()) recorderSizes
            else lens?.supported60FpsSizes.orEmpty()
        } else {
            allSupported
        }

        if (supported.isEmpty()) return target

        supported.firstOrNull {
            maxOf(it.width, it.height) == targetLong &&
                minOf(it.width, it.height) == targetShort
        }?.let {
            return it
        }

        val notLargerThanTarget = supported.filter {
            maxOf(it.width, it.height) <= targetLong &&
                minOf(it.width, it.height) <= targetShort
        }
        return notLargerThanTarget.maxByOrNull {
            it.width.toLong() * it.height
        } ?: supported.minByOrNull {
            kotlin.math.abs(
                it.width.toLong() * it.height -
                    target.width.toLong() * target.height
            )
        } ?: Size(1920, 1080)
    }

    fun resolvePhotoCaptureSize(
        lens: CameraLensInfo?,
        settings: CameraSettingsState
    ): Size? {
        val sizes = lens?.supportedPhotoSizes.orEmpty()
        if (sizes.isEmpty()) return null

        val byArea = sizes.sortedBy { it.width.toLong() * it.height.toLong() }
        val largest = byArea.last()
        val largestArea = largest.width.toLong() * largest.height.toLong()

        if (
            settings.photoResolution == com.example.steadycam.core.PhotoResolutionOption.MP_48 &&
            largestArea >= MIN_48MP_PIXELS
        ) {
            return largest
        }

        val twelveMegapixelCandidates = byArea.filter {
            val area = it.width.toLong() * it.height
            area in 9_000_000L..16_000_000L
        }
        return twelveMegapixelCandidates.minByOrNull {
            kotlin.math.abs(it.width.toLong() * it.height -
                com.example.steadycam.core.PhotoResolutionOption.MP_12.targetMegapixels)
        } ?: byArea.minByOrNull {
            kotlin.math.abs(it.width.toLong() * it.height -
                com.example.steadycam.core.PhotoResolutionOption.MP_12.targetMegapixels)
        }
    }

    /**
     * Returns the real Camera2 JPEG output for a full-resolution rear main-camera still.
     * Prefer the maximum-resolution pixel array when exposed; otherwise use a standard
     * 48MP JPEG stream. Physical auxiliary lenses are intentionally excluded.
     */
    fun getNative48MpCaptureConfig(): Native48MpCaptureConfig? {
        val lens = getActiveLens() ?: return null
        if (lens.isFront || lens.physicalCameraId != null) return null

        val maximumResolution = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            lens.supportsUltraHighResolutionSensor
        ) {
            lens.maximumResolutionPhotoSizes
                .filter { it.width.toLong() * it.height >= MIN_48MP_PIXELS }
                .maxByOrNull { it.width.toLong() * it.height }
        } else null

        val standardResolution = lens.supportedPhotoSizes
            .filter { it.width.toLong() * it.height >= MIN_48MP_PIXELS }
            .maxByOrNull { it.width.toLong() * it.height }

        val selected = maximumResolution ?: standardResolution ?: return null
        return Native48MpCaptureConfig(
            cameraId = lens.logicalCameraId,
            size = selected,
            maximumResolutionPixelMode = maximumResolution != null
        )
    }

    fun hasNative48MpJpegCapture(): Boolean =
        getNative48MpCaptureConfig() != null

    /**
     * Only returns a MediaRecorder stream size that Camera2 reports can run at
     * 60 FPS. The setting UI may downgrade the requested resolution before capture.
     */
    fun getNative60FpsRecordingSize(settings: CameraSettingsState): Size? {
        val lens = getActiveLens() ?: return null
        if (lens.isFront || lens.physicalCameraId != null) return null

        val requestedWidth = settings.resolution.width
        val requestedHeight = settings.resolution.height
        val requestedArea = requestedWidth.toLong() * requestedHeight
        val sizes = lens.supported60FpsRecordingSizes.filter { size ->
            val ratio = maxOf(size.width, size.height).toDouble() /
                minOf(size.width, size.height).coerceAtLeast(1)
            kotlin.math.abs(ratio - (16.0 / 9.0)) < 0.08
        }
        val exactRequestedSize = sizes.firstOrNull {
            (it.width == requestedWidth && it.height == requestedHeight) ||
                (it.width == requestedHeight && it.height == requestedWidth)
        }
        if (exactRequestedSize != null) return exactRequestedSize

        // Never silently replace a requested 4K60 recording with 1080p60.
        // If the native recorder stream is missing, let MainActivity try the
        // CameraX path and verify its actual negotiated preview size/FPS.
        if (requestedArea >= 3840L * 2160L) return null

        return sizes
            .filter { it.width.toLong() * it.height <= requestedArea }
            .maxByOrNull { it.width.toLong() * it.height }
    }

    fun getNative60FpsPreviewSize(): Size? {
        val lens = getActiveLens() ?: return null
        if (lens.isFront || lens.physicalCameraId != null) return null
        val sizes = lens.supported60FpsSizes
        return sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
            ?: sizes.firstOrNull { it.width == 1080 && it.height == 1920 }
            ?: sizes
                .filter {
                    maxOf(it.width, it.height) <= 1920 &&
                        minOf(it.width, it.height) <= 1080
                }
                .maxByOrNull { it.width.toLong() * it.height }
    }

    /**
     * Return an exact MediaRecorder 4K output only when the device advertises a
     * normal-speed stream whose minimum frame duration can sustain 30 FPS.
     */
    fun getNative30FpsRecordingSize(settings: CameraSettingsState): Size? {
        if (settings.captureMode != CaptureMode.VIDEO || settings.targetFps != 30) return null
        val lens = getActiveLens() ?: return null
        if (lens.isFront || lens.physicalCameraId != null) return null

        val requested = Size(settings.resolution.width, settings.resolution.height)
        if (maxOf(requested.width, requested.height) < 3840 ||
            minOf(requested.width, requested.height) < 2160
        ) return null

        return lens.supported30FpsRecordingSizes.firstOrNull { size ->
            (size.width == requested.width && size.height == requested.height) ||
                (size.width == requested.height && size.height == requested.width)
        }
    }

    /** Fixed 30 FPS is preferred; otherwise select the narrowest advertised range that includes 30. */
    fun getNative30FpsAeRange(): Range<Int>? {
        val ranges = getActiveLens()?.supportedFpsRanges.orEmpty()
        return ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: ranges.filter { it.lower <= 30 && it.upper >= 30 }
                .minByOrNull { it.upper - it.lower }
    }

    /** Choose a light 16:9 preview output to pair with a separate 4K MediaRecorder surface. */
    fun getNative30FpsPreviewSize(): Size? {
        val lens = getActiveLens() ?: return null
        if (lens.isFront || lens.physicalCameraId != null) return null
        val sizes = lens.supportedVideoSizes
        return sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
            ?: sizes.firstOrNull { it.width == 1080 && it.height == 1920 }
            ?: sizes.filter {
                maxOf(it.width, it.height) <= 1920 &&
                    minOf(it.width, it.height) <= 1080
            }.maxByOrNull { it.width.toLong() * it.height }
    }

    /**
     * Prefer a fixed 60-60 AE target. If only an adaptive range reaching 60
     * is exposed, use its narrowest range and let the saved MP4 verification
     * report whether the scene actually sustained 60 FPS.
     */
    fun getNative60FpsAeRange(): Range<Int>? {
        val lens = getActiveLens() ?: return null
        if (lens.isFront || lens.physicalCameraId != null) return null
        val ranges = lens.supportedFpsRanges
        val regularRange = ranges.firstOrNull {
            it.lower == 60 && it.upper == 60
        } ?: ranges
            .filter { it.lower < 60 && it.upper >= 60 }
            .minByOrNull { it.upper - it.lower }
        if (regularRange != null) return regularRange

        // Constrained high-speed modes have their own FPS ranges and do not
        // necessarily appear in CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES.
        return lens.constrainedHighSpeedVideoModes
            .mapNotNull { mode ->
                val rangeText = mode.substringAfter('@').substringBefore("fps")
                val limits = rangeText.split('-').mapNotNull { it.toIntOrNull() }
                if (limits.size == 2) Range(limits[0], limits[1]) else null
            }
            .filter { it.lower <= 60 && it.upper >= 60 }
            .minByOrNull { it.upper - it.lower }
    }

    /**
     * Release CameraX's ownership before opening the same device through Camera2.
     * The selected lens and the GL preview engine remain available for rebinding.
     */
    fun unbindCameraXForNativeCapture() {
        runCatching { cameraProvider?.unbindAll() }
        boundCamera = null
        preview = null
        imageCapture = null
        directVideoCaptureUseCase = null
        directVideoCapture60Ready = false
        negotiatedFrameRateRange = null
        maximumResolutionJpegAvailable = false
        fullSensorRawJpegAvailable = false
        fullSensorRawJpegCaptureEnabled = false
    }

    private fun buildSelectorForLens(lens: CameraLensInfo): CameraSelector {
        val facing =
            if (lens.isFront) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }

        val builder = CameraSelector.Builder()
            .requireLensFacing(facing)
            .addCameraFilter { infos ->
                // Never silently fall back to a different rear camera. A physical
                // ultra-wide route is valid only when its logical parent is selected.
                val exact = infos.filter { info ->
                    runCatching {
                        info.cameraId == lens.logicalCameraId
                    }.getOrDefault(false)
                }
                if (exact.isEmpty()) {
                    Log.e(
                        TAG,
                        "CameraX did not expose logical camera ${lens.logicalCameraId} " +
                            "for requested lens ${lens.label}; available=${infos.mapNotNull { info ->
                                runCatching { info.cameraId }.getOrNull()
                            }}"
                    )
                }
                exact
            }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            lens.physicalCameraId != null
        ) {
            builder.setPhysicalCameraId(lens.physicalCameraId)
        }
        return builder.build()
    }

    fun release() {
        cameraScope.cancel()

        runCatching {
            cameraProvider?.unbindAll()
        }

        boundCamera = null
        zoomOpticalFactorOverride = null
        negotiatedFrameRateRange = null
        preview = null
        imageCapture = null

        analysisExecutor.shutdownNow()
        captureExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "CameraEngine"
        private const val MIN_48MP_PIXELS = 44_000_000L
    }
}