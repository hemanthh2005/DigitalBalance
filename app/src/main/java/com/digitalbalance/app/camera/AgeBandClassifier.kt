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
    val medianPermittedProb: Float? = null,
    val minPermittedProb: Float? = null,
    val maxPermittedProb: Float? = null,
    val stdDev: Float? = null,
    val childFrameRatio: Float = 0f,
    val sampleCount: Int,
    val reason: String
)

/**
 * Multi-frame age-band classifier enforcing conservative child-safety outlier & variance safeguards.
 *
 * Active mode ([AgeModelOutputKind.CALIBRATED_PERMITTED_LOGIT]):
 * - Consumes calibrated `P(15+ permitted)` probabilities from `mobilenet_v3_small_age_band_v1.tflite`.
 * - Enforces exact 1:1 thresholds with Python held-out evaluation (`tChild=0.28`, `tPermitted=0.64`,
 *   `tChildStrong=0.18`, `tPermittedFrameMin=0.49`, `maxProbStdDev=0.14`, `maxProbSpread=0.32`).
 * - Never classifies a user as PERMITTED if any frame drops into child range (`<= tChild`), if
 *   probability variance exceeds bounds, or if `minP < tPermittedFrameMin`.
 *
 * Rollback mode ([AgeModelOutputKind.LEGACY_SCALED_YEARS]):
 * - Preserves legacy regression aggregation for `model_age_nonq.tflite` (`age / 116`).
 */
class AgeBandClassifier(
    private val requiredSamples: Int = DEFAULT_REQUIRED_SAMPLES
) {
    companion object {
        const val DEFAULT_REQUIRED_SAMPLES = 5

        // Legacy UTKFace regression thresholds retained strictly for rollback support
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

    /**
     * Evaluates calibrated `P(15+ permitted)` probability samples from the active binary classifier.
     */
    fun addProbabilitySampleAndEvaluate(
        calibratedPermittedProb: Float?,
        spec: AgeModelSpec = AgeModelRegistry.activeSpec()
    ): AgeBandAssessment {
        if (calibratedPermittedProb == null ||
            calibratedPermittedProb.isNaN() ||
            calibratedPermittedProb.isInfinite() ||
            calibratedPermittedProb < 0f ||
            calibratedPermittedProb > 1f
        ) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.UNCERTAIN,
                ageBand = AgeBandCategory.UNCERTAIN,
                confidence = 0f,
                medianEstimatedAge = null,
                sampleCount = samples.size,
                reason = "Age classifier probability unavailable or out of [0,1] bounds."
            )
        }

        samples.add(calibratedPermittedProb)
        if (samples.size < requiredSamples) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.COLLECTING,
                ageBand = AgeBandCategory.UNCERTAIN,
                confidence = 0f,
                medianEstimatedAge = null,
                sampleCount = samples.size,
                reason = "Collecting calibrated age-band samples (${samples.size}/$requiredSamples)..."
            )
        }

        return evaluateProbabilityWindow(samples.toList(), spec)
    }

    fun evaluateProbabilityWindow(
        window: List<Float>,
        spec: AgeModelSpec = AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC
    ): AgeBandAssessment {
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
        val n = sorted.size
        val mid = n / 2
        val median = if (n % 2 == 0) {
            (sorted[mid - 1] + sorted[mid]) / 2f
        } else {
            sorted[mid]
        }
        val minProb = sorted.first()
        val maxProb = sorted.last()
        val spread = maxProb - minProb
        val q25Index = (n / 4).coerceAtMost(sorted.lastIndex)
        val q25 = sorted[q25Index]

        val mean = window.average().toFloat()
        val variance = window.map { (it - mean) * (it - mean) }.average().toFloat()
        val stdDev = sqrt(variance)

        val childVotes = window.count { it <= spec.tChild }
        val childFrameRatio = childVotes.toFloat() / n.toFloat()
        val strongChildVotes = window.count { it <= spec.tChildStrong }

        // Child consensus check runs BEFORE variance check so 1 noisy high outlier cannot hide a child.
        if ((median <= spec.tChild && childVotes * 2 > n) ||
            (strongChildVotes * 5 >= n * 3 && median <= spec.tChild + 0.06f)
        ) {
            val marginFactor = ((spec.tChild - median) / spec.tChild.coerceAtLeast(0.1f)).coerceIn(0f, 1f)
            val ratioBonus = (childFrameRatio - 0.5f).coerceIn(0f, 0.5f) * 0.25f
            val conf = (0.74f + marginFactor * 0.16f + ratioBonus).coerceIn(0f, 0.99f)
            return AgeBandAssessment(
                outcome = AgeBandOutcome.CHILD,
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                confidence = conf,
                medianEstimatedAge = null,
                medianPermittedProb = median,
                minPermittedProb = minProb,
                maxPermittedProb = maxProb,
                stdDev = stdDev,
                childFrameRatio = childFrameRatio,
                sampleCount = n,
                reason = "Calibrated classifier indicates child age band (0-14)."
            )
        }

        // Mixed child-zone dips or unstable frame probabilities -> UNCERTAIN (Guardian PIN fallback)
        if (childVotes > 0 || stdDev > spec.maxProbStdDev || spread > spec.maxProbSpread) {
            return AgeBandAssessment(
                outcome = AgeBandOutcome.UNCERTAIN,
                ageBand = AgeBandCategory.UNCERTAIN,
                confidence = 0.25f,
                medianEstimatedAge = null,
                medianPermittedProb = median,
                minPermittedProb = minProb,
                maxPermittedProb = maxProb,
                stdDev = stdDev,
                childFrameRatio = childFrameRatio,
                sampleCount = n,
                reason = if (childVotes > 0) {
                    "Frame window included child-range probability; automatic unlock prevented."
                } else {
                    "High frame probability variance across burst; classification uncertain."
                }
            )
        }

        // Conservative 15+ permitted consensus: ALL frames stay safely above child & minimum frame floors.
        if (median >= spec.tPermitted &&
            mean >= (spec.tPermitted - 0.02f) &&
            q25 >= (spec.tPermitted - 0.05f) &&
            minProb >= spec.tPermittedFrameMin
        ) {
            val marginFactor = ((median - spec.tPermitted) / (1f - spec.tPermitted).coerceAtLeast(0.1f)).coerceIn(0f, 1f)
            val stabilityBonus = (1f - (stdDev / spec.maxProbStdDev.coerceAtLeast(0.01f))).coerceIn(0f, 1f) * 0.14f
            val conf = (0.70f + marginFactor * 0.18f + stabilityBonus).coerceIn(0f, 0.99f)
            return AgeBandAssessment(
                outcome = AgeBandOutcome.ADULT,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                confidence = conf,
                medianEstimatedAge = null,
                medianPermittedProb = median,
                minPermittedProb = minProb,
                maxPermittedProb = maxProb,
                stdDev = stdDev,
                childFrameRatio = childFrameRatio,
                sampleCount = n,
                reason = "Calibrated 15+ permitted age band confirmed across all quality frames."
            )
        }

        return AgeBandAssessment(
            outcome = AgeBandOutcome.UNCERTAIN,
            ageBand = AgeBandCategory.UNCERTAIN,
            confidence = 0.45f,
            medianEstimatedAge = null,
            medianPermittedProb = median,
            minPermittedProb = minProb,
            maxPermittedProb = maxProb,
            stdDev = stdDev,
            childFrameRatio = childFrameRatio,
            sampleCount = n,
            reason = "Probability fell within conservative abstention band; Guardian PIN fallback required."
        )
    }

    /**
     * Legacy UTKFace continuous-age sample evaluator preserved ONLY for rollback compatibility.
     */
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
