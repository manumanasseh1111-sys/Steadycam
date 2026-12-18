package com.example.steadycam.stabilization

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.abs

data class MotionSample(
    val timestampNs: Long,
    val x: Float,
    val y: Float,
    val z: Float
)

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
                val sample = MotionSample(
                    timestampNs = event.timestamp,
                    x = event.values[0],
                    y = event.values[1],
                    z = event.values[2]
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
     * Extracts all gyroscope samples in (fromNs, toNs] for frame-synchronized integration,
     * keeping the last sample at or before toNs as anchor if needed.
     */
    fun drainGyroWindow(fromNs: Long, toNs: Long): List<MotionSample> {
        synchronized(gyroLock) {
            if (gyroBuffer.isEmpty()) return emptyList()
            val out = ArrayList<MotionSample>(16)
            while (gyroBuffer.isNotEmpty() && gyroBuffer.first().timestampNs <= fromNs - 50_000_000L) {
                gyroBuffer.removeFirst()
            }
            val it = gyroBuffer.iterator()
            while (it.hasNext()) {
                val s = it.next()
                if (s.timestampNs in (fromNs + 1)..toNs) {
                    out.add(s)
                } else if (s.timestampNs > toNs) {
                    break
                }
            }
            // Remove consumed older samples while leaving recent ones for interpolation
            while (gyroBuffer.isNotEmpty() && gyroBuffer.first().timestampNs < toNs - 20_000_000L) {
                gyroBuffer.removeFirst()
            }
            // If no sample fell cleanly in the short window, return the closest recent sample
            if (out.isEmpty() && gyroBuffer.isNotEmpty()) {
                val closest = gyroBuffer.minByOrNull { abs(it.timestampNs - toNs) }
                if (closest != null && abs(closest.timestampNs - toNs) < 60_000_000L) {
                    out.add(closest)
                }
            }
            return out
        }
    }

    companion object {
        private const val MAX_BUFFER_SAMPLES = 256
        private const val MAX_ORIENTATION_SAMPLES = 1024
    }
}
