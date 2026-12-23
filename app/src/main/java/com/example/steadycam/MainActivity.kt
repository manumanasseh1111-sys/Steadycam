package com.example.steadycam

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.ImageCapture
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.steadycam.ai.AIEngine
import com.example.steadycam.ai.ImageEnhancementEngine
import com.example.steadycam.ai.SubjectTrackingEngine
import com.example.steadycam.camera.Camera2Controller
import com.example.steadycam.camera.Camera2ProCaptureEngine
import com.example.steadycam.camera.CameraCapabilitiesDetector
import com.example.steadycam.camera.CameraEngine
import com.example.steadycam.camera.CameraZoomPresets
import com.example.steadycam.camera.CameraLensInfo
import com.example.steadycam.camera.ManualControlsEngine
import com.example.steadycam.camera.PhotoCaptureEngine
import com.example.steadycam.core.CameraSettingsManager
import com.example.steadycam.core.CaptureOutputValidation
import com.example.steadycam.core.CameraSettingsState
import com.example.steadycam.core.CaptureMode
import com.example.steadycam.core.PerformanceManager
import com.example.steadycam.core.PerformanceProfile
import com.example.steadycam.core.PhotoResolutionOption
import com.example.steadycam.core.StabilizationMode
import com.example.steadycam.core.SteadyCamEvent
import com.example.steadycam.core.WhiteBalancePreset
import com.example.steadycam.databinding.ActivityMainBinding
import com.example.steadycam.gallery.GalleryActivity
import com.example.steadycam.gallery.MediaGalleryManager
import com.example.steadycam.graphics.ColorGradeParams
import com.example.steadycam.graphics.GraphicsEngine
import com.example.steadycam.graphics.LutManager
import com.example.steadycam.graphics.PhotoProcessingEngine
import com.example.steadycam.stabilization.GyroscopeProcessor
import com.example.steadycam.stabilization.HorizonLockEngine
import com.example.steadycam.stabilization.StabilizationEngine
import com.example.steadycam.ui.LutAdapter
import com.example.steadycam.ui.SettingsSheetHelper
import com.example.steadycam.ui.SideControlTool
import com.example.steadycam.video.RecordingStatus
import com.example.steadycam.video.VideoRecordingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class ActivePanel { NONE, MANUAL, LUT, STAB_AI }

    private lateinit var binding: ActivityMainBinding

    private lateinit var settingsManager: CameraSettingsManager
    private lateinit var performanceManager: PerformanceManager
    private lateinit var manualControlsEngine: ManualControlsEngine
    private lateinit var camera2Controller: Camera2Controller
    private lateinit var capabilitiesDetector: CameraCapabilitiesDetector
    private lateinit var cameraEngine: CameraEngine
    private lateinit var camera2ProCaptureEngine: Camera2ProCaptureEngine

    private lateinit var gyroProcessor: GyroscopeProcessor
    private lateinit var horizonLockEngine: HorizonLockEngine
    private lateinit var stabilizationEngine: StabilizationEngine

    private lateinit var lutManager: LutManager
    private lateinit var graphicsEngine: GraphicsEngine
    private lateinit var photoProcessingEngine: PhotoProcessingEngine
    private lateinit var imageEnhancementEngine: ImageEnhancementEngine
    private lateinit var photoCaptureEngine: PhotoCaptureEngine

    private lateinit var trackingEngine: SubjectTrackingEngine
    private lateinit var aiEngine: AIEngine

    private lateinit var galleryManager: MediaGalleryManager
    private lateinit var videoRecordingEngine: VideoRecordingEngine
    private lateinit var lutAdapter: LutAdapter

    private var activePanel = ActivePanel.NONE
    private var colorGradeParams = ColorGradeParams()
    private var cameraStarted = false
    private var nativeCamera2StartPending = false
    private var nativeCamera2PhotoPending = false
    private var standardPhotoPending = false
    private var lastAutoEvMs = 0L
    private var autoExposureMeteringPending = false
    private var preHorizonLockCameraId: String? = null
    private var preHorizonLockZoomRatio: Float? = null
    private var horizonWideFallbackToastShown = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camOk = grants[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val legacyStorageOk = Build.VERSION.SDK_INT > Build.VERSION_CODES.P ||
            grants[Manifest.permission.WRITE_EXTERNAL_STORAGE] == true ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        if (camOk) {
            startCameraSession()
            if (!legacyStorageOk) {
                Toast.makeText(
                    this,
                    "Storage permission denied — photos and videos cannot be saved on Android 9 and older.",
                    Toast.LENGTH_LONG
                ).show()
            }
            if (grants[Manifest.permission.RECORD_AUDIO] != true &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, "Microphone denied — video will record without audio.", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, getString(R.string.permission_rationale), Toast.LENGTH_LONG).show()
        }
    }

    private val importCubeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lutManager.importCubeLut(uri)
            .onSuccess { lut ->
                settingsManager.update { it.copy(selectedLutId = lut.id) }
                graphicsEngine.setLut(lut)
                Toast.makeText(this, "Imported 3D LUT: ${lut.title} (${lut.size}³)", Toast.LENGTH_SHORT).show()
            }
            .onFailure { err ->
                AlertDialog.Builder(this)
                    .setTitle("Invalid .cube LUT")
                    .setMessage(err.localizedMessage ?: "Unsupported LUT file format.")
                    .setPositiveButton("OK", null)
                    .show()
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enableImmersiveMode()

        initEngines()
        setupUiListeners()
        observeFlows()
        requestRequiredPermissions()
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun initEngines() {
        settingsManager = CameraSettingsManager(this)
        performanceManager = PerformanceManager(this)
        manualControlsEngine = ManualControlsEngine()
        camera2Controller = Camera2Controller(manualControlsEngine)
        capabilitiesDetector = CameraCapabilitiesDetector(this)
        cameraEngine = CameraEngine(this, capabilitiesDetector, manualControlsEngine, camera2Controller)

        gyroProcessor = GyroscopeProcessor(this)
        horizonLockEngine = HorizonLockEngine()
        stabilizationEngine = StabilizationEngine(gyroProcessor, horizonLockEngine, performanceManager)

        lutManager = LutManager(this)
        graphicsEngine = GraphicsEngine(stabilizationEngine, performanceManager)
        graphicsEngine.displayContext = this
        photoProcessingEngine = PhotoProcessingEngine()
        imageEnhancementEngine = ImageEnhancementEngine()
        galleryManager = MediaGalleryManager(this)
        camera2ProCaptureEngine = Camera2ProCaptureEngine(this, galleryManager)
        photoCaptureEngine = PhotoCaptureEngine(
            this,
            galleryManager,
            photoProcessingEngine,
            imageEnhancementEngine,
            lifecycleScope
        )

        trackingEngine = SubjectTrackingEngine()
        aiEngine = AIEngine(trackingEngine, performanceManager).also { ai ->
            ai.onSubjectFocusRequested = { nx, ny ->
                runOnUiThread {
                    if (settingsManager.state.value.aiTrackingEnabled) {
                        cameraEngine.triggerFocusAndMetering(nx, ny, lockFocus = false)
                    }
                }
            }
        }

        videoRecordingEngine = VideoRecordingEngine(this, galleryManager, performanceManager)

        cameraEngine.setSurfaceProvider(graphicsEngine)
        cameraEngine.setImageAnalyzer(aiEngine)
        binding.glCameraView.attachGraphicsEngine(graphicsEngine)

        // Sync initial settings into engines
        val initSettings = settingsManager.state.value
        performanceManager.setProfile(initSettings.performanceProfile)
        stabilizationEngine.mode = initSettings.stabilizationMode
        stabilizationEngine.strength = initSettings.stabilizationStrength
        syncAiCapturePipeline(initSettings)
        graphicsEngine.setLut(lutManager.getLutById(initSettings.selectedLutId))
        colorGradeParams = colorGradeParams.copy(
            beforeAfterCompare = initSettings.beforeAfterCompare,
            beforeAfterSplit = initSettings.beforeAfterSplit
        )
        graphicsEngine.setColorGradeParams(colorGradeParams)
        graphicsEngine.setLiveEnhancementEnabled(initSettings.liveVideoEnhancementEnabled)
    }

    private fun setupUiListeners() {
        binding.glCameraView.onTapNormalized = { nx, ny ->
            val focusToken = binding.trackingOverlayView.showFocusTap(nx, ny)
            if (settingsManager.state.value.aiTrackingEnabled) {
                trackingEngine.selectTargetAt(nx, ny)
            }
            val surfacePoint = graphicsEngine.mapDisplayPointToCameraSurface(nx, ny)
            val focusX = surfacePoint?.first ?: nx
            val focusY = surfacePoint?.second ?: ny
            cameraEngine.triggerFocusAndMetering(focusX, focusY) { successful ->
                binding.trackingOverlayView.showFocusResult(focusToken, successful)
            }
        }

        binding.glCameraView.onPinchZoomScale = { scaleFactor ->
            if (settingsManager.state.value.stabilizationMode != StabilizationMode.HORIZON_LOCK) {
                val currentZoom = manualControlsEngine.state.value.zoomRatio
                cameraEngine.setZoomRatio(currentZoom * scaleFactor)
            }
        }

        binding.glCameraView.onExposureDragSteps = { steps ->
            val lens = cameraEngine.getActiveLens()
            val state = manualControlsEngine.state.value
            val range = lens?.aeCompensationRange
            if (range != null && state.isAutoExposure && !state.aeLocked) {
                val nextIndex = (state.evIndex + steps).coerceIn(range.lower, range.upper)
                if (nextIndex != state.evIndex) {
                    manualControlsEngine.update { it.copy(evIndex = nextIndex) }
                    cameraEngine.applyExposureCompensationIndex(nextIndex)
                }
            }
        }

        binding.seekZoomPreset.setOnSeekBarChangeListener(simpleSeekListener { progress, fromUser ->
            if (fromUser) applyZoomPreset(progress)
        })

        binding.btnUltraWidePreset.setOnClickListener {
            applyUltraWidePreset()
        }

        binding.glCameraView.onCompareSplitDragged = { split ->
            colorGradeParams = colorGradeParams.copy(beforeAfterSplit = split)
            graphicsEngine.setColorGradeParams(colorGradeParams)
        }

        binding.btnModePhoto.setOnClickListener { switchCaptureMode(CaptureMode.PHOTO) }
        binding.btnModeVideo.setOnClickListener { switchCaptureMode(CaptureMode.VIDEO) }

        binding.tabPro.setOnClickListener { togglePanel(ActivePanel.MANUAL) }
        binding.tabLut.setOnClickListener { togglePanel(ActivePanel.LUT) }
        binding.tabStabAi.setOnClickListener { togglePanel(ActivePanel.STAB_AI) }

        binding.btnShutter.setOnClickListener {
            if (binding.quickWheel.visibility == View.VISIBLE) {
                hideQuickWheel()
            } else {
                onPrimaryCapturePressed()
            }
        }
        binding.btnShutter.setOnLongClickListener {
            val recording = videoRecordingEngine.state.value.status != RecordingStatus.IDLE
            if (!recording && !nativeCamera2StartPending && !nativeCamera2PhotoPending) {
                if (binding.quickWheel.visibility == View.VISIBLE) hideQuickWheel() else showQuickWheel()
                true
            } else {
                false
            }
        }
        binding.btnShutter.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    view.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90L).start()
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                }
            }
            false
        }
        binding.quickWheel.setOnClickListener { hideQuickWheel() }
        binding.wheelCenter.setOnClickListener { hideQuickWheel() }
        binding.btnPauseResume.setOnClickListener {
            when (videoRecordingEngine.state.value.status) {
                RecordingStatus.RECORDING -> {
                    if (camera2ProCaptureEngine.isRecording) {
                        camera2ProCaptureEngine.pauseRecording { result ->
                            runOnUiThread {
                                result.onSuccess {
                                    videoRecordingEngine.pauseRecording()
                                }.onFailure { error ->
                                    Toast.makeText(
                                        this,
                                        "Pause failed: ${error.localizedMessage}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    } else {
                        videoRecordingEngine.pauseRecording()
                    }
                }
                RecordingStatus.PAUSED -> {
                    if (camera2ProCaptureEngine.isRecording) {
                        camera2ProCaptureEngine.resumeRecording { result ->
                            runOnUiThread {
                                result.onSuccess {
                                    videoRecordingEngine.resumeRecording()
                                }.onFailure { error ->
                                    Toast.makeText(
                                        this,
                                        "Resume failed: ${error.localizedMessage}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    } else {
                        videoRecordingEngine.resumeRecording()
                    }
                }
                else -> Unit
            }
        }

        binding.btnSwitchCamera.setOnClickListener {
            if (nativeCamera2StartPending || nativeCamera2PhotoPending ||
                videoRecordingEngine.state.value.status != RecordingStatus.IDLE
            ) {
                Toast.makeText(this, "Finish the current capture before switching camera.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            cameraEngine.switchFrontBack(this, settingsManager.state.value)
            updateActiveLensMeta()
            rebuildStabModeButtons()
        }

        binding.btnFlash.setOnClickListener { cycleFlashOrTorch() }
        binding.btnPerfHud.setOnClickListener {
            settingsManager.update { it.copy(showDevPerfHud = !it.showDevPerfHud) }
        }
        binding.btnSettings.setOnClickListener { openSettingsDialog() }
        binding.btnResFpsPill.setOnClickListener { openSettingsDialog() }
        binding.btnStabPill.setOnClickListener { togglePanel(ActivePanel.STAB_AI) }

        // Reference-inspired quick controls reuse the existing camera settings and engines.
        binding.btnQuickLock.setOnClickListener {
            manualControlsEngine.update { it.copy(aeLocked = !it.aeLocked) }
            cameraEngine.applyManualControlsNow(settingsManager.state.value)
        }
        binding.btnAutoExposure.setOnClickListener { applyInstantAutoExposure() }
        binding.btnQuickLevel.setOnClickListener {
            binding.switchHorizonUi.isChecked = !binding.switchHorizonUi.isChecked
        }
        binding.btnQuickGuides.setOnClickListener {
            val style = binding.horizonLevelView.cycleFrameGuideStyle()
            binding.switchGrid.isChecked = style != com.example.steadycam.ui.FrameGuideStyle.OFF
            binding.btnQuickGuides.text = style.shortLabel
            binding.btnQuickGuides.contentDescription = "Frame guide: ${style.description}"
            binding.btnQuickGuides.isSelected = style != com.example.steadycam.ui.FrameGuideStyle.OFF
            binding.btnQuickGuides.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            Toast.makeText(this, "Frame guide · ${style.description}", Toast.LENGTH_SHORT).show()
        }
        binding.btnQuickAi.setOnClickListener {
            binding.switchAiTracking.isChecked = !binding.switchAiTracking.isChecked
        }

        // The old button stacks remain in the layout as hidden compatibility
        // views for the existing settings code. The visible UI is gesture-first.
        binding.quickSideControls.visibility = View.GONE
        binding.zoomRail.visibility = View.GONE

        binding.sideControlWheel.onToolActivated = { tool ->
            when (tool) {
                SideControlTool.AE_LOCK -> binding.btnQuickLock.performClick()
                SideControlTool.FOCUS -> {
                    binding.btnAfMfToggle.performClick()
                    if (activePanel != ActivePanel.MANUAL) {
                        togglePanel(ActivePanel.MANUAL)
                    }
                    binding.panelManual.post {
                        binding.panelManual.smoothScrollTo(0, binding.tvFocusLabel.top)
                    }
                }
                SideControlTool.WB -> {
                    if (activePanel != ActivePanel.MANUAL) {
                        togglePanel(ActivePanel.MANUAL)
                    }
                    binding.panelManual.post {
                        binding.panelManual.smoothScrollTo(0, binding.tvWbLabel.top)
                    }
                }
                SideControlTool.ISO -> {
                    if (activePanel != ActivePanel.MANUAL) {
                        togglePanel(ActivePanel.MANUAL)
                    }
                    binding.panelManual.post {
                        binding.panelManual.smoothScrollTo(0, binding.tvIsoLabel.top)
                    }
                }
                SideControlTool.AI -> binding.btnQuickAi.performClick()
                SideControlTool.LEVEL -> binding.btnQuickLevel.performClick()
                SideControlTool.GRID -> binding.btnQuickGuides.performClick()
            }
        }

        binding.zoomArcControl.onZoomChanged = { requestedZoom ->
            val settings = settingsManager.state.value
            if (settings.stabilizationMode == StabilizationMode.HORIZON_LOCK) {
                binding.zoomArcControl.setZoom(manualControlsEngine.state.value.zoomRatio)
            } else {
                val activeLens = cameraEngine.getActiveLens()
                val isUltraWide = activeLens != null && !activeLens.isFront &&
                    CameraZoomPresets.opticalFactor(activeLens) <= 0.75f

                when {
                    requestedZoom <= 0.68f && !isUltraWide -> applyUltraWidePreset()
                    requestedZoom >= 0.92f && isUltraWide -> applyZoomPreset(1)
                    else -> {
                        val appliedZoom = cameraEngine.setZoomRatio(
                            requestedZoom,
                            opticalZoomFactorOverride = if (!isUltraWide && requestedZoom >= 0.92f) 1.0f else null
                        )
                        binding.zoomArcControl.setZoom(appliedZoom)
                    }
                }
            }
        }

        binding.btnZoom25x.setOnClickListener { applyZoomPreset(4) }
        binding.btnZoom2x.setOnClickListener { applyZoomPreset(3) }
        binding.btnZoom15x.setOnClickListener { applyZoomPreset(2) }
        binding.btnZoom1x.setOnClickListener { applyZoomPreset(1) }

        binding.btnWheelPhoto.setOnClickListener {
            hideQuickWheel()
            binding.btnModePhoto.performClick()
        }
        binding.btnWheelGallery.setOnClickListener {
            hideQuickWheel()
            binding.btnGallery.performClick()
        }
        binding.btnWheelVideo.setOnClickListener {
            hideQuickWheel()
            binding.btnModeVideo.performClick()
        }
        binding.btnWheelGrid.setOnClickListener {
            hideQuickWheel()
            binding.switchGrid.isChecked = !binding.switchGrid.isChecked
        }
        binding.btnWheelSettings.setOnClickListener {
            hideQuickWheel()
            openSettingsDialog()
        }

        binding.btnGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }

        setupManualPanelListeners()
        setupLutPanelListeners()
        setupStabAiPanelListeners()
    }

    private fun setupManualPanelListeners() {
        binding.btnAeModeToggle.setOnClickListener {
            val lens = cameraEngine.getActiveLens()
            if (lens?.supportsManualSensor != true) {
                Toast.makeText(this, "Manual ISO/Shutter unsupported on this lens.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            manualControlsEngine.update { it.copy(isAutoExposure = !it.isAutoExposure) }
            cameraEngine.applyManualControlsNow(settingsManager.state.value)
        }

        binding.btnAeLock.setOnClickListener {
            manualControlsEngine.update { it.copy(aeLocked = !it.aeLocked) }
            cameraEngine.applyManualControlsNow(settingsManager.state.value)
        }

        binding.seekIso.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val range = cameraEngine.getActiveLens()?.isoRange ?: return@simpleSeekListener
            val iso = range.lower + ((range.upper - range.lower) * (p / 100f)).roundToInt()
            manualControlsEngine.update { it.copy(isAutoExposure = false, manualIso = iso) }
            cameraEngine.applyManualControlsNow(settingsManager.state.value)
        })

        binding.seekShutter.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val presets = manualControlsEngine.shutterPresetsNs
            val ns = presets[p.coerceIn(0, presets.lastIndex)]
            manualControlsEngine.update { it.copy(isAutoExposure = false, manualShutterNs = ns) }
            cameraEngine.applyManualControlsNow(settingsManager.state.value)
        })

        binding.seekEv.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val range = cameraEngine.getActiveLens()?.aeCompensationRange ?: return@simpleSeekListener
            val ev = range.lower + ((range.upper - range.lower) * (p / binding.seekEv.max.toFloat())).roundToInt()
            manualControlsEngine.update { it.copy(evIndex = ev) }
            cameraEngine.applyExposureCompensationIndex(ev)
        })

        binding.btnAfMfToggle.setOnClickListener {
            val lens = cameraEngine.getActiveLens()
            if (lens?.supportsManualFocus != true) {
                Toast.makeText(this, "Manual focus unsupported on this lens.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            manualControlsEngine.update { it.copy(isAutoFocus = !it.isAutoFocus) }
            cameraEngine.applyManualControlsNow(settingsManager.state.value)
        }

        binding.seekFocus.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val maxD = cameraEngine.getActiveLens()?.minFocusDistanceDiopters ?: return@simpleSeekListener
            if (maxD <= 0f) return@simpleSeekListener
            val diopters = (p / 100f) * maxD
            manualControlsEngine.update { it.copy(isAutoFocus = false, manualFocusDiopters = diopters) }
            cameraEngine.applyManualControlsNow(settingsManager.state.value)
        })

        binding.btnWbPresetCycle.setOnClickListener {
            val entries = WhiteBalancePreset.entries
            val cur = manualControlsEngine.state.value.whiteBalancePreset
            val next = entries[(cur.ordinal + 1) % entries.size]
            manualControlsEngine.update { it.copy(whiteBalancePreset = next, manualKelvin = next.kelvin) }
            cameraEngine.applyManualControlsNow(settingsManager.state.value)
        }

        binding.seekWbKelvin.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val kelvin = 2000 + p * 100
            val supportsManualWb = cameraEngine.getActiveLens()?.supportsManualPostProcessing == true
            if (supportsManualWb) {
                manualControlsEngine.update {
                    it.copy(whiteBalancePreset = WhiteBalancePreset.MANUAL, manualKelvin = kelvin)
                }
                cameraEngine.applyManualControlsNow(settingsManager.state.value)
            } else {
                // Graceful fallback via GPU shader temperature when HAL lacks MANUAL_POST_PROCESSING
                val normTemp = ((kelvin - 5500) / 4500f).coerceIn(-1f, 1f)
                colorGradeParams = colorGradeParams.copy(temperature = normTemp)
                graphicsEngine.setColorGradeParams(colorGradeParams)
            }
        })
    }

    private fun setupLutPanelListeners() {
        lutAdapter = LutAdapter(
            onSelect = { lut ->
                val id = lut?.id ?: "none"
                settingsManager.update { it.copy(selectedLutId = id) }
                graphicsEngine.setLut(lut)
                lutAdapter.submitLuts(lutManager.luts.value, id)
            },
            onToggleFavorite = { lut -> lutManager.toggleFavorite(lut.id) },
            onDeleteCustom = { lut ->
                lutManager.deleteCustomLut(lut.id)
                if (settingsManager.state.value.selectedLutId == lut.id) {
                    settingsManager.update { it.copy(selectedLutId = "none") }
                    graphicsEngine.setLut(null)
                }
            }
        )
        binding.rvLuts.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvLuts.adapter = lutAdapter

        binding.btnImportLut.setOnClickListener {
            importCubeLauncher.launch(arrayOf("*/*"))
        }

        binding.btnBeforeAfter.setOnClickListener {
            val next = !colorGradeParams.beforeAfterCompare
            colorGradeParams = colorGradeParams.copy(beforeAfterCompare = next)
            binding.glCameraView.isCompareModeActive = next
            graphicsEngine.setColorGradeParams(colorGradeParams)
            binding.btnBeforeAfter.text = if (next) "SPLIT ON" else "SPLIT OFF"
            binding.btnBeforeAfter.setTextColor(
                ContextCompat.getColor(this, if (next) R.color.sc_amber else R.color.sc_text_secondary)
            )
        }

        binding.btnResetGrade.setOnClickListener {
            colorGradeParams = ColorGradeParams()
            binding.glCameraView.isCompareModeActive = false
            graphicsEngine.setColorGradeParams(colorGradeParams)
            settingsManager.update { it.copy(selectedLutId = "none") }
            graphicsEngine.setLut(null)
            syncGradeSeekbarsToParams()
        }

        binding.seekLutIntensity.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            colorGradeParams = colorGradeParams.copy(lutIntensity = p / 100f)
            binding.tvLutIntensity.text = "LUT Intensity: $p%"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
        binding.seekContrast.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val v = (p - 50) / 50f
            colorGradeParams = colorGradeParams.copy(contrast = v)
            binding.tvContrastLabel.text = "Contrast: ${(v * 100).roundToInt()}"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
        binding.seekSaturation.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val v = (p - 50) / 50f
            colorGradeParams = colorGradeParams.copy(saturation = v)
            binding.tvSaturationLabel.text = "Saturation: ${(v * 100).roundToInt()}"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
        binding.seekTemp.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val v = (p - 50) / 50f
            colorGradeParams = colorGradeParams.copy(temperature = v)
            binding.tvTempLabel.text = "Temperature: ${(v * 100).roundToInt()}"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
        binding.seekTintGrade.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val v = (p - 50) / 50f
            colorGradeParams = colorGradeParams.copy(tint = v)
            binding.tvTintGradeLabel.text = "Tint: ${(v * 100).roundToInt()}"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
        binding.seekHighlights.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val v = (p - 50) / 50f
            colorGradeParams = colorGradeParams.copy(highlights = v)
            binding.tvHighlightsLabel.text = "Highlights: ${(v * 100).roundToInt()}"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
        binding.seekShadows.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val v = (p - 50) / 50f
            colorGradeParams = colorGradeParams.copy(shadows = v)
            binding.tvShadowsLabel.text = "Shadows: ${(v * 100).roundToInt()}"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
        binding.seekSharpness.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            colorGradeParams = colorGradeParams.copy(sharpness = p / 100f)
            binding.tvSharpnessLabel.text = "Sharpness: $p%"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
        binding.seekNoiseReduction.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            colorGradeParams = colorGradeParams.copy(noiseReduction = p / 100f)
            binding.tvNrLabel.text = "Noise Reduction: $p%"
            graphicsEngine.setColorGradeParams(colorGradeParams)
        })
    }

    private fun setupStabAiPanelListeners() {
        rebuildStabModeButtons()

        binding.seekStabStrength.setOnSeekBarChangeListener(simpleSeekListener { p, fromUser ->
            if (!fromUser) return@simpleSeekListener
            val percent = p.coerceIn(10, 100)
            val strength = percent / 100f
            stabilizationEngine.strength = strength
            settingsManager.update { it.copy(stabilizationStrength = strength) }
        })

        binding.switchAiTracking.setOnCheckedChangeListener { _, checked ->
            aiEngine.trackingEnabled = checked
            if (!checked) {
                trackingEngine.clearTarget()
                binding.trackingOverlayView.updateSubjects(emptyList())
            }
            settingsManager.update { it.copy(aiTrackingEnabled = checked) }
        }

        binding.switchAiEnhance.setOnCheckedChangeListener { _, checked ->
            settingsManager.update { it.copy(aiPhotoEnhanceEnabled = checked) }
        }

        binding.switchLiveEnhance.setOnCheckedChangeListener { _, checked ->
            graphicsEngine.setLiveEnhancementEnabled(checked)
            settingsManager.update { it.copy(liveVideoEnhancementEnabled = checked) }
        }

        binding.switchAiAeAssist.setOnCheckedChangeListener { _, checked ->
            aiEngine.exposureAssistEnabled = checked
            settingsManager.update { it.copy(aiAutoExposureAssist = checked) }
        }

        binding.switchGrid.setOnCheckedChangeListener { _, checked ->
            binding.horizonLevelView.showGrid = checked
            settingsManager.update { it.copy(showGrid = checked) }
        }

        binding.switchHorizonUi.setOnCheckedChangeListener { _, checked ->
            binding.horizonLevelView.showHorizon = checked
            settingsManager.update { it.copy(showHorizonIndicator = checked) }
        }

        binding.switchHistogram.setOnCheckedChangeListener { _, checked ->
            aiEngine.histogramEnabled = checked
            binding.histogramView.visibility = if (checked) View.VISIBLE else View.GONE
            settingsManager.update { it.copy(showHistogram = checked) }
        }
    }

    private fun stabilizationModeUnavailableReason(mode: StabilizationMode): String? {
        val lens = cameraEngine.getActiveLens()
        return when (mode) {
            StabilizationMode.OFF -> null
            StabilizationMode.HARDWARE_ONLY -> {
                if (lens?.supportsOis != true && lens?.supportsDeviceEis != true) {
                    "This camera lens does not advertise OIS or device EIS."
                } else {
                    null
                }
            }
            StabilizationMode.GYRO_CINEMATIC -> {
                if (!gyroProcessor.hasGyroscope) {
                    "Gyro EIS requires a gyroscope sensor."
                } else {
                    null
                }
            }
            StabilizationMode.HORIZON_LEVEL -> {
                val hasAbsoluteOrientation = gyroProcessor.hasHorizonOrientation
                val hasFallbackFusion = gyroProcessor.hasGyroscope && gyroProcessor.hasAccelerometer
                if (!hasAbsoluteOrientation && !hasFallbackFusion) {
                    "Horizon correction requires a rotation-vector sensor, or both gyroscope and accelerometer."
                } else {
                    null
                }
            }
            StabilizationMode.HORIZON_LOCK -> {
                when {
                    settingsManager.state.value.captureMode != CaptureMode.VIDEO ->
                        "Horizon Lock is available in Video mode only."
                    cameraEngine.getActiveLens()?.isFront == true ->
                        "Horizon Lock requires the rear camera."
                    !gyroProcessor.hasHorizonOrientation &&
                        !(gyroProcessor.hasGyroscope && gyroProcessor.hasAccelerometer) ->
                        "Horizon Lock requires a rotation-vector sensor, or both gyroscope and accelerometer."
                    else -> null
                }
            }
        }
    }

    private fun stabilizationSensorSummary(): String {
        val sensors = buildList {
            if (gyroProcessor.hasGyroscope) add("Gyroscope")
            if (gyroProcessor.hasAccelerometer) add("Accelerometer")
            if (gyroProcessor.hasHorizonOrientation) add("Rotation vector")
        }
        return sensors.takeIf { it.isNotEmpty() }?.joinToString(" + ") ?: "No motion sensors detected"
    }

    private fun rebuildStabModeButtons() {
        binding.stabModesRow.removeAllViews()
        val current = settingsManager.state.value.stabilizationMode
        for (mode in StabilizationMode.entries) {
            val unavailableReason = stabilizationModeUnavailableReason(mode)
            val chip = TextView(this).apply {
                text = mode.label
                textSize = 11f
                alpha = if (unavailableReason == null) 1f else 0.42f
                setPadding(24, 12, 24, 12)
                setBackgroundResource(R.drawable.bg_pill_glass)
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (mode == current) R.color.sc_emerald else R.color.sc_text_secondary
                    )
                )
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 12 }
                layoutParams = lp
                setOnClickListener {
                    if (videoRecordingEngine.state.value.status != RecordingStatus.IDLE) {
                        Toast.makeText(
                            this@MainActivity,
                            "Stop recording before changing stabilization mode.",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }

                    val reason = stabilizationModeUnavailableReason(mode)
                    if (reason != null) {
                        Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }

                    val previousMode = settingsManager.state.value.stabilizationMode
                    if (mode == previousMode) return@setOnClickListener

                    val activeLens = cameraEngine.getActiveLens()
                    val activeZoom = manualControlsEngine.state.value.zoomRatio
                    var targetCameraId = activeLens?.cameraId
                    var targetZoom = activeZoom
                    val enteringHorizonLock =
                        mode == StabilizationMode.HORIZON_LOCK &&
                            previousMode != StabilizationMode.HORIZON_LOCK
                    val leavingHorizonLock =
                        previousMode == StabilizationMode.HORIZON_LOCK &&
                            mode != StabilizationMode.HORIZON_LOCK

                    if (enteringHorizonLock) {
                        horizonWideFallbackToastShown = false
                        preHorizonLockCameraId = activeLens?.cameraId
                        preHorizonLockZoomRatio = activeZoom
                        val ultraWide = CameraZoomPresets.bestLensForPreset(
                            cameraEngine.capabilityReport.value?.lenses.orEmpty(),
                            0.6f
                        )
                        if (ultraWide != null) {
                            targetCameraId = ultraWide.cameraId
                        } else {
                            // Probe the active logical camera's advertised zoom range.
                            // If its HAL exposes 0.6x, CameraX routes the request to its
                            // wider physical module. Otherwise keep the limitation visible.
                            val reachableWideZoom = cameraEngine.setZoomRatio(0.6f)
                            if (reachableWideZoom > 0.75f) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "This OnePlus camera driver does not expose 0.6x to CameraX. Horizon Lock will use a tighter crop.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        targetZoom = 0.6f
                    } else if (leavingHorizonLock) {
                        horizonWideFallbackToastShown = false
                        targetCameraId = preHorizonLockCameraId ?: activeLens?.cameraId
                        targetZoom = preHorizonLockZoomRatio ?: 1f
                    }

                    // Camera2 configures OIS for non-OFF modes and device EIS only
                    // for HARDWARE_ONLY. Keep one bind when lens or mode requires it.
                    val needsRebind =
                        (mode == StabilizationMode.OFF) !=
                            (previousMode == StabilizationMode.OFF) ||
                        (mode == StabilizationMode.HARDWARE_ONLY) !=
                            (previousMode == StabilizationMode.HARDWARE_ONLY)
                    val lensChanged = targetCameraId != activeLens?.cameraId

                    stabilizationEngine.mode = mode
                    settingsManager.update { it.copy(stabilizationMode = mode) }
                    val updatedSettings = settingsManager.state.value

                    if (lensChanged || needsRebind) {
                        cameraEngine.bindCamera(
                            this@MainActivity,
                            updatedSettings,
                            targetCameraId,
                            targetZoom
                        )
                        updateActiveLensMeta()
                    } else if (kotlin.math.abs(targetZoom - activeZoom) > 0.001f) {
                        val appliedZoom = cameraEngine.setZoomRatio(targetZoom)
                        if (enteringHorizonLock && appliedZoom > 0.75f) {
                            Toast.makeText(
                                this@MainActivity,
                                "This OnePlus camera driver does not expose 0.6x to CameraX. Horizon Lock will use a tighter crop.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }

                    rebuildStabModeButtons()
                }
            }
            binding.stabModesRow.addView(chip)
        }
        // Refresh sensor/lens availability text as well as the selected chip.
        // This matters after the camera capability scan or a front/rear lens switch.
        renderSettingsUi(settingsManager.state.value)
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    cameraEngine.capabilityReport.collect { report ->
                        if (report != null) {
                            buildLensButtons()
                            rebuildStabModeButtons()
                        }
                    }
                }
                launch {
                    cameraEngine.activeCameraId.collect { cameraId ->
                        if (cameraId != null) updateActiveLensMeta()
                    }
                }
                launch {
                    settingsManager.state.collect { s ->
                        syncAiCapturePipeline(s)
                        renderSettingsUi(s)
                    }
                }
                launch {
                    manualControlsEngine.state.collect { m ->
                        renderManualUi(m)
                    }
                }
                launch {
                    lutManager.luts.collect { list ->
                        lutAdapter.submitLuts(list, settingsManager.state.value.selectedLutId)
                    }
                }
                launch {
                    horizonLockEngine.orientation.collect { ori ->
                        binding.horizonLevelView.updateOrientation(ori)
                    }
                }
                launch {
                    aiEngine.results.collect { res ->
                        val s = settingsManager.state.value
                        binding.trackingOverlayView.updateSubjects(
                            if (s.aiTrackingEnabled) res.subjects else emptyList()
                        )
                        if (s.showHistogram) {
                            binding.histogramView.updateBins(res.histogramBins)
                        }
                        if (s.aiAutoExposureAssist && !standardPhotoPending && !nativeCamera2PhotoPending) {
                            val now = System.currentTimeMillis()
                            val exposureState = manualControlsEngine.state.value
                            val lens = cameraEngine.getActiveLens()
                            val aeRange = lens?.aeCompensationRange
                            val evStep = lens?.aeCompensationStep?.toFloat()
                                ?.takeIf { it.isFinite() && it > 0f }
                            if (
                                now - lastAutoEvMs > 650L &&
                                exposureState.isAutoExposure &&
                                !exposureState.aeLocked &&
                                aeRange != null &&
                                evStep != null
                            ) {
                                // The meter returns a correction from the current
                                // frame, not an absolute EV setting. Add it to the
                                // current camera index so the loop converges instead
                                // of repeatedly resetting exposure toward zero.
                                val correctionIndex =
                                    com.example.steadycam.ai.SceneExposureMeter
                                        .toAeCompensationIndexDelta(
                                            res.exposureAdvice.suggestedEvStops,
                                            evStep
                                        )
                                val targetIndex = (exposureState.evIndex + correctionIndex)
                                    .coerceIn(aeRange.lower, aeRange.upper)

                                val delta = targetIndex - exposureState.evIndex
                                // Move one hardware EV step per interval. Camera AE gets
                                // time to settle before the next frame-based correction.
                                val nextIndex = exposureState.evIndex +
                                    delta.coerceIn(-1, 1)

                                if (nextIndex != exposureState.evIndex) {
                                    lastAutoEvMs = now
                                    manualControlsEngine.update {
                                        it.copy(evIndex = nextIndex)
                                    }
                                    // Exposure-only request: do not rebuild focus or WB
                                    // controls while the sensor is converging.
                                    cameraEngine.applyExposureCompensationIndex(nextIndex)
                                }
                            }
                        }
                    }
                }
                launch {
                    videoRecordingEngine.state.collect { rec ->
                        renderRecordingUi(rec)
                    }
                }
                launch {
                    performanceManager.metrics.collect { m ->
                        if (settingsManager.state.value.showDevPerfHud) {
                            binding.tvDevPerfStats.text = buildString {
                                appendLine("Preview: ${m.previewFps} FPS | Rec: ${m.recordingFps} FPS (Drop ${m.droppedFrames})")
                                appendLine("GPU: ${m.gpuFrameTimeMs} ms | Meter: ${m.exposureAnalysisTimeMs} ms | ML: ${m.aiInferenceTimeMs} ms")
                                appendLine("AI interval: ${m.adaptiveAiIntervalMs} ms | Exposure assist: ${settingsManager.state.value.aiAutoExposureAssist}")
                                val exposureAdvice = aiEngine.results.value.exposureAdvice
                                appendLine(
                                    "AI meter: ${String.format(java.util.Locale.US, "%+.2f EV", exposureAdvice.suggestedEvStops)} | ${exposureAdvice.hintLabel}"
                                )
                                appendLine("CPU: ${m.cpuUsagePercent}% | Heap: ${m.usedMemoryMb}/${m.maxMemoryMb} MB")
                                appendLine("Thermal: ${m.thermalLevel.label} | ${m.activeResolution} @ ${m.activeBitrateMbps}M")
                                append("Profile: ${m.activeProfile.displayName} | Sharp=${m.adaptiveSharpenEnabled}")
                            }
                        }
                    }
                }
                launch {
                    cameraEngine.events.collect { ev ->
                        when (ev) {
                            is SteadyCamEvent.Info -> Toast.makeText(this@MainActivity, ev.message, Toast.LENGTH_SHORT).show()
                            is SteadyCamEvent.Warning -> Toast.makeText(this@MainActivity, ev.message, Toast.LENGTH_SHORT).show()
                            is SteadyCamEvent.Error -> {
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle(ev.title)
                                    .setMessage(ev.detail)
                                    .setPositiveButton("OK", null)
                                    .show()
                            }
                        }
                    }
                }
                launch {
                    // Periodic 1s telemetry & 250ms recording timer tick
                    var tickCount = 0
                    while (isActive) {
                        delay(250L)
                        videoRecordingEngine.updateDurationTick()
                        if (++tickCount % 4 == 0) {
                            performanceManager.sampleAndPublish()
                        }
                    }
                }
            }
        }
    }

    private fun renderSettingsUi(s: CameraSettingsState) {
        val isVideo = s.captureMode == CaptureMode.VIDEO
        binding.btnModePhoto.isSelected = !isVideo
        binding.btnModeVideo.isSelected = isVideo
        binding.btnModePhoto.setTextColor(ContextCompat.getColor(this, if (!isVideo) R.color.sc_text_primary else R.color.sc_text_secondary))
        binding.btnModeVideo.setTextColor(ContextCompat.getColor(this, if (isVideo) R.color.sc_text_primary else R.color.sc_text_secondary))

        val recStatus = videoRecordingEngine.state.value.status
        binding.btnShutter.setBackgroundResource(
            when {
                !isVideo -> R.drawable.bg_shutter_photo
                recStatus == RecordingStatus.RECORDING || recStatus == RecordingStatus.PAUSED -> R.drawable.bg_shutter_recording
                else -> R.drawable.bg_shutter_video
            }
        )

        val lens = cameraEngine.getActiveLens()
        // Show the user's selected recording preset, not CameraX's negotiated
        // preview stream. A 4K request can use a smaller preview while the native
        // Camera2 MediaRecorder receives the full 3840x2160 output.
        val resShort = when (s.resolution) {
            com.example.steadycam.core.VideoResolutionOption.UHD_4K -> "4K"
            com.example.steadycam.core.VideoResolutionOption.FHD_1080P -> "1080p"
            com.example.steadycam.core.VideoResolutionOption.HD_720P -> "720p"
        }
        binding.btnResFpsPill.text = "$resShort\n${s.targetFps} FPS"

        binding.btnStabPill.text = when (s.stabilizationMode) {
            StabilizationMode.OFF -> "OFF"
            StabilizationMode.HARDWARE_ONLY -> "OIS"
            StabilizationMode.GYRO_CINEMATIC -> "GYRO"
            StabilizationMode.HORIZON_LEVEL -> "LEVEL"
            StabilizationMode.HORIZON_LOCK -> "360°"
        }
        // Horizon Lock owns the widest source and crop; don't let the zoom arc
        // silently fight that fixed camera route.
        binding.zoomArcControl.isEnabled =
            s.stabilizationMode != StabilizationMode.HORIZON_LOCK

        binding.devPerfCard.visibility = if (s.showDevPerfHud) View.VISIBLE else View.GONE
        binding.btnPerfHud.setTextColor(
            ContextCompat.getColor(this, if (s.showDevPerfHud) R.color.sc_cyan else R.color.sc_text_secondary)
        )
        binding.histogramView.visibility = if (s.showHistogram) View.VISIBLE else View.GONE
        binding.btnQuickLevel.isSelected = s.showHorizonIndicator
        binding.btnQuickAi.isSelected = s.aiTrackingEnabled
        binding.btnWheelGrid.isSelected = s.showGrid
        binding.horizonLevelView.showGrid = s.showGrid
        binding.btnQuickGuides.text = if (s.showGrid) binding.horizonLevelView.frameGuideStyle.shortLabel else "OFF"
        binding.btnQuickGuides.isSelected = s.showGrid
        binding.horizonLevelView.showHorizon = s.showHorizonIndicator
        binding.switchGrid.isChecked = s.showGrid
        binding.switchHorizonUi.isChecked = s.showHorizonIndicator
        binding.switchHistogram.isChecked = s.showHistogram
        binding.switchAiTracking.isChecked = s.aiTrackingEnabled
        binding.switchAiEnhance.isChecked = s.aiPhotoEnhanceEnabled
        binding.switchLiveEnhance.isChecked = s.liveVideoEnhancementEnabled
        graphicsEngine.setLiveEnhancementEnabled(s.liveVideoEnhancementEnabled)
        binding.switchAiAeAssist.isChecked = s.aiAutoExposureAssist
        aiEngine.exposureAssistEnabled = s.aiAutoExposureAssist
        aiEngine.histogramEnabled = s.showHistogram
        val strengthPercent = (s.stabilizationStrength * 100).roundToInt().coerceIn(10, 100)
        binding.seekStabStrength.progress = strengthPercent
        binding.seekStabStrength.isEnabled =
            s.stabilizationMode == StabilizationMode.GYRO_CINEMATIC ||
                s.stabilizationMode == StabilizationMode.HORIZON_LEVEL
        binding.tvStabStrength.text = when (s.stabilizationMode) {
            StabilizationMode.GYRO_CINEMATIC -> "Gyro EIS Strength: $strengthPercent%"
            StabilizationMode.HORIZON_LEVEL -> "Horizon Level Strength: $strengthPercent%"
            StabilizationMode.HORIZON_LOCK -> "Horizon Lock: full correction (strength fixed)"
            StabilizationMode.HARDWARE_ONLY -> "Strength is controlled by camera hardware"
            StabilizationMode.OFF -> "Strength is unavailable while stabilization is off"
        }
        val unavailableReason = stabilizationModeUnavailableReason(s.stabilizationMode)
        binding.tvStabModeDescription.text = buildString {
            append(s.stabilizationMode.description)
            append("\nSensors: ${stabilizationSensorSummary()}")
            if (unavailableReason != null) append("\nUnavailable: $unavailableReason")
            if (s.stabilizationMode == StabilizationMode.HORIZON_LOCK) {
                append("\nUses the widest rear source available (0.6x when exposed by CameraX), then applies a rotation-safe crop to keep one real frame. No mirrored or blurred duplicate layer.")
            }
        }
        performanceManager.setProfile(s.performanceProfile)
    }

    /**
     * Keep scene exposure metering alive at low cost in UHD30 sessions.
     * ML subject detection is intentionally skipped at 4K to protect thermal headroom.
     */
    private fun syncAiCapturePipeline(settings: CameraSettingsState) {
        aiEngine.trackingEnabled = settings.aiTrackingEnabled
        aiEngine.histogramEnabled = settings.showHistogram
        aiEngine.exposureAssistEnabled = settings.aiAutoExposureAssist

        val isUhdVideo = settings.captureMode == CaptureMode.VIDEO &&
            settings.resolution.width.toLong() * settings.resolution.height >= 3840L * 2160L
        aiEngine.exposureOnlyMode = isUhdVideo && settings.aiAutoExposureAssist
    }

    private fun renderManualUi(m: com.example.steadycam.camera.ManualControlsState) {
        val lens = m.activeLens
        val isoText = if (m.isAutoExposure) "Auto (${m.telemetry.liveIso ?: "--"})" else "${m.manualIso}"
        val shutText = if (m.isAutoExposure) {
            "Auto (${m.telemetry.liveExposureTimeNs?.let { ManualControlsEngine.formatShutterSpeed(it) } ?: "--"})"
        } else {
            ManualControlsEngine.formatShutterSpeed(m.manualShutterNs)
        }
        val crop = stabilizationEngine.currentCropPercent
        val aiCount = aiEngine.results.value.subjects.size
        val actualCameraFps = m.telemetry.liveFrameDurationNs
            ?.takeIf { it > 0L }
            ?.let { 1_000_000_000f / it.toFloat() }
        val fpsText = actualCameraFps?.let {
            String.format(java.util.Locale.US, "CAM %.1f FPS", it)
        } ?: "CAM FPS --"
        val cameraEvText = m.telemetry.liveExposureCompensationIndex?.let { "AE EV $it" } ?: "AE EV --"
        binding.tvTelemetryStrip.text =
            "ISO $isoText  •  $shutText  •  $cameraEvText  •  $fpsText  •  ${m.telemetry.afStateLabel}  •  CROP $crop%  •  AI $aiCount"

        binding.tvZoomReadout.text = String.format("%.1f×", m.zoomRatio)
        val activeOpticalFactorForArc = CameraZoomPresets.opticalFactor(lens)
        val visibleMaxZoom = ((lens?.maxZoomRatio ?: 10f) * activeOpticalFactorForArc)
            .coerceIn(2f, 10f)
        binding.zoomArcControl.setZoomRange(0.6f, visibleMaxZoom)
        binding.zoomArcControl.setZoom(m.zoomRatio)
        val selectedZoomIndex = CameraZoomPresets.nearestIndex(m.zoomRatio)
        binding.btnZoom1x.isSelected = selectedZoomIndex == 1
        binding.btnZoom15x.isSelected = selectedZoomIndex == 2
        binding.btnZoom2x.isSelected = selectedZoomIndex == 3
        binding.btnZoom25x.isSelected = selectedZoomIndex == 4
        binding.btnZoom1x.setTextColor(ContextCompat.getColor(this, if (selectedZoomIndex == 1) R.color.sc_text_primary else R.color.sc_text_secondary))
        binding.btnZoom15x.setTextColor(ContextCompat.getColor(this, if (selectedZoomIndex == 2) R.color.sc_text_primary else R.color.sc_text_secondary))
        binding.btnZoom2x.setTextColor(ContextCompat.getColor(this, if (selectedZoomIndex == 3) R.color.sc_text_primary else R.color.sc_text_secondary))
        binding.btnZoom25x.setTextColor(ContextCompat.getColor(this, if (selectedZoomIndex == 4) R.color.sc_text_primary else R.color.sc_text_secondary))
        binding.btnQuickLock.isSelected = m.aeLocked
        val activeOpticalFactor = CameraZoomPresets.opticalFactor(lens)
        val ultraWideSelected = lens != null && !lens.isFront &&
            (activeOpticalFactor <= 0.75f || m.zoomRatio <= 0.66f) &&
            kotlin.math.abs(m.zoomRatio - 0.6f) <= 0.06f
        binding.btnUltraWidePreset.isSelected = ultraWideSelected
        binding.btnUltraWidePreset.setTextColor(
            ContextCompat.getColor(
                this,
                if (ultraWideSelected) R.color.sc_amber else R.color.sc_text_secondary
            )
        )
        binding.btnUltraWidePreset.isEnabled =
            settingsManager.state.value.stabilizationMode != StabilizationMode.HORIZON_LOCK
        if (settingsManager.state.value.stabilizationMode == StabilizationMode.HORIZON_LOCK) {
            val activeLensIsUltraWide = CameraZoomPresets.opticalFactor(lens) <= 0.75f
            val logicalCameraReachedWideZoom = m.zoomRatio <= 0.75f
            if (!activeLensIsUltraWide && !logicalCameraReachedWideZoom &&
                !horizonWideFallbackToastShown
            ) {
                horizonWideFallbackToastShown = true
                Toast.makeText(
                    this,
                    "CameraX cannot access this phone's 0.6x ultra-wide feed. Horizon Lock is using a tighter crop.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else {
            horizonWideFallbackToastShown = false
        }
        val zoomIndex = CameraZoomPresets.nearestIndex(m.zoomRatio)
        if (binding.seekZoomPreset.progress != zoomIndex) binding.seekZoomPreset.progress = zoomIndex
        binding.btnAeModeToggle.text = if (m.isAutoExposure) "AE: AUTO" else "AE: MANUAL"
        binding.btnAeLock.text = if (m.aeLocked) "AE LOCKED" else "AE LOCK"
        binding.btnAeLock.setTextColor(
            ContextCompat.getColor(this, if (m.aeLocked) R.color.sc_amber else R.color.sc_text_secondary)
        )

        val manualSensorOk = lens?.supportsManualSensor == true
        binding.seekIso.isEnabled = manualSensorOk
        binding.seekShutter.isEnabled = manualSensorOk
        binding.tvIsoLabel.text = if (manualSensorOk) "ISO: $isoText" else "ISO: Unsupported on this lens"
        binding.tvShutterLabel.text = if (manualSensorOk) "Shutter: $shutText" else "Shutter: Unsupported on this lens"

        val actualEv = m.telemetry.liveExposureCompensationIndex?.toString() ?: "pending"
        binding.tvEvLabel.text = "Exposure Comp (EV): ${m.evIndex} · Camera: $actualEv"
        val manualFocusOk = lens?.supportsManualFocus == true
        binding.seekFocus.isEnabled = manualFocusOk
        binding.tvFocusLabel.text = when {
            !manualFocusOk -> "Focus: Fixed / Auto only"
            m.isAutoFocus -> "Focus: Continuous AF"
            else -> String.format("Manual Focus: %.2f D", m.manualFocusDiopters)
        }

        val wbExtra = if (m.whiteBalancePreset == WhiteBalancePreset.MANUAL) "${m.manualKelvin}K" else m.whiteBalancePreset.label
        binding.tvWbLabel.text = "White Balance: $wbExtra"

        binding.btnFlash.text = when {
            m.torchEnabled -> "ϟ"
            m.flashMode == ImageCapture.FLASH_MODE_ON -> "ϟ+"
            m.flashMode == ImageCapture.FLASH_MODE_AUTO -> "Aϟ"
            else -> "ϟ"
        }
        binding.btnFlash.contentDescription = when {
            m.torchEnabled -> "Torch on"
            m.flashMode == ImageCapture.FLASH_MODE_ON -> "Flash on"
            m.flashMode == ImageCapture.FLASH_MODE_AUTO -> "Flash automatic"
            else -> "Flash off"
        }
        binding.btnFlash.setTextColor(
            ContextCompat.getColor(
                this,
                if (m.torchEnabled || m.flashMode == ImageCapture.FLASH_MODE_ON) R.color.sc_text_primary
                else R.color.sc_text_secondary
            )
        )
    }

    private fun renderRecordingUi(rec: com.example.steadycam.video.RecordingUiState) {
        when (rec.status) {
            RecordingStatus.IDLE, RecordingStatus.FINALIZING -> {
                binding.recordingBanner.visibility = View.GONE
            }
            RecordingStatus.RECORDING, RecordingStatus.PAUSED -> {
                binding.recordingBanner.visibility = View.VISIBLE
                val totalSec = (rec.durationMs / 1000L).toInt()
                val prefix = if (rec.status == RecordingStatus.PAUSED) "⏸ PAUSED" else "● REC"
                val micTag = if (rec.audioEnabled) "" else " • MUTE"
                binding.tvRecordingTimer.text =
                    String.format("%s %02d:%02d • %s%s", prefix, totalSec / 60, totalSec % 60, rec.resolutionLabel, micTag)
                binding.btnPauseResume.text = if (rec.status == RecordingStatus.PAUSED) "RESUME" else "PAUSE"
            }
        }
        renderSettingsUi(settingsManager.state.value)
    }

    private fun switchCaptureMode(mode: CaptureMode) {
        if (nativeCamera2StartPending || nativeCamera2PhotoPending ||
            videoRecordingEngine.state.value.status != RecordingStatus.IDLE
        ) {
            Toast.makeText(this, "Finish recording before switching mode.", Toast.LENGTH_SHORT).show()
            return
        }
        settingsManager.update { it.copy(captureMode = mode) }
        val updatedSettings = settingsManager.state.value
        syncAiCapturePipeline(updatedSettings)
        // Rebind so video mode can drop the still-capture stream and use
        // the lightweight 4K exposure meter when UHD recording is selected.
        cameraEngine.bindCamera(this, updatedSettings)
        updateActiveLensMeta()
        cameraEngine.applyManualControlsNow(settingsManager.state.value)
    }

    /**
     * Opens the glass radial menu from the shutter with a spring-like upward pop.
     * A short shutter tap remains a normal capture; only a long press opens this.
     */
    private fun showQuickWheel() {
        val menu = binding.quickWheel
        if (menu.visibility == View.VISIBLE) return

        if (activePanel != ActivePanel.NONE) {
            binding.panelManual.visibility = View.GONE
            binding.panelLut.visibility = View.GONE
            binding.panelStabAi.visibility = View.GONE
            activePanel = ActivePanel.NONE
        }

        menu.visibility = View.VISIBLE
        menu.bringToFront()
        menu.pivotX = menu.width / 2f
        menu.pivotY = menu.height.toFloat()
        menu.alpha = 0f
        menu.scaleX = 0.32f
        menu.scaleY = 0.32f
        menu.rotation = -10f
        binding.btnShutter.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        menu.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .rotation(0f)
            .setDuration(360L)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.85f))
            .start()
    }

    /** Closes the radial menu with a quick shrink/fade back into the shutter. */
    private fun hideQuickWheel() {
        val menu = binding.quickWheel
        if (menu.visibility != View.VISIBLE) return
        menu.animate().cancel()
        menu.animate()
            .alpha(0f)
            .scaleX(0.72f)
            .scaleY(0.72f)
            .rotation(8f)
            .setDuration(170L)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction {
                menu.visibility = View.GONE
                menu.alpha = 1f
                menu.scaleX = 1f
                menu.scaleY = 1f
                menu.rotation = 0f
            }
            .start()
    }

    private fun togglePanel(panel: ActivePanel) {
        activePanel = if (activePanel == panel) ActivePanel.NONE else panel
        val manualSelected = activePanel == ActivePanel.MANUAL
        val lutSelected = activePanel == ActivePanel.LUT
        val stabSelected = activePanel == ActivePanel.STAB_AI

        binding.panelManual.visibility = if (manualSelected) View.VISIBLE else View.GONE
        binding.panelLut.visibility = if (lutSelected) View.VISIBLE else View.GONE
        binding.panelStabAi.visibility = if (stabSelected) View.VISIBLE else View.GONE
        if (activePanel != ActivePanel.NONE) hideQuickWheel()

        binding.tabPro.isSelected = manualSelected
        binding.tabLut.isSelected = lutSelected
        binding.tabStabAi.isSelected = stabSelected
        binding.tabPro.setTextColor(ContextCompat.getColor(this, if (manualSelected) R.color.sc_text_primary else R.color.sc_text_secondary))
        binding.tabLut.setTextColor(ContextCompat.getColor(this, if (lutSelected) R.color.sc_text_primary else R.color.sc_text_secondary))
        binding.tabStabAi.setTextColor(ContextCompat.getColor(this, if (stabSelected) R.color.sc_text_primary else R.color.sc_text_secondary))
    }

    private fun onPrimaryCapturePressed() {
        val settings = settingsManager.state.value
        if (nativeCamera2StartPending || nativeCamera2PhotoPending) return
        if (settings.captureMode == CaptureMode.PHOTO) {
            val is48MpCapture = settings.photoResolution == PhotoResolutionOption.MP_48
            if (is48MpCapture) {
                val lens = cameraEngine.getActiveLens()
                val nativeConfig = cameraEngine.getNative48MpCaptureConfig()
                if (lens == null || nativeConfig == null) {
                    Toast.makeText(
                        this,
                        "The selected rear camera does not expose a native 48 MP JPEG output.",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }

                val displayRotation = when (windowManager.defaultDisplay.rotation) {
                    android.view.Surface.ROTATION_90 -> 90
                    android.view.Surface.ROTATION_180 -> 180
                    android.view.Surface.ROTATION_270 -> 270
                    else -> 0
                }
                val jpegOrientation = if (lens.isFront) {
                    (lens.sensorOrientationDeg + displayRotation) % 360
                } else {
                    (lens.sensorOrientationDeg - displayRotation + 360) % 360
                }

                Toast.makeText(
                    this,
                    "Capturing native full-resolution JPEG...",
                    Toast.LENGTH_SHORT
                ).show()
                nativeCamera2PhotoPending = true
                cameraEngine.unbindCameraXForNativeCapture()
                camera2ProCaptureEngine.capture48Mp(
                    cameraId = nativeConfig.cameraId,
                    outputSize = nativeConfig.size,
                    maximumResolutionPixelMode = nativeConfig.maximumResolutionPixelMode,
                    jpegOrientationDegrees = jpegOrientation
                ) { result ->
                    runOnUiThread {
                        nativeCamera2PhotoPending = false
                        if (!isFinishing && !isDestroyed) {
                            cameraEngine.bindCamera(
                                this,
                                settingsManager.state.value,
                                targetCameraId = lens.cameraId
                            )
                            updateActiveLensMeta()
                        }

                        result.onSuccess { photo ->
                            val megapixels =
                                photo.width.toLong() * photo.height.toLong() / 1_000_000.0
                            val dimensions = String.format(
                                java.util.Locale.US,
                                "%dx%d • %.1f MP",
                                photo.width,
                                photo.height,
                                megapixels
                            )
                            Toast.makeText(
                                this,
                                "Saved native Camera2 original • $dimensions",
                                Toast.LENGTH_LONG
                            ).show()
                            refreshGalleryThumbnail()
                        }.onFailure { error ->
                            Toast.makeText(
                                this,
                                "48 MP capture failed: ${error.localizedMessage}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                return
            }

            val capture = cameraEngine.imageCapture ?: return
            val isFront = cameraEngine.getActiveLens()?.isFront == true
            val activeLut = if (is48MpCapture) null else lutManager.getLutById(settings.selectedLutId)
            val runAiEnhancement = settings.aiPhotoEnhanceEnabled && !is48MpCapture
            val captureColorParams = if (is48MpCapture) {
                // A 48 MP JPEG is already the full-resolution camera output. Running
                // the current bitmap grading pipeline would downscale it to 4096px.
                // Preserve the 48 MP original and keep all post-processing off here.
                ColorGradeParams(sharpness = 0f, noiseReduction = 0f)
            } else {
                colorGradeParams.copy(beforeAfterCompare = false)
            }

            if (standardPhotoPending) return
            standardPhotoPending = true
            // Use the freshest converged AE result; the wait is short and skipped
            // entirely when the camera has already settled.
            cameraEngine.runWhenExposureSettled {
                if (isFinishing || isDestroyed) {
                    standardPhotoPending = false
                    return@runWhenExposureSettled
                }
                photoCaptureEngine.capturePhoto(
                    imageCapture = capture,
                    executor = cameraEngine.captureExecutor,
                    activeLut = activeLut,
                    colorParams = captureColorParams,
                    aiEnhanceEnabled = runAiEnhancement,
                    isFrontCamera = isFront,
                    captureRawJpegPair = is48MpCapture &&
                        cameraEngine.isFullSensorRawJpegCaptureEnabled(),
                    allowSemanticAi = settings.performanceProfile == PerformanceProfile.MAXIMUM_QUALITY,
                    onProcessingComplete = { processingResult ->
                        runOnUiThread {
                            processingResult.onSuccess { processedUri ->
                                if (processedUri != null) {
                                    Toast.makeText(
                                        this,
                                        "Processed photo ready",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    refreshGalleryThumbnail()
                                }
                            }.onFailure { error ->
                                Toast.makeText(
                                    this,
                                    "Original saved; enhancement failed: ${error.localizedMessage}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                ) { result ->
                    runOnUiThread {
                        standardPhotoPending = false
                        result.onSuccess { res ->
                        val megapixels = (
                            res.capturedWidth.toLong() * res.capturedHeight.toLong() / 100_000L
                        ).toFloat() / 10f
                        val captureSize = String.format(
                            java.util.Locale.US,
                            "%dx%d • %.1f MP",
                            res.capturedWidth,
                            res.capturedHeight,
                            megapixels
                        )
                        val isFull48Mp = CaptureOutputValidation.is48Mp(
                            res.capturedWidth,
                            res.capturedHeight
                        )
                        val msg = when {
                            is48MpCapture && !isFull48Mp ->
                                "48 MP was requested, but the camera returned " + captureSize +
                                    ". The original was saved; this session did not deliver a full 48 MP frame."
                            res.rawDngUri != null ->
                                "Saved full-sensor JPEG + DNG • " + captureSize
                            res.processingPending ->
                                "Photo saved • enhancing in background • " + captureSize
                            res.wasProcessed ->
                                "Saved Original + Graded" + (if (res.aiEnhanced) " (AI+)" else "") + " • " + captureSize
                            else ->
                                "Photo saved • " + captureSize
                        }
                        Toast.makeText(
                            this,
                            msg,
                            if (is48MpCapture && !isFull48Mp) {
                                Toast.LENGTH_LONG
                            } else {
                                Toast.LENGTH_SHORT
                            }
                        ).show()
                        refreshGalleryThumbnail()
                        }.onFailure { err ->
                            Toast.makeText(this, "Capture failed: ${err.localizedMessage}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        } else {
            when (videoRecordingEngine.state.value.status) {
                RecordingStatus.IDLE -> startVideoRecording()
                RecordingStatus.RECORDING, RecordingStatus.PAUSED -> stopVideoRecording()
                RecordingStatus.FINALIZING -> Unit
            }
        }
    }

    private fun startVideoRecording() {
        val s = settingsManager.state.value

        // A 4K selection must never be encoded from a lower-resolution preview.
        // If CameraX negotiated less than UHD, route the capture to the device's
        // real Camera2 MediaRecorder 4K30 output rather than silently upscaling.
        if (s.targetFps == 30 && s.resolution ==
            com.example.steadycam.core.VideoResolutionOption.UHD_4K
        ) {
            val lens = cameraEngine.getActiveLens()
            val previewSize = cameraEngine.getBoundPreviewResolution()
            val previewIsBelow4k = previewSize == null ||
                maxOf(previewSize.width, previewSize.height) < 3840 ||
                minOf(previewSize.width, previewSize.height) < 2160
            // Compare the negotiated preview against the actual 4K preset, not
            // resolvePreviewOrRecordingSize(), which deliberately falls back to
            // smaller preview sizes and previously caused this native path to
            // be skipped on devices reporting e.g. 3108x1748.
            if (previewIsBelow4k && startNative4k30Recording(s, lens)) {
                return
            }
        }

        if (s.targetFps >= 60) {
            if (nativeCamera2StartPending || camera2ProCaptureEngine.isRecording) return

            val lens = cameraEngine.getActiveLens()
            val recordingSize = cameraEngine.getNative60FpsRecordingSize(s)
            val fpsRange = cameraEngine.getNative60FpsAeRange()
            if (lens == null) {
                Toast.makeText(
                    this,
                    "No active camera is available for 60 FPS recording.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            // Native MediaRecorder and regular AE metadata are not exposed on
            // every vendor camera path. Still try the verified CameraX/GL route
            // when its bound preview session genuinely negotiates 60 FPS.
            if (recordingSize == null || fpsRange == null) {
                // Some devices expose 60 FPS for the PRIVATE/SurfaceTexture
                // preview stream but not for a separate MediaRecorder output.
                // In that case keep CameraX + GL active and encode its frames at
                // 60 only after the actual bound preview and session are verified.
                val previewSize = cameraEngine.getBoundPreviewResolution()
                val negotiatedRange = cameraEngine.getNegotiatedFrameRateRange()
                val previewStreamSupports60 = previewSize != null &&
                    lens.supported60FpsSizes.any {
                        (it.width == previewSize.width && it.height == previewSize.height) ||
                            (it.width == previewSize.height && it.height == previewSize.width)
                    }
                val cameraXSessionSupports60 = negotiatedRange != null &&
                    negotiatedRange.lower <= 60 && negotiatedRange.upper >= 60

                if (!previewStreamSupports60 || !cameraXSessionSupports60) {
                    Toast.makeText(
                        this,
                        "No verified 60 FPS camera preview session is currently bound. Choose 30 FPS or inspect the hardware report.",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }

                Toast.makeText(
                    this,
                    "Using verified CameraX preview + GL recording at 60 FPS. Stabilization and LUT remain active; saved FPS will be checked.",
                    Toast.LENGTH_LONG
                ).show()
                // Deliberately fall through to the existing GL/MediaCodec path.
            } else {
                val displayRotation = when (windowManager.defaultDisplay.rotation) {
                    android.view.Surface.ROTATION_90 -> 90
                    android.view.Surface.ROTATION_180 -> 180
                    android.view.Surface.ROTATION_270 -> 270
                    else -> 0
                }
                val orientationHint =
                    (lens.sensorOrientationDeg - displayRotation + 360) % 360

                nativeCamera2StartPending = true
                cameraEngine.unbindCameraXForNativeCapture()

                val previewSize = cameraEngine.getNative60FpsPreviewSize()
                val startNativeRecording: (android.view.Surface?) -> Unit = { previewSurface ->
                    camera2ProCaptureEngine.start60FpsRecording(
                        cameraId = lens.logicalCameraId,
                        videoSize = recordingSize,
                        previewSurface = previewSurface,
                        fpsRange = fpsRange,
                        orientationHintDegrees = orientationHint,
                        bitrateMbps = s.videoBitrateMbps,
                        useHevc = s.useHevc,
                        wantAudio = s.recordAudio,
                        onStarted = { audioEnabled, encoderName, previewAttached ->
                            nativeCamera2StartPending = false
                            videoRecordingEngine.markExternalRecordingStarted(
                                width = recordingSize.width,
                                height = recordingSize.height,
                                fps = 60,
                                bitrateMbps = s.videoBitrateMbps,
                                audioEnabled = audioEnabled,
                                encoderName = encoderName
                            )
                            val resolutionLabel = if (
                                maxOf(recordingSize.width, recordingSize.height) >= 3840
                            ) "4K" else "${minOf(recordingSize.width, recordingSize.height)}p"
                            val fpsMessage = if (fpsRange.lower == 60) {
                                "fixed 60 FPS"
                            } else {
                                "up to 60 FPS (adaptive AE ${fpsRange.lower}-${fpsRange.upper})"
                            }
                            val previewMessage = if (previewAttached) {
                                "Live preview active."
                            } else {
                                "Camera cannot run preview and recorder together at 60 FPS; preview is paused while recording."
                            }
                            Toast.makeText(
                                this,
                                "Camera2 native ${resolutionLabel} $fpsMessage started. Hardware stabilization is used; GL Horizon Lock and LUT are bypassed. $previewMessage",
                                Toast.LENGTH_LONG
                            ).show()
                        },
                        onError = { error ->
                            runOnUiThread {
                                nativeCamera2StartPending = false
                                if (videoRecordingEngine.state.value.status != RecordingStatus.IDLE) {
                                    videoRecordingEngine.markExternalRecordingFinalizing()
                                    videoRecordingEngine.completeExternalRecording(
                                        Result.failure(error)
                                    ) { saved ->
                                        handleVideoSaveResult(saved)
                                    }
                                }
                                if (!isFinishing && !isDestroyed) {
                                    cameraEngine.bindCamera(
                                        this,
                                        settingsManager.state.value,
                                        targetCameraId = lens.cameraId
                                    )
                                    updateActiveLensMeta()
                                }
                                Toast.makeText(
                                    this,
                                    "Native 60 FPS start failed: ${error.localizedMessage}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    )
                }

                if (previewSize != null) {
                    graphicsEngine.prepareNativeCamera2PreviewSurface(
                        size = previewSize,
                        rotationDegrees = orientationHint
                    ) { surfaceResult ->
                        startNativeRecording(surfaceResult.getOrNull())
                    }
                } else {
                    startNativeRecording(null)
                }
                return
            }
        }

        val lens = cameraEngine.getActiveLens()
        val requestedSize: Size = cameraEngine.resolvePreviewOrRecordingSize(lens, s)
        val actualSize = cameraEngine.getBoundPreviewResolution()
        val size = actualSize ?: requestedSize
        if (actualSize != null &&
            actualSize.width * actualSize.height < requestedSize.width * requestedSize.height
        ) {
            Toast.makeText(
                this,
                "Camera negotiated ${actualSize.width}x${actualSize.height}; recording at the actual camera resolution.",
                Toast.LENGTH_LONG
            ).show()
        }
        // Encode using the codec's conventional landscape dimensions (e.g.
        // 3840x2160). For portrait capture, rotate the GL output into that buffer
        // and mark the MP4 with a 90-degree orientation hint. This avoids asking
        // the encoder for a less commonly supported 2160x3840 stream.
        val portraitOutput =
            resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val encW = maxOf(size.width, size.height)
        val encH = minOf(size.width, size.height)
        val orientationHint = if (portraitOutput) 90 else 0

        // The selected setting is only a request. Encode at 60 only when the
        // actual bound CameraX session reports a range that includes 60 FPS.
        // This prevents the app from writing a 60-FPS MP4 by duplicating 30-FPS
        // camera frames after CameraX has negotiated a lower session rate.
        val negotiatedFpsRange = cameraEngine.getNegotiatedFrameRateRange()
        val recordingFps = if (s.targetFps >= 60) {
            if (negotiatedFpsRange != null &&
                negotiatedFpsRange.lower <= 60 &&
                negotiatedFpsRange.upper >= 60
            ) {
                60
            } else {
                Toast.makeText(
                    this,
                    "Camera session did not confirm 60 FPS. Recording at 30 FPS instead.",
                    Toast.LENGTH_LONG
                ).show()
                30
            }
        } else {
            s.targetFps
        }

        videoRecordingEngine.startRecording(
            width = encW,
            height = encH,
            fps = recordingFps,
            bitrateMbps = s.videoBitrateMbps,
            useHevc = s.useHevc,
            wantAudio = s.recordAudio,
            orientationHintDeg = orientationHint,
            onSurfaceReady = { surface ->
                graphicsEngine.attachVideoEncoderSurface(
                    surface = surface,
                    width = encW,
                    height = encH,
                    recorder = videoRecordingEngine,
                    rotateOutput90 = portraitOutput
                )
            },
            onError = { err ->
                runOnUiThread {
                    Toast.makeText(this, "Recorder error: ${err.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    /**
     * Records true 4K30 directly from Camera2 when the CameraX preview stream
     * has negotiated a smaller size. The viewfinder can stay lightweight, while
     * MediaRecorder receives a separately advertised native 4K output surface.
     *
     * This direct path uses the camera's hardware OIS/EIS. GL-only effects such
     * as Horizon-360, gyro processing, LUTs and live GPU enhancement are bypassed.
     */
    private fun startNative4k30Recording(
        settings: CameraSettingsState,
        lens: CameraLensInfo?
    ): Boolean {
        if (nativeCamera2StartPending || camera2ProCaptureEngine.isRecording) return true
        val activeLens = lens ?: run {
            Toast.makeText(this, "No active camera is available for native 4K. Using the active preview stream instead.", Toast.LENGTH_LONG).show()
            return false
        }

        if (settings.stabilizationMode == StabilizationMode.HORIZON_LOCK ||
            settings.stabilizationMode == StabilizationMode.HORIZON_LEVEL ||
            settings.stabilizationMode == StabilizationMode.GYRO_CINEMATIC
        ) {
            Toast.makeText(
                this,
                "Native 4K30 is required to preserve full UHD resolution. GL gyro/horizon effects and LUT are bypassed for this clip; camera OIS/EIS is used when supported.",
                Toast.LENGTH_LONG
            ).show()
        }

        val recordingSize = cameraEngine.getNative30FpsRecordingSize(settings)
        val fpsRange = cameraEngine.getNative30FpsAeRange()
        if (recordingSize == null || fpsRange == null) {
            Toast.makeText(
                this,
                "Native 4K30 is not exposed by this camera. Recording with the active preview stream instead.",
                Toast.LENGTH_LONG
            ).show()
            return false
        }

        val displayRotation = when (windowManager.defaultDisplay.rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        val orientationHint =
            (activeLens.sensorOrientationDeg - displayRotation + 360) % 360

        nativeCamera2StartPending = true
        cameraEngine.unbindCameraXForNativeCapture()

        val startNativeRecording: (android.view.Surface?) -> Unit = { previewSurface ->
            camera2ProCaptureEngine.startNativeVideoRecording(
                cameraId = activeLens.logicalCameraId,
                videoSize = recordingSize,
                targetFps = 30,
                previewSurface = previewSurface,
                fpsRange = fpsRange,
                orientationHintDegrees = orientationHint,
                bitrateMbps = settings.videoBitrateMbps,
                useHevc = settings.useHevc,
                wantAudio = settings.recordAudio,
                onStarted = { audioEnabled, encoderName, previewAttached ->
                    nativeCamera2StartPending = false
                    videoRecordingEngine.markExternalRecordingStarted(
                        width = recordingSize.width,
                        height = recordingSize.height,
                        fps = 30,
                        bitrateMbps = settings.videoBitrateMbps,
                        audioEnabled = audioEnabled,
                        encoderName = encoderName
                    )
                    val effectsNote = if (
                        settings.selectedLutId != "none" ||
                        settings.liveVideoEnhancementEnabled
                    ) {
                        " GL looks/live enhancement are bypassed in native 4K."
                    } else ""
                    val previewNote = if (previewAttached) {
                        " Preview active."
                    } else {
                        " Preview paused for this recording."
                    }
                    Toast.makeText(
                        this,
                        "Native 4K 30 FPS recording started. Camera hardware stabilization is used.$effectsNote$previewNote",
                        Toast.LENGTH_LONG
                    ).show()
                },
                onError = { error ->
                    runOnUiThread {
                        nativeCamera2StartPending = false
                        if (!isFinishing && !isDestroyed) {
                            cameraEngine.bindCamera(
                                this,
                                settingsManager.state.value,
                                targetCameraId = activeLens.cameraId
                            )
                            updateActiveLensMeta()
                        }
                        Toast.makeText(
                            this,
                            "Native 4K30 start failed: ${error.localizedMessage}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            )
        }

        val previewOutputSize = cameraEngine.getNative30FpsPreviewSize()
        if (previewOutputSize != null) {
            graphicsEngine.prepareNativeCamera2PreviewSurface(
                size = previewOutputSize,
                rotationDegrees = orientationHint
            ) { surfaceResult ->
                startNativeRecording(surfaceResult.getOrNull())
            }
        } else {
            startNativeRecording(null)
        }
        return true
    }

    private fun stopVideoRecording() {
        if (camera2ProCaptureEngine.isRecording) {
            videoRecordingEngine.markExternalRecordingFinalizing()
            camera2ProCaptureEngine.stopNativeVideoRecording { result ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        cameraEngine.bindCamera(
                            this,
                            settingsManager.state.value,
                            targetCameraId = cameraEngine.activeCameraId.value
                        )
                        updateActiveLensMeta()
                    }
                    videoRecordingEngine.completeExternalRecording(result) { saved ->
                        handleVideoSaveResult(saved)
                    }
                }
            }
            return
        }

        videoRecordingEngine.stopRecording(
            detachSurfaceCallback = {
                graphicsEngine.attachVideoEncoderSurface(null, 1, 1, null)
            },
            onSaved = { result ->
                runOnUiThread { handleVideoSaveResult(result) }
            }
        )
    }

    private fun handleVideoSaveResult(result: Result<android.net.Uri?>) {
        result.onSuccess {
            val report = videoRecordingEngine.lastOutputVerification
            val message = report?.let { verified ->
                val fpsText = verified.averageFrameRate?.let {
                    String.format(java.util.Locale.US, "%.1f", it)
                } ?: "--"
                val resolutionText = if (verified.isUhd4k) {
                    "4K UHD"
                } else {
                    "${verified.width}x${verified.height}"
                }
                when {
                    verified.verified4k60 ->
                        "Verified 4K 60 FPS • $fpsText FPS average"
                    verified.requestedFps >= 60 && verified.isUhd4k ->
                        "Saved 4K UHD • $fpsText FPS average; 60 FPS was not sustained"
                    verified.requestedFps >= 60 ->
                        "Saved $resolutionText • $fpsText FPS average; 60 FPS was not sustained"
                    else ->
                        "Video saved • $resolutionText • $fpsText FPS average"
                }
            } ?: "Video saved; output metadata could not be verified."
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            refreshGalleryThumbnail()
        }.onFailure { error ->
            Toast.makeText(
                this,
                "Save failed: ${error.localizedMessage}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * One-tap exposure tune: wait for CameraX centre metering to complete,
     * then restore AE/unlock it and submit the scene-derived EV target.
     */
    private fun applyInstantAutoExposure() {
        if (autoExposureMeteringPending) return
        autoExposureMeteringPending = true
        binding.btnAutoExposure.isEnabled = false

        cameraEngine.triggerFocusAndMetering(
            normalizedX = 0.5f,
            normalizedY = 0.5f,
            lockFocus = false
        ) {
            runOnUiThread {
                autoExposureMeteringPending = false
                binding.btnAutoExposure.isEnabled = true

                // Read the newest analysis frame after metering, not the stale
                // suggestion captured before the AE/AF metering action completed.
                val lens = cameraEngine.getActiveLens()
                val advice = aiEngine.results.value.exposureAdvice
                val evStep = lens?.aeCompensationStep?.toFloat()
                    ?.takeIf { it.isFinite() && it > 0f }
                val range = lens?.aeCompensationRange
                val currentIndex = manualControlsEngine.state.value.evIndex
                val correctionIndex = if (evStep != null && range != null) {
                    com.example.steadycam.ai.SceneExposureMeter
                        .toAeCompensationIndexDelta(advice.suggestedEvStops, evStep)
                } else {
                    0
                }
                val targetIndex = if (range != null) {
                    (currentIndex + correctionIndex).coerceIn(range.lower, range.upper)
                } else {
                    0
                }

                manualControlsEngine.update {
                    it.copy(
                        isAutoExposure = true,
                        aeLocked = false,
                        evIndex = targetIndex
                    )
                }
                // The engine serializes AE-mode/unlock first, then sends the EV request.
                cameraEngine.applyManualControlsNow(settingsManager.state.value)
                lastAutoEvMs = System.currentTimeMillis()

                binding.btnAutoExposure.performHapticFeedback(
                    android.view.HapticFeedbackConstants.CONFIRM
                )
                binding.btnAutoExposure.animate()
                    .scaleX(1.08f)
                    .scaleY(1.08f)
                    .setDuration(90L)
                    .withEndAction {
                        binding.btnAutoExposure.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(130L)
                            .start()
                    }
                    .start()

                val targetEv = if (evStep != null) targetIndex * evStep else 0f
                val evLabel = String.format(java.util.Locale.US, "%+.1f EV", targetEv)
                Toast.makeText(
                    this,
                    "Auto meter · target $evLabel · ${advice.hintLabel}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun cycleFlashOrTorch() {
        val s = settingsManager.state.value
        if (s.captureMode == CaptureMode.VIDEO) {
            manualControlsEngine.update { it.copy(torchEnabled = !it.torchEnabled) }
        } else {
            val nextFlash = when (manualControlsEngine.state.value.flashMode) {
                ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                else -> ImageCapture.FLASH_MODE_OFF
            }
            manualControlsEngine.update { it.copy(flashMode = nextFlash, torchEnabled = false) }
        }
        cameraEngine.applyManualControlsNow(s)
    }

    private fun openSettingsDialog() {
        if (nativeCamera2StartPending || nativeCamera2PhotoPending ||
            videoRecordingEngine.state.value.status != RecordingStatus.IDLE
        ) {
            Toast.makeText(this, "Finish the current capture before changing settings.", Toast.LENGTH_SHORT).show()
            return
        }
        SettingsSheetHelper.show(
            context = this,
            settingsManager = settingsManager,
            activeLens = cameraEngine.getActiveLens(),
            report = cameraEngine.capabilityReport.value,
            actualPreviewResolution = cameraEngine.getBoundPreviewResolution(),
            negotiatedFrameRateRange = cameraEngine.getNegotiatedFrameRateRange(),
            maximumResolutionJpegAvailable = cameraEngine.hasNative48MpJpegCapture(),
            fullSensorRawJpegAvailable = cameraEngine.isFullSensorRawJpegAvailable(),
            onRebindRequested = {
                val updatedSettings = settingsManager.state.value
                syncAiCapturePipeline(updatedSettings)
                cameraEngine.bindCamera(this, updatedSettings)
                updateActiveLensMeta()
            }
        )
    }

    private fun requestRequiredPermissions() {
        val req = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        // Public Pictures/Movies file writes on Android 9 and older still need
        // WRITE_EXTERNAL_STORAGE. Scoped-storage Android 10+ uses MediaStore.
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            req += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        val missing = req.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startCameraSession()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startCameraSession() {
        if (cameraStarted) return
        cameraStarted = true
        graphicsEngine.start()
        val capabilityReport = cameraEngine.initializeCapabilities()
        rebuildStabModeButtons()
        val startupSettings = settingsManager.state.value
        syncAiCapturePipeline(startupSettings)
        var startupCameraId = cameraEngine.activeCameraId.value
        var startupZoom: Float? = null
        if (startupSettings.stabilizationMode == StabilizationMode.HORIZON_LOCK) {
            val defaultLens = cameraEngine.getActiveLens()
            preHorizonLockCameraId = defaultLens?.cameraId
            preHorizonLockZoomRatio = 1f
            val ultraWide = CameraZoomPresets.bestLensForPreset(
                capabilityReport.lenses,
                0.6f
            )
            if (ultraWide != null) startupCameraId = ultraWide.cameraId
            // Ask a logical multi-camera HAL for its ultra-wide optical range too.
            startupZoom = 0.6f
        }
        cameraEngine.bindCamera(
            this,
            startupSettings,
            targetCameraId = startupCameraId,
            initialLogicalZoomRatio = startupZoom
        )
        buildLensButtons()
        updateActiveLensMeta()
        refreshGalleryThumbnail()
    }

    private fun applyZoomPreset(index: Int) {
        if (index == 0) {
            applyUltraWidePreset()
            return
        }
        if (settingsManager.state.value.stabilizationMode == StabilizationMode.HORIZON_LOCK) {
            Toast.makeText(
                this,
                "Horizon Lock keeps the widest camera source selected. Turn it off to change zoom.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val requested = CameraZoomPresets.presetAt(index)
        val currentLens = cameraEngine.getActiveLens() ?: return
        val lenses = cameraEngine.capabilityReport.value?.lenses.orEmpty()
        // For every normal rear zoom preset, use the main rear camera and let
        // CameraX perform digital zoom. The 0.6x auxiliary route is selected
        // only by applyUltraWidePreset().
        val targetLens = if (currentLens.isFront) {
            currentLens
        } else {
            CameraZoomPresets.bestLensForPreset(lenses, requested)
        }
        val useMainRearZoomReference = !currentLens.isFront && requested >= 0.8f
        val isRecording = videoRecordingEngine.state.value.status != RecordingStatus.IDLE

        // Optical lens changes require a camera-session rebind, so only allow
        // those between clips. Digital zoom remains available during recording.
        if (isRecording && targetLens != null && targetLens.cameraId != currentLens.cameraId) {
            val applied = cameraEngine.setZoomRatio(requested)
            if (abs(applied - requested) > 0.04f) {
                Toast.makeText(
                    this,
                    "This zoom needs a lens switch. Stop recording to use that camera.",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }

        if (!currentLens.isFront && targetLens != null && targetLens.cameraId != currentLens.cameraId) {
            cameraEngine.selectLens(
                targetLens.cameraId,
                this,
                settingsManager.state.value,
                requested,
                opticalZoomFactorOverride = if (useMainRearZoomReference) 1.0f else null
            )
            buildLensButtons()
            updateActiveLensMeta()
            rebuildStabModeButtons()
        } else {
            val applied = cameraEngine.setZoomRatio(
                requested,
                opticalZoomFactorOverride = if (useMainRearZoomReference) 1.0f else null
            )
            if (abs(applied - requested) > 0.04f) {
                val actualText = String.format(java.util.Locale.US, "%.1f", applied)
                Toast.makeText(
                    this,
                    "This lens cannot reach " + requested + "x. Using " + actualText + "x instead.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun applyUltraWidePreset() {
        if (settingsManager.state.value.stabilizationMode == StabilizationMode.HORIZON_LOCK) {
            Toast.makeText(
                this,
                "Horizon Lock keeps its selected camera source. Turn it off to change zoom.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val currentLens = cameraEngine.getActiveLens()
        val currentZoom = manualControlsEngine.state.value.zoomRatio
        val currentIsUltraWide = currentLens != null && !currentLens.isFront &&
            (CameraZoomPresets.opticalFactor(currentLens) <= 0.75f ||
                abs(currentZoom - 0.6f) <= 0.04f)
        val isRecording = videoRecordingEngine.state.value.status != RecordingStatus.IDLE

        if (isRecording) {
            if (!currentIsUltraWide) {
                Toast.makeText(
                    this,
                    "Stop recording before switching to the 0.6x ultra-wide camera.",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            val applied = cameraEngine.setZoomRatio(0.6f)
            if (abs(applied - 0.6f) > 0.04f) {
                Toast.makeText(
                    this,
                    "The active ultra-wide lens cannot reach exactly 0.6x.",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }

        if (currentIsUltraWide && abs(currentZoom - 0.6f) <= 0.04f) return

        // Pass the requested optical ratio into CameraEngine. It re-checks every
        // CameraX route and binds the real ultra-wide lens rather than faking 0.6x
        // with a clamped 1x main-camera feed.
        cameraEngine.bindCamera(
            this,
            settingsManager.state.value,
            targetCameraId = cameraEngine.activeCameraId.value,
            initialLogicalZoomRatio = 0.6f
        )
    }

    private fun buildLensButtons() {
        binding.lensButtonsContainer.removeAllViews()
        val lenses = cameraEngine.capabilityReport.value?.lenses.orEmpty()
        val activeId = cameraEngine.activeCameraId.value
        for (lens in lenses) {
            val chip = TextView(this).apply {
                text = lens.label.substringBefore(" (")
                textSize = 10f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = android.view.Gravity.CENTER
                minWidth = (42 * resources.displayMetrics.density).roundToInt()
                setPadding(
                    (10 * resources.displayMetrics.density).roundToInt(),
                    (7 * resources.displayMetrics.density).roundToInt(),
                    (10 * resources.displayMetrics.density).roundToInt(),
                    (7 * resources.displayMetrics.density).roundToInt()
                )
                isSelected = lens.cameraId == activeId
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_camera_chip_selector)
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (isSelected) R.color.sc_text_primary else R.color.sc_text_secondary
                    )
                )
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    (34 * resources.displayMetrics.density).roundToInt()
                ).apply {
                    marginEnd = (5 * resources.displayMetrics.density).roundToInt()
                }
                setOnClickListener {
                    if (videoRecordingEngine.state.value.status != RecordingStatus.IDLE) return@setOnClickListener
                    if (settingsManager.state.value.stabilizationMode == StabilizationMode.HORIZON_LOCK) {
                        Toast.makeText(
                            this@MainActivity,
                            "Turn off Horizon Lock before changing lenses.",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }
                    cameraEngine.selectLens(lens.cameraId, this@MainActivity, settingsManager.state.value)
                    buildLensButtons()
                    updateActiveLensMeta()
                    rebuildStabModeButtons()
                }
            }
            binding.lensButtonsContainer.addView(chip)
        }
    }

    private fun updateActiveLensMeta() {
        val lens: CameraLensInfo? = cameraEngine.getActiveLens()
        val isFront = lens?.isFront == true
        val sensorOrientation = lens?.sensorOrientationDeg ?: 90
        graphicsEngine.setCameraOrientationMeta(isFront, sensorOrientation)
        aiEngine.isFrontCamera = isFront
        val s = settingsManager.state.value
        val resolved = cameraEngine.resolvePreviewOrRecordingSize(lens, s)
        performanceManager.setVideoStreamInfo("${resolved.width}x${resolved.height}@${s.targetFps}", s.videoBitrateMbps * 1_000_000)

        buildLensButtons()
    }

    private fun syncGradeSeekbarsToParams() {
        binding.seekLutIntensity.progress = (colorGradeParams.lutIntensity * 100).roundToInt()
        binding.seekContrast.progress = 50
        binding.seekSaturation.progress = 50
        binding.seekTemp.progress = 50
        binding.seekTintGrade.progress = 50
        binding.seekHighlights.progress = 50
        binding.seekShadows.progress = 50
        binding.seekSharpness.progress = 15
        binding.seekNoiseReduction.progress = 0
        binding.btnBeforeAfter.text = "SPLIT OFF"
        lutAdapter.submitLuts(lutManager.luts.value, settingsManager.state.value.selectedLutId)
    }

    private fun refreshGalleryThumbnail() {
        lifecycleScope.launch(Dispatchers.IO) {
            val latest = galleryManager.queryAllMedia().firstOrNull() ?: return@launch
            val thumb: Bitmap? = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentResolver.loadThumbnail(latest.uri, Size(128, 128), null)
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Images.Thumbnails.getThumbnail(
                        contentResolver, latest.id, MediaStore.Images.Thumbnails.MINI_KIND, null
                    )
                }
            }.getOrNull()
            withContext(Dispatchers.Main) {
                if (thumb != null) binding.btnGallery.setImageBitmap(thumb)
            }
        }
    }

    private fun simpleSeekListener(onChange: (Int, Boolean) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) = onChange(progress, fromUser)
        override fun onStartTrackingTouch(sb: SeekBar?) = Unit
        override fun onStopTrackingTouch(sb: SeekBar?) = Unit
    }

    override fun onResume() {
        super.onResume()
        stabilizationEngine.start()
        if (cameraStarted) refreshGalleryThumbnail()
    }

    override fun onPause() {
        super.onPause()
        if (videoRecordingEngine.state.value.status == RecordingStatus.RECORDING ||
            videoRecordingEngine.state.value.status == RecordingStatus.PAUSED
        ) {
            stopVideoRecording()
        }
        stabilizationEngine.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        aiEngine.release()
        imageEnhancementEngine.release()
        graphicsEngine.release()
        camera2ProCaptureEngine.release()
        cameraEngine.release()
        performanceManager.release()
    }
}
