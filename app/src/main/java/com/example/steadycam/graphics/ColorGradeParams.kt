package com.example.steadycam.graphics

import kotlin.math.abs

/**
 * Real-time GPU color grading parameters applied in the OpenGL ES 3.0 shader pipeline
 * for both live preview/recording and photo post-processing.
 */
data class ColorGradeParams(
    val lutIntensity: Float = 1.0f,
    val contrast: Float = 0.0f,       // -1.0 .. +1.0
    val saturation: Float = 0.0f,     // -1.0 .. +1.0
    val temperature: Float = 0.0f,    // -1.0 (cool) .. +1.0 (warm)
    val tint: Float = 0.0f,           // -1.0 (green) .. +1.0 (magenta)
    val highlights: Float = 0.0f,     // -1.0 .. +1.0
    val shadows: Float = 0.0f,        // -1.0 .. +1.0
    val sharpness: Float = 0.15f,     // 0.0 .. 1.0
    val noiseReduction: Float = 0.0f, // 0.0 .. 1.0
    val beforeAfterCompare: Boolean = false,
    val beforeAfterSplit: Float = 0.5f
) {
    fun isIdentity(): Boolean {
        return abs(contrast) < 0.01f &&
            abs(saturation) < 0.01f &&
            abs(temperature) < 0.01f &&
            abs(tint) < 0.01f &&
            abs(highlights) < 0.01f &&
            abs(shadows) < 0.01f &&
            sharpness < 0.01f &&
            noiseReduction < 0.01f
    }
}
