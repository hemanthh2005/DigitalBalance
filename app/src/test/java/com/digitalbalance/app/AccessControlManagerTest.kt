package com.digitalbalance.app

import com.digitalbalance.app.services.accessibility.AccessControlManager
import com.digitalbalance.app.services.accessibility.AccessControlState
import com.digitalbalance.app.services.accessibility.ForegroundDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessControlManagerTest {

    private val selfPkg = "com.digitalbalance.app"
    private val launchers = setOf("com.google.android.apps.nexuslauncher", "com.miui.home")

    @Test
    fun testUnauthorizedPackageRequiresProtectionCheck() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now })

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
    fun testAuthorizedPackageAllowsActiveSessionAndRevokesOnHomeExit() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now })

        manager.authorizePackageTemporarily("com.google.android.youtube")
        assertEquals("com.google.android.youtube", manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_GRANTED, manager.currentState)

        // Brief launcher handoff (200ms) while target app is opening should keep pending auth
        now += 200L
        assertEquals(
            ForegroundDecision.ALLOW_SYSTEM_EXEMPT,
            manager.onWindowStateChanged("com.google.android.apps.nexuslauncher", selfPkg, launchers, false)
        )
        assertEquals("com.google.android.youtube", manager.getAuthorizedPackage())

        // YouTube opens -> allowed and session becomes active
        now += 300L
        assertEquals(
            ForegroundDecision.ALLOW_AUTHORIZED,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
        assertTrue(manager.isSessionActiveFor("com.google.android.youtube"))

        // Internal activity switch within YouTube -> still allowed in same session
        now += 2_000L
        assertEquals(
            ForegroundDecision.ALLOW_AUTHORIZED,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )

        // User leaves YouTube to launcher -> authorization immediately revoked
        now += 1_000L
        assertEquals(
            ForegroundDecision.ALLOW_SYSTEM_EXEMPT,
            manager.onWindowStateChanged("com.miui.home", selfPkg, launchers, false)
        )
        assertNull(manager.getAuthorizedPackage())
        assertFalse(manager.isSessionActiveFor("com.google.android.youtube"))
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)

        // Re-opening YouTube requires verification again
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

        manager.authorizePackageTemporarily("com.google.android.youtube")
        now += 200L
        assertEquals(
            ForegroundDecision.ALLOW_AUTHORIZED,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )

        // Switching directly to Instagram revokes YouTube auth and evaluates Instagram
        now += 500L
        val decision = manager.onWindowStateChanged("com.instagram.android", selfPkg, launchers, false)
        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, decision)
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)

        // Switching back to YouTube must also evaluate protection
        now += 500L
        assertEquals(
            ForegroundDecision.EVALUATE_PROTECTION,
            manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        )
    }

    @Test
    fun testPendingAuthorizationExpiresOnHandoffTimeout() {
        var now = 1_000L
        val manager = AccessControlManager(clockMs = { now })

        manager.authorizePackageTemporarily("com.google.android.youtube")
        now += AccessControlManager.PENDING_HANDOFF_TIMEOUT_MS + 1L

        val decision = manager.onWindowStateChanged("com.google.android.youtube", selfPkg, launchers, false)
        assertEquals(ForegroundDecision.EVALUATE_PROTECTION, decision)
        assertNull(manager.getAuthorizedPackage())
        assertEquals(AccessControlState.ACCESS_REVOKED, manager.currentState)
    }
}
