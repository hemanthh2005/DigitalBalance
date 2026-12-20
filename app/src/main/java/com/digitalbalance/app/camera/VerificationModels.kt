package com.digitalbalance.app.camera

/**
 * Policy-aligned age-band classification.
 * Never claims legal adulthood: distinguishes protected children (0–14) from
 * the 15+ permitted age band or an uncertain state.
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
 * Method by which a temporary protected-app authorization session was granted.
 */
enum class AuthorizationMethod {
    NONE,
    LIVE_PERMITTED_FACE_VERIFICATION,
    GUARDIAN_PIN_FALLBACK
}

/**
 * Explicit runtime state of the temporary protected-app authorization session.
 */
enum class GuardianAuthorizationState {
    NONE,
    ACTIVE,
    EXPIRED,
    REVOKED,
    WRONG_PACKAGE
}

/**
 * Mutually exclusive access-control decisions emitted by [VerificationDecisionEngine].
 */
enum class FinalAccessDecision {
    /** Confident single-face LIVE PAD + 15+ PERMITTED age band in valid session -> auto-allow without PIN. */
    ALLOW_PERMITTED_FACE,

    /** Valid Guardian PIN fallback for an inconclusive/uncertain session -> allow bounded session. */
    ALLOW_GUARDIAN_PIN,

    /** Confident CHILD (0–14) detected -> hard block, zero Guardian PIN exposure. */
    CHILD_DENIED,

    /** Presentation attack detected -> hard block, zero PIN bypass. */
    SPOOF_DENIED,

    /** Inconclusive verification (no face, poor quality/lighting, camera fail, uncertain age/PAD, timeout) -> offer Retry + Guardian PIN fallback. */
    UNCERTAIN_REQUIRE_PIN,

    /** Stale verification token or target package mismatch -> remain blocked. */
    SESSION_INVALID_DENY
}

/**
 * Explicit separated output model decoupling:
 * A. Face detection & framing/lighting quality
 * B. Presentation Attack Detection (PAD)
 * C. Age-band classification
 * D. Verification session & authorization state
 * E. Final access-control decision & privacy-preserving reason
 */
data class VerificationResult(
    val facePresent: Boolean,
    val faceDetectionResult: String = if (facePresent) "SINGLE_FACE" else "NO_FACE",
    val ageBand: AgeBandCategory,
    val ageConfidence: Float,
    val livenessResult: PadLivenessResult,
    val livenessConfidence: Float,
    val finalDecision: FinalAccessDecision,
    val authorizationMethod: AuthorizationMethod = AuthorizationMethod.NONE,
    val verificationDurationMs: Long,
    val reason: String = "",
    val predictedMedianAgeYears: Float? = null,
    val faceQualityPassed: Boolean = facePresent,
    val sessionIsCurrent: Boolean = true,
    val packageMatches: Boolean = true,
    val authorizationState: GuardianAuthorizationState = GuardianAuthorizationState.NONE,
    val authorizationExpiresAtMs: Long? = null
) {
    val isAllowed: Boolean
        get() = finalDecision == FinalAccessDecision.ALLOW_PERMITTED_FACE ||
            finalDecision == FinalAccessDecision.ALLOW_GUARDIAN_PIN

    val allowPinFallback: Boolean
        get() = finalDecision == FinalAccessDecision.UNCERTAIN_REQUIRE_PIN
}
