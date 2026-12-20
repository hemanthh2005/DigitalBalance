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
 * Conservative multi-frame age-band classifier aligned to policy:
 * - CHILD (0–14): prioritized minimal Child False Acceptance Rate.
 *   Because UTKFace regression exhibits adult skew and upward variance on pediatric faces,
 *   predictions with median < [CHILD_MEDIAN_THRESHOLD] (18.0f) and childFrameRatio >= 0.70
 *   (frames < 19.0f) classify as [AgeBandCategory.CHILD_0_TO_14].
 * - PERMITTED AGE BAND (15+): median >= [PERMITTED_MEDIAN_THRESHOLD] (25.0f), min frame >= 21.0f,
 *   and stdDev <= 4.5f -> [AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS] (requires PAD LIVE).
 * - UNCERTAIN: [18.0f, 25.0f) ambiguous zone, low dip < 21.0f, or noisy variance > 4.5f ->
 *   [AgeBandCategory.UNCERTAIN], never auto-grants access (routes to Guardian PIN fallback).
 *
 * Does NOT claim legal adulthood or bypass PAD liveness.
 */
class AgeBandClassifier(
    private val requiredSamples: Int = DEFAULT_REQUIRED_SAMPLES
) {
    companion object {
        const val DEFAULT_REQUIRED_SAMPLES = 5
        const val PERMITTED_MEDIAN_THRESHOLD = 25.0f
        const val PERMITTED_MIN_FRAME_THRESHOLD = 21.0f
        const val CHILD_MEDIAN_THRESHOLD = 18.0f
        const val CHILD_UPPER_FRAME_THRESHOLD = 19.0f
        const val MAX_STD_DEV = 4.5f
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

        val mean = window.average().toFloat()
        val variance = window.map { (it - mean) * (it - mean) }.average().toFloat()
        val stdDev = sqrt(variance)

        val childFrameCount = window.count { it < CHILD_UPPER_FRAME_THRESHOLD }
        val childFrameRatio = childFrameCount.toFloat() / window.size.toFloat()

        if (stdDev > MAX_STD_DEV) {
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
                reason = "High variance across frames; age classification confidence insufficient."
            )
        }

        val stabilityBonus = (1f - (stdDev / MAX_STD_DEV)).coerceIn(0f, 1f) * 0.20f

        if (median < CHILD_MEDIAN_THRESHOLD && childFrameRatio >= 0.70f) {
            val marginFactor = ((CHILD_MEDIAN_THRESHOLD - median) / 7.5f).coerceIn(0f, 1f)
            val conf = (0.72f + marginFactor * 0.16f + stabilityBonus * 0.6f).coerceIn(0f, 0.99f)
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
                reason = "Consistent child age band (0-14) detected across live frames."
            )
        }

        if (median >= PERMITTED_MEDIAN_THRESHOLD && minAge >= PERMITTED_MIN_FRAME_THRESHOLD) {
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
                reason = "Validated 15+ permitted age band across consistent frames."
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
            reason = "Uncertain age-band estimate; guardian confirmation required."
        )
    }
}
