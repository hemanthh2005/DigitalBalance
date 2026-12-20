package com.digitalbalance.app

import com.digitalbalance.app.camera.GuardianAuthorizationState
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

    @Test
    fun testUnauthorizedPackageRequiresProtectionCheck_andUnverifiedCallFailsClosed() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now })

        // Calling legacy helper without guardianVerified = true must fail closed
        assertFalse(manager.authorizePackageTemporarily("com.google.android.youtube"))
        assertNull(manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = false))
        assertNull(manager.getAuthorizedPackage())

        val decision = manager.onWindowStateChanged(
            packageName = "com.google.android.youtube",
            selfPackage = selfPkg,
            launcherPackages = launchers,
            isTransientSystemUi = false
        )

        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, decision)
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.IDLE, manager.currentState)
    }

    @Test
    fun testGuardianAuthorizedPackageAllowsActiveSessionAndRevokesOnHomeExit() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now })

        val session = manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)
        assertNotNull(session)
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

        now += 2_000L
        assertEquals(
            ForegroundDecision.ALLOW_AUTHORIZED,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )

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

        manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)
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
        assertEquals(
            GuardianAuthorizationState.WRONG_PACKAGE,
            manager.getAuthorizationSnapshot("com.instagram.android").state
        )

        now += 500L
        assertEquals(
            ForegroundDecision.EVALUATE_PROTECTION,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
    }

    @Test
    fun testPendingAuthorizationExpiresOnHandoffTimeoutAndSessionTtl() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now }, defaultSessionTtlMs = 60_000L)

        manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)
        now += AccessControlManager.PENDING_HANDOFF_TIMEOUT_MS + 1L

        val decision = manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, decision)
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)

        // Also expires mid-session once active session TTL elapses
        manager.authorizePackageByGuardian("com.google.android.youtube", guardianVerified = true)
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
        assertNull(manager.getAuthorizedPackage())
        assertEquals(GuardianAuthorizationState.EXPIRED, manager.getAuthorizationSnapshot().state)
    }
}
