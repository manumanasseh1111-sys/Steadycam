package com.example.steadycam.ai

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Smooth, scene-aware EV recommendation for the live camera feedback loop.
 *
 * It uses the centre-weighted luma distribution, not a single global average.
 * Brightness correction is deliberately conservative in high-dynamic-range
 * scenes so dark foliage can be lifted without sacrificing a bright sky.
 */
internal object SceneExposureMeter {

    private const val TARGET_MEDIAN_LUMA = 0.42f
    private const val LOG_TWO = 0.6931472f

    fun toAeCompensationIndexDelta(
        suggestedEvStops: Float,
        compensationStep: Float
    ): Int {
        if (!suggestedEvStops.isFinite() ||
            !compensationStep.isFinite() ||
            compensationStep <= 0f
        ) return 0

        // Avoid toggling a whole camera EV step for tiny metering noise.
        if (abs(suggestedEvStops) < compensationStep * 0.40f) return 0
        return (suggestedEvStops / compensationStep).roundToInt()
    }

    fun recommend(
        meanLuma: Float,
        medianLuma: Float,
        p90Luma: Float,
        p95Luma: Float,
        highlightClipRatio: Float,
        brightRatio: Float,
        shadowCrushRatio: Float
    ): SceneExposureAdvice {
        val mean = meanLuma.coerceIn(0f, 1f)
        val p50 = medianLuma.coerceIn(0.04f, 1f)
        val p90 = p90Luma.coerceIn(0f, 1f)
        val p95 = p95Luma.coerceIn(0f, 1f)
        val clipped = highlightClipRatio.coerceIn(0f, 1f)
        val bright = brightRatio.coerceIn(0f, 1f)
        val crushed = shadowCrushRatio.coerceIn(0f, 1f)

        // A proportional correction around a natural midtone target. The 0.55
        // gain intentionally avoids chasing every small exposure fluctuation.
        var ev = (ln(TARGET_MEDIAN_LUMA / p50) / LOG_TWO * 0.55f)
            .coerceIn(-1.0f, 0.75f)

        // Protect highlight texture first. A bright upper tail with a dark median
        // is treated as a high-DR scene, not as permission to brighten everything.
        when {
            clipped >= 0.12f -> ev = minOf(ev, -1.50f)
            clipped >= 0.04f -> ev = minOf(ev, -0.90f)
            p95 >= 0.93f && p90 >= 0.84f && p50 > 0.34f ->
                ev = minOf(ev, -0.65f)
            bright >= 0.20f && p90 >= 0.82f && p50 > 0.34f ->
                ev = minOf(ev, -0.35f)
            p95 >= 0.90f && p50 < 0.30f ->
                ev = minOf(ev, 0.15f)
            bright >= 0.16f && p90 >= 0.82f && p50 < 0.30f ->
                ev = minOf(ev, 0.15f)
        }

        // Lift genuinely dark scenes only when the upper range leaves room.
        if (crushed >= 0.35f && p90 < 0.78f && p95 < 0.88f) {
            ev = maxOf(ev, 0.50f)
        } else if (mean < 0.20f && p50 < 0.22f && p90 < 0.68f) {
            ev = maxOf(ev, 0.45f)
        }

        // Quantise more finely than a typical camera AE step. The controller
        // converts this to device EV indices and slews toward it over time.
        ev = (ev * 6f).roundToInt() / 6f
        val label = when {
            ev <= -1.0f -> "Protect highlights · reduce exposure"
            ev <= -0.25f -> "Bright scene · reduce exposure"
            ev >= 0.50f -> "Dark scene · lift shadows"
            ev >= 0.20f -> "Underexposed · lift exposure"
            else -> "Balanced · natural exposure"
        }

        return SceneExposureAdvice(
            meanLuma = mean,
            highlightClipRatio = clipped,
            shadowCrushRatio = crushed,
            suggestedEvDelta = (ev * 3f).roundToInt(),
            hintLabel = label,
            suggestedEvStops = ev
        )
    }
}
