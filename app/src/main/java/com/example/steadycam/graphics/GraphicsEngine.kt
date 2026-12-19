package com.example.steadycam.graphics

import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.Matrix
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.core.content.ContextCompat
import com.example.steadycam.core.PerformanceManager
import com.example.steadycam.stabilization.HorizonLockEngine
import com.example.steadycam.stabilization.StabilizationEngine
import com.example.steadycam.video.VideoRecordingEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GraphicsEngine(
    private val stabilizationEngine: StabilizationEngine,
    private val performanceManager: PerformanceManager
) : Preview.SurfaceProvider {

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglCore: EglCore? = null

    private var displaySurface: Surface? = null
    private var displayEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var displayWidth = 1080
    private var displayHeight = 1920

    // Remember display requests received before GL initialization.
    @Volatile
    private var requestedDisplaySurface: Surface? = null

    @Volatile
    private var requestedDisplayWidth = 1080

    @Volatile
    private var requestedDisplayHeight = 1920

    private var encoderSurface: Surface? = null
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var encoderWidth = 1920
    private var encoderHeight = 1080

    private var videoRecorder: VideoRecordingEngine? = null

    @Volatile
    private var rotateEncoderOutput90: Boolean = false

    private var oesTextureId = 0
    private var lutTextureId = 0

    private var surfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null

    @Volatile
    private var activeCameraSize = Size(1920, 1080)

    // Reject late transformation callbacks from a previous camera/lens request.
    @Volatile
    private var surfaceRequestGeneration = 0L

    // CameraX may attach extra crop/rotation/mirror metadata beyond the
    // SurfaceTexture producer matrix. Keep that transform separate so the
    // GL thread can compose it with each frame's current SurfaceTexture matrix.
    @Volatile
    private var activeCameraCropSize = Size(1920, 1080)

    @Volatile
    private var cameraXAdditionalTransform = FloatArray(16).apply {
        Matrix.setIdentityM(this, 0)
    }

    private val combinedCameraTextureMatrix = FloatArray(16)

    @Volatile
    private var focusPreviewTransform: FocusPreviewTransform? = null

    fun mapDisplayPointToCameraSurface(
        normalizedX: Float,
        normalizedY: Float
    ): Pair<Float, Float>? =
        focusPreviewTransform?.let {
            FocusPointMapper.displayToSurface(normalizedX, normalizedY, it)
        }

    private var programId = 0
    private var drawCallCount = 0L

    private var uTexMatrixLoc = -1
    private var uStabMatrixLoc = -1
    private var uAspectScaleLoc = -1
    private var uRotateOutput90Loc = -1
    private var uSourceTexLoc = -1
    private var uLutTexLoc = -1
    private var uHasLutLoc = -1
    private var uLutSizeLoc = -1
    private var uLutDomainMinLoc = -1
    private var uLutDomainMaxLoc = -1
    private var uLutIntensityLoc = -1
    private var uContrastLoc = -1
    private var uSaturationLoc = -1
    private var uTemperatureLoc = -1
    private var uTintLoc = -1
    private var uHighlightsLoc = -1
    private var uShadowsLoc = -1
    private var uSharpnessLoc = -1
    private var uNoiseReductionLoc = -1
    private var uTexelSizeLoc = -1
    private var uCompareEnabledLoc = -1
    private var uCompareSplitLoc = -1

    private val texMatrix = FloatArray(16)
    private val stabMatrix = FloatArray(9)

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                    1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                    1f,  1f, 1f, 1f
                )
            )
            position(0)
        }

    @Volatile
    private var currentLut: CubeLut? = null

    @Volatile
    private var pendingLutUpload = false

    @Volatile
    private var colorParams: ColorGradeParams = ColorGradeParams()

    @Volatile
    private var liveEnhancementEnabled: Boolean = true

    fun setLiveEnhancementEnabled(enabled: Boolean) {
        liveEnhancementEnabled = enabled
    }

    @Volatile
    private var isFrontCamera = false

    @Volatile
    private var sensorOrientationDeg = 90

    // CameraX rotation needed for the current target/display orientation.
    @Volatile
    private var cameraRotationDegrees = 90

    @Volatile
    private var released = false

    @Volatile
    private var loggedFrameTransform = false

    // Camera and sensor timestamps can use either elapsed-realtime or
    // monotonic time. Detect the camera's base once, then convert its frame
    // timestamps into SensorEvent.timestamp's elapsed-realtime time base.
    private var cameraTimestampClockResolved = false
    private var cameraTimestampUsesElapsedRealtime = true

    @Volatile
    var displayContext: Context? = null

    // ---------------------------------------------------------
    // HELPERS
    // ---------------------------------------------------------

    private fun cameraFrameTimestampForSensors(cameraTimestampNs: Long): Long {
        if (cameraTimestampNs <= 0L) return SystemClock.elapsedRealtimeNanos()

        val elapsedRealtimeNs = SystemClock.elapsedRealtimeNanos()
        val monotonicNs = System.nanoTime()

        if (!cameraTimestampClockResolved) {
            cameraTimestampUsesElapsedRealtime =
                kotlin.math.abs(elapsedRealtimeNs - cameraTimestampNs) <=
                    kotlin.math.abs(monotonicNs - cameraTimestampNs)
            cameraTimestampClockResolved = true
            Log.i(
                TAG,
                "Camera timestamp clock: " +
                    if (cameraTimestampUsesElapsedRealtime) "elapsedRealtime" else "monotonic"
            )
        }

        return if (cameraTimestampUsesElapsedRealtime) {
            cameraTimestampNs
        } else {
            cameraTimestampNs + (elapsedRealtimeNs - monotonicNs)
        }
    }

    // A 3x3 identity matrix, so the quad is never multiplied by zero.
    private fun setIdentity3(m: FloatArray) {
        java.util.Arrays.fill(m, 0f)
        m[0] = 1f
        m[4] = 1f
        m[8] = 1f
    }

    // Returns [x, y, width, height] so the camera image fills the target
    // without stretching (center-crop).
    private fun coverViewport(viewW: Int, viewH: Int): IntArray {
        val camW = activeCameraCropSize.width.coerceAtLeast(1)
        val camH = activeCameraCropSize.height.coerceAtLeast(1)

        // Sensor buffers are landscape; with 90/270 rotation the visible
        // image is portrait, so swap width and height.
        val rotated = cameraRotationDegrees % 180 != 0
        val contentW = if (rotated) camH else camW
        val contentH = if (rotated) camW else camH

        val contentAspect = contentW.toFloat() / contentH
        val viewAspect = viewW.toFloat() / viewH

        var w = viewW
        var h = viewH

        if (contentAspect > viewAspect) {
            w = (viewH * contentAspect).toInt()
        } else {
            h = (viewW / contentAspect).toInt()
        }

        return intArrayOf((viewW - w) / 2, (viewH - h) / 2, w, h)
    }

    // ---------------------------------------------------------
    // OPENGL INITIALIZATION
    // ---------------------------------------------------------

    fun start() {
        if (glThread != null) return

        released = false

        val thread = HandlerThread("SteadyCam-GL").apply {
            start()
        }

        glThread = thread

        val handler = Handler(thread.looper)
        glHandler = handler

        val latch = CountDownLatch(1)

        handler.post {
            try {
                initGl()
                applyRequestedDisplaySurface()
            } catch (e: Exception) {
                Log.e(TAG, "OpenGL initialization failed", e)
            } finally {
                latch.countDown()
            }
        }

        if (!latch.await(3, TimeUnit.SECONDS)) {
            Log.e(TAG, "OpenGL initialization timed out")
        }
    }

    private fun initGl() {
        val core = EglCore(recordable = true)
        eglCore = core

        val dummy = core.createOffscreenSurface(16, 16)
        core.makeCurrent(dummy)

        programId = CinematicShaders.compileProgram(
            CinematicShaders.VERTEX_SHADER,
            CinematicShaders.FRAGMENT_OES
        )

        uTexMatrixLoc =
            GLES30.glGetUniformLocation(programId, "uTexMatrix")

        uStabMatrixLoc =
            GLES30.glGetUniformLocation(programId, "uStabMatrix")

        uAspectScaleLoc =
            GLES30.glGetUniformLocation(programId, "uAspectScale")

        uRotateOutput90Loc =
            GLES30.glGetUniformLocation(programId, "uRotateOutput90")

        uSourceTexLoc =
            GLES30.glGetUniformLocation(programId, "uSourceTex")

        uLutTexLoc =
            GLES30.glGetUniformLocation(programId, "uLutTex")

        uHasLutLoc =
            GLES30.glGetUniformLocation(programId, "uHasLut")

        uLutSizeLoc =
            GLES30.glGetUniformLocation(programId, "uLutSize")

        uLutDomainMinLoc =
            GLES30.glGetUniformLocation(programId, "uLutDomainMin")

        uLutDomainMaxLoc =
            GLES30.glGetUniformLocation(programId, "uLutDomainMax")

        uLutIntensityLoc =
            GLES30.glGetUniformLocation(programId, "uLutIntensity")

        uContrastLoc =
            GLES30.glGetUniformLocation(programId, "uContrast")

        uSaturationLoc =
            GLES30.glGetUniformLocation(programId, "uSaturation")

        uTemperatureLoc =
            GLES30.glGetUniformLocation(programId, "uTemperature")

        uTintLoc =
            GLES30.glGetUniformLocation(programId, "uTint")

        uHighlightsLoc =
            GLES30.glGetUniformLocation(programId, "uHighlights")

        uShadowsLoc =
            GLES30.glGetUniformLocation(programId, "uShadows")

        uSharpnessLoc =
            GLES30.glGetUniformLocation(programId, "uSharpness")

        uNoiseReductionLoc =
            GLES30.glGetUniformLocation(programId, "uNoiseReduction")

        uTexelSizeLoc =
            GLES30.glGetUniformLocation(programId, "uTexelSize")

        uCompareEnabledLoc =
            GLES30.glGetUniformLocation(programId, "uCompareEnabled")

        uCompareSplitLoc =
            GLES30.glGetUniformLocation(programId, "uCompareSplit")

        val tex = IntArray(2)

        GLES30.glGenTextures(2, tex, 0)

        oesTextureId = tex[0]
        lutTextureId = tex[1]

        GLES30.glBindTexture(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            oesTextureId
        )

        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR
        )

        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )

        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )

        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )

        GLES30.glBindTexture(
            GLES30.GL_TEXTURE_3D,
            lutTextureId
        )

        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_3D,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR
        )

        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_3D,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )

        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_3D,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )

        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_3D,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )

        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_3D,
            GLES30.GL_TEXTURE_WRAP_R,
            GLES30.GL_CLAMP_TO_EDGE
        )

        core.destroySurface(dummy)

        val st = SurfaceTexture(oesTextureId)

        st.setOnFrameAvailableListener(
            { renderFrame() },
            glHandler
        )

        surfaceTexture = st

        Log.d(TAG, "OpenGL initialized successfully")
    }

    // ---------------------------------------------------------
    // CAMERA X PREVIEW
    // ---------------------------------------------------------

    override fun onSurfaceRequested(request: SurfaceRequest) {
        start()

        val handler = glHandler ?: run {
            Log.e(TAG, "GL handler unavailable")
            return
        }

        val requestGeneration = synchronized(this) {
            surfaceRequestGeneration += 1L
            surfaceRequestGeneration
        }
        val size = request.resolution
        activeCameraSize = size
        activeCameraCropSize = size
        cameraRotationDegrees = sensorOrientationDeg
        // A lens switch or camera rebind can issue a new SurfaceRequest while
        // the old CameraX crop/rotation matrix is still cached. Start the new
        // producer with identity and replace it as soon as transformation info
        // for this request arrives; never apply the previous lens's transform.
        cameraXAdditionalTransform = FloatArray(16).apply {
            Matrix.setIdentityM(this, 0)
        }
        loggedFrameTransform = false

        handler.post {
            val st = surfaceTexture ?: run {
                Log.e(TAG, "SurfaceTexture unavailable")
                return@post
            }

            st.setDefaultBufferSize(
                size.width,
                size.height
            )

            cameraSurface?.release()

            val newCamSurface = Surface(st)
            cameraSurface = newCamSurface

            val context = displayContext

            if (context == null) {
                Log.e(TAG, "Display context not set")
                newCamSurface.release()
                cameraSurface = null
                return@post
            }

            request.setTransformationInfoListener(
                ContextCompat.getMainExecutor(context)
            ) { info ->
                if (requestGeneration != surfaceRequestGeneration) {
                    Log.d(TAG, "Ignoring stale CameraX transformation info for request $requestGeneration")
                    return@setTransformationInfoListener
                }

                val rotationDegrees = ((info.rotationDegrees % 360) + 360) % 360
                val cropRect = android.graphics.Rect(info.cropRect)
                val cropWidth = cropRect.width().coerceAtLeast(1)
                val cropHeight = cropRect.height().coerceAtLeast(1)

                cameraRotationDegrees = rotationDegrees
                activeCameraCropSize = Size(cropWidth, cropHeight)

                val swapsAxes = rotationDegrees % 180 != 0
                val orientedWidth = if (swapsAxes) cropHeight else cropWidth
                val orientedHeight = if (swapsAxes) cropWidth else cropHeight
                stabilizationEngine.aspectRatio =
                    orientedWidth.toFloat() / orientedHeight.coerceAtLeast(1)

                // Match CameraX's own SurfaceOutputImpl calculation:
                // the SurfaceTexture matrix is only part of the transform.
                // Compose CameraX's remaining rotation, mirror and crop onto it.
                cameraXAdditionalTransform =
                    CameraXTextureTransform.buildAdditionalTransform(
                        bufferSize = size,
                        cropRect = cropRect,
                        rotationDegrees = rotationDegrees,
                        mirroring = info.isMirroring(),
                        hasCameraTransform = info.hasCameraTransform(),
                        sensorOrientationDegrees = sensorOrientationDeg,
                        isFrontCamera = isFrontCamera
                    )

                Log.i(
                    TAG,
                    "CameraX transform: rotation=$rotationDegrees, " +
                        "crop=$cropRect, buffer=${size.width}x${size.height}, " +
                        "hasCameraTransform=${info.hasCameraTransform()}, " +
                        "mirroring=${info.isMirroring()}, " +
                        "sensorOrientation=$sensorOrientationDeg, front=$isFrontCamera"
                )
            }

            request.provideSurface(
                newCamSurface,
                ContextCompat.getMainExecutor(context)
            ) { result ->
                Log.d(
                    TAG,
                    "CameraX surface result: ${result.resultCode}"
                )
            }
        }
    }

    // ---------------------------------------------------------
    // CAMERA ORIENTATION
    // ---------------------------------------------------------

    fun setCameraOrientationMeta(
        isFront: Boolean,
        sensorOrientation: Int
    ) {
        isFrontCamera = isFront
        sensorOrientationDeg = sensorOrientation
    }

    /**
     * Exposes the GL SurfaceTexture as a native Camera2 preview target after
     * CameraX has been unbound. Camera2 then feeds the same GL renderer, so
     * the on-screen preview can continue while MediaRecorder receives a
     * separate direct camera stream.
     */
    fun prepareNativeCamera2PreviewSurface(
        size: Size,
        rotationDegrees: Int,
        onReady: (Result<Surface>) -> Unit
    ) {
        // Invalidate any late CameraX crop/rotation callback from the SurfaceRequest
        // that was just released by unbindAll().
        synchronized(this) {
            surfaceRequestGeneration += 1L
        }
        start()
        val handler = glHandler
        val context = displayContext
        if (handler == null || context == null) {
            onReady(Result.failure(
                IllegalStateException("The GL preview is not ready for a native Camera2 session.")
            ))
            return
        }

        handler.post {
            try {
                val st = surfaceTexture
                    ?: error("The GL camera SurfaceTexture has not been initialized.")
                st.setDefaultBufferSize(
                    size.width.coerceAtLeast(1),
                    size.height.coerceAtLeast(1)
                )

                // CameraX was unbound before this call, so its producer no longer
                // owns this SurfaceTexture. Replace only the Surface wrapper.
                cameraSurface?.release()
                val nativeSurface = Surface(st)
                cameraSurface = nativeSurface
                activeCameraSize = size
                activeCameraCropSize = size
                val normalizedRotation = ((rotationDegrees % 360) + 360) % 360
                cameraRotationDegrees = normalizedRotation
                cameraXAdditionalTransform =
                    CameraXTextureTransform.buildAdditionalTransform(
                        bufferSize = size,
                        cropRect = Rect(0, 0, size.width, size.height),
                        rotationDegrees = normalizedRotation,
                        mirroring = false,
                        // Unlike the CameraX copied/GL path, this Surface is
                        // connected directly to the Camera2 device. Its
                        // SurfaceTexture producer matrix therefore carries the
                        // camera sensor transform. Remove that producer transform
                        // before applying the display-relative rotation exactly
                        // once, matching CameraX's hasCameraTransform contract.
                        hasCameraTransform = true,
                        sensorOrientationDegrees = sensorOrientationDeg,
                        isFrontCamera = isFrontCamera
                    )
                loggedFrameTransform = false

                // The stream is rotated by the final sensor-to-display
                // transform above, not by the fixed sensor mounting angle.
                // Using sensorOrientationDeg here breaks aspect ratio whenever
                // display rotation cancels or changes the sensor rotation.
                val swapsAxes = normalizedRotation % 180 != 0
                val orientedWidth = if (swapsAxes) size.height else size.width
                val orientedHeight = if (swapsAxes) size.width else size.height
                stabilizationEngine.aspectRatio =
                    orientedWidth.toFloat() / orientedHeight.coerceAtLeast(1)

                ContextCompat.getMainExecutor(context).execute {
                    onReady(Result.success(nativeSurface))
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Unable to prepare native Camera2 preview surface", t)
                ContextCompat.getMainExecutor(context).execute {
                    onReady(Result.failure(t))
                }
            }
        }
    }

    // ---------------------------------------------------------
    // DISPLAY SURFACE
    // ---------------------------------------------------------

    fun setDisplaySurface(
        surface: Surface?,
        width: Int,
        height: Int
    ) {
        requestedDisplaySurface = surface
        requestedDisplayWidth = width.coerceAtLeast(1)
        requestedDisplayHeight = height.coerceAtLeast(1)
        if (surface == null) focusPreviewTransform = null

        val handler = glHandler

        if (handler == null) {
            Log.d(TAG, "Display surface stored until GL starts")
            return
        }

        handler.post {
            applyRequestedDisplaySurface()
        }
    }

    private fun applyRequestedDisplaySurface() {
        val core = eglCore ?: return

        val surface = requestedDisplaySurface

        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
            core.makeNothingCurrent()

            core.destroySurface(displayEglSurface)

            displayEglSurface = EGL14.EGL_NO_SURFACE
        }

        displaySurface = surface

        displayWidth =
            requestedDisplayWidth.coerceAtLeast(1)

        displayHeight =
            requestedDisplayHeight.coerceAtLeast(1)

        if (surface != null && surface.isValid) {
            try {
                displayEglSurface =
                    core.createWindowSurface(surface)

                Log.d(
                    TAG,
                    "Display EGL surface created: ${displayWidth}x${displayHeight}"
                )
            } catch (e: Exception) {
                displayEglSurface = EGL14.EGL_NO_SURFACE
                Log.e(TAG, "Unable to create display EGL surface", e)
            }
        } else {
            Log.d(TAG, "Display surface is not currently valid")
        }
    }

    // ---------------------------------------------------------
    // VIDEO ENCODER SURFACE
    // ---------------------------------------------------------

    fun attachVideoEncoderSurface(
        surface: Surface?,
        width: Int,
        height: Int,
        recorder: VideoRecordingEngine?,
        rotateOutput90: Boolean = false
    ) {
        glHandler?.post {
            val core = eglCore ?: return@post

            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                core.makeNothingCurrent()

                core.destroySurface(encoderEglSurface)

                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }

            encoderSurface = surface

            encoderWidth = width.coerceAtLeast(1)
            encoderHeight = height.coerceAtLeast(1)

            videoRecorder = recorder
            rotateEncoderOutput90 = rotateOutput90

            if (surface != null && surface.isValid) {
                try {
                    encoderEglSurface =
                        core.createWindowSurface(surface)
                } catch (e: Exception) {
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                    Log.e(TAG, "Encoder EGL surface creation failed", e)
                }
            }
        }
    }

    // ---------------------------------------------------------
    // LUT AND COLOR SETTINGS
    // ---------------------------------------------------------

    fun setLut(lut: CubeLut?) {
        currentLut = lut
        pendingLutUpload = true
    }

    fun setColorGradeParams(params: ColorGradeParams) {
        colorParams = params
    }

    private fun uploadCurrentLut() {
        val lut = currentLut ?: return

        GLES30.glBindTexture(
            GLES30.GL_TEXTURE_3D,
            lutTextureId
        )

        val buffer = lut.toDirectByteBuffer()

        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGBA8,
            lut.size,
            lut.size,
            lut.size,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            buffer
        )
    }

    // ---------------------------------------------------------
    // CAMERA FRAME RENDERING
    // ---------------------------------------------------------

    private fun renderFrame() {
        if (released) return

        val core = eglCore ?: return
        val st = surfaceTexture ?: return

        val startNs = System.nanoTime()

        val targetForUpdate = when {
            displayEglSurface != EGL14.EGL_NO_SURFACE ->
                displayEglSurface

            encoderEglSurface != EGL14.EGL_NO_SURFACE ->
                encoderEglSurface

            else -> {
                runCatching {
                    core.makeCurrent(
                        core.createOffscreenSurface(16, 16)
                    )
                    st.updateTexImage()
                }.onFailure {
                    Log.e(TAG, "Unable to update camera texture", it)
                }
                return
            }
        }

        try {
            core.makeCurrent(targetForUpdate)

            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            Matrix.multiplyMM(
                combinedCameraTextureMatrix,
                0,
                texMatrix,
                0,
                cameraXAdditionalTransform,
                0
            )
            if (!loggedFrameTransform) {
                loggedFrameTransform = true
                Log.i(
                    TAG,
                    "SurfaceTexture matrix=${texMatrix.joinToString(prefix = "[", postfix = "]") { "%.4f".format(java.util.Locale.US, it) }}, " +
                        "CameraX crop size=${activeCameraCropSize.width}x${activeCameraCropSize.height}, " +
                        "cameraRollSign=${HorizonLockEngine.cameraImageRollSign(isFrontCamera, combinedCameraTextureMatrix)}, " +
                        "camera=${activeCameraSize.width}x${activeCameraSize.height}, " +
                        "display=${displayWidth}x${displayHeight}, " +
                        "encoder=${encoderWidth}x${encoderHeight}"
                )
            }

        } catch (e: Exception) {
            Log.e(TAG, "Camera frame update failed", e)
            return
        }

        val frameTsNs = st.timestamp

        if (pendingLutUpload) {
            pendingLutUpload = false
            uploadCurrentLut()
        }

        // Start from identity so the frame is never multiplied by zero.
        setIdentity3(stabMatrix)

        val sensorFrameTimestampNs = cameraFrameTimestampForSensors(frameTsNs)
        val cameraRollSign =
            HorizonLockEngine.cameraImageRollSign(isFrontCamera, combinedCameraTextureMatrix)

        stabilizationEngine.computeTransformMatrix(
            frameTimestampNs = sensorFrameTimestampNs,
            outMatrix3 = stabMatrix,
            cameraRollSign = cameraRollSign,
            cameraTextureMatrix = combinedCameraTextureMatrix
        )

        // Safety: a valid matrix never has 0 in the bottom-right cell.
        if (stabMatrix[8] == 0f) setIdentity3(stabMatrix)

        // Render to phone display.
        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
            try {
                if (targetForUpdate != displayEglSurface) {
                    core.makeCurrent(displayEglSurface)
                }

                drawQuad(
                    displayWidth,
                    displayHeight,
                    allowBeforeAfterCompare = true,
                    captureFocusTransform = true
                )

                core.swapBuffers(displayEglSurface)

                performanceManager.onPreviewFrameRendered(
                    System.nanoTime() - startNs
                )

            } catch (e: Exception) {
                Log.e(TAG, "Display rendering failed", e)
            }
        }

        // Render to video encoder.
        val rec = videoRecorder

        if (
            encoderEglSurface != EGL14.EGL_NO_SURFACE &&
            rec != null &&
            rec.shouldEncodeFrame()
        ) {
            try {
                core.makeCurrent(encoderEglSurface)

                drawQuad(
                    encoderWidth,
                    encoderHeight,
                    allowBeforeAfterCompare = false,
                    rotateOutput90 = rotateEncoderOutput90
                )

                val adjustedTsNs =
                    rec.mapFramePresentationTimeNs(frameTsNs)

                core.setPresentationTime(
                    encoderEglSurface,
                    adjustedTsNs
                )

                core.swapBuffers(encoderEglSurface)

                rec.drainEncoderFrame()

            } catch (e: Exception) {
                Log.e(TAG, "Video rendering failed", e)
            }
        }
    }

    // ---------------------------------------------------------
    // OPENGL DRAWING
    // ---------------------------------------------------------

    private fun drawQuad(
        viewW: Int,
        viewH: Int,
        allowBeforeAfterCompare: Boolean,
        rotateOutput90: Boolean = false,
        captureFocusTransform: Boolean = false
    ) {
        // For portrait recording we encode landscape-sized pixels and set the MP4
        // orientation hint. The output is already rotated into that landscape
        // buffer, so it must use the full encoder viewport without center-cropping.
        val vp = if (rotateOutput90) {
            intArrayOf(0, 0, viewW, viewH)
        } else {
            coverViewport(viewW, viewH)
        }

        // Clear the whole target first, then draw inside the cover viewport.
        GLES30.glViewport(0, 0, viewW, viewH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glViewport(vp[0], vp[1], vp[2], vp[3])

        GLES30.glUseProgram(programId)

        quadVertices.position(0)

        GLES30.glEnableVertexAttribArray(0)

        GLES30.glVertexAttribPointer(
            0,
            2,
            GLES30.GL_FLOAT,
            false,
            16,
            quadVertices
        )

        quadVertices.position(2)

        GLES30.glEnableVertexAttribArray(1)

        GLES30.glVertexAttribPointer(
            1,
            2,
            GLES30.GL_FLOAT,
            false,
            16,
            quadVertices
        )

        GLES30.glUniformMatrix4fv(
            uTexMatrixLoc,
            1,
            false,
            combinedCameraTextureMatrix,
            0
        )

        GLES30.glUniformMatrix3fv(
            uStabMatrixLoc,
            1,
            false,
            stabMatrix,
            0
        )

        // FIX: the shader needs the aspect ratio of the area it draws into,
        // so rotation from stabilization / horizon lock isn't stretched.
        val drawAspect = if (rotateOutput90) {
            stabilizationEngine.aspectRatio.coerceIn(0.25f, 4f)
        } else {
            vp[2].toFloat() / vp[3].toFloat()
        }

        if (captureFocusTransform && !rotateOutput90 &&
            drawAspect.isFinite() && drawAspect > 0f
        ) {
            val aspectScaleX = if (drawAspect >= 1f) drawAspect else 1f
            val aspectScaleY = if (drawAspect >= 1f) 1f else 1f / drawAspect
            focusPreviewTransform = FocusPreviewTransform(
                viewWidth = viewW,
                viewHeight = viewH,
                viewportLeft = vp[0],
                viewportBottom = vp[1],
                viewportWidth = vp[2],
                viewportHeight = vp[3],
                aspectScaleX = aspectScaleX,
                aspectScaleY = aspectScaleY,
                stabilizationMatrix = stabMatrix.copyOf()
            )
        }

        if (drawAspect >= 1f) {
            GLES30.glUniform2f(uAspectScaleLoc, drawAspect, 1f)
        } else {
            GLES30.glUniform2f(uAspectScaleLoc, 1f, 1f / drawAspect)
        }
        GLES30.glUniform1i(uRotateOutput90Loc, if (rotateOutput90) 1 else 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        GLES30.glBindTexture(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            oesTextureId
        )

        GLES30.glUniform1i(
            uSourceTexLoc,
            0
        )

        val lut = currentLut

        if (lut != null) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)

            GLES30.glBindTexture(
                GLES30.GL_TEXTURE_3D,
                lutTextureId
            )

            GLES30.glUniform1i(uLutTexLoc, 1)
            GLES30.glUniform1i(uHasLutLoc, 1)

            GLES30.glUniform1f(
                uLutSizeLoc,
                lut.size.toFloat()
            )

            GLES30.glUniform3fv(
                uLutDomainMinLoc,
                1,
                lut.domainMin,
                0
            )

            GLES30.glUniform3fv(
                uLutDomainMaxLoc,
                1,
                lut.domainMax,
                0
            )

        } else {
            // Keep the 3D LUT sampler on its own unit (1) even with no LUT,
            // so it never shares unit 0 with the external camera texture.
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
            GLES30.glUniform1i(uLutTexLoc, 1)
            GLES30.glUniform1i(uHasLutLoc, 0)
        }

        // Always return to unit 0 before drawing.
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        val p = colorParams

        val optionalShaderWorkAllowed = performanceManager.shouldRunSharpeningShader()
        val runLiveEnhancement = liveEnhancementEnabled && optionalShaderWorkAllowed
        val sharp = when {
            runLiveEnhancement -> maxOf(p.sharpness, 0.20f)
            optionalShaderWorkAllowed -> p.sharpness
            // Balanced/thermal-safe rendering keeps a small natural edge lift
            // but avoids the stronger multi-tap sharpening path.
            else -> minOf(p.sharpness, 0.08f)
        }
        // The same low-latency edge-aware GPU filter runs on preview and encoder
        // surfaces. A restrained denoise floor avoids hiding fine hair/fabric detail.
        val noiseReduction = if (runLiveEnhancement) {
            maxOf(p.noiseReduction, 0.03f)
        } else {
            p.noiseReduction
        }
        // Apply a small natural color lift only while live enhancement is enabled.
        // User-controlled grading remains additive and can still be dialed down.
        val liveContrastBoost = if (runLiveEnhancement) 0.012f else 0f
        // Let measured scene colour pass through naturally; avoid a permanent saturation boost.
        val liveSaturationBoost = 0f

        GLES30.glUniform1f(uLutIntensityLoc, p.lutIntensity)
        GLES30.glUniform1f(uContrastLoc, (p.contrast + liveContrastBoost).coerceIn(-1f, 1f))
        GLES30.glUniform1f(uSaturationLoc, (p.saturation + liveSaturationBoost).coerceIn(-1f, 1f))
        GLES30.glUniform1f(uTemperatureLoc, p.temperature)
        GLES30.glUniform1f(uTintLoc, p.tint)
        GLES30.glUniform1f(uHighlightsLoc, p.highlights)
        GLES30.glUniform1f(uShadowsLoc, p.shadows)
        GLES30.glUniform1f(uSharpnessLoc, sharp)
        GLES30.glUniform1f(uNoiseReductionLoc, noiseReduction)

        GLES30.glUniform2f(
            uTexelSizeLoc,
            1f / activeCameraSize.width.coerceAtLeast(1),
            1f / activeCameraSize.height.coerceAtLeast(1)
        )

        val compareOn =
            allowBeforeAfterCompare && p.beforeAfterCompare

        GLES30.glUniform1i(
            uCompareEnabledLoc,
            if (compareOn) 1 else 0
        )

        GLES30.glUniform1f(
            uCompareSplitLoc,
            p.beforeAfterSplit
        )

        GLES30.glDrawArrays(
            GLES30.GL_TRIANGLE_STRIP,
            0,
            4
        )

        // glGetError can synchronise with the driver. Sample it periodically
        // instead of forcing a GPU/CPU round-trip on every preview/encoder frame.
        drawCallCount++
        if (drawCallCount % 120L == 0L) {
            val glErr = GLES30.glGetError()
            if (glErr != GLES30.GL_NO_ERROR) {
                Log.e(TAG, "GL error after draw: 0x${Integer.toHexString(glErr)}")
            }
        }

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    // ---------------------------------------------------------
    // RELEASE
    // ---------------------------------------------------------

    fun release() {
        released = true

        requestedDisplaySurface = null

        val handler = glHandler

        if (handler != null) {
            val latch = CountDownLatch(1)

            handler.post {
                try {
                    surfaceTexture?.setOnFrameAvailableListener(null)

                    surfaceTexture?.release()
                    surfaceTexture = null

                    cameraSurface?.release()
                    cameraSurface = null

                    val core = eglCore

                    if (core != null) {
                        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
                            core.destroySurface(displayEglSurface)
                        }

                        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                            core.destroySurface(encoderEglSurface)
                        }

                        if (programId != 0) {
                            GLES30.glDeleteProgram(programId)
                        }

                        if (oesTextureId != 0 || lutTextureId != 0) {
                            GLES30.glDeleteTextures(
                                2,
                                intArrayOf(oesTextureId, lutTextureId),
                                0
                            )
                        }

                        core.release()
                    }

                    displayEglSurface = EGL14.EGL_NO_SURFACE
                    encoderEglSurface = EGL14.EGL_NO_SURFACE

                    eglCore = null
                    programId = 0
                    oesTextureId = 0
                    lutTextureId = 0

                } catch (e: Exception) {
                    Log.e(TAG, "GL release error", e)
                } finally {
                    latch.countDown()
                }
            }

            latch.await(1500, TimeUnit.MILLISECONDS)
        }

        glThread?.quitSafely()

        glThread = null
        glHandler = null
    }

    companion object {
        private const val TAG = "GraphicsEngine"
    }
}
