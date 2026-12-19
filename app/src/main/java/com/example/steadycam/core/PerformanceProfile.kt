package com.example.steadycam.core

/**
 * Adaptive runtime performance profiles balancing frame rate, AI workload,
 * OpenGL shader fidelity, stabilization crop/smoothness, and thermal headroom.
 */
enum class PerformanceProfile(
    val displayName: String,
    val description: String,
    val aiAnalysisIntervalMs: Long,
    val targetPreviewWidth: Int,
    val targetPreviewHeight: Int,
    val maxLutQuality: Boolean,
    val enableHighQualitySharpening: Boolean,
    val stabilizationSmoothingGain: Float,
    val prefer4kWhenSupported: Boolean
) {
    PERFORMANCE(
        displayName = "Performance",
        description = "Prioritises 60 FPS smoothness, minimal latency, and cool thermals",
        aiAnalysisIntervalMs = 280L,
        targetPreviewWidth = 1280,
        targetPreviewHeight = 720,
        maxLutQuality = true,
        enableHighQualitySharpening = false,
        stabilizationSmoothingGain = 0.85f,
        prefer4kWhenSupported = false
    ),
    BALANCED(
        displayName = "Balanced",
        description = "Optimal blend of 1080p/4K clarity, battery life, and stabilization",
        aiAnalysisIntervalMs = 220L,
        targetPreviewWidth = 1920,
        targetPreviewHeight = 1080,
        maxLutQuality = true,
        enableHighQualitySharpening = false,
        stabilizationSmoothingGain = 1.0f,
        prefer4kWhenSupported = false
    ),
    CINEMATIC(
        displayName = "Cinematic",
        description = "Prioritises 3D LUT accuracy, film grading, and smooth gyro stabilization",
        aiAnalysisIntervalMs = 150L,
        targetPreviewWidth = 1920,
        targetPreviewHeight = 1080,
        maxLutQuality = true,
        enableHighQualitySharpening = true,
        stabilizationSmoothingGain = 1.15f,
        prefer4kWhenSupported = true
    ),
    MAXIMUM_QUALITY(
        displayName = "Maximum Quality",
        description = "Highest supported resolution, bitrate, AI precision, and GPU pipeline",
        aiAnalysisIntervalMs = 110L,
        targetPreviewWidth = 1920,
        targetPreviewHeight = 1080,
        maxLutQuality = true,
        enableHighQualitySharpening = true,
        stabilizationSmoothingGain = 1.25f,
        prefer4kWhenSupported = true
    )
}
