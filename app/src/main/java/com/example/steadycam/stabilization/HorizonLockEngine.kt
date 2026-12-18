package com.example.steadycam.stabilization

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

data class HorizonOrientation(
    val rollDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val isLevel: Boolean = true
)

/**
 * Complementary sensor-fusion filter combining fast gyroscope integration with
 * gravity accelerometer drift correction to track true Earth horizon roll and pitch.
 */
class HorizonLockEngine {

    private var fusedRollRad: Float = 0f
    private var fusedPitchRad: Float = 0f
    private var initialized: Boolean = false
    private var lastUiEmitNs: Long = 0L

    private val _orientation = MutableStateFlow(HorizonOrientation())
    val orientation: StateFlow<HorizonOrientation> = _orientation.asStateFlow()

    /**
     * Updates horizon orientation from Android's fused world-up vector.
     *
     * The vector is sampled from TYPE_GAME_ROTATION_VECTOR at the camera
     * frame timestamp. Its projection into the device X/Y plane gives the
     * horizon roll without assuming that raw accelerometer X/Y are portrait
     * aligned or manually integrating gyro samples.
     */
    fun updateFromWorldUpVector(
        upX: Float,
        upY: Float,
        upZ: Float,
        timestampNs: Long
    ): Float {
        val horizontalMagnitude = sqrt(upX * upX + upY * upY)
        // When the camera points almost straight up/down, projected world-up
        // has too little length to define a stable horizon. Hold last good roll.
        if (horizontalMagnitude < 0.05f) return fusedRollRad

        fusedRollRad = normalizeAngleRad(atan2(-upX.toDouble(), upY.toDouble()).toFloat())
        fusedPitchRad = atan2(upZ.toDouble(), horizontalMagnitude.toDouble()).toFloat()
        initialized = true

        if (timestampNs - lastUiEmitNs >= 33_000_000L) {
            lastUiEmitNs = timestampNs
            val rDeg = Math.toDegrees(fusedRollRad.toDouble()).toFloat()
            val pDeg = Math.toDegrees(fusedPitchRad.toDouble()).toFloat()
            _orientation.value = HorizonOrientation(
                rollDeg = rDeg,
                pitchDeg = pDeg,
                isLevel = abs(rDeg) < 1.5f
            )
        }
        return fusedRollRad
    }

    /**
     * Updates fused roll & pitch given angular rate delta (radians) over dtSec
     * and the latest accelerometer reading. Used as a fallback when no fused
     * rotation-vector sensor is available.
     */
    fun update(
        dPitchRad: Float,
        dRollRad: Float,
        accel: MotionSample?,
        timestampNs: Long
    ): Float {
        if (!initialized && accel != null) {
            val (accPitch, accRoll) = computeAccelPitchRoll(accel.x, accel.y, accel.z)
            fusedPitchRad = accPitch
            fusedRollRad = accRoll
            initialized = true
        } else {
            fusedPitchRad += dPitchRad
            fusedRollRad = normalizeAngleRad(fusedRollRad + dRollRad)

            if (accel != null) {
                val mag = sqrt(accel.x * accel.x + accel.y * accel.y + accel.z * accel.z)
                // Only fuse gravity when linear acceleration disturbance is small
                if (abs(mag - 9.81f) < 2.2f) {
                    val (accPitch, accRoll) = computeAccelPitchRoll(accel.x, accel.y, accel.z)
                    val alpha = 0.96f
                    fusedPitchRad = alpha * fusedPitchRad + (1f - alpha) * accPitch
                    // Shortest-path angular blend for 360-degree wrap-around
                    val rollDiff = normalizeAngleRad(accRoll - fusedRollRad)
                    fusedRollRad = normalizeAngleRad(fusedRollRad + (1f - alpha) * rollDiff)
                }
            }
        }

        if (timestampNs - lastUiEmitNs >= 33_000_000L) {
            lastUiEmitNs = timestampNs
            val rDeg = Math.toDegrees(fusedRollRad.toDouble()).toFloat()
            val pDeg = Math.toDegrees(fusedPitchRad.toDouble()).toFloat()
            _orientation.value = HorizonOrientation(
                rollDeg = rDeg,
                pitchDeg = pDeg,
                isLevel = abs(rDeg) < 1.5f
            )
        }

        return fusedRollRad
    }

    fun reset() {
        initialized = false
        fusedRollRad = 0f
        fusedPitchRad = 0f
        _orientation.value = HorizonOrientation()
    }

    companion object {
        /**
         * Computes pitch and roll relative to portrait screen coordinates:
         * When upright portrait, gravity is along -Y (ay ~ +9.81 on Android sensor coords),
         * so roll = atan2(ax, ay) = 0 deg!
         */
        fun computeAccelPitchRoll(ax: Float, ay: Float, az: Float): Pair<Float, Float> {
            val roll = atan2(ax.toDouble(), ay.toDouble()).toFloat()
            val horiz = sqrt((ax * ax + ay * ay).toDouble()).toFloat().coerceAtLeast(0.001f)
            val pitch = atan2(az.toDouble(), horiz.toDouble()).toFloat()
            return pitch to roll
        }

        fun rollRadiansFromWorldUp(upX: Float, upY: Float): Float =
            normalizeAngleRad(atan2(-upX.toDouble(), upY.toDouble()).toFloat())

        /**
         * Maps device roll into the actual camera-image roll using the
         * SurfaceTexture transform determinant. This follows the same
         * orientation detection used by the HorizonCam frame planner.
         */
        fun cameraImageRollSign(isFrontCamera: Boolean, surfaceTextureMatrix: FloatArray): Float {
            if (surfaceTextureMatrix.size < 6) return 1f
            val determinant =
                surfaceTextureMatrix[0] * surfaceTextureMatrix[5] -
                    surfaceTextureMatrix[4] * surfaceTextureMatrix[1]
            val deviceAligned = if (isFrontCamera) determinant > 0f else determinant < 0f
            return if (deviceAligned) 1f else -1f
        }

        fun normalizeAngleRad(angle: Float): Float {
            var a = angle
            val twoPi = (2.0 * Math.PI).toFloat()
            while (a > Math.PI) a -= twoPi
            while (a < -Math.PI) a += twoPi
            return a
        }
    }
}
