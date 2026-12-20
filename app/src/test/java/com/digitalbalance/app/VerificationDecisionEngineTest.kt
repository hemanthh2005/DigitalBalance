package com.digitalbalance.app

import com.digitalbalance.app.camera.AgeBandCategory
import com.digitalbalance.app.camera.AgeBandClassifier
import com.digitalbalance.app.camera.AgeBandOutcome
import com.digitalbalance.app.camera.FinalAccessDecision
import com.digitalbalance.app.camera.GuardianPinRateLimiter
import com.digitalbalance.app.camera.PadAggregator
import com.digitalbalance.app.camera.PadLivenessResult
import com.digitalbalance.app.camera.TfliteAgeEstimator
import com.digitalbalance.app.camera.VerificationDecisionEngine
import com.digitalbalance.app.camera.VerificationDecisionInput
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

class VerificationDecisionEngineTest {

    // 0. Predicted child age 5 -> CHILD_0_TO_14 -> DENY_CHILD
    @Test
    fun t00_childAged5Estimate_isClassifiedAsChildAndDenied() {
        val classifier = AgeBandClassifier()
        val assessment = classifier.evaluateWindow(listOf(4.8f, 5.1f, 5.4f, 4.9f, 5.3f))
        assertEquals(AgeBandCategory.CHILD_0_TO_14, assessment.ageBand)

        val decision = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = assessment.ageBand,
                ageConfidence = assessment.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.95f
            )
        )
        assertEquals(FinalAccessDecision.DENY_CHILD, decision.finalDecision)
    }

    // 1. Predicted child age 10 -> CHILD_0_TO_14 -> DENY_CHILD
    @Test
    fun t01_childAged10Estimate_isClassifiedAsChildAndDenied() {
        val classifier = AgeBandClassifier()
        val assessment = classifier.evaluateWindow(listOf(9.5f, 10.2f, 10.8f, 11.0f, 10.4f))
        assertEquals(AgeBandCategory.CHILD_0_TO_14, assessment.ageBand)

        val decision = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = assessment.ageBand,
                ageConfidence = assessment.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.94f,
                verificationDurationMs = 420L
            )
        )
        assertEquals(FinalAccessDecision.DENY_CHILD, decision.finalDecision)
    }

    // 2. Predicted child ages 12 and 14 -> CHILD_0_TO_14 -> DENY_CHILD
    @Test
    fun t02_childAged12And14Estimates_areClassifiedAsChildAndDenied() {
        val classifier = AgeBandClassifier()
        val age12 = classifier.evaluateWindow(listOf(11.8f, 12.1f, 12.6f, 13.0f, 12.4f))
        val age14 = classifier.evaluateWindow(listOf(13.9f, 14.1f, 14.4f, 14.8f, 14.2f))
        assertEquals(AgeBandCategory.CHILD_0_TO_14, age12.ageBand)
        assertEquals(AgeBandCategory.CHILD_0_TO_14, age14.ageBand)

        val result14 = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = age14.ageBand,
                ageConfidence = age14.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.91f
            )
        )
        assertEquals(FinalAccessDecision.DENY_CHILD, result14.finalDecision)
    }

    // 3. Real 10–14 child with upward UTKFace bias never auto-allows
    @Test
    fun t03_childWithUpwardModelDrift_neverAutoAllows() {
        val classifier = AgeBandClassifier()
        val mildDrift = classifier.evaluateWindow(listOf(16.2f, 16.8f, 17.4f, 17.1f, 17.5f))
        assertEquals(AgeBandCategory.CHILD_0_TO_14, mildDrift.ageBand)

        val strongerDrift = classifier.evaluateWindow(listOf(19.8f, 20.4f, 21.2f, 20.9f, 22.1f))
        assertEquals(AgeBandCategory.UNCERTAIN, strongerDrift.ageBand)

        val mildDecision = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = mildDrift.ageBand,
                ageConfidence = mildDrift.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.95f
            )
        )
        val strongerDecision = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = strongerDrift.ageBand,
                ageConfidence = strongerDrift.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.95f
            )
        )
        assertEquals(FinalAccessDecision.DENY_CHILD, mildDecision.finalDecision)
        assertNotEquals(FinalAccessDecision.ALLOW, strongerDecision.finalDecision)
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, strongerDecision.finalDecision)
    }

    // 4. Permitted 15+ age band + LIVE PAD + validated confidence -> ALLOW
    @Test
    fun t04_permitted15PlusWithLivePadAndConfidence_isAllowed() {
        val classifier = AgeBandClassifier()
        val adult = classifier.evaluateWindow(listOf(26.5f, 27.8f, 28.2f, 29.0f, 27.4f))
        assertEquals(AgeBandOutcome.ADULT, adult.outcome)
        assertEquals(AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS, adult.ageBand)

        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = adult.ageBand,
                ageConfidence = adult.confidence,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.89f,
                verificationDurationMs = 480L
            )
        )
        assertEquals(FinalAccessDecision.ALLOW, result.finalDecision)
        assertTrue(result.facePresent)
        assertEquals(PadLivenessResult.LIVE, result.livenessResult)
        assertEquals(480L, result.verificationDurationMs)
    }

    // 5. Printed photo spoof attempt even with permitted age band -> DENY_SPOOF
    @Test
    fun t05_printedPhotoSpoof_withPermittedAge_isDeniedAsSpoof() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.92f,
                livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                livenessConfidence = 0.88f,
                verificationDurationMs = 260L
            )
        )
        assertEquals(FinalAccessDecision.DENY_SPOOF, result.finalDecision)
    }

    // 6. Screen replay attack rejected by PadAggregator multi-frame detection
    @Test
    fun t06_screenReplayAttack_isRejectedByPadAggregatorAndDecisionEngine() {
        val pad = PadAggregator(requiredSamples = 3, timeoutMs = 4000L)
        val step1 = pad.addSampleAndEvaluate(liveScore = 0.44f, timestampMs = 100L)
        assertFalse(step1.isTerminal)
        val step2 = pad.addSampleAndEvaluate(liveScore = 0.46f, timestampMs = 200L)
        assertTrue(step2.isTerminal)
        assertEquals(PadLivenessResult.SPOOF_PRINT_OR_REPLAY, step2.status)

        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = step2.status,
                livenessConfidence = step2.confidence
            )
        )
        assertEquals(FinalAccessDecision.DENY_SPOOF, result.finalDecision)
    }

    // 7. Uncertain age -> never auto-grants access (REQUIRE_FALLBACK_PIN)
    @Test
    fun t07_uncertainAge_neverAutoAllows() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0.45f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.90f
            )
        )
        assertNotEquals(FinalAccessDecision.ALLOW, result.finalDecision)
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, result.finalDecision)
    }

    // 8. Uncertain liveness or low liveness confidence -> never auto-grants access
    @Test
    fun t08_uncertainOrLowConfidenceLiveness_neverAutoAllows() {
        val uncertain = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.88f,
                livenessResult = PadLivenessResult.UNCERTAIN,
                livenessConfidence = 0.61f
            )
        )
        val belowThreshold = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.88f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.55f
            )
        )
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, uncertain.finalDecision)
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, belowThreshold.finalDecision)
    }

    // 9. No face detected -> DENY_NO_FACE
    @Test
    fun t09_noFacePresent_isDenied() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = false,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.95f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.95f
            )
        )
        assertEquals(FinalAccessDecision.DENY_NO_FACE, result.finalDecision)
        assertFalse(result.facePresent)
    }

    // 10. Multiple ambiguous faces -> DENY_NO_FACE
    @Test
    fun t10_multipleFacesPresent_isDenied() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                multipleFaces = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.90f
            )
        )
        assertEquals(FinalAccessDecision.DENY_NO_FACE, result.finalDecision)
    }

    // 11. Child detected cannot be bypassed by strong facePresence or LIVE PAD
    @Test
    fun t11_childDetected_cannotBeOverriddenByFacePresenceOrLivePad() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                ageConfidence = 0.86f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.99f
            )
        )
        assertEquals(FinalAccessDecision.DENY_CHILD, result.finalDecision)
    }

    // 12. Camera failure, permission denial, or model unavailability -> FAIL_SAFE_DENY
    @Test
    fun t12_modelOrCameraFailure_failsSafeClosed() {
        val modelError = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = false,
                cameraOrModelError = "TFLite PAD model failed to initialize"
            )
        )
        val padError = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.95f,
                livenessResult = PadLivenessResult.ERROR,
                livenessConfidence = 0f
            )
        )
        assertEquals(FinalAccessDecision.FAIL_SAFE_DENY, modelError.finalDecision)
        assertEquals(FinalAccessDecision.FAIL_SAFE_DENY, padError.finalDecision)
    }

    // 13. PadAggregator requires multiple consistent live frames and times out conservatively
    @Test
    fun t13_padAggregator_enforcesMultiFrameLiveAndTimeoutFailClosed() {
        val pad = PadAggregator(requiredSamples = 3, timeoutMs = 1500L)
        val f1 = pad.addSampleAndEvaluate(liveScore = 0.92f, timestampMs = 100L)
        assertFalse(f1.isTerminal)
        val f2 = pad.addSampleAndEvaluate(liveScore = 0.88f, timestampMs = 220L)
        assertFalse(f2.isTerminal)
        val f3 = pad.addSampleAndEvaluate(liveScore = 0.90f, timestampMs = 340L)
        assertTrue(f3.isTerminal)
        assertEquals(PadLivenessResult.LIVE, f3.status)

        val timeoutPad = PadAggregator(requiredSamples = 3, timeoutMs = 1000L)
        timeoutPad.addSampleAndEvaluate(liveScore = 0.65f, timestampMs = 100L)
        val timedOut = timeoutPad.addSampleAndEvaluate(liveScore = 0.64f, timestampMs = 1200L)
        assertTrue(timedOut.isTerminal)
        assertEquals(PadLivenessResult.UNCERTAIN, timedOut.status)
    }

    // 14. Verify actual bundled TFLite assets exist with valid TFL3 headers
    @Test
    fun t14_bundledAgeAndPadTfliteAssetsExistWithTfl3Headers() {
        val candidateBaseDirs = listOf(
            File("src/main/assets"),
            File("app/src/main/assets")
        )
        val assetsDir = candidateBaseDirs.firstOrNull { it.exists() && it.isDirectory }
        assertTrue("Assets directory must exist for verification models", assetsDir != null)

        val expectedAssets = listOf(
            "model_age_nonq.tflite",
            "spoof_model_scale_2_7.tflite",
            "spoof_model_scale_4_0.tflite"
        )
        expectedAssets.forEach { fileName ->
            val file = File(assetsDir, fileName)
            assertTrue("Expected TFLite asset missing: ${file.path}", file.exists() && file.length() > 100_000L)
            val bytes = file.inputStream().use { input ->
                ByteArray(8).also { buf -> input.read(buf) }
            }
            val magic = String(bytes, 4, 4, Charsets.US_ASCII)
            assertEquals("Invalid TFLite FlatBuffer magic for $fileName", "TFL3", magic)
        }
    }

    // 15. Temporary single-app authorization revokes cleanly on home exit
    @Test
    fun t15_temporaryAuthorization_revokesOnExitSoNextOpenRequiresVerificationAgain() {
        var now = 2_000L
        val manager = AccessControlManager(clockMs = { now })
        val selfPkg = "com.digitalbalance.app"
        val launchers = setOf("com.google.android.apps.nexuslauncher")

        manager.authorizePackageTemporarily("com.google.android.youtube")
        now += 200L
        assertEquals(
            ForegroundDecision.ALLOW_AUTHORIZED,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
        now += 1_500L
        assertEquals(
            ForegroundDecision.ALLOW_SYSTEM_EXEMPT,
            manager.onWindowStateChanged("com.google.android.apps.nexuslauncher", selfPkg, launchers, false)
        )
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)
        assertEquals(
            ForegroundDecision.EVALUATE_PROTECTION,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
    }

    // 16. Low age confidence (below MIN_AGE_CONFIDENCE) cannot auto-allow even with LIVE PAD
    @Test
    fun t16_lowAgeConfidence_evenWithLivePad_requiresFallbackPin() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.40f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.93f
            )
        )
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, result.finalDecision)
    }

    // 17. Poor quality input (dark/washed-out/pose failure) never auto-allows
    @Test
    fun t17_poorQualityFaceInput_neverAutoAllows() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = false,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.92f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.91f
            )
        )
        assertNotEquals(FinalAccessDecision.ALLOW, result.finalDecision)
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, result.finalDecision)
        assertFalse(result.faceQualityPassed)
    }

    // 18. UTKFace square portrait alignment preserves 1:1 aspect ratio without stretching
    @Test
    fun t18_utkFaceAlignedCrop_preservesSquareAspectRatioWithinBounds() {
        val crop = TfliteAgeEstimator.computeUtkFaceAlignedSquareCrop(
            boxLeft = 180,
            boxTop = 160,
            boxRight = 320,
            boxBottom = 350,
            imageWidth = 480,
            imageHeight = 640
        )
        assertNotNull(crop)
        val nonNullCrop = crop!!
        assertEquals(nonNullCrop.width, nonNullCrop.height)
        assertTrue(nonNullCrop.left >= 0 && nonNullCrop.top >= 0)
        assertTrue(nonNullCrop.right <= 480 && nonNullCrop.bottom <= 640)
    }

    // 19. Guardian PIN brute-force rate limiter locks repeated wrong attempts and resets on success
    @Test
    fun t19_guardianPinRateLimiter_locksOutAfterRepeatedFailuresAndResets() {
        var now = 10_000L
        val limiter = GuardianPinRateLimiter(clockMs = { now })

        assertEquals(0L, limiter.recordFailure())
        assertEquals(0L, limiter.recordFailure())
        assertFalse(limiter.isLockedOut())

        val firstLock = limiter.recordFailure()
        assertEquals(30L, firstLock)
        assertTrue(limiter.isLockedOut())

        now += 30_001L
        assertFalse(limiter.isLockedOut())

        limiter.recordSuccess()
        assertEquals(0, limiter.getFailedAttemptCount())
        assertEquals(0L, limiter.getRemainingLockoutSeconds())
    }
}
