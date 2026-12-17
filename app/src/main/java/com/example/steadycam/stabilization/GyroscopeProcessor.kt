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
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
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
    }
}
