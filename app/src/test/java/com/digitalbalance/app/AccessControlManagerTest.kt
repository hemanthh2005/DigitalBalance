package com.digitalbalance.app

import com.digitalbalance.app.camera.AgeBandCategory
import com.digitalbalance.app.camera.AuthorizationMethod
import com.digitalbalance.app.camera.FinalAccessDecision
import com.digitalbalance.app.camera.GuardianAuthorizationState
import com.digitalbalance.app.camera.PadLivenessResult
import com.digitalbalance.app.camera.VerificationResult
import com.digitalbalance.app.services.accessibility.AccessControlManager
import com.digitalbalance.app.services.accessibility.AccessControlState
import com.digitalbalance.app.services.accessibility.ForegroundDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessControlManagerTest {

    private val selfPkg = "com.digitalbalance.app"
    private val launchers = setOf("com.google.android.apps.nexuslauncher", "com.miui.home")

    private fun permittedLiveResult(
        sessionIsCurrent: Boolean = true,
        packageMatches: Boolean = true,
        decision: FinalAccessDecision = FinalAccessDecision.ALLOW_PERMITTED_FACE
    ) = VerificationResult(
        facePresent = true,
        faceDetectionResult = "SINGLE_QUALITY_FACE",
        ageBand = AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS,
        ageConfidence = 0.88f,
        livenessResult = PadLivenessResult.LIVE,
        livenessConfidence = 0.92f,
        finalDecision = decision,
        authorizationMethod = AuthorizationMethod.LIVE_PERMITTED_FACE_VERIFICATION,
        verificationDurationMs = 450L,
        faceQualityPassed = true,
        sessionIsCurrent = sessionIsCurrent,
        packageMatches = packageMatches
    )

    @Test
    fun testUnauthorizedAndStaleOrChildAttempts_failClosed() {
        val now = 1_000L
        val manager = AccessControlManager(clockMs = { now })

        // Stale session token rejected
        assertNull(
            manager.authorizePackageFromPermittedFaceVerification(
                packageName = "com.google.android.youtube",
                verificationResult = permittedLiveResult(),
                expectedSessionToken = 1L,
                currentSessionToken = 2L
            )
        )
        // Confirmed CHILD_DENIED rejected by PIN fallback
        assertNull(
            manager.authorizePackageFromGuardianPin(
                packageName = "com.google.android.youtube",
                pinVerified = true,
                rateLimited = false,
                priorDecision = FinalAccessDecision.CHILD_DENIED
            )
        )
        assertNull(manager.getAuthorizedPackage())

        val decision = manager.onWindowStateChanged(
            packageName = "com.google.android.youtube",
            selfPackage = selfPkg,
            launcherPackages = launchers,
            isTransientSystemUi = false
        )
        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, decision)
        assertEquals(AccessControlState.IDLE, manager.currentState)
    }

    @Test
    fun testPermittedLiveFaceAuthorization_grantsBoundedSessionAndRevokesOnHomeExit() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now })

        val session = manager.authorizePackageFromPermittedFaceVerification(
            packageName = "com.google.android.youtube",
            verificationResult = permittedLiveResult(),
            expectedSessionToken = 3L,
            currentSessionToken = 3L
        )
        assertNotNull(session)
        assertEquals(AuthorizationMethod.LIVE_PERMITTED_FACE_VERIFICATION, session!!.authorizationMethod)
        assertEquals("com.google.android.youtube", manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_GRANTED, manager.currentState)

        now += 200L
        assertEquals(
            ForegroundDecision.ALLOW_SYSTEM_EXEMPT,
            manager.onWindowStateChanged("com.google.android.apps.nexuslauncher", selfPkg, launchers, false)
        )
        assertEquals("com.google.android.youtube", manager.getAuthorizedPackage())

        now += 300L
        assertEquals(
            ForegroundDecision.ALLOW_AUTHORIZED,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
        assertTrue(manager.isSessionActiveFor("com.google.android.youtube"))

        now += 1_000L
        assertEquals(
            ForegroundDecision.ALLOW_SYSTEM_EXEMPT,
            manager.onWindowStateChanged("com.miui.home", selfPkg, launchers, false)
        )
        assertNull(manager.getAuthorizedPackage())
        assertFalse(manager.isSessionActiveFor("com.google.android.youtube"))
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)

        now += 500L
        assertEquals(
            ForegroundDecision.EVALUATE_PROTECTION,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
    }

    @Test
    fun testNoAuthorizationLeakageBetweenProtectedApps() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now })

        manager.authorizePackageFromGuardianPin(
            packageName = "com.google.android.youtube",
            pinVerified = true,
            rateLimited = false,
            priorDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN
        )
        now += 200L
        assertEquals(
            ForegroundDecision.ALLOW_AUTHORIZED,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )

        now += 500L
        val decision = manager.onWindowStateChanged("com.instagram.android", selfPkg, launchers, false)
        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, decision)
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)
    }

    @Test
    fun testPendingAuthorizationExpiresOnHandoffTimeoutAndSessionTtl() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now }, defaultSessionTtlMs = 60_000L)

        manager.authorizePackageFromPermittedFaceVerification(
            packageName = "com.google.android.youtube",
            verificationResult = permittedLiveResult(),
            expectedSessionToken = 1L,
            currentSessionToken = 1L
        )
        now += AccessControlManager.PENDING_HANDOFF_TIMEOUT_MS + 1L

        val decision = manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, decision)
        assertNull(manager.getAuthorizedPackage())

        manager.authorizePackageFromGuardianPin(
            packageName = "com.google.android.youtube",
            pinVerified = true,
            rateLimited = false,
            priorDecision = FinalAccessDecision.UNCERTAIN_REQUIRE_PIN
        )
        now += 1_000L
        assertEquals(
            ForegroundDecision.ALLOW_AUTHORIZED,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
        now += 60_000L
        assertEquals(
            ForegroundDecision.EVALUATE_PROTECTION,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
        assertEquals(GuardianAuthorizationState.EXPIRED, manager.getAuthorizationSnapshot().state)
    }
}
