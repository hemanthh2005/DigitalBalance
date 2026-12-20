package com.digitalbalance.app

import com.digitalbalance.app.camera.AgeBandCategory
import com.digitalbalance.app.camera.AgeBandClassifier
import com.digitalbalance.app.camera.FinalAccessDecision
import com.digitalbalance.app.camera.GuardianAuthorizationState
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

    private val selfPkg = "com.digitalbalance.app"
    private val launchers = setOf("com.google.android.apps.nexuslauncher")

    // 1. Child + live face -> BLOCK (DENY_CHILD, even with LIVE PAD)
    @Test
    fun t01_childPlusLiveFace_alwaysBlocks() {
        val classifier = AgeBandClassifier()
        val childWindow = classifier.evaluateWindow(listOf(9.8f, 10.1f, 10.6f, 10.4f, 10.0f))
        assertEquals(AgeBandCategory.CHILD_0_TO_14, childWindow.ageBand)

        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = childWindow.ageBand,
                ageConfidence = childWindow.confidence,
                predictedMedianAgeYears = childWindow.medianEstimatedAge,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.98f,
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.DENY_CHILD, result.finalDecision)
        assertFalse(result.guardianAuthorized)
    }

    // 2. Child + spoof -> BLOCK (DENY_SPOOF)
    @Test
    fun t02_childPlusSpoof_alwaysBlocks() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.CHILD_0_TO_14,
                ageConfidence = 0.85f,
                livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                livenessConfidence = 0.91f,
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.DENY_SPOOF, result.finalDecision)
        assertFalse(result.guardianAuthorized)
    }

    // 3. PERMITTED + live face + NO guardian authorization -> DO NOT AUTO-UNLOCK (REQUIRE_FALLBACK_PIN)
    // Proves that even a wrong adult prediction for a child cannot unlock a protected app.
    @Test
    fun t03_permittedPlusLiveFace_withoutGuardianAuthorization_doesNotAutoUnlock() {
        val classifier = AgeBandClassifier()
        val adultLikeOutput = classifier.evaluateWindow(listOf(27.5f, 28.0f, 28.4f, 29.1f, 27.8f))
        assertEquals(AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS, adultLikeOutput.ageBand)

        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = true,
                ageBand = adultLikeOutput.ageBand,
                ageConfidence = adultLikeOutput.confidence,
                predictedMedianAgeYears = adultLikeOutput.medianEstimatedAge,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.96f,
                guardianAuthorized = false,
                guardianAuthorizationState = GuardianAuthorizationState.NONE
            )
        )
        assertNotEquals(FinalAccessDecision.ALLOW, result.finalDecision)
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, result.finalDecision)
        assertFalse(result.guardianAuthorized)
    }

    // 4. UNCERTAIN + live face -> BLOCK and offer Guardian authorization
    @Test
    fun t04_uncertainAgePlusLiveFace_blocksAndRequiresGuardianPin() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.UNCERTAIN,
                ageConfidence = 0.45f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.92f,
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, result.finalDecision)
        assertFalse(result.guardianAuthorized)
    }

    // 5. No face -> BLOCK
    @Test
    fun t05_noFace_blocks() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = false,
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.DENY_NO_FACE, result.finalDecision)
        assertEquals("NO_FACE", result.faceDetectionResult)
    }

    // 6. Multiple faces -> BLOCK
    @Test
    fun t06_multipleFaces_blocks() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                multipleFaces = true,
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.DENY_NO_FACE, result.finalDecision)
        assertEquals("MULTIPLE_FACES", result.faceDetectionResult)
    }

    // 7. Poor image quality -> BLOCK (never auto-allow)
    @Test
    fun t07_poorImageQuality_blocks() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                faceQualitySuitable = false,
                faceDetectionResult = "LOW_LIGHT_TOO_DARK",
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.92f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.90f,
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, result.finalDecision)
        assertFalse(result.faceQualityPassed)
    }

    // 8. Camera permission failure -> FAIL_SAFE_DENY
    @Test
    fun t08_cameraPermissionFailure_failsClosed() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = false,
                cameraPermissionDenied = true,
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.FAIL_SAFE_DENY, result.finalDecision)
        assertEquals("CAMERA_PERMISSION_DENIED", result.faceDetectionResult)
    }

    // 9. Model inference exception -> FAIL_SAFE_DENY
    @Test
    fun t09_modelInferenceException_failsClosed() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                cameraOrModelError = "TFLite age inference exception",
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.FAIL_SAFE_DENY, result.finalDecision)
    }

    // 10. PAD exception -> FAIL_SAFE_DENY
    @Test
    fun t10_padException_failsClosed() {
        val result = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                livenessResult = PadLivenessResult.ERROR,
                guardianAuthorized = false
            )
        )
        assertEquals(FinalAccessDecision.FAIL_SAFE_DENY, result.finalDecision)
    }

    // 11. Correct Guardian PIN -> ALLOW for bounded session independent of face-age classification
    @Test
    fun t11_correctGuardianPin_grantsBoundedSessionIndependentOfAgeModel() {
        var now = 10_000L
        val manager = AccessControlManager(clockMs = { now }, defaultSessionTtlMs = 120_000L)
        val session = manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)
        assertNotNull(session)

        val decision = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = false,
                ageBand = AgeBandCategory.UNCERTAIN,
                livenessResult = PadLivenessResult.UNCERTAIN,
                guardianAuthorized = true,
                guardianAuthorizationState = manager.getAuthorizationSnapshot("com.google.android.youtube").state,
                authorizationExpiresAtMs = session!!.expiresAtMs,
                evaluatedAtMs = now
            )
        )
        assertEquals(FinalAccessDecision.ALLOW, decision.finalDecision)
        assertTrue(decision.guardianAuthorized)
        assertEquals(GuardianAuthorizationState.ACTIVE, decision.guardianAuthorizationState)
    }

    // 12. Incorrect Guardian PIN -> denied + rate limiter cooldown enforced
    @Test
    fun t12_incorrectGuardianPin_deniesAccessAndTriggersRateLimiter() {
        var now = 5_000L
        val manager = AccessControlManager(clockMs = { now })
        val deniedSession = manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = false)
        assertNull(deniedSession)
        assertNull(manager.getAuthorizedPackage())

        val limiter = GuardianPinRateLimiter(clockMs = { now })
        assertEquals(0L, limiter.recordFailure())
        assertEquals(0L, limiter.recordFailure())
        assertEquals(30L, limiter.recordFailure())
        assertTrue(limiter.isLockedOut())
    }

    // 13. Expired guardian authorization -> rejected & re-blocked
    @Test
    fun t13_expiredGuardianAuthorization_isRevokedAndReblocked() {
        var now = 10_000L
        val manager = AccessControlManager(clockMs = { now }, defaultSessionTtlMs = 60_000L)
        val session = manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)!!

        // Advance beyond TTL
        now += 60_001L
        val decision = manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, decision)
        assertNull(manager.getAuthorizedPackage())

        val engineResult = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.9f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.9f,
                guardianAuthorized = true,
                guardianAuthorizationState = GuardianAuthorizationState.ACTIVE,
                authorizationExpiresAtMs = session.expiresAtMs,
                evaluatedAtMs = now
            )
        )
        assertNotEquals(FinalAccessDecision.ALLOW, engineResult.finalDecision)
        assertEquals(GuardianAuthorizationState.EXPIRED, engineResult.guardianAuthorizationState)
    }

    // 14. Authorization revoked after screen-off and protection state changes
    @Test
    fun t14_authorizationRevokedOnScreenOffAndProtectionToggle() {
        val manager = AccessControlManager()
        manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)
        assertEquals("com.google.android.youtube", manager.getAuthorizedPackage())

        // Screen-off clears authorization
        manager.clearAuthorization()
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)

        // Toggling Child Mode off or modifying protected package set also clears authorization
        manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)
        manager.onProtectionStateChanged(childModeEnabled = false, protectedPackages = setOf("com.google.android.youtube"))
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)
    }

    // 15. Process restart starts fail-closed with zero authorization
    @Test
    fun t15_processRestart_hasNoPersistedAuthorization() {
        val beforeRestart = AccessControlManager()
        beforeRestart.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)

        // Simulated fresh process / service restart
        val afterRestart = AccessControlManager()
        assertNull(afterRestart.getAuthorizedPackage())
        assertEquals(AccessControlState.IDLE, afterRestart.currentState)
        assertEquals(
            ForegroundDecision.EVALUATE_PROTECTION,
            afterRestart.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
    }

    // 16. Simultaneous verification and foreground transition never allows stale grant
    @Test
    fun t16_simultaneousVerificationAndForegroundTransition_staysProtected() {
        var now = 2_000L
        val manager = AccessControlManager(clockMs = { now })

        // User opens protected YouTube while no guardian auth exists -> must evaluate protection
        assertEquals(
            ForegroundDecision.EVALUATE_PROTECTION,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
        // Overlay opens (self) -> allowed as self UI, no auth granted
        assertEquals(
            ForegroundDecision.ALLOW_SELF,
            manager.onWindowStateChanged(selfPkg, selfPkg, launchers, false)
        )
        assertNull(manager.getAuthorizedPackage())
        assertEquals(
            ForegroundDecision.EVALUATE_PROTECTION,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
    }

    // 17. Protected application switched during verification revokes previous app auth
    @Test
    fun t17_protectedAppSwitchedDuringVerification_preventsCrossAppAccess() {
        var now = 3_000L
        val manager = AccessControlManager(clockMs = { now })
        manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)

        // User immediately switches to Chrome instead
        val chromeDecision = manager.onWindowStateChanged("com.android.chrome", selfPkg, launchers, false)
        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, chromeDecision)
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)
    }

    // 18. Guardian authorization for a different application cannot authorize current app
    @Test
    fun t18_guardianAuthorizationForDifferentApp_isRejected() {
        val manager = AccessControlManager()
        val ytSession = manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)!!
        val snapForChrome = manager.getAuthorizationSnapshot("com.android.chrome")
        assertEquals(GuardianAuthorizationState.WRONG_PACKAGE, snapForChrome.state)

        val decision = VerificationDecisionEngine.evaluate(
            VerificationDecisionInput(
                facePresent = true,
                ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
                ageConfidence = 0.90f,
                livenessResult = PadLivenessResult.LIVE,
                livenessConfidence = 0.90f,
                guardianAuthorized = true,
                guardianAuthorizationState = snapForChrome.state,
                authorizationExpiresAtMs = ytSession.expiresAtMs
            )
        )
        assertNotEquals(FinalAccessDecision.ALLOW, decision.finalDecision)
        assertEquals(FinalAccessDecision.REQUIRE_FALLBACK_PIN, decision.finalDecision)
    }

    // 19. UTKFace square crop + PadAggregator + TFL3 asset checks
    @Test
    fun t19_utkFaceCropAndPadAndBundledTfliteAssetsValid() {
        val crop = TfliteAgeEstimator.computeUtkFaceAlignedSquareCrop(180, 160, 320, 350, 480, 640)
        assertNotNull(crop)
        assertEquals(crop!!.width, crop.height)

        val pad = PadAggregator(requiredSamples = 3, timeoutMs = 1500L)
        pad.addSampleAndEvaluate(0.90f, 100L)
        pad.addSampleAndEvaluate(0.88f, 200L)
        val live = pad.addSampleAndEvaluate(0.91f, 300L)
        assertEquals(PadLivenessResult.LIVE, live.status)

        val assetsDir = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.exists() }
        listOf("model_age_nonq.tflite", "spoof_model_scale_2_7.tflite", "spoof_model_scale_4_0.tflite").forEach { name ->
            val file = File(assetsDir, name)
            assertTrue(file.exists() && file.length() > 100_000L)
            val bytes = file.inputStream().use { ByteArray(8).also { b -> it.read(b) } }
            assertEquals("TFL3", String(bytes, 4, 4, Charsets.US_ASCII))
        }
    }
}
