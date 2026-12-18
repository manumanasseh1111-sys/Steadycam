package com.example.steadycam.stabilization

import com.example.steadycam.core.PerformanceManager
import com.example.steadycam.core.StabilizationMode
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.exp
import java.util.concurrent.atomic.AtomicBoolean

data class StabilizationStatus(
    val mode: StabilizationMode = StabilizationMode.GYRO_CINEMATIC,
    val activeCropPercent: Int = 0,
    val gyroAvailable: Boolean = true,
    val statusDetail: String = "Gyro EIS Active"
)

/**
 * Combines frame-timestamp-synchronized gyroscope integration, exponential trajectory
 * smoothing (EIS), horizon levelling / 360-degree horizon lock, and automatic
 * edge-safe crop compensation into a 3x3 GPU homography matrix.
 */
class StabilizationEngine(
    private val gyroProcessor: GyroscopeProcessor,
    private val horizonLockEngine: HorizonLockEngine,
    private val performanceManager: PerformanceManager
) {

    @Volatile
    var mode: StabilizationMode = StabilizationMode.GYRO_CINEMATIC

    @Volatile
    var strength: Float = 0.75f

    @Volatile
    var aspectRatio: Float = 9f / 16f

    private var lastFrameTsNs: Long = 0L
    private var integratedYaw: Float = 0f
    private var integratedPitch: Float = 0f
    private var integratedRoll: Float = 0f

    private var smoothedYaw: Float = 0f
    private var smoothedPitch: Float = 0f
    private var smoothedRoll: Float = 0f

    // Reused frame-local output buffers avoid allocations on every GL frame.
    private val worldUpVector = FloatArray(3)
    private val imageMotionAxes = FloatArray(2)

    // Horizon Level follows absolute fused orientation, but a short low-pass
    // prevents sensor noise from becoming visible frame-to-frame image wobble.
    private var filteredHorizonLevelRoll = 0f
    private var hasFilteredHorizonLevelRoll = false
    private var filteredHorizonLockRoll = 0f
    private var previousHorizonLockTargetRoll = 0f
    private var filteredHorizonLockRollRate = 0f
    private var hasFilteredHorizonLockRoll = false

    // Sensor lifecycle callbacks and the GL renderer run on different threads.
    // Queue resets and apply them only on the render thread to avoid mutating
    // frame integrators while a frame is being calculated.
    private val resetRequested = AtomicBoolean(false)
    private var lastComputedMode: StabilizationMode? = null

    @Volatile
    var currentCropPercent: Int = 0
        private set

    fun start() {
        gyroProcessor.start()
        resetIntegrators()
    }

    fun stop() {
        gyroProcessor.stop()
        resetIntegrators()
    }

    fun resetIntegrators() {
        resetRequested.set(true)
    }

    /**
     * Applies lifecycle and mode-transition resets on the GL/render thread.
     * A mode switch must never inherit gyro correction accumulated by the
     * previous mode, otherwise returning to Gyro EIS can jump the preview.
     */
    private fun applyPendingResetIfNeeded(activeMode: StabilizationMode) {
        if (!resetRequested.getAndSet(false) && activeMode == lastComputedMode) return

        lastComputedMode = activeMode
        lastFrameTsNs = 0L
        integratedYaw = 0f
        integratedPitch = 0f
        integratedRoll = 0f
        smoothedYaw = 0f
        smoothedPitch = 0f
        smoothedRoll = 0f
        filteredHorizonLevelRoll = 0f
        hasFilteredHorizonLevelRoll = false
        filteredHorizonLockRoll = 0f
        previousHorizonLockTargetRoll = 0f
        filteredHorizonLockRollRate = 0f
        hasFilteredHorizonLockRoll = false
        horizonLockEngine.reset()
    }

    /**
     * Computes a 3x3 column-major UV stabilization matrix for the OpenGL vertex shader,
     * synchronized to the exact hardware camera frame timestamp.
     */
    fun computeTransformMatrix(
        frameTimestampNs: Long,
        outMatrix3: FloatArray,
        cameraRollSign: Float = 1f,
        cameraTextureMatrix: FloatArray? = null
    ) {
        val activeMode = mode
        applyPendingResetIfNeeded(activeMode)
        if (!gyroProcessor.hasGyroscope && !gyroProcessor.hasHorizonOrientation) {
            setIdentity(outMatrix3)
            currentCropPercent = 0
            return
        }

        // Always integrate gyro + gravity so HorizonLevelView stays live even in OFF/HW mode
        val dtTotalSec: Float
        var dPitch = 0f
        var dYaw = 0f
        var dRoll = 0f

        if (lastFrameTsNs == 0L || frameTimestampNs <= lastFrameTsNs) {
            lastFrameTsNs = frameTimestampNs
            dtTotalSec = 0f
        } else {
            val frameDeltaNs = frameTimestampNs - lastFrameTsNs
            dtTotalSec = (frameDeltaNs / 1_000_000_000.0).toFloat().coerceIn(0f, 0.1f)
            if (frameDeltaNs <= 100_000_000L) {
                val integratedMotion = gyroProcessor.integrateGyroWindow(
                    fromNs = lastFrameTsNs,
                    toNs = frameTimestampNs
                )
                // Android phone body axes: X=pitch, Y=yaw, Z=roll.
                dPitch = integratedMotion.x
                dYaw = integratedMotion.y
                dRoll = integratedMotion.z
            } else {
                // A large camera-frame gap is not a real instantaneous movement.
                // Discard its accumulated delta rather than injecting a visible jump.
                integratedYaw = 0f
                integratedPitch = 0f
                integratedRoll = 0f
                smoothedYaw = 0f
                smoothedPitch = 0f
                smoothedRoll = 0f
            }
            lastFrameTsNs = frameTimestampNs
        }

        // Gyro X/Y are expressed in device coordinates. Rotate and mirror
        // them into the displayed camera-image axes using the same producer
        // transform that the shader applies to the texture.
        if (cameraTextureMatrix != null &&
            mapGyroMotionToImageAxes(
                deviceYaw = dYaw,
                devicePitch = dPitch,
                textureMatrix = cameraTextureMatrix,
                out = imageMotionAxes
            )
        ) {
            dYaw = imageMotionAxes[0]
            dPitch = imageMotionAxes[1]
        }

        // Prefer a fused absolute orientation sample interpolated to this
        // camera frame's timestamp. Keep the gyro + accelerometer path only
        // for devices without a rotation-vector sensor.
        val deviceRollRad = if (
            gyroProcessor.worldUpVectorAt(frameTimestampNs, worldUpVector)
        ) {
            horizonLockEngine.updateFromWorldUpVector(
                upX = worldUpVector[0],
                upY = worldUpVector[1],
                upZ = worldUpVector[2],
                timestampNs = frameTimestampNs
            )
        } else {
            horizonLockEngine.update(
                dPitchRad = dPitch,
                dRollRad = -dRoll,
                accel = gyroProcessor.latestAccel,
                timestampNs = frameTimestampNs
            )
        }

        // The same phone roll can map to opposite image roll depending on
        // the producer's SurfaceTexture orientation and front-camera mirror.
        val worldRollRad = deviceRollRad * cameraRollSign

        // Horizon Level is a roll-only correction. Smooth the absolute fused
        // orientation instead of combining it with a second gyro-integrated
        // roll estimate, which can introduce small oscillations.
        val stabilizationGain = strength.coerceIn(0.1f, 1f)
        val maxHorizonLevelTilt = Math.toRadians(45.0).toFloat()
        val horizonLevelTarget = worldRollRad.coerceIn(
            -maxHorizonLevelTilt,
            maxHorizonLevelTilt
        ) * stabilizationGain
        val horizonLockRollRad = if (activeMode == StabilizationMode.HORIZON_LOCK) {
            if (!hasFilteredHorizonLockRoll) {
                filteredHorizonLockRoll = worldRollRad
                previousHorizonLockTargetRoll = worldRollRad
                filteredHorizonLockRollRate = 0f
                hasFilteredHorizonLockRoll = true
            } else {
                val filtered = smoothAdaptiveHorizonLockRoll(
                    currentRoll = filteredHorizonLockRoll,
                    previousTargetRoll = previousHorizonLockTargetRoll,
                    filteredRateRadPerSec = filteredHorizonLockRollRate,
                    targetRoll = worldRollRad,
                    dtSeconds = dtTotalSec
                )
                filteredHorizonLockRoll = filtered.first
                filteredHorizonLockRollRate = filtered.second
                previousHorizonLockTargetRoll = worldRollRad
            }
            filteredHorizonLockRoll
        } else {
            hasFilteredHorizonLockRoll = false
            worldRollRad
        }

        val horizonLevelRollRad = if (activeMode == StabilizationMode.HORIZON_LEVEL) {
            if (!hasFilteredHorizonLevelRoll) {
                filteredHorizonLevelRoll = horizonLevelTarget
                hasFilteredHorizonLevelRoll = true
            } else {
                filteredHorizonLevelRoll = smoothHorizonLevelRoll(
                    currentRoll = filteredHorizonLevelRoll,
                    targetRoll = horizonLevelTarget,
                    dtSeconds = dtTotalSec,
                    timeConstantSeconds = 0.18f
                )
            }
            filteredHorizonLevelRoll
        } else {
            hasFilteredHorizonLevelRoll = false
            horizonLevelTarget
        }

        if (activeMode == StabilizationMode.OFF || activeMode == StabilizationMode.HARDWARE_ONLY) {
            setIdentity(outMatrix3)
            currentCropPercent = 0
            return
        }

        // Accumulate raw orientation & compute low-pass virtual camera path
        integratedYaw += dYaw
        integratedPitch += dPitch
        integratedRoll += dRoll

        val profileGain = performanceManager.getProfile().stabilizationSmoothingGain
            .coerceIn(0.7f, 1.3f)
        // Use a time-constant filter instead of a fixed per-frame alpha. This
        // keeps the stabilizer's response consistent at 24/30/60 FPS.
        // A slightly longer time constant removes handheld micro-jitter more
        // effectively while remaining frame-rate independent. The performance
        // profile still scales the response for slower devices.
        val smoothingTimeConstant = (0.22f / profileGain).coerceIn(0.16f, 0.30f)
        val followAlpha = if (dtTotalSec > 0f) {
            (1.0 - exp(-dtTotalSec.toDouble() / smoothingTimeConstant)).toFloat()
                .coerceIn(0f, 0.45f)
        } else {
            0f
        }

        smoothedYaw += (integratedYaw - smoothedYaw) * followAlpha
        smoothedPitch += (integratedPitch - smoothedPitch) * followAlpha
        smoothedRoll += (integratedRoll - smoothedRoll) * followAlpha

        // Stabilization correction = virtual - raw, clamped so we never over-crop
        // More correction headroom is needed for walking/handheld movement;
        // computeCropScaleForTransform() calculates the edge-safe crop from it.
        // Keep a fixed geometric safety limit, then apply the user gain to
        // the correction itself. This makes the strength slider behave
        // monotonically instead of changing only the crop limit.
        val maxShiftUv = 0.11f
        val fovApproxRad = 1.05f // ~60 deg vertical/horizontal FOV mapping
        // Both horizon modes are roll-only corrections. Applying the separate
        // yaw/pitch EIS translation creates frame movement unrelated to horizon
        // leveling, so leave translation to the cinematic EIS mode.
        val tx = if (
            activeMode == StabilizationMode.HORIZON_LOCK ||
            activeMode == StabilizationMode.HORIZON_LEVEL
        ) {
            0f
        } else {
            applyTranslationDeadband(
                ((smoothedYaw - integratedYaw) / fovApproxRad)
                    .coerceIn(-maxShiftUv, maxShiftUv),
                thresholdUv = 0.0015f
            ) * stabilizationGain
        }
        val ty = if (
            activeMode == StabilizationMode.HORIZON_LOCK ||
            activeMode == StabilizationMode.HORIZON_LEVEL
        ) {
            0f
        } else {
            applyTranslationDeadband(
                ((smoothedPitch - integratedPitch) / fovApproxRad)
                    .coerceIn(-maxShiftUv, maxShiftUv),
                thresholdUv = 0.0015f
            ) * stabilizationGain
        }

        // Exponential leak to keep raw and smoothed centered over long steady shots
        val recenterRetention = if (dtTotalSec > 0f) {
            exp(-dtTotalSec.toDouble() / 3.0).toFloat()
        } else {
            1f
        }
        integratedYaw *= recenterRetention
        smoothedYaw *= recenterRetention
        integratedPitch *= recenterRetention
        smoothedPitch *= recenterRetention
        // Keep the roll integrators bounded over very long recording sessions too.
        integratedRoll *= recenterRetention
        smoothedRoll *= recenterRetention

        val eisRoll = mapRollCorrectionToCameraImage(
            correctionRad = applyAngularDeadband(
                (smoothedRoll - integratedRoll).coerceIn(-0.20f, 0.20f),
                thresholdRad = 0.0035f
            ) * stabilizationGain,
            cameraRollSign = cameraRollSign
        )
        val corrRollRad = when (activeMode) {
            StabilizationMode.GYRO_CINEMATIC -> eisRoll
            StabilizationMode.HORIZON_LEVEL -> horizonLevelRollRad
            StabilizationMode.HORIZON_LOCK -> horizonLockRollRad
            else -> 0f
        }

        // Horizon Lock must not zoom-breathe as the phone rotates. Reserve one
        // fixed diagonal crop that covers every possible roll angle, using the
        // widest physical source selected by CameraEngine. Other modes retain their
        // angle-specific crop so they do not pay this full-rotation cost.
        val scale = if (activeMode == StabilizationMode.HORIZON_LOCK) {
            computeCropScaleForFullHorizonLock(
                maxShiftUv = 0f,
                aspectRatio = aspectRatio
            )
        } else {
            computeCropScaleForTransform(
                rotationRad = corrRollRad,
                shiftX = tx,
                shiftY = ty,
                aspectRatio = aspectRatio
            )
        }
        currentCropPercent = (((scale - 1f) / scale) * 100f).toInt().coerceIn(0, 65)

        val invScale = 1f / scale
        val c = cos(corrRollRad.toDouble()).toFloat() * invScale
        val s = sin(corrRollRad.toDouble()).toFloat() * invScale

        // Column-major 3x3 matrix for GLSL mat3
        outMatrix3[0] = c
        outMatrix3[1] = s
        outMatrix3[2] = 0f

        outMatrix3[3] = -s
        outMatrix3[4] = c
        outMatrix3[5] = 0f

        outMatrix3[6] = tx
        outMatrix3[7] = ty
        outMatrix3[8] = 1f
    }

    companion object {
        // The Horizon Lock source crop is computed per frame from the expanded field of view.

        /**
         * Adaptive one-euro filter for absolute horizon roll. Low movement keeps a
         * stable horizon; fast deliberate movement raises the cutoff to reduce lag.
         * Both derivative and value filters use shortest-path angular differences.
         */
        fun smoothAdaptiveHorizonLockRoll(
            currentRoll: Float,
            previousTargetRoll: Float,
            filteredRateRadPerSec: Float,
            targetRoll: Float,
            dtSeconds: Float
        ): Pair<Float, Float> {
            val dt = dtSeconds.coerceIn(0f, 0.1f)
            if (dt <= 0f) return currentRoll to filteredRateRadPerSec

            val targetDelta = HorizonLockEngine.normalizeAngleRad(targetRoll - previousTargetRoll)
            val measuredRate = targetDelta / dt
            val derivativeAlpha = oneEuroAlpha(dt, 1.0f)
            val filteredRate = filteredRateRadPerSec +
                (measuredRate - filteredRateRadPerSec) * derivativeAlpha

            val adaptiveCutoffHz = (1.1f + 0.22f * abs(filteredRate)).coerceIn(1.1f, 4.0f)
            val valueAlpha = oneEuroAlpha(dt, adaptiveCutoffHz)
            val valueDelta = HorizonLockEngine.normalizeAngleRad(targetRoll - currentRoll)
            val filteredValue = HorizonLockEngine.normalizeAngleRad(
                currentRoll + valueDelta * valueAlpha
            )
            return filteredValue to filteredRate
        }

        private fun oneEuroAlpha(dtSeconds: Float, cutoffHz: Float): Float {
            val safeCutoff = cutoffHz.coerceAtLeast(0.01f)
            val tau = 1.0f / (2.0f * Math.PI.toFloat() * safeCutoff)
            return dtSeconds / (dtSeconds + tau)
        }

        /**
         * Maps device-frame yaw/pitch deltas into the displayed camera-image
         * axes. The texture matrix maps display UVs to source-camera UVs, so
         * its normalized 2x2 inverse gives the required source-to-display map.
         */
        fun mapGyroMotionToImageAxes(
            deviceYaw: Float,
            devicePitch: Float,
            textureMatrix: FloatArray,
            out: FloatArray
        ): Boolean {
            if (textureMatrix.size < 6 || out.size < 2) return false

            var a = textureMatrix[0]
            var c = textureMatrix[1]
            var b = textureMatrix[4]
            var d = textureMatrix[5]

            val xLength = kotlin.math.sqrt(a * a + c * c)
            val yLength = kotlin.math.sqrt(b * b + d * d)
            if (xLength < 1e-6f || yLength < 1e-6f) return false

            a /= xLength
            c /= xLength
            b /= yLength
            d /= yLength

            val determinant = a * d - b * c
            if (kotlin.math.abs(determinant) < 1e-6f) return false

            out[0] = (d * deviceYaw - b * devicePitch) / determinant
            out[1] = (-c * deviceYaw + a * devicePitch) / determinant
            return out[0].isFinite() && out[1].isFinite()
        }

        fun mapRollCorrectionToCameraImage(
            correctionRad: Float,
            cameraRollSign: Float
        ): Float {
            val sign = if (cameraRollSign < 0f) -1f else 1f
            return correctionRad * sign
        }

        fun applyTranslationDeadband(value: Float, thresholdUv: Float): Float {
            val threshold = thresholdUv.coerceAtLeast(0f)
            val magnitude = abs(value)
            if (magnitude <= threshold) return 0f
            return kotlin.math.sign(value) * (magnitude - threshold)
        }

        fun applyAngularDeadband(value: Float, thresholdRad: Float): Float {
            val threshold = thresholdRad.coerceAtLeast(0f)
            val magnitude = abs(value)
            if (magnitude <= threshold) return 0f
            return kotlin.math.sign(value) * (magnitude - threshold)
        }

        fun computeCropScaleForFullHorizonLock(
            maxShiftUv: Float,
            aspectRatio: Float
        ): Float {
            val aspect = aspectRatio.coerceIn(0.25f, 4f)
            val aspectScaleX = if (aspect >= 1f) aspect else 1f
            val aspectScaleY = if (aspect >= 1f) 1f else 1f / aspect
            val shift = abs(maxShiftUv)

            val availableX = (1f - 2f * shift / aspectScaleX).coerceAtLeast(0.05f)
            val availableY = (1f - 2f * shift / aspectScaleY).coerceAtLeast(0.05f)

            // These are the maxima of the rotated rectangle's horizontal and
            // vertical extents over 0..360 degrees. One constant scale therefore
            // prevents zoom changes and keeps the complete output frame in-bounds.
            val worstRotationX = sqrt(
                1f + (aspectScaleY / aspectScaleX) * (aspectScaleY / aspectScaleX)
            )
            val worstRotationY = sqrt(
                1f + (aspectScaleX / aspectScaleY) * (aspectScaleX / aspectScaleY)
            )

            return max(
                1f,
                max(worstRotationX / availableX, worstRotationY / availableY)
            ).coerceAtMost(2.5f)
        }

        fun smoothHorizonLevelRoll(
            currentRoll: Float,
            targetRoll: Float,
            dtSeconds: Float,
            timeConstantSeconds: Float = 0.09f
        ): Float {
            val dt = dtSeconds.coerceIn(0f, 0.1f)
            if (dt <= 0f) return currentRoll

            val timeConstant = timeConstantSeconds.coerceIn(0.02f, 0.5f)
            val alpha = (
                1.0 - exp(-dt.toDouble() / timeConstant.toDouble())
            ).toFloat().coerceIn(0f, 1f)
            val delta = HorizonLockEngine.normalizeAngleRad(targetRoll - currentRoll)
            return HorizonLockEngine.normalizeAngleRad(currentRoll + delta * alpha)
        }

        /**
         * Computes the minimum zoom scale >= 1.0 needed so that rotating by [rotationRad]
         * and shifting by ([shiftX], [shiftY]) keeps all 4 frame corners inside [0, 1]^2.
         */
        fun computeCropScaleForTransform(
            rotationRad: Float,
            shiftX: Float,
            shiftY: Float,
            aspectRatio: Float
        ): Float {
            val aspect = aspectRatio.coerceIn(0.25f, 4f)

            // Match the aspect-correct coordinate system used by CinematicShaders:
            // portrait uses (1, 1/aspect), landscape uses (aspect, 1).
            val aspectScaleX = if (aspect >= 1f) aspect else 1f
            val aspectScaleY = if (aspect >= 1f) 1f else 1f / aspect

            val cosA = abs(cos(rotationRad.toDouble()).toFloat())
            val sinA = abs(sin(rotationRad.toDouble()).toFloat())

            // Rotation and translation happen in the same matrix. Their crop
            // requirements must therefore be combined, not calculated separately.
            // For each axis, reserve room for the translation first, then calculate
            // how much the rotated opposite axis expands the required source area.
            val availableX = (
                1f - 2f * abs(shiftX) / aspectScaleX
            ).coerceAtLeast(0.05f)
            val availableY = (
                1f - 2f * abs(shiftY) / aspectScaleY
            ).coerceAtLeast(0.05f)

            val requiredScaleX =
                (cosA + sinA * (aspectScaleY / aspectScaleX)) / availableX
            val requiredScaleY =
                (cosA + sinA * (aspectScaleX / aspectScaleY)) / availableY

            return max(1f, max(requiredScaleX, requiredScaleY))
                .coerceAtMost(2.5f)
        }

        private fun setIdentity(m: FloatArray) {
            m[0] = 1f; m[1] = 0f; m[2] = 0f
            m[3] = 0f; m[4] = 1f; m[5] = 0f
            m[6] = 0f; m[7] = 0f; m[8] = 1f
        }
    }
}
