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
    val sampleCount: Int,
    val reason: String
)

/**
 * Stage 3: Conservative Multi-Frame Age-Band Classifier aligned to policy:
 * - CHILD (0–14): prioritized minimal Child False Acceptance Rate.
 *   Because UTKFace regression skews slightly upward on pediatric faces, predictions with
 *   median < [CHILD_MEDIAN_THRESHOLD] (17.0f) and >= 75% frames < 18.0f classify as [AgeBandCategory.CHILD_0_TO_14].
 * - PERMITTED AGE BAND (15+): median >= [PERMITTED_MEDIAN_THRESHOLD] (23.5f), min frame >= 19.5f,
 *   and stdDev <= 5.5f -> [AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS] (still requires PAD LIVE).
 * - UNCERTAIN: [17.0f, 23.5f) boundary zone, low outlier dips, or noisy stdDev -> [AgeBandCategory.UNCERTAIN],
 *   never auto-grants access (routes to Guardian PIN fallback).
 *
 * Does NOT claim legal adulthood.
 */
class AgeBandClassifier(
    private val requiredSamples: Int = DEFAULT_REQUIRED_SAMPLES
) {
    companion object {
        const val DEFAULT_REQUIRED_SAMPLES = 4
        const val PERMITTED_MEDIAN_THRESHOLD = 23.5f
        const val PERMITTED_MIN_FRAME_THRESHOLD = 19.5f
        const val CHILD_MEDIAN_THRESHOLD = 17.0f
        const val CHILD_UPPER_FRAME_THRESHOLD = 18.0f
        const val MAX_STD_DEV = 5.5f
        const val MIN_VALID_AGE = 0.5f
        const val MAX_VALID_AGE = 116.0f
    }

    private val samples = mutableListOf<Float>()

    fun reset() {
        samples.clear()
    }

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

        val mean = window.average().toFloat()
        val variance = window.map { (it - mean) * (it - mean) }.average().toFloat()
        val stdDev = sqrt(variance)

        if (stdDev > MAX_STD_DEV) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.UNCERTAIN,
                ageBand = AgeBandCategory.UNCERTAIN,
                confidence = 0.25f,
                medianEstimatedAge = median,
                sampleCount = window.size,
                reason = "High variance across frames; age classification confidence insufficient."
            )
        }

        val stabilityBonus = (1f - (stdDev / MAX_STD_DEV)).coerceIn(0f, 1f) * 0.20f

        val childFrameCount = window.count { it < CHILD_UPPER_FRAME_THRESHOLD }
        if (median < CHILD_MEDIAN_THRESHOLD && childFrameCount * 4 >= window.size * 3) {
            val marginFactor = ((CHILD_MEDIAN_THRESHOLD - median) / 7.0f).coerceIn(0f, 1f)
            val conf = (0.72f + marginFactor * 0.16f + stabilityBonus * 0.6f).coerceIn(0f, 0.99f)
            return AgeBandAssessment(
                outcome = AgeBandOutcome.CHILD,
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                confidence = conf,
                medianEstimatedAge = median,
                sampleCount = window.size,
                reason = "Consistent child age band (0-14) detected across live frames."
            )
        }

        if (median >= PERMITTED_MEDIAN_THRESHOLD && sorted.first() >= PERMITTED_MIN_FRAME_THRESHOLD) {
            val marginFactor = ((median - PERMITTED_MEDIAN_THRESHOLD) / 8.0f).coerceIn(0f, 1f)
            val conf = (0.68f + marginFactor * 0.20f + stabilityBonus * 0.6f).coerceIn(0f, 0.99f)
            return AgeBandAssessment(
                outcome = AgeBandOutcome.ADULT,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                confidence = conf,
                medianEstimatedAge = median,
                sampleCount = window.size,
                reason = "Validated 15+ permitted age band across consistent frames."
            )
        }

        return AgeBandAssessment(
            outcome = AgeBandOutcome.UNCERTAIN,
            ageBand = AgeBandCategory.UNCERTAIN,
            confidence = 0.45f,
            medianEstimatedAge = median,
            sampleCount = window.size,
            reason = "Uncertain age-band estimate; guardian confirmation required."
        )
    }
}
