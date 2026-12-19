package com.example.steadycam.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

enum class ThermalLevel(val label: String, val isThrottling: Boolean) {
    NONE("Nominal", false),
    LIGHT("Warm", false),
    MODERATE("Moderate", true),
    SEVERE("High Heat", true),
    CRITICAL("Critical", true)
}

data class PerformanceMetrics(
    val previewFps: Float = 0f,
    val recordingFps: Float = 0f,
    val droppedFrames: Int = 0,
    val cpuUsagePercent: Float = 0f,
    val usedMemoryMb: Long = 0L,
    val maxMemoryMb: Long = 0L,
    val systemAvailMemMb: Long = 0L,
    val gpuFrameTimeMs: Float = 0f,
    val aiInferenceTimeMs: Float = 0f,
    val exposureAnalysisTimeMs: Float = 0f,
    val thermalLevel: ThermalLevel = ThermalLevel.NONE,
    val activeResolution: String = "--",
    val activeBitrateMbps: Float = 0f,
    val activeProfile: PerformanceProfile = PerformanceProfile.BALANCED,
    val adaptiveAiIntervalMs: Long = 140L,
    val adaptiveSharpenEnabled: Boolean = true
)

/**
 * Tracks real measurable runtime telemetry (frame timestamps, SystemClock/Debug memory,
 * /proc/stat or Process.getElapsedCpuTime delta, Android PowerManager thermal status)
 * and dynamically adapts optional processing load without interrupting active recording.
 */
class PerformanceManager(context: Context) {

    private val appContext = context.applicationContext
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private val _metrics = MutableStateFlow(PerformanceMetrics())
    val metrics: StateFlow<PerformanceMetrics> = _metrics.asStateFlow()

    private var profile: PerformanceProfile = PerformanceProfile.BALANCED
    private var thermalLevel: ThermalLevel = ThermalLevel.NONE

    private val previewFrameCount = AtomicInteger(0)
    private val recordingFrameCount = AtomicInteger(0)
    private val droppedFrameCount = AtomicInteger(0)

    private var lastSampleWallMs = SystemClock.elapsedRealtime()
    private var lastProcessCpuMs = Process.getElapsedCpuTime()
    private val cpuCores = max(1, Runtime.getRuntime().availableProcessors())

    private val lastGpuNs = AtomicLong(0L)
    private val lastAiNs = AtomicLong(0L)
    private val lastExposureAnalysisNs = AtomicLong(0L)

    @Volatile
    private var currentResolutionText: String = "--"

    @Volatile
    private var currentBitrateMbps: Float = 0f

    private var thermalListener: Any? = null

    init {
        registerThermalListener()
    }

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            thermalLevel = mapThermalStatus(powerManager.currentThermalStatus)
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                thermalLevel = mapThermalStatus(status)
                publishSnapshot()
            }
            powerManager.addThermalStatusListener(listener)
            thermalListener = listener
        }
    }

    fun release() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (thermalListener as? PowerManager.OnThermalStatusChangedListener)?.let { listener ->
                runCatching { powerManager?.removeThermalStatusListener(listener) }
            }
        }
        thermalListener = null
    }

    fun setProfile(newProfile: PerformanceProfile) {
        profile = newProfile
        publishSnapshot()
    }

    fun getProfile(): PerformanceProfile = profile

    fun setVideoStreamInfo(resolution: String, bitrateBps: Int) {
        currentResolutionText = resolution
        currentBitrateMbps = bitrateBps / 1_000_000f
    }

    fun onPreviewFrameRendered(gpuRenderTimeNs: Long) {
        previewFrameCount.incrementAndGet()
        lastGpuNs.set(gpuRenderTimeNs)
    }

    fun onRecordingFrameEncoded() {
        recordingFrameCount.incrementAndGet()
    }

    fun onFrameDropped() {
        droppedFrameCount.incrementAndGet()
    }

    fun resetRecordingCounters() {
        recordingFrameCount.set(0)
        droppedFrameCount.set(0)
    }

    fun onAiInferenceCompleted(durationNs: Long) {
        lastAiNs.set(durationNs)
    }

    fun onExposureAnalysisCompleted(durationNs: Long) {
        lastExposureAnalysisNs.set(durationNs.coerceAtLeast(0L))
    }

    /**
     * Effective AI analysis cadence adjusted for thermal headroom.
     */
    fun getEffectiveAiIntervalMs(): Long {
        val base = profile.aiAnalysisIntervalMs
        return when (thermalLevel) {
            ThermalLevel.NONE -> base
            ThermalLevel.LIGHT -> (base * 1.25f).toLong()
            ThermalLevel.MODERATE -> (base * 1.8f).toLong()
            ThermalLevel.SEVERE -> (base * 2.8f).toLong()
            ThermalLevel.CRITICAL -> 500L
        }
    }

    /**
     * Disables expensive multi-tap shader sharpening under severe thermal throttling
     * while preserving core recording and stabilization.
     */
    fun shouldRunSharpeningShader(): Boolean {
        if (!profile.enableHighQualitySharpening) return false
        return thermalLevel != ThermalLevel.SEVERE && thermalLevel != ThermalLevel.CRITICAL
    }

    /**
     * Periodic tick called every ~1 second by the UI/monitoring coroutine.
     */
    fun sampleAndPublish() {
        val nowWall = SystemClock.elapsedRealtime()
        val elapsedMs = max(1L, nowWall - lastSampleWallMs)
        val elapsedSec = elapsedMs / 1000f

        val pFrames = previewFrameCount.getAndSet(0)
        val rFrames = recordingFrameCount.getAndSet(0)
        val previewFps = pFrames / elapsedSec
        val recordingFps = rFrames / elapsedSec

        val nowCpuMs = Process.getElapsedCpuTime()
        val cpuDeltaMs = max(0L, nowCpuMs - lastProcessCpuMs)
        lastProcessCpuMs = nowCpuMs
        lastSampleWallMs = nowWall

        // Normalized process CPU usage across available cores (0-100%)
        val cpuPct = ((cpuDeltaMs.toFloat() / elapsedMs.toFloat()) / cpuCores.toFloat() * 100f)
            .coerceIn(0f, 100f)

        val rt = Runtime.getRuntime()
        val usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxHeapMb = rt.maxMemory() / (1024L * 1024L)

        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)
        val availSysMb = memInfo.availMem / (1024L * 1024L)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            thermalLevel = mapThermalStatus(powerManager.currentThermalStatus)
        }

        _metrics.value = PerformanceMetrics(
            previewFps = (previewFps * 10f).roundToInt() / 10f,
            recordingFps = (recordingFps * 10f).roundToInt() / 10f,
            droppedFrames = droppedFrameCount.get(),
            cpuUsagePercent = (cpuPct * 10f).roundToInt() / 10f,
            usedMemoryMb = usedHeapMb,
            maxMemoryMb = maxHeapMb,
            systemAvailMemMb = availSysMb,
            gpuFrameTimeMs = (lastGpuNs.get() / 1_000_000f * 100f).roundToInt() / 100f,
            aiInferenceTimeMs = (lastAiNs.get() / 1_000_000f * 10f).roundToInt() / 10f,
            exposureAnalysisTimeMs = (lastExposureAnalysisNs.get() / 1_000_000f * 100f).roundToInt() / 100f,
            thermalLevel = thermalLevel,
            activeResolution = currentResolutionText,
            activeBitrateMbps = (currentBitrateMbps * 10f).roundToInt() / 10f,
            activeProfile = profile,
            adaptiveAiIntervalMs = getEffectiveAiIntervalMs(),
            adaptiveSharpenEnabled = shouldRunSharpeningShader()
        )
    }

    private fun publishSnapshot() {
        val current = _metrics.value
        _metrics.value = current.copy(
            thermalLevel = thermalLevel,
            activeProfile = profile,
            adaptiveAiIntervalMs = getEffectiveAiIntervalMs(),
            adaptiveSharpenEnabled = shouldRunSharpeningShader()
        )
    }

    private fun mapThermalStatus(status: Int): ThermalLevel {
        return when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> ThermalLevel.CRITICAL
            status >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
            status >= PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
            status >= PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.LIGHT
            else -> ThermalLevel.NONE
        }
    }
}
