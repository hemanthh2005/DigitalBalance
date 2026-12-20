package com.digitalbalance.app.camera

/**
 * Input for automated Face + PAD + Age-Band verification path.
 */
data class FaceVerificationDecisionInput(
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
    val sessionIsCurrent: Boolean = true,
    val packageMatches: Boolean = true,
    val verificationDurationMs: Long = 0L,
    val cameraPermissionDenied: Boolean = false,
    val cameraInitFailed: Boolean = false,
    val cameraOrModelError: String? = null
)

/**
 * Input for independent Guardian PIN fallback authorization path.
 */
data class GuardianPinDecisionInput(
    val pinVerified: Boolean,
    val rateLimited: Boolean = false,
    val priorDecision: FinalAccessDecision? = null,
    val sessionIsCurrent: Boolean = true,
    val packageMatches: Boolean = true,
    val sessionTtlMs: Long = 180_000L,
    val evaluatedAtMs: Long = System.currentTimeMillis(),
    val lastMlResult: VerificationResult? = null
)

/**
 * Centralized Child Safety Decision Engine enforcing TWO clean, mutually exclusive access routes:
 *
 * 1. [evaluateFaceVerification]:
 *    - Stale session token or package mismatch -> [FinalAccessDecision.SESSION_INVALID_DENY]
 *    - Confirmed PAD spoof -> [FinalAccessDecision.SPOOF_DENIED] (blocked, zero PIN bypass)
 *    - Confirmed CHILD (0–14) -> [FinalAccessDecision.CHILD_DENIED] (blocked, zero Guardian PIN exposure)
 *    - Inconclusive / poor quality / no face / multiple faces / camera or model fail / uncertain age or PAD ->
 *      [FinalAccessDecision.UNCERTAIN_REQUIRE_PIN] (blocked, offers Retry + Guardian PIN fallback)
 *    - Single quality face + PAD LIVE (>= [MIN_LIVE_CONFIDENCE]) + confident PERMITTED 15+ (>= [MIN_AGE_CONFIDENCE]) +
 *      current session & matching package -> [FinalAccessDecision.ALLOW_PERMITTED_FACE] (automatic unlock, no PIN!)
 *
 * 2. [evaluateGuardianPinFallback]:
 *    - Strictly forbidden if [priorDecision] is [FinalAccessDecision.CHILD_DENIED] or [FinalAccessDecision.SPOOF_DENIED].
 *    - Succeeds ONLY when `pinVerified && !rateLimited && sessionIsCurrent && packageMatches`, returning
 *      [FinalAccessDecision.ALLOW_GUARDIAN_PIN].
 */
object VerificationDecisionEngine {

    const val MIN_LIVE_CONFIDENCE = 0.72f
    const val MIN_AGE_CONFIDENCE = 0.65f

    fun evaluateFaceVerification(input: FaceVerificationDecisionInput): VerificationResult {
        val safeAgeConf = input.ageConfidence.coerceIn(0f, 1f)
        val safeLiveConf = input.livenessConfidence.coerceIn(0f, 1f)

        val resolvedFaceResult = when {
            input.cameraPermissionDenied -> "CAMERA_PERMISSION_DENIED"
            input.cameraInitFailed -> "CAMERA_INIT_FAILED"
            !input.cameraOrModelError.isNullOrBlank() -> "MODEL_OR_CAMERA_ERROR"
            input.multipleFaces -> "MULTIPLE_FACES"
            !input.facePresent -> "NO_FACE"
            !input.faceQualitySuitable -> input.faceDetectionResult
            else -> input.faceDetectionResult
        }

        // 0. Session token & target package must match current restriction session
        if (!input.sessionIsCurrent || !input.packageMatches) {
            return VerificationResult(
                facePresent = input.facePresent,
                faceDetectionResult = resolvedFaceResult,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0f,
                livenessResult = input.livenessResult,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.SESSION_INVALID_DENY,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = input.verificationDurationMs,
                reason = if (!input.packageMatches) {
                    "Verification package does not match foreground target app."
                } else {
                    "Stale verification session ignored."
                },
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = false,
                sessionIsCurrent = input.sessionIsCurrent,
                packageMatches = input.packageMatches,
                authorizationState = if (!input.packageMatches) GuardianAuthorizationState.WRONG_PACKAGE else GuardianAuthorizationState.REVOKED
            )
        }

        // 1. Confirmed presentation attack always denies with zero PIN bypass
        if (input.livenessResult == PadLivenessResult.SPOOF_PRINT_OR_REPLAY) {
            return VerificationResult(
                facePresent = input.facePresent,
                faceDetectionResult = resolvedFaceResult,
                ageBand = input.ageBand,
                ageConfidence = safeAgeConf,
                livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.SPOOF_DENIED,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Confirmed presentation attack (photo or screen replay); access blocked.",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        // 2. Confirmed child (0–14) always denies cleanly with zero PIN UI exposure
        // (Cannot be overridden by LIVE PAD or face presence.)
        if (input.facePresent && !input.multipleFaces && input.ageBand == AgeBandCategory.CHILD_0_TO_14) {
            return VerificationResult(
                facePresent = true,
                faceDetectionResult = resolvedFaceResult,
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                ageConfidence = safeAgeConf,
                livenessResult = input.livenessResult,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.CHILD_DENIED,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Child age band (0-14) detected; protected application remains blocked.",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        // 3. Camera permission/init errors, model/PAD exceptions -> inconclusive fallback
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
                finalDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = input.verificationDurationMs,
                reason = input.cameraOrModelError ?: when {
                    input.cameraPermissionDenied -> "Camera permission unavailable; Guardian PIN fallback required."
                    input.cameraInitFailed -> "Camera initialization failed; Guardian PIN fallback required."
                    else -> "Verification model error; Guardian PIN fallback required."
                },
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = false,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        // 4. No face or multiple faces -> inconclusive fallback
        if (!input.facePresent || input.multipleFaces) {
            return VerificationResult(
                facePresent = false,
                faceDetectionResult = resolvedFaceResult,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0f,
                livenessResult = PadLivenessResult.UNCERTAIN,
                livenessConfidence = safeLiveConf,
                finalDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = input.verificationDurationMs,
                reason = if (input.multipleFaces) {
                    "Multiple faces detected. Retry or use Guardian PIN fallback."
                } else {
                    "No single clear face detected. Retry or use Guardian PIN fallback."
                },
                predictedMedianAgeYears = null,
                faceQualityPassed = false,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        // 5. Poor face quality or unconfirmed PAD -> inconclusive fallback (never auto-allow)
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
                finalDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = input.verificationDurationMs,
                reason = when {
                    !input.faceQualitySuitable -> "Poor lighting or face framing. Retry or use Guardian PIN fallback."
                    input.livenessResult != PadLivenessResult.LIVE -> "Live presence inconclusive. Retry or use Guardian PIN fallback."
                    else -> "Liveness confidence insufficient. Retry or use Guardian PIN fallback."
                },
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = input.faceQualitySuitable,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        // 6. Uncertain age band or low age confidence -> inconclusive fallback (never auto-allow)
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
                finalDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = input.verificationDurationMs,
                reason = "Age band uncertain. Retry or use Guardian PIN fallback.",
                predictedMedianAgeYears = input.predictedMedianAgeYears,
                faceQualityPassed = true,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        // 7. PERMITTED 15+ + LIVE PAD + quality single face + valid session -> automatic unlock without PIN
        return VerificationResult(
            facePresent = true,
            faceDetectionResult = resolvedFaceResult,
            ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
            ageConfidence = safeAgeConf,
            livenessResult = PadLivenessResult.LIVE,
            livenessConfidence = safeLiveConf,
            finalDecision = FinalAccessDecision.ALLOW_PERMITTED_FACE,
            authorizationMethod = AuthorizationMethod.LIVE_PERMITTED_FACE_VERIFICATION,
            verificationDurationMs = input.verificationDurationMs,
            reason = "Live person verified within 15+ permitted age band; automatic authorization granted.",
            predictedMedianAgeYears = input.predictedMedianAgeYears,
            faceQualityPassed = true,
            authorizationState = GuardianAuthorizationState.ACTIVE
        )
    }

    fun evaluateGuardianPinFallback(input: GuardianPinDecisionInput): VerificationResult {
        val last = input.lastMlResult
        if (!input.sessionIsCurrent || !input.packageMatches) {
            return VerificationResult(
                facePresent = last?.facePresent ?: false,
                faceDetectionResult = last?.faceDetectionResult ?: "PIN_SESSION_INVALID",
                ageBand = last?.ageBand ?: AgeBandCategory.UNCERTAIN,
                ageConfidence = last?.ageConfidence ?: 0f,
                livenessResult = last?.livenessResult ?: PadLivenessResult.UNCERTAIN,
                livenessConfidence = last?.livenessConfidence ?: 0f,
                finalDecision = FinalAccessDecision.SESSION_INVALID_DENY,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = 0L,
                reason = "Stale session or package switch rejected before Guardian PIN authorization.",
                sessionIsCurrent = input.sessionIsCurrent,
                packageMatches = input.packageMatches,
                authorizationState = GuardianAuthorizationState.REVOKED
            )
        }

        if (input.priorDecision == FinalAccessDecision.CHILD_DENIED) {
            return VerificationResult(
                facePresent = true,
                faceDetectionResult = last?.faceDetectionResult ?: "SINGLE_QUALITY_FACE",
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                ageConfidence = last?.ageConfidence ?: 0f,
                livenessResult = last?.livenessResult ?: PadLivenessResult.UNCERTAIN,
                livenessConfidence = last?.livenessConfidence ?: 0f,
                finalDecision = FinalAccessDecision.CHILD_DENIED,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = 0L,
                reason = "Confirmed child restriction cannot be bypassed via fallback PIN.",
                predictedMedianAgeYears = last?.predictedMedianAgeYears,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        if (input.priorDecision == FinalAccessDecision.SPOOF_DENIED) {
            return VerificationResult(
                facePresent = last?.facePresent ?: false,
                faceDetectionResult = last?.faceDetectionResult ?: "SPOOF",
                ageBand = last?.ageBand ?: AgeBandCategory.UNCERTAIN,
                ageConfidence = last?.ageConfidence ?: 0f,
                livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                livenessConfidence = last?.livenessConfidence ?: 0f,
                finalDecision = FinalAccessDecision.SPOOF_DENIED,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = 0L,
                reason = "Confirmed spoof attempt cannot be bypassed via fallback PIN.",
                predictedMedianAgeYears = last?.predictedMedianAgeYears,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        if (input.rateLimited || !input.pinVerified) {
            return VerificationResult(
                facePresent = last?.facePresent ?: false,
                faceDetectionResult = last?.faceDetectionResult ?: "PIN_FAILED",
                ageBand = last?.ageBand ?: AgeBandCategory.UNCERTAIN,
                ageConfidence = last?.ageConfidence ?: 0f,
                livenessResult = last?.livenessResult ?: PadLivenessResult.UNCERTAIN,
                livenessConfidence = last?.livenessConfidence ?: 0f,
                finalDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN,
                authorizationMethod = AuthorizationMethod.NONE,
                verificationDurationMs = 0L,
                reason = if (input.rateLimited) {
                    "Guardian PIN rate-limited after repeated incorrect attempts."
                } else {
                    "Incorrect or unverified Guardian PIN."
                },
                predictedMedianAgeYears = last?.predictedMedianAgeYears,
                authorizationState = GuardianAuthorizationState.NONE
            )
        }

        return VerificationResult(
            facePresent = last?.facePresent ?: false,
            faceDetectionResult = last?.faceDetectionResult ?: "GUARDIAN_PIN",
            ageBand = last?.ageBand ?: AgeBandCategory.UNCERTAIN,
            ageConfidence = last?.ageConfidence ?: 0f,
            livenessResult = last?.livenessResult ?: PadLivenessResult.UNCERTAIN,
            livenessConfidence = last?.livenessConfidence ?: 0f,
            finalDecision = FinalAccessDecision.ALLOW_GUARDIAN_PIN,
            authorizationMethod = AuthorizationMethod.GUARDIAN_PIN_FALLBACK,
            verificationDurationMs = 0L,
            reason = "Guardian PIN verified during fallback session.",
            predictedMedianAgeYears = last?.predictedMedianAgeYears,
            authorizationState = GuardianAuthorizationState.ACTIVE,
            authorizationExpiresAtMs = input.evaluatedAtMs + input.sessionTtlMs
        )
    }
}
