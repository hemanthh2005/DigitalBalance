package com.digitalbalance.app

import com.digitalbalance.app.camera.AgeBandCategory
import com.digitalbalance.app.camera.AgeBandClassifier
import com.digitalbalance.app.camera.AgeBandOutcome
import com.digitalbalance.app.camera.AgeFrameDiagnostic
import com.digitalbalance.app.camera.AgeModelMode
import com.digitalbalance.app.camera.AgeModelOutputKind
import com.digitalbalance.app.camera.AgeModelRegistry
import com.digitalbalance.app.camera.AuthorizationMethod
import com.digitalbalance.app.camera.FaceVerificationDecisionInput
import com.digitalbalance.app.camera.FinalAccessDecision
import com.digitalbalance.app.camera.GuardianAuthorizationState
import com.digitalbalance.app.camera.GuardianPinDecisionInput
import com.digitalbalance.app.camera.GuardianPinRateLimiter
import com.digitalbalance.app.camera.PadAggregator
import com.digitalbalance.app.camera.PadLivenessResult
import com.digitalbalance.app.camera.TfliteAgeEstimator
import com.digitalbalance.app.camera.VerificationDecisionEngine
import com.digitalbalance.app.services.accessibility.AccessControlManager
import com.digitalbalance.app.services.accessibility.AccessControlState
import com.digitalbalance.app.services.accessibility.ForegroundDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class VerificationDecisionEngineTest {

    private val selfPkg = "com.digitalbalance.app"
    private val launchers = setOf("com.google.android.apps.nexuslauncher")

    // 1. Real child represented by CHILD classifier output -> CHILD_DENIED, no Guardian PIN
    @Test
    fun t01_childClassifierOutput_returnsChildDeniedWithNoPinFallback() {
        val classifier = AgeBandClassifier()
        val childWindow = classifier.evaluateWindow(listOf(9.8f, 10.2f, 10.5f, 10.1f, 10.4f))
        assertEquals(AgeBandCategory.CHILD_0_TO_14, childWindow.ageBand)

        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = childWindow.ageBand,
                ageConfidence = childWindow.confidence,
                predictedMedianAgeYears = childWindow.medianEstimatedAge,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.96f
            )
        )
        assertEquals(FinalAccessDecision.CHILD_DENIED, decision.finalDecision)
        assertFalse(decision.isAllowed)
        assertFalse(decision.allowPinFallback)
    }

    // 2. Documents that mixed child+adult outliers never allow, while misclassified consistent
    // model output (false acceptance by model_age_nonq) is an upstream age-model limitation.
    @Test
    fun t02_mixedChildOutlierFrames_preventAutoPermitted_andModelLimitationDocumented() {
        val classifier = AgeBandClassifier()
        // Mixed: one low child-range outlier + four adult-range predictions MUST stay UNCERTAIN
        val mixedOutlier = classifier.evaluateWindow(listOf(13.0f, 26.0f, 27.0f, 28.0f, 27.5f))
        assertEquals(AgeBandOutcome.UNCERTAIN, mixedOutlier.outcome)
        assertEquals(AgeBandCategory.UNCERTAIN, mixedOutlier.ageBand)

        val mixedDecision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = mixedOutlier.ageBand,
                ageConfidence = mixedOutlier.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.92f
            )
        )
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, mixedDecision.finalDecision)
        assertFalse(mixedDecision.isAllowed)

        // Contrast: majority child frames even with 1 noisy adult outlier still classify CHILD
        val majorityChild = classifier.evaluateWindow(listOf(11.0f, 12.0f, 14.0f, 15.0f, 28.0f))
        assertEquals(AgeBandCategory.CHILD_0_TO_14, majorityChild.ageBand)
    }

    // 3. PERMITTED + LIVE + current session -> automatic ALLOW_PERMITTED_FACE, no Guardian PIN
    @Test
    fun t03_permittedPlusLiveAndValidSession_autoAllowsWithoutPin() {
        val classifier = AgeBandClassifier()
        val permitted = classifier.evaluateWindow(listOf(27.0f, 28.0f, 28.5f, 27.5f, 29.0f))
        assertEquals(AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS, permitted.ageBand)

        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = permitted.ageBand,
                ageConfidence = permitted.confidence,
                predictedMedianAgeYears = permitted.medianEstimatedAge,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.94f,
                sessionIsCurrent = true,
                packageMatches = true,
                verificationDurationMs = 460L
            )
        )
        assertEquals(FinalAccessDecision.ALLOW_PERMITTED_FACE, decision.finalDecision)
        assertEquals(AuthorizationMethod.LIVE_PERMITTED_FACE_VERIFICATION, decision.authorizationMethod)
        assertTrue(decision.isAllowed)
        assertFalse(decision.allowPinFallback)

        val manager = AccessControlManager()
        val session = manager.authorizePackageFromPermittedFaceVerification(
            packageName = "com.google.android.youtube",
            verificationResult = decision,
            expectedSessionToken = 1L,
            currentSessionToken = 1L
        )
        assertNotNull(session)
        assertEquals(AuthorizationMethod.LIVE_PERMITTED_FACE_VERIFICATION, session!!.authorizationMethod)
    }

    // 4. PERMITTED + LIVE + stale session -> SESSION_INVALID_DENY (BLOCK)
    @Test
    fun t04_permittedPlusLiveButStaleSession_isBlocked() {
        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.94f,
                sessionIsCurrent = false,
                packageMatches = true
            )
        )
        assertEquals(FinalAccessDecision.SESSION_INVALID_DENY, decision.finalDecision)
        assertFalse(decision.isAllowed)
    }

    // 5. PERMITTED + PAD failure -> never auto-allows (UNCERTAIN_REQUIRE_PIN or SPOOF_DENIED)
    @Test
    fun t05_permittedWithPadFailure_neverAutoAllows() {
        val padError = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = PadLivenessResult.ERROR
            )
        )
        val padUncertain = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = PadLivenessResult.UNCERTAIN,
                livenessConfidence = 0.55f
            )
        )
        assertFalse(padError.isAllowed)
        assertFalse(padUncertain.isAllowed)
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, padError.finalDecision)
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, padUncertain.finalDecision)
    }

    // 6. UNCERTAIN age -> UNCERTAIN_REQUIRE_PIN (Guardian PIN fallback)
    @Test
    fun t06_uncertainAge_offersGuardianPinFallback() {
        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0.45f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.90f
            )
        )
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, decision.finalDecision)
        assertFalse(decision.isAllowed)
        assertTrue(decision.allowPinFallback)
    }

    // 7. No face -> Retry and Guardian PIN fallback
    @Test
    fun t07_noFace_offersRetryAndGuardianPinFallback() {
        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(facePresent = false)
        )
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, decision.finalDecision)
        assertTrue(decision.allowPinFallback)
        assertFalse(decision.isAllowed)
    }

    // 8. Poor lighting / image quality -> UNCERTAIN_REQUIRE_PIN fallback (never adult auto-allow)
    @Test
    fun t08_poorLighting_returnsUncertainFallback() {
        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = false,
                faceDetectionResult = "LOW_LIGHT_TOO_DARK",
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.91f
            )
        )
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, decision.finalDecision)
        assertFalse(decision.isAllowed)
        assertTrue(decision.allowPinFallback)
    }

    // 9. Camera initialization failure -> fallback without automatic permission
    @Test
    fun t09_cameraInitializationFailure_offersFallbackWithoutAllowing() {
        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = false,
                cameraInitFailed = true,
                cameraOrModelError = "Camera initialization failed"
            )
        )
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, decision.finalDecision)
        assertFalse(decision.isAllowed)
        assertTrue(decision.allowPinFallback)
    }

    // 10. Camera retry genuinely starts a clean new buffer analysis
    @Test
    fun t10_retryResetsAgeAndPadBuffersCleanly() {
        val pad = PadAggregator(requiredSamples = 3, timeoutMs = 1_000L)
        val age = AgeBandClassifier(requiredSamples = 5)

        // Attempt 1 fails/times out with inconclusive data
        pad.addSampleAndEvaluate(0.60f, 100L)
        val firstTimeout = pad.addSampleAndEvaluate(0.61f, 1_200L)
        assertTrue(firstTimeout.isTerminal)
        assertEquals(PadLivenessResult.UNCERTAIN, firstTimeout.status)
        age.addSampleAndEvaluate(19.0f)

        // Retry resets all buffers cleanly
        pad.reset()
        age.reset()
        assertEquals(0, age.snapshotSamples().size)

        assertFalse(pad.addSampleAndEvaluate(0.91f, 2_000L).isTerminal)
        assertFalse(pad.addSampleAndEvaluate(0.90f, 2_120L).isTerminal)
        val retryPass = pad.addSampleAndEvaluate(0.92f, 2_240L)
        assertTrue(retryPass.isTerminal)
        assertEquals(PadLivenessResult.LIVE, retryPass.status)
    }

    // 11. Old camera callback after retry -> ignored & rejected
    @Test
    fun t11_oldCameraCallbackAfterRetry_cannotAuthorize() {
        val manager = AccessControlManager()
        val oldResult = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.93f,
                sessionIsCurrent = true,
                packageMatches = true
            )
        )
        assertEquals(FinalAccessDecision.ALLOW_PERMITTED_FACE, oldResult.finalDecision)

        // Current session token advanced to 2 on Retry; old token 1 MUST be rejected
        val session = manager.authorizePackageFromPermittedFaceVerification(
            packageName = "com.google.android.youtube",
            verificationResult = oldResult,
            expectedSessionToken = 1L,
            currentSessionToken = 2L
        )
        assertNull(session)
        assertNull(manager.getAuthorizedPackage())
    }

    // 12. Confirmed CHILD result -> Guardian PIN fallback cannot open/unlock
    @Test
    fun t12_childResult_cannotBeBypassedByGuardianPinFallback() {
        val pinDecision = VerificationDecisionEngine.evaluateGuardianPinFallback(
            GuardianPinDecisionInput(
                pinVerified = true,
                priorDecision = FinalAccessDecision.CHILD_DENIED,
                sessionIsCurrent = true,
                packageMatches = true
            )
        )
        assertEquals(FinalAccessDecision.CHILD_DENIED, pinDecision.finalDecision)
        assertFalse(pinDecision.isAllowed)

        val manager = AccessControlManager()
        assertNull(
            manager.authorizePackageFromGuardianPin(
                packageName = "com.google.android.youtube",
                pinVerified = true,
                rateLimited = false,
                priorDecision = FinalAccessDecision.CHILD_DENIED
            )
        )
    }

    // 13. Confirmed spoof -> SPOOF_DENIED (BLOCK, zero auto-allow or PIN bypass)
    @Test
    fun t13_confirmedSpoof_blocksWithNoPinBypass() {
        val spoof = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                livenessConfidence = 0.89f
            )
        )
        assertEquals(FinalAccessDecision.SPOOF_DENIED, spoof.finalDecision)
        assertFalse(spoof.isAllowed)
        assertFalse(spoof.allowPinFallback)

        val manager = AccessControlManager()
        assertNull(
            manager.authorizePackageFromGuardianPin(
                packageName = "com.google.android.youtube",
                pinVerified = true,
                rateLimited = false,
                priorDecision = FinalAccessDecision.SPOOF_DENIED
            )
        )
    }

    // 14. Wrong Guardian PIN -> BLOCK and rate-limit lockout
    @Test
    fun t14_wrongGuardianPin_blocksAndTriggersRateLimiting() {
        var now = 10_000L
        val decision = VerificationDecisionEngine.evaluateGuardianPinFallback(
            GuardianPinDecisionInput(
                pinVerified = false,
                priorDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN
            )
        )
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, decision.finalDecision)
        assertFalse(decision.isAllowed)

        val limiter = GuardianPinRateLimiter(clockMs = { now })
        assertEquals(0L, limiter.recordFailure())
        assertEquals(0L, limiter.recordFailure())
        assertEquals(30L, limiter.recordFailure())
        assertTrue(limiter.isLockedOut())
    }

    // 15. Correct Guardian PIN during valid fallback session -> ALLOW_GUARDIAN_PIN
    @Test
    fun t15_correctGuardianPinDuringValidFallback_allowsBoundedSession() {
        val decision = VerificationDecisionEngine.evaluateGuardianPinFallback(
            GuardianPinDecisionInput(
                pinVerified = true,
                rateLimited = false,
                priorDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN,
                sessionIsCurrent = true,
                packageMatches = true,
                sessionTtlMs = 180_000L
            )
        )
        assertEquals(FinalAccessDecision.ALLOW_GUARDIAN_PIN, decision.finalDecision)
        assertTrue(decision.isAllowed)
        assertEquals(AuthorizationMethod.GUARDIAN_PIN_FALLBACK, decision.authorizationMethod)

        val manager = AccessControlManager()
        val session = manager.authorizePackageFromGuardianPin(
            packageName = "com.google.android.youtube",
            pinVerified = true,
            rateLimited = false,
            priorDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN
        )
        assertNotNull(session)
        assertEquals(AuthorizationMethod.GUARDIAN_PIN_FALLBACK, session!!.authorizationMethod)
    }

    // 16. Screen-off -> revokes active authorization immediately
    @Test
    fun t16_screenOff_revokesAuthorization() {
        val manager = AccessControlManager()
        manager.authorizePackageFromGuardianPin(
            packageName = "com.google.android.youtube",
            pinVerified = true,
            rateLimited = false,
            priorDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN
        )
        assertEquals("com.google.android.youtube", manager.getAuthorizedPackage())

        manager.clearAuthorization()
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)
    }

    // 17. Protected app changed mid-verification -> old result cannot authorize new app
    @Test
    fun t17_protectedAppChangedMidVerification_blocksOldResult() {
        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.91f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.94f,
                sessionIsCurrent = true,
                packageMatches = false
            )
        )
        assertEquals(FinalAccessDecision.SESSION_INVALID_DENY, decision.finalDecision)
        assertFalse(decision.isAllowed)

        val manager = AccessControlManager()
        assertNull(
            manager.authorizePackageFromPermittedFaceVerification(
                packageName = "com.android.chrome",
                verificationResult = decision,
                expectedSessionToken = 1L,
                currentSessionToken = 1L
            )
        )
    }

    // 18. Child Mode disabled or per-app protection changed -> revokes active session
    @Test
    fun t18_childModeOrAppProtectionChange_revokesActiveSession() {
        val manager = AccessControlManager()
        manager.authorizePackageFromGuardianPin(
            packageName = "com.google.android.youtube",
            pinVerified = true,
            rateLimited = false,
            priorDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN
        )
        manager.onProtectionStateChanged(
            childModeEnabled = true,
            protectedPackages = setOf("com.google.android.youtube")
        )
        assertEquals("com.google.android.youtube", manager.getAuthorizedPackage())

        // Removing protection from app revokes active session
        manager.onProtectionStateChanged(childModeEnabled = true, protectedPackages = emptySet())
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)
        assertEquals(GuardianAuthorizationState.REVOKED, manager.getAuthorizationSnapshot().state)

        // Re-authorize under active Child Mode, then disabling Child Mode also revokes active grant
        manager.onProtectionStateChanged(
            childModeEnabled = true,
            protectedPackages = setOf("com.google.android.youtube")
        )
        manager.authorizePackageFromGuardianPin(
            packageName = "com.google.android.youtube",
            pinVerified = true,
            rateLimited = false,
            priorDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN
        )
        manager.onProtectionStateChanged(childModeEnabled = false, protectedPackages = setOf("com.google.android.youtube"))
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)
        assertEquals(GuardianAuthorizationState.REVOKED, manager.getAuthorizationSnapshot().state)
    }

    // 19. UTKFace 1:1 square crop + bundled TFLite model assets & SHA-256 integrity check
    @Test
    fun t19_utkFaceSquareCropAndBundledTfliteModelsValid() {
        val crop = TfliteAgeEstimator.computeUtkFaceAlignedSquareCrop(180, 160, 320, 350, 480, 640)
        assertNotNull(crop)
        assertEquals(crop!!.width, crop.height)

        val assetsDir = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.exists() }
        val expectedAssets = listOf(
            "mobilenet_v3_small_age_band_v1.tflite",
            "model_age_nonq.tflite",
            "spoof_model_scale_2_7.tflite",
            "spoof_model_scale_4_0.tflite"
        )
        expectedAssets.forEach { name ->
            val file = File(assetsDir, name)
            assertTrue("Missing TFLite asset $name", file.exists() && file.length() > 100_000L)
            val bytes = file.inputStream().use { ByteArray(8).also { b -> it.read(b) } }
            assertEquals("TFL3", String(bytes, 4, 4, Charsets.US_ASCII))
        }

        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                var read = input.read(buf)
                while (read > 0) {
                    digest.update(buf, 0, read)
                    read = input.read(buf)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        val activeAsset = File(assetsDir, AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC.assetFileName)
        assertEquals(3_738_844L, activeAsset.length())
        assertEquals(AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC.sha256, sha256Hex(activeAsset))

        val backupAsset = File(assetsDir, AgeModelRegistry.LEGACY_UTKFACE_BACKUP_SPEC.assetFileName)
        assertEquals(4_275_500L, backupAsset.length())
        assertEquals(AgeModelRegistry.LEGACY_UTKFACE_BACKUP_SPEC.sha256, sha256Hex(backupAsset))
    }

    // 20. Calibrated MobileNetV3-Small CHILD logit -> CHILD_DENIED with NO PIN
    @Test
    fun t20_calibratedChildLogitWindow_returnsChildDeniedWithoutPin() {
        val spec = AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC
        val probs = listOf(-2.2f, -1.9f, -2.5f, -1.8f, -2.0f).map { rawLogit ->
            AgeModelRegistry.logitToCalibratedPermittedProb(rawLogit, spec)!!
        }
        assertTrue(probs.all { it <= spec.tChild })

        val classifier = AgeBandClassifier(requiredSamples = 5)
        val assessment = classifier.evaluateProbabilityWindow(probs, spec)
        assertEquals(AgeBandOutcome.CHILD, assessment.outcome)
        assertEquals(AgeBandCategory.CHILD_0_TO_14, assessment.ageBand)

        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = assessment.ageBand,
                ageConfidence = assessment.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.95f
            )
        )
        assertEquals(FinalAccessDecision.CHILD_DENIED, decision.finalDecision)
        assertFalse(decision.isAllowed)
        assertFalse(decision.allowPinFallback)
    }

    // 21. Calibrated MobileNetV3-Small PERMITTED logit + LIVE PAD -> automatic access
    @Test
    fun t21_calibratedPermittedLogitPlusLivePad_allowsAccessWithoutPin() {
        val spec = AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC
        val probs = listOf(1.6f, 1.9f, 2.1f, 1.8f, 2.0f).map { rawLogit ->
            AgeModelRegistry.logitToCalibratedPermittedProb(rawLogit, spec)!!
        }
        assertTrue(probs.all { it >= spec.tPermitted })

        val classifier = AgeBandClassifier(requiredSamples = 5)
        val assessment = classifier.evaluateProbabilityWindow(probs, spec)
        assertEquals(AgeBandOutcome.ADULT, assessment.outcome)
        assertEquals(AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS, assessment.ageBand)

        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = assessment.ageBand,
                ageConfidence = assessment.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.94f,
                sessionIsCurrent = true,
                packageMatches = true,
                verificationDurationMs = 420L
            )
        )
        assertEquals(FinalAccessDecision.ALLOW_PERMITTED_FACE, decision.finalDecision)
        assertTrue(decision.isAllowed)
        assertFalse(decision.allowPinFallback)
    }

    // 22. Calibrated borderline / mixed probability window -> UNCERTAIN_REQUIRE_PIN
    @Test
    fun t22_calibratedBorderlineOrNoisyProbabilities_requirePinFallback() {
        val spec = AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC
        val probs = listOf(0.05f, 0.25f, -0.15f, 0.30f, -0.05f).map { rawLogit ->
            AgeModelRegistry.logitToCalibratedPermittedProb(rawLogit, spec)!!
        }
        val classifier = AgeBandClassifier(requiredSamples = 5)
        val assessment = classifier.evaluateProbabilityWindow(probs, spec)
        assertEquals(AgeBandOutcome.UNCERTAIN, assessment.outcome)
        assertEquals(AgeBandCategory.UNCERTAIN, assessment.ageBand)

        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = assessment.ageBand,
                ageConfidence = assessment.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.91f
            )
        )
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, decision.finalDecision)
        assertFalse(decision.isAllowed)
        assertTrue(decision.allowPinFallback)
    }

    // 23. Age model loading failure and poor crop quality fail closed
    @Test
    fun t23_ageModelLoadingErrorAndPoorQuality_failClosed() {
        val loadErr = AgeFrameDiagnostic(
            rawOutput = null,
            calibratedPermittedProb = null,
            predictedAgeYears = null,
            modelAssetName = AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC.assetFileName,
            inputSize = 224,
            cropWidth = 0,
            cropHeight = 0,
            cropAspectRatio = 0f,
            inputMin = 0f,
            inputMax = 0f,
            meanR = 0f,
            meanG = 0f,
            meanB = 0f,
            meanLuma = 0f,
            qualityRejectionReason = "INTERPRETER_UNAVAILABLE",
            inferenceMs = 0L
        )
        assertTrue(loadErr.isModelError)

        val decision = VerificationDecisionEngine.evaluateFaceVerification(
            FaceVerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.95f,
                livenessResult = PadLivenessResult.ERROR,
                livenessConfidence = 0f,
                cameraOrModelError = loadErr.qualityRejectionReason
            )
        )
        assertEquals(FinalAccessDecision.UNCERTAIN_REQUIRE_PIN, decision.finalDecision)
        assertFalse(decision.isAllowed)

        val poorQuality = AgeFrameDiagnostic(
            rawOutput = null,
            cropWidth = 224,
            cropHeight = 224,
            cropAspectRatio = 1f,
            inputMin = 0f,
            inputMax = 0.1f,
            meanR = 0.04f,
            meanG = 0.04f,
            meanB = 0.04f,
            meanLuma = 0.04f,
            qualityRejectionReason = "LOW_LIGHT_TOO_DARK",
            inferenceMs = 1L
        )
        assertFalse(poorQuality.isModelError)
    }

    // 24. Model registry rollback configuration preserves legacy UTKFace spec cleanly
    @Test
    fun t24_ageModelRegistryRollbackSpecIntegrity() {
        val prevMode = AgeModelRegistry.activeMode
        try {
            AgeModelRegistry.activeMode = AgeModelMode.CALIBRATED_MOBILENET_V3_SMALL_V1
            val active = AgeModelRegistry.activeSpec()
            assertEquals("mobilenet_v3_small_age_band_v1.tflite", active.assetFileName)
            assertEquals(224, active.inputSize)
            assertEquals(AgeModelOutputKind.CALIBRATED_PERMITTED_LOGIT, active.outputKind)

            AgeModelRegistry.activeMode = AgeModelMode.LEGACY_UTKFACE_REGRESSION_BACKUP
            val rollback = AgeModelRegistry.activeSpec()
            assertEquals("model_age_nonq.tflite", rollback.assetFileName)
            assertEquals(200, rollback.inputSize)
            assertEquals(AgeModelOutputKind.LEGACY_SCALED_YEARS, rollback.outputKind)
            assertEquals(116.0f, rollback.legacyOutputScaleYears, 0.001f)
        } finally {
            AgeModelRegistry.activeMode = prevMode
        }
    }
}
