package com.digitalbalance.app.camera

import kotlin.math.sqrt

enum class AgeBandOutcome {
    COLLECTING,
    ADULT,
    CHILD,
    UNCERTAIN
}

data class AgeBandAssessment(
    val outcome: AgeBandOutcome,
    val ageBand: AgeBandCategory,
    val confidence: Float,
    val medianEstimatedAge: Float?,
    val minEstimatedAge: Float? = null,
    val maxEstimatedAge: Float? = null,
    val stdDev: Float? = null,
    val childFrameRatio: Float = 0f,
    val sampleCount: Int,
    val reason: String
)

/**
 * Multi-frame age-band classifier enforcing Part 2 outlier & variation safeguards:
 *
 * - Never classifies someone as PERMITTED merely because an average/median is high:
 *   any single frame dropping below [PERMITTED_MIN_FRAME_THRESHOLD] (20.5f) or wide spread
 *   ([maxAge - minAge] > [MAX_RANGE_SPREAD] or [stdDev] > [MAX_STD_DEV]) prevents PERMITTED.
 * - Does NOT discard low child predictions when another frame jumps high:
 *   - Clear pediatric consensus (median < [CHILD_MEDIAN_THRESHOLD] AND majority child frames)
 *     or majority strong child frames (`>= 60%` frames `< 16.5f` with median `< 19.5f`) -> CHILD (0–14).
 *   - Mixed child + high-adult outliers -> UNCERTAIN (requires Guardian PIN fallback).
 * - PERMITTED (15+ age band) ONLY when median >= 24.5f, 25th-percentile >= 22.5f,
 *   min frame >= 20.5f, range spread <= 9.0f, and stdDev <= 4.0f.
 *
 * NOTE: `model_age_nonq.tflite` was trained on UTKFace continuous regression (`age / 116`).
 * This classifier conservatively aggregates raw outputs but cannot alone overcome fundamental
 * UTKFace dataset bias on young faces; see `MODEL_LICENSE.txt` for full evaluation limits.
 */
class AgeBandClassifier(
    private val requiredSamples: Int = DEFAULT_REQUIRED_SAMPLES
) {
    companion object {
        const val DEFAULT_REQUIRED_SAMPLES = 5
        const val PERMITTED_MEDIAN_THRESHOLD = 24.5f
        const val PERMITTED_MEAN_THRESHOLD = 24.0f
        const val PERMITTED_Q25_THRESHOLD = 22.5f
        const val PERMITTED_MIN_FRAME_THRESHOLD = 20.5f
        const val CHILD_MEDIAN_THRESHOLD = 18.0f
        const val CHILD_UPPER_FRAME_THRESHOLD = 19.0f
        const val STRONG_CHILD_FRAME_THRESHOLD = 16.5f
        const val MAX_STD_DEV = 4.0f
        const val MAX_RANGE_SPREAD = 9.0f
        const val MIN_VALID_AGE = 0.5f
        const val MAX_VALID_AGE = 116.0f
    }

    private val samples = mutableListOf<Float>()

    fun reset() {
        samples.clear()
    }

    fun snapshotSamples(): List<Float> = samples.toList()

    fun addSampleAndEvaluate(predictedAgeYears: Float?): AgeBandAssessment {
        if (predictedAgeYears == null ||
            predictedAgeYears.isNaN() ||
            predictedAgeYears.isInfinite() ||
            predictedAgeYears < MIN_VALID_AGE ||
            predictedAgeYears > MAX_VALID_AGE
        ) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.UNCERTAIN,
                ageBand = AgeBandCategory.UNCERTAIN,
                confidence = 0f,
                medianEstimatedAge = null,
                sampleCount = samples.size,
                reason = "Age estimation output unavailable or out of range."
            )
        }

        samples.add(predictedAgeYears)
        if (samples.size < requiredSamples) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.COLLECTING,
                ageBand = AgeBandCategory.UNCERTAIN,
                confidence = 0f,
                medianEstimatedAge = null,
                sampleCount = samples.size,
                reason = "Collecting age-band confidence samples (${samples.size}/$requiredSamples)..."
            )
        }

        return evaluateWindow(samples.toList())
    }

    fun evaluateWindow(window: List<Float>): AgeBandAssessment {
        if (window.size < requiredSamples) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.COLLECTING,
                ageBand = AgeBandCategory.UNCERTAIN,
                confidence = 0f,
                medianEstimatedAge = null,
                sampleCount = window.size,
                reason = "Insufficient samples for confident age-band classification."
            )
        }

        val sorted = window.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 0) {
            (sorted[mid - 1] + sorted[mid]) / 2f
        } else {
            sorted[mid]
        }
        val minAge = sorted.first()
        val maxAge = sorted.last()
        val spread = maxAge - minAge
        val q25Index = (sorted.size / 4).coerceAtMost(sorted.lastIndex)
        val q25 = sorted[q25Index]

        val mean = window.average().toFloat()
        val variance = window.map { (it - mean) * (it - mean) }.average().toFloat()
        val stdDev = sqrt(variance)

        val childFrameCount = window.count { it < CHILD_UPPER_FRAME_THRESHOLD }
        val childFrameRatio = childFrameCount.toFloat() / window.size.toFloat()
        val strongChildCount = window.count { it < STRONG_CHILD_FRAME_THRESHOLD }

        // Child consensus check runs BEFORE rejecting high spread so one noisy high outlier
        // frame does NOT discard clear majority child predictions.
        if ((median < CHILD_MEDIAN_THRESHOLD && childFrameRatio >= 0.70f) ||
            (strongChildCount * 5 >= window.size * 3 && median < 19.5f)
        ) {
            val marginFactor = ((CHILD_MEDIAN_THRESHOLD - median) / 7.5f).coerceIn(0f, 1f)
            val ratioBonus = (childFrameRatio - 0.5f).coerceIn(0f, 0.5f) * 0.25f
            val conf = (0.72f + marginFactor * 0.16f + ratioBonus).coerceIn(0f, 0.99f)
            return AgeBandAssessment(
                outcome = AgeBandOutcome.CHILD,
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                confidence = conf,
                medianEstimatedAge = median,
                minEstimatedAge = minAge,
                maxEstimatedAge = maxAge,
                stdDev = stdDev,
                childFrameRatio = childFrameRatio,
                sampleCount = window.size,
                reason = "Consistent child age band (0-14) evidence across frames."
            )
        }

        // High frame variance, wide min/max spread, or ANY child-range outlier frame -> UNCERTAIN
        if (stdDev > MAX_STD_DEV || spread > MAX_RANGE_SPREAD || childFrameCount > 0) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.UNCERTAIN,
                ageBand = AgeBandCategory.UNCERTAIN,
                confidence = 0.25f,
                medianEstimatedAge = median,
                minEstimatedAge = minAge,
                maxEstimatedAge = maxAge,
                stdDev = stdDev,
                childFrameRatio = childFrameRatio,
                sampleCount = window.size,
                reason = when {
                    childFrameCount > 0 -> "Mixed frames include low child-range prediction; auto-unlock prevented."
                    else -> "High variance across frames (stdDev/spread exceeded); age classification uncertain."
                }
            )
        }

        val stabilityBonus = (1f - (stdDev / MAX_STD_DEV)).coerceIn(0f, 1f) * 0.20f

        if (median >= PERMITTED_MEDIAN_THRESHOLD &&
            mean >= PERMITTED_MEAN_THRESHOLD &&
            q25 >= PERMITTED_Q25_THRESHOLD &&
            minAge >= PERMITTED_MIN_FRAME_THRESHOLD
        ) {
            val marginFactor = ((median - PERMITTED_MEDIAN_THRESHOLD) / 8.0f).coerceIn(0f, 1f)
            val conf = (0.68f + marginFactor * 0.20f + stabilityBonus * 0.6f).coerceIn(0f, 0.99f)
            return AgeBandAssessment(
                outcome = AgeBandOutcome.ADULT,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                confidence = conf,
                medianEstimatedAge = median,
                minEstimatedAge = minAge,
                maxEstimatedAge = maxAge,
                stdDev = stdDev,
                childFrameRatio = childFrameRatio,
                sampleCount = window.size,
                reason = "Validated 15+ permitted age band with low variation across all frames."
            )
        }

        return AgeBandAssessment(
            outcome = AgeBandOutcome.UNCERTAIN,
            ageBand = AgeBandCategory.UNCERTAIN,
            confidence = 0.45f,
            medianEstimatedAge = median,
            minEstimatedAge = minAge,
            maxEstimatedAge = maxAge,
            stdDev = stdDev,
            childFrameRatio = childFrameRatio,
            sampleCount = window.size,
            reason = "Uncertain age-band estimate; Guardian PIN fallback required."
        )
    }
}
