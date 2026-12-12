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
    val medianEstimatedAge: Float?,
    val sampleCount: Int,
    val reason: String
)

/**
 * Stage 3: Conservative Multi-Frame Adult/Child Age-Band Classifier.
 *
 * Uses multiple consecutive live-frame predictions from the on-device UTKFace TFLite age
 * regression model and applies conservative confidence intervals around age 18:
 * - High-confidence CHILD: median < 15.0 and >= 75% frames < 16.5 and stdDev <= 6.5
 * - High-confidence ADULT: median >= 22.0 and min frame >= 19.0 and stdDev <= 6.5
 * - Otherwise (including [15.0, 22.0) ambiguous zone or noisy variance): UNCERTAIN
 *
 * Never treats an uncertain age estimate as an adult.
 */
class AgeBandClassifier(
    private val requiredSamples: Int = DEFAULT_REQUIRED_SAMPLES
) {
    companion object {
        const val DEFAULT_REQUIRED_SAMPLES = 4
        const val ADULT_MEDIAN_THRESHOLD = 22.0f
        const val ADULT_MIN_FRAME_THRESHOLD = 19.0f
        const val CHILD_MEDIAN_THRESHOLD = 15.0f
        const val CHILD_UPPER_FRAME_THRESHOLD = 16.5f
        const val MAX_STD_DEV = 6.5f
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
                medianEstimatedAge = null,
                sampleCount = samples.size,
                reason = "Age estimation output unavailable or out of range."
            )
        }

        samples.add(predictedAgeYears)
        if (samples.size < requiredSamples) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.COLLECTING,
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
                medianEstimatedAge = median,
                sampleCount = window.size,
                reason = "High variance across frames; age classification confidence insufficient."
            )
        }

        val childFrameCount = window.count { it < CHILD_UPPER_FRAME_THRESHOLD }
        if (median < CHILD_MEDIAN_THRESHOLD && childFrameCount * 4 >= window.size * 3) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.CHILD,
                medianEstimatedAge = median,
                sampleCount = window.size,
                reason = "Consistent child age-band classification across live frames."
            )
        }

        if (median >= ADULT_MEDIAN_THRESHOLD && sorted.first() >= ADULT_MIN_FRAME_THRESHOLD) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.ADULT,
                medianEstimatedAge = median,
                sampleCount = window.size,
                reason = "High-confidence adult age-band classification across live frames."
            )
        }

        return AgeBandAssessment(
            outcome = AgeBandOutcome.UNCERTAIN,
            medianEstimatedAge = median,
            sampleCount = window.size,
            reason = "Borderline or uncertain age-band estimate; guardian confirmation required."
        )
    }
}
