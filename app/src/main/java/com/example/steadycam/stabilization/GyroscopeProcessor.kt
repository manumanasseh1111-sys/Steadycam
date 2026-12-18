package com.example.steadycam.stabilization

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class MotionSample(
    val timestampNs: Long,
    val x: Float,
    val y: Float,
    val z: Float
)

data class MotionDelta(
    val x: Float = 0f,
    val y: Float = 0f,
    val z: Float = 0f
)

/**
 * Frame-window gyro integration using the real timestamps of adjacent sensor
 * samples. Gaps are rejected rather than stretching one sample across a frame.
 */
object GyroscopeMath {
    private const val MAX_SAMPLE_GAP_NS = 25_000_000L
    private const val MAX_FINAL_HOLD_NS = 15_000_000L
    private const val MAX_FRAME_GAP_NS = 100_000_000L

    fun integrate(
        samples: List<MotionSample>,
        fromNs: Long,
        toNs: Long
    ): MotionDelta {
        if (toNs <= fromNs || toNs - fromNs > MAX_FRAME_GAP_NS || samples.isEmpty()) {
            return MotionDelta()
        }

        val ordered = samples
            .asSequence()
            .filter {
                it.timestampNs in (fromNs - MAX_SAMPLE_GAP_NS)..(toNs + MAX_FINAL_HOLD_NS) &&
                    it.x.isFinite() && it.y.isFinite() && it.z.isFinite()
            }
            .sortedBy { it.timestampNs }
            .distinctBy { it.timestampNs }
            .toList()

        if (ordered.size < 2) {
            val only = ordered.firstOrNull() ?: return MotionDelta()
            val start = max(fromNs, only.timestampNs)
            val end = min(toNs, only.timestampNs + MAX_FINAL_HOLD_NS)
            if (end <= start) return MotionDelta()
            val dt = (end - start) / 1_000_000_000f
            return MotionDelta(only.x * dt, only.y * dt, only.z * dt)
        }

        var totalX = 0.0
        var totalY = 0.0
        var totalZ = 0.0
        var coveredUntil = fromNs

        for (index in 0 until ordered.lastIndex) {
            val a = ordered[index]
            val b = ordered[index + 1]
            val spanNs = b.timestampNs - a.timestampNs
            if (spanNs <= 0L || spanNs > MAX_SAMPLE_GAP_NS) continue

            val startNs = max(fromNs, a.timestampNs)
            val endNs = min(toNs, b.timestampNs)
            if (endNs <= startNs) continue

            val startFraction = (startNs - a.timestampNs).toDouble() / spanNs
            val endFraction = (endNs - a.timestampNs).toDouble() / spanNs
            val dt = (endNs - startNs) / 1_000_000_000.0

            fun interpolate(first: Float, second: Float, fraction: Double): Double =
                first + (second - first) * fraction

            val ax = interpolate(a.x, b.x, startFraction)
            val ay = interpolate(a.y, b.y, startFraction)
            val az = interpolate(a.z, b.z, startFraction)
            val bx = interpolate(a.x, b.x, endFraction)
            val by = interpolate(a.y, b.y, endFraction)
            val bz = interpolate(a.z, b.z, endFraction)

            totalX += (ax + bx) * 0.5 * dt
            totalY += (ay + by) * 0.5 * dt
            totalZ += (az + bz) * 0.5 * dt
            coveredUntil = max(coveredUntil, endNs)
        }

        val last = ordered.lastOrNull { it.timestampNs <= toNs }
        if (last != null && toNs - last.timestampNs in 1L..MAX_FINAL_HOLD_NS) {
            val startNs = max(max(fromNs, last.timestampNs), coveredUntil)
            if (toNs > startNs) {
                val dt = (toNs - startNs) / 1_000_000_000.0
                totalX += last.x * dt
                totalY += last.y * dt
                totalZ += last.z * dt
            }
        }

        return MotionDelta(totalX.toFloat(), totalY.toFloat(), totalZ.toFloat())
    }
}

/**
 * Collects high-rate gyroscope and accelerometer measurements on a dedicated
 * background thread and stores them in timestamp-ordered ring buffers for
 * exact video frame timestamp synchronization.
 */
class GyroscopeProcessor(context: Context) : SensorEventListener {

    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val rotationVectorSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val orientationMaxExtrapolationNs = 25_000_000L

    private val rotationMatrix = FloatArray(9)
    private val orientationLock = Any()
    private val orientationTimestamps = LongArray(MAX_ORIENTATION_SAMPLES)
    private val orientationUpX = FloatArray(MAX_ORIENTATION_SAMPLES)
    private val orientationUpY = FloatArray(MAX_ORIENTATION_SAMPLES)
    private val orientationUpZ = FloatArray(MAX_ORIENTATION_SAMPLES)
    private var orientationHead = -1
    private var orientationCount = 0

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    private val gyroBuffer = ArrayDeque<MotionSample>(256)
    private val accelLock = Any()
    private val gyroLock = Any()

    @Volatile
    var latestAccel: MotionSample? = null
        private set

    @Volatile
    var isRunning: Boolean = false
        private set

    val hasGyroscope: Boolean get() = gyroSensor != null
    val hasAccelerometer: Boolean get() = accelSensor != null
    val hasHorizonOrientation: Boolean get() = rotationVectorSensor != null

    fun start() {
        if (isRunning) return
        val thread = HandlerThread("SteadyCam-Sensors").apply { start() }
        sensorThread = thread
        val handler = Handler(thread.looper)
        sensorHandler = handler

        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, handler)
        }
        accelSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler)
        }
        // Prefer Android's fused game rotation vector for horizon direction.
        // 5,000 us requests up to 200 Hz without HIGH_SAMPLING_RATE_SENSORS.
        rotationVectorSensor?.let {
            sensorManager.registerListener(this, it, 5_000, handler)
        }
        isRunning = true
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        sensorManager.unregisterListener(this)
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        synchronized(gyroLock) { gyroBuffer.clear() }
        synchronized(orientationLock) {
            orientationHead = -1
            orientationCount = 0
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> {
                runCatching {
                    try {
                        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    } catch (_: IllegalArgumentException) {
                        SensorManager.getRotationMatrixFromVector(
                            rotationMatrix,
                            event.values.copyOf(4)
                        )
                    }
                    // Third row of the device-to-world rotation matrix:
                    // world-up expressed in the phone's device coordinate system.
                    synchronized(orientationLock) {
                        orientationHead =
                            (orientationHead + 1) % MAX_ORIENTATION_SAMPLES
                        orientationTimestamps[orientationHead] = event.timestamp
                        orientationUpX[orientationHead] = rotationMatrix[6]
                        orientationUpY[orientationHead] = rotationMatrix[7]
                        orientationUpZ[orientationHead] = rotationMatrix[8]
                        orientationCount =
                            (orientationCount + 1).coerceAtMost(MAX_ORIENTATION_SAMPLES)
                    }
                }
            }
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> {
                // TYPE_GYROSCOPE_UNCALIBRATED carries estimated bias in
                // values[3..5]. Integrating that bias as real motion causes slow
                // drift and visible EIS wobble, so subtract it before buffering.
                val isUncalibrated = event.sensor.type == Sensor.TYPE_GYROSCOPE_UNCALIBRATED
                val biasX = if (isUncalibrated && event.values.size >= 6) event.values[3] else 0f
                val biasY = if (isUncalibrated && event.values.size >= 6) event.values[4] else 0f
                val biasZ = if (isUncalibrated && event.values.size >= 6) event.values[5] else 0f
                val sample = MotionSample(
                    timestampNs = event.timestamp,
                    x = event.values[0] - biasX,
                    y = event.values[1] - biasY,
                    z = event.values[2] - biasZ
                )
                synchronized(gyroLock) {
                    if (gyroBuffer.size >= MAX_BUFFER_SAMPLES) {
                        gyroBuffer.removeFirst()
                    }
                    gyroBuffer.addLast(sample)
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                synchronized(accelLock) {
                    latestAccel = MotionSample(
                        timestampNs = event.timestamp,
                        x = event.values[0],
                        y = event.values[1],
                        z = event.values[2]
                    )
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Gets the fused world-up vector at a camera-frame timestamp. Samples are
     * interpolated instead of using the most recent sensor event, avoiding
     * visible horizon lag when the camera and sensor run at different rates.
     *
     * The timestamp must use the same elapsed-realtime time base as SensorEvent.timestamp.
     * Writes a normalized (x, y, z) vector into [out].
     */
    fun worldUpVectorAt(timestampNs: Long, out: FloatArray): Boolean {
        if (out.size < 3) return false

        synchronized(orientationLock) {
            if (orientationCount == 0) return false

            val oldestIndex =
                (orientationHead - orientationCount + 1 + MAX_ORIENTATION_SAMPLES) %
                    MAX_ORIENTATION_SAMPLES
            val oldestTimestamp = orientationTimestamps[oldestIndex]
            val newestTimestamp = orientationTimestamps[orientationHead]

            // Never reuse an old orientation indefinitely. Camera/sensor clocks
            // can be close but not identical on every vendor pipeline; stale samples
            // create visible lag and then sudden catch-up when a new event arrives.
            if (timestampNs < oldestTimestamp - orientationMaxExtrapolationNs ||
                timestampNs > newestTimestamp + orientationMaxExtrapolationNs
            ) {
                return false
            }

            if (timestampNs <= oldestTimestamp) {
                out[0] = orientationUpX[oldestIndex]
                out[1] = orientationUpY[oldestIndex]
                out[2] = orientationUpZ[oldestIndex]
            } else if (timestampNs >= newestTimestamp) {
                out[0] = orientationUpX[orientationHead]
                out[1] = orientationUpY[orientationHead]
                out[2] = orientationUpZ[orientationHead]
            } else {
                var previousIndex = oldestIndex
                var found = false

                for (step in 1 until orientationCount) {
                    val nextIndex =
                        (oldestIndex + step) % MAX_ORIENTATION_SAMPLES
                    val nextTimestamp = orientationTimestamps[nextIndex]

                    if (nextTimestamp >= timestampNs) {
                        val previousTimestamp = orientationTimestamps[previousIndex]
                        val span = (nextTimestamp - previousTimestamp).coerceAtLeast(1L)
                        val fraction =
                            ((timestampNs - previousTimestamp).toFloat() / span)
                                .coerceIn(0f, 1f)

                        out[0] = orientationUpX[previousIndex] +
                            (orientationUpX[nextIndex] - orientationUpX[previousIndex]) * fraction
                        out[1] = orientationUpY[previousIndex] +
                            (orientationUpY[nextIndex] - orientationUpY[previousIndex]) * fraction
                        out[2] = orientationUpZ[previousIndex] +
                            (orientationUpZ[nextIndex] - orientationUpZ[previousIndex]) * fraction
                        found = true
                        break
                    }
                    previousIndex = nextIndex
                }

                if (!found) {
                    out[0] = orientationUpX[orientationHead]
                    out[1] = orientationUpY[orientationHead]
                    out[2] = orientationUpZ[orientationHead]
                }
            }
        }

        val magnitude = kotlin.math.sqrt(
            out[0] * out[0] + out[1] * out[1] + out[2] * out[2]
        )
        if (magnitude < 1e-6f) return false
        out[0] /= magnitude
        out[1] /= magnitude
        out[2] /= magnitude
        return true
    }

    /**
     * Integrates angular velocity over one camera-frame interval using actual
     * sensor timestamps. Keeps a short predecessor window for interpolation.
     */
    fun integrateGyroWindow(fromNs: Long, toNs: Long): MotionDelta {
        if (toNs <= fromNs || toNs - fromNs > 100_000_000L) return MotionDelta()

        val samples = synchronized(gyroLock) {
            while (
                gyroBuffer.size > 2 &&
                gyroBuffer[1].timestampNs < fromNs - 40_000_000L
            ) {
                gyroBuffer.removeFirst()
            }

            gyroBuffer.filter {
                it.timestampNs in (fromNs - 40_000_000L)..(toNs + 12_000_000L)
            }
        }

        return GyroscopeMath.integrate(samples, fromNs, toNs)
    }

    companion object {
        private const val MAX_BUFFER_SAMPLES = 256
        private const val MAX_ORIENTATION_SAMPLES = 1024
    }
}
