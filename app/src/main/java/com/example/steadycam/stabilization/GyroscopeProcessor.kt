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
    private val orientationBuffer = ArrayDeque<MotionSample>(1024)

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
        synchronized(orientationLock) { orientationBuffer.clear() }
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
                    val sample = MotionSample(
                        timestampNs = event.timestamp,
                        x = rotationMatrix[6],
                        y = rotationMatrix[7],
                        z = rotationMatrix[8]
                    )
                    synchronized(orientationLock) {
                        if (orientationBuffer.size >= MAX_ORIENTATION_SAMPLES) {
                            orientationBuffer.removeFirst()
                        }
                        orientationBuffer.addLast(sample)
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
        val samples = synchronized(orientationLock) { orientationBuffer.toList() }
        if (samples.isEmpty()) return false

        val first = samples.first()
        val last = samples.last()

        val x: Float
        val y: Float
        val z: Float

        if (timestampNs <= first.timestampNs) {
            x = first.x; y = first.y; z = first.z
        } else if (timestampNs >= last.timestampNs) {
            x = last.x; y = last.y; z = last.z
        } else {
            var before = first
            var after: MotionSample? = null
            for (sample in samples) {
                if (sample.timestampNs >= timestampNs) {
                    after = sample
                    break
                }
                before = sample
            }
            val next = after ?: last
            val span = (next.timestampNs - before.timestampNs).coerceAtLeast(1L)
            val fraction = ((timestampNs - before.timestampNs).toFloat() / span)
                .coerceIn(0f, 1f)
            x = before.x + (next.x - before.x) * fraction
            y = before.y + (next.y - before.y) * fraction
            z = before.z + (next.z - before.z) * fraction
        }

        val magnitude = kotlin.math.sqrt(x * x + y * y + z * z)
        if (magnitude < 1e-6f) return false
        out[0] = x / magnitude
        out[1] = y / magnitude
        out[2] = z / magnitude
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
