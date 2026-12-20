package com.digitalbalance.app.camera

/**
 * Input snapshot passed to [VerificationDecisionEngine.evaluate].
 * Separates face presence/quality, PAD liveness output, age-band classification, and runtime faults.
 */
data class VerificationDecisionInput(
    val facePresent: Boolean,
    val multipleFaces: Boolean = false,
    val faceQualitySuitable: Boolean = facePresent,
    val ageBand: AgeBandCategory = AgeBandCategory.UNCERTAIN,
    val ageConfidence: Float = 0f,
    val predictedMedianAgeYears: Float? = null,
    val livenessResult: PadLivenessResult = PadLivenessResult.UNCERTAIN,
    val livenessConfidence: Float = 0f,
    val verificationDurationMs: Long = 0L,
    val cameraOrModelError: String? = null
)

/**
 * Centralized fail-closed decision engine.
 *
 * Security invariants (never bypassed):
 * 1. Camera or model error -> [FinalAccessDecision.FAIL_SAFE_DENY]
 * 2. Spoof / presentation attack detected -> [FinalAccessDecision.DENY_SPOOF] (even if age is 15+)
 * 3. Multiple faces or no face -> [FinalAccessDecision.DENY_NO_FACE]
 * 4. Child (age 0–14) -> [FinalAccessDecision.DENY_CHILD] (no Guardian PIN bypass)
 * 5. Uncertain liveness or uncertain age -> [FinalAccessDecision.REQUIRE_FALLBACK_PIN] (never auto-allow)
 * 6. [FinalAccessDecision.ALLOW] ONLY when:
 *    facePresent && faceQualitySuitable && !multipleFaces &&
 *    livenessResult == LIVE && livenessConfidence >= MIN_LIVE_CONFIDENCE &&
 *    ageBand == PERMITTED_AGE_BAND_15_PLUS && ageConfidence >= MIN_AGE_CONFIDENCE
 */
object VerificationDecisionEngine {

    const val MIN_LIVE_CONFIDENCE = 0.72f
    const val MIN_AGE_CONFIDENCE = 0.65f

    fun evaluate(input: VerificationDecisionInput): VerificationResult {
        val safeAgeConf = input.ageConfidence.coerceIn(0f, 1f)
        val safeLiveConf = input.livenessConfidence.coerceIn(0f, 1f)

        // 1. Fail-closed on runtime / camera / model errors
        if (!input.cameraOrModelError.isNullOrBlank() || input.livenessResult == PadLivenessResult.ERROR) {
            return VerificationResult(
                facePresent = input.facePresent,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0f,
                livenessResult = PadLivenessResult.ERROR,
                livenessConfidence = 0f,
                finalDecision = FinalAccessDecision.FAIL_SAFE_DENY,
                verificationDurationMs = input.verificationDurationMs,
                reason = input.cameraOrModelError ?: "Verification engine unavailable",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = false
            )
        }

        // 2. Spoof / presentation attack always denies regardless of face/age score
        if (input.livenessResult == PadLivenessResult.SPOOF_PRINT_OR_REPLAY) {
            return VerificationResult(
                facePresent = input.facePresent,
                ageBand = input.ageBand,
                ageConfidence = safeAgeConf,
                livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.DENY_SPOOF,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Presentation attack suspected (photo or screen replay)",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable
            )
        }

        // 3. No face or multiple faces can never grant access
        if (!input.facePresent || input.multipleFaces) {
            return VerificationResult(
                facePresent = false,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0f,
                livenessResult = PadLivenessResult.UNCERTAIN,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.DENY_NO_FACE,
                verificationDurationMs = input.verificationDurationMs,
                reason = if (input.multipleFaces) "Multiple faces detected" else "No single clear face detected",
                predictedMedianAgeYears = null,
                faceQualityPassed = false
            )
        }

        // 4. Child detected (0–14) always denies without auto-allow or Guardian fallback bypass
        if (input.ageBand == AgeBandCategory.CHILD_0_TO_14) {
            return VerificationResult(
                facePresent = true,
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                ageConfidence = safeAgeConf,
                livenessResult = input.livenessResult,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.DENY_CHILD,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Child age band (0-14) detected",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable
            )
        }

        // 5. Unsuitable face quality or uncertain liveness / insufficient PAD confidence -> never auto-allow
        if (!input.faceQualitySuitable ||
            input.livenessResult != PadLivenessResult.LIVE ||
            safeLiveConf < MIN_LIVE_CONFIDENCE
        ) {
            return VerificationResult(
                facePresent = true,
                ageBand = input.ageBand,
                ageConfidence = safeAgeConf,
                livenessResult = if (input.livenessResult == PadLivenessResult.LIVE && safeLiveConf < MIN_LIVE_CONFIDENCE) {
                    PadLivenessResult.UNCERTAIN
                } else {
                    input.livenessResult
                },
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.REQUIRE_FALLBACK_PIN,
                verificationDurationMs = input.verificationDurationMs,
                reason = when {
                    !input.faceQualitySuitable -> "Face framing or clarity unsuitable"
                    input.livenessResult != PadLivenessResult.LIVE -> "Live presence unconfirmed"
                    else -> "Liveness confidence below required threshold"
                },
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable
            )
        }

        // 6. Uncertain age band or low age confidence -> never auto-allow; allow Guardian PIN fallback
        if (input.ageBand != AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS ||
            safeAgeConf < MIN_AGE_CONFIDENCE
        ) {
            return VerificationResult(
                facePresent = true,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = safeAgeConf,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.REQUIRE_FALLBACK_PIN,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Age band uncertain or below confidence threshold",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = true
            )
        }

        // 7. Strict intersection: single quality face + confirmed LIVE PAD + validated 15+ permitted age band
        return VerificationResult(
            facePresent = true,
            ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
            ageConfidence = safeAgeConf,
            livenessResult = PadLivenessResult.LIVE,
            livenessConfidence = safeLiveConf,
            finalDecision = FinalAccessDecision.ALLOW,
            verificationDurationMs = input.verificationDurationMs,
            reason = "Live person verified within 15+ permitted age band",
            predictedMedianAgeYears = input.predictedMedianAgeYears,
            faceQualityPassed = true
        )
    }
}
