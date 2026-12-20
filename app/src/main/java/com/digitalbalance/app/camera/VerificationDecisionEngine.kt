package com.digitalbalance.app.camera

/**
 * Input snapshot passed to [VerificationDecisionEngine.evaluate].
 * Strictly decouples camera/ML observations from independent Guardian PIN authorization.
 */
data class VerificationDecisionInput(
    val facePresent: Boolean,
    val multipleFaces: Boolean = false,
    val faceQualitySuitable: Boolean = facePresent,
    val faceDetectionResult: String = when {
        multipleFaces -> "MULTIPLE_FACES"
        !facePresent -> "NO_FACE"
        !faceQualitySuitable -> "POOR_QUALITY"
        else -> "SINGLE_QUALITY_FACE"
    },
    val ageBand: AgeBandCategory = AgeBandCategory.UNCERTAIN,
    val ageConfidence: Float = 0f,
    val predictedMedianAgeYears: Float? = null,
    val livenessResult: PadLivenessResult = PadLivenessResult.UNCERTAIN,
    val livenessConfidence: Float = 0f,
    val guardianAuthorized: Boolean = false,
    val guardianAuthorizationState: GuardianAuthorizationState = if (guardianAuthorized) {
        GuardianAuthorizationState.ACTIVE
    } else {
        GuardianAuthorizationState.NONE
    },
    val authorizationExpiresAtMs: Long? = null,
    val evaluatedAtMs: Long = System.currentTimeMillis(),
    val verificationDurationMs: Long = 0L,
    val cameraPermissionDenied: Boolean = false,
    val cameraInitFailed: Boolean = false,
    val cameraOrModelError: String? = null
)

/**
 * Centralized Guardian-Controlled Access Decision Engine.
 *
 * Security Invariants (NEVER bypassed):
 * - WHEN CHILD PROTECTION MODE IS ENABLED AND AN APP IS PROTECTED, ACCESS MUST REMAIN BLOCKED
 *   UNTIL VALID, NON-EXPIRED, PACKAGE-SCOPED GUARDIAN AUTHORIZATION EXISTS.
 * - Face detection, PAD liveness, and UTKFace age estimation are supplementary safety signals
 *   ONLY — no face-age prediction (even PERMITTED 15+ with high confidence + LIVE PAD) can ever
 *   independently emit [FinalAccessDecision.ALLOW].
 * - [FinalAccessDecision.ALLOW] is emitted ONLY when `guardianAuthorized == true`,
 *   `guardianAuthorizationState == GuardianAuthorizationState.ACTIVE`, and session expiry has
 *   not elapsed.
 */
object VerificationDecisionEngine {

    const val MIN_LIVE_CONFIDENCE = 0.72f
    const val MIN_AGE_CONFIDENCE = 0.65f

    fun evaluate(input: VerificationDecisionInput): VerificationResult {
        val safeAgeConf = input.ageConfidence.coerceIn(0f, 1f)
        val safeLiveConf = input.livenessConfidence.coerceIn(0f, 1f)

        val resolvedFaceResult = when {
            input.cameraPermissionDenied -> "CAMERA_PERMISSION_DENIED"
            input.cameraInitFailed -> "CAMERA_INIT_FAILED"
            !input.cameraOrModelError.isNullOrBlank() -> "MODEL_OR_CAMERA_ERROR"
            input.multipleFaces -> "MULTIPLE_FACES"
            !input.facePresent -> "NO_FACE"
            !input.faceQualitySuitable -> "POOR_QUALITY"
            else -> input.faceDetectionResult
        }

        // Independent Guardian Authorization gate checked first against active, unexpired session
        if (input.guardianAuthorized) {
            val expiredByClock = input.authorizationExpiresAtMs != null &&
                input.evaluatedAtMs >= input.authorizationExpiresAtMs

            if (expiredByClock || input.guardianAuthorizationState == GuardianAuthorizationState.EXPIRED) {
                return VerificationResult(
                    facePresent = input.facePresent,
                    faceDetectionResult = resolvedFaceResult,
                    ageBand = input.ageBand,
                    ageConfidence = safeAgeConf,
                    livenessResult = input.livenessResult,
                    livenessConfidence = safeLiveConf,
                    finalDecision = FinalAccessDecision.REQUIRE_FALLBACK_PIN,
                    verificationDurationMs = input.verificationDurationMs,
                    reason = "Guardian authorization session expired; re-authorization required.",
                    predictedMedianAgeYears = input.predictedMedianAgeYears,
                    faceQualityPassed = input.faceQualitySuitable,
                    guardianAuthorized = false,
                    guardianAuthorizationState = GuardianAuthorizationState.EXPIRED,
                    authorizationExpiresAtMs = input.authorizationExpiresAtMs
                )
            }

            if (input.guardianAuthorizationState == GuardianAuthorizationState.WRONG_PACKAGE ||
                input.guardianAuthorizationState == GuardianAuthorizationState.REVOKED ||
                input.guardianAuthorizationState == GuardianAuthorizationState.NONE
            ) {
                return VerificationResult(
                    facePresent = input.facePresent,
                    faceDetectionResult = resolvedFaceResult,
                    ageBand = input.ageBand,
                    ageConfidence = safeAgeConf,
                    livenessResult = input.livenessResult,
                    livenessConfidence = safeLiveConf,
                    finalDecision = FinalAccessDecision.REQUIRE_FALLBACK_PIN,
                    verificationDurationMs = input.verificationDurationMs,
                    reason = "Guardian authorization invalid or scoped to another session (${input.guardianAuthorizationState}).",
                    predictedMedianAgeYears = input.predictedMedianAgeYears,
                    faceQualityPassed = input.faceQualitySuitable,
                    guardianAuthorized = false,
                    guardianAuthorizationState = input.guardianAuthorizationState,
                    authorizationExpiresAtMs = null
                )
            }

            // Explicit valid Guardian authorization (independent of camera/face-age outcome)
            return VerificationResult(
                facePresent = input.facePresent,
                faceDetectionResult = resolvedFaceResult,
                ageBand = input.ageBand,
                ageConfidence = safeAgeConf,
                livenessResult = input.livenessResult,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.ALLOW,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Valid guardian authorization active for session.",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable,
                guardianAuthorized = true,
                guardianAuthorizationState = GuardianAuthorizationState.ACTIVE,
                authorizationExpiresAtMs = input.authorizationExpiresAtMs
            )
        }

        // From here onward: NO valid Guardian authorization exists -> NEVER emit ALLOW.

        // 1. Fail-closed on camera permission denied, init failure, model or PAD exceptions
        if (input.cameraPermissionDenied ||
            input.cameraInitFailed ||
            !input.cameraOrModelError.isNullOrBlank() ||
            input.livenessResult == PadLivenessResult.ERROR
        ) {
            return VerificationResult(
                facePresent = input.facePresent,
                faceDetectionResult = resolvedFaceResult,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0f,
                livenessResult = PadLivenessResult.ERROR,
                livenessConfidence = 0f,
                finalDecision = FinalAccessDecision.FAIL_SAFE_DENY,
                verificationDurationMs = input.verificationDurationMs,
                reason = input.cameraOrModelError ?: when {
                    input.cameraPermissionDenied -> "Camera permission denied; Guardian PIN required."
                    input.cameraInitFailed -> "Camera initialization failed; Guardian PIN required."
                    else -> "Verification engine error; Guardian PIN required."
                },
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = false,
                guardianAuthorized = false,
                guardianAuthorizationState = input.guardianAuthorizationState,
                authorizationExpiresAtMs = null
            )
        }

        // 2. Spoof / presentation attack always blocks
        if (input.livenessResult == PadLivenessResult.SPOOF_PRINT_OR_REPLAY) {
            return VerificationResult(
                facePresent = input.facePresent,
                faceDetectionResult = resolvedFaceResult,
                ageBand = input.ageBand,
                ageConfidence = safeAgeConf,
                livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.DENY_SPOOF,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Presentation attack suspected (photo or screen replay); access blocked.",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable,
                guardianAuthorized = false,
                guardianAuthorizationState = input.guardianAuthorizationState,
                authorizationExpiresAtMs = null
            )
        }

        // 3. No face or multiple faces always blocks
        if (!input.facePresent || input.multipleFaces) {
            return VerificationResult(
                facePresent = false,
                faceDetectionResult = resolvedFaceResult,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0f,
                livenessResult = PadLivenessResult.UNCERTAIN,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.DENY_NO_FACE,
                verificationDurationMs = input.verificationDurationMs,
                reason = if (input.multipleFaces) {
                    "Multiple faces detected; access blocked."
                } else {
                    "No single clear face detected; Guardian PIN required."
                },
                predictedMedianAgeYears = null,
                faceQualityPassed = false,
                guardianAuthorized = false,
                guardianAuthorizationState = input.guardianAuthorizationState,
                authorizationExpiresAtMs = null
            )
        }

        // 4. Child detected (0–14) always blocks (never overridden by liveness or face presence)
        if (input.ageBand == AgeBandCategory.CHILD_0_TO_14) {
            return VerificationResult(
                facePresent = true,
                faceDetectionResult = resolvedFaceResult,
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                ageConfidence = safeAgeConf,
                livenessResult = input.livenessResult,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.DENY_CHILD,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Child age band (0-14) detected; protected application remains blocked.",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable,
                guardianAuthorized = false,
                guardianAuthorizationState = input.guardianAuthorizationState,
                authorizationExpiresAtMs = null
            )
        }

        // 5. Poor face quality, uncertain liveness, or low PAD confidence -> block & require Guardian PIN
        if (!input.faceQualitySuitable ||
            input.livenessResult != PadLivenessResult.LIVE ||
            safeLiveConf < MIN_LIVE_CONFIDENCE
        ) {
            return VerificationResult(
                facePresent = true,
                faceDetectionResult = resolvedFaceResult,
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
                    !input.faceQualitySuitable -> "Poor face framing or image quality; Guardian PIN required."
                    input.livenessResult != PadLivenessResult.LIVE -> "Live presence unconfirmed; Guardian PIN required."
                    else -> "Liveness confidence below threshold; Guardian PIN required."
                },
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable,
                guardianAuthorized = false,
                guardianAuthorizationState = input.guardianAuthorizationState,
                authorizationExpiresAtMs = null
            )
        }

        // 6. Uncertain age band or low age confidence -> block & require Guardian PIN
        if (input.ageBand != AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS ||
            safeAgeConf < MIN_AGE_CONFIDENCE
        ) {
            return VerificationResult(
                facePresent = true,
                faceDetectionResult = resolvedFaceResult,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = safeAgeConf,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.REQUIRE_FALLBACK_PIN,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Age band uncertain; Guardian PIN authorization required.",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = true,
                guardianAuthorized = false,
                guardianAuthorizationState = input.guardianAuthorizationState,
                authorizationExpiresAtMs = null
            )
        }

        // 7. CRITICAL SECURITY INVARIANT:
        // Even with PERMITTED_AGE_BAND_15_PLUS + LIVE PAD + high confidence,
        // face/age estimation MUST NEVER automatically unlock a protected application.
        return VerificationResult(
            facePresent = true,
            faceDetectionResult = resolvedFaceResult,
            ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
            ageConfidence = safeAgeConf,
            livenessResult = PadLivenessResult.LIVE,
            livenessConfidence = safeLiveConf,
            finalDecision = FinalAccessDecision.REQUIRE_FALLBACK_PIN,
            verificationDurationMs = input.verificationDurationMs,
            reason = "Permitted age-band check passed; Guardian PIN authorization still required before unlocking.",
            predictedMedianAgeYears = input.predictedMedianAgeYears,
            faceQualityPassed = true,
            guardianAuthorized = false,
            guardianAuthorizationState = input.guardianAuthorizationState,
            authorizationExpiresAtMs = null
        )
    }
}
