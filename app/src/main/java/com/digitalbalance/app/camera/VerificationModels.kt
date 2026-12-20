package com.digitalbalance.app.camera

/**
 * Policy-aligned age-band classification.
 * Never claims legal adulthood and never independently grants protected-app access.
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
 * Explicit runtime state of the independent Guardian PIN authorization session.
 */
enum class GuardianAuthorizationState {
    NONE,
    ACTIVE,
    EXPIRED,
    REVOKED,
    WRONG_PACKAGE
}

/**
 * Final fail-closed authorization outcome emitted by [VerificationDecisionEngine].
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
 * A. Face detection & quality ([facePresent], [faceDetectionResult], [faceQualityPassed])
 * B. Age-band classification ([ageBand], [ageConfidence], [predictedMedianAgeYears])
 * C. Presentation Attack Detection ([livenessResult], [livenessConfidence])
 * D. Independent Guardian authorization state ([guardianAuthorized], [guardianAuthorizationState], [authorizationExpiresAtMs])
 * E. Centralized policy decision ([finalDecision], [reason], [verificationDurationMs])
 */
data class VerificationResult(
    val facePresent: Boolean,
    val faceDetectionResult: String = if (facePresent) "SINGLE_FACE" else "NO_FACE",
    val ageBand: AgeBandCategory,
    val ageConfidence: Float,
    val livenessResult: PadLivenessResult,
    val livenessConfidence: Float,
    val finalDecision: FinalAccessDecision,
    val verificationDurationMs: Long,
    val reason: String = "",
    val predictedMedianAgeYears: Float? = null,
    val faceQualityPassed: Boolean = facePresent,
    val guardianAuthorized: Boolean = false,
    val guardianAuthorizationState: GuardianAuthorizationState = GuardianAuthorizationState.NONE,
    val authorizationExpiresAtMs: Long? = null
)
