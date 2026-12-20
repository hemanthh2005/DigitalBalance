package com.digitalbalance.app.camera

/**
 * Policy-aligned age-band classification.
 * Never claims legal adulthood: distinguishes protected children (0–14) from
 * the 15+ permitted age band or an uncertain zone requiring guardian PIN fallback.
 */
enum class AgeBandCategory {
    CHILD_0_TO_14,
    PERMITTED_AGE_BAND_15_PLUS,
    UNCERTAIN
}

/**
 * Independent Presentation Attack Detection (PAD) / live-person status.
 */
enum class PadLivenessResult {
    LIVE,
    SPOOF_PRINT_OR_REPLAY,
    UNCERTAIN,
    ERROR
}

/**
 * Final fail-safe authorization outcome emitted by [VerificationDecisionEngine].
 */
enum class FinalAccessDecision {
    ALLOW,
    DENY_CHILD,
    DENY_SPOOF,
    DENY_NO_FACE,
    REQUIRE_FALLBACK_PIN,
    FAIL_SAFE_DENY
}

/**
 * Explicit separated output model decoupling:
 * A. Face detection / quality suitability ([facePresent], [faceQualityReason])
 * B. Age-band classification ([ageBand], [ageConfidence])
 * C. Presentation Attack Detection / anti-spoofing ([livenessResult], [livenessConfidence])
 * D. Centralized policy decision ([finalDecision], [verificationDurationMs])
 */
data class VerificationResult(
    val facePresent: Boolean,
    val ageBand: AgeBandCategory,
    val ageConfidence: Float,
    val livenessResult: PadLivenessResult,
    val livenessConfidence: Float,
    val finalDecision: FinalAccessDecision,
    val verificationDurationMs: Long,
    val reason: String = "",
    val predictedMedianAgeYears: Float? = null,
    val faceQualityPassed: Boolean = facePresent
)
