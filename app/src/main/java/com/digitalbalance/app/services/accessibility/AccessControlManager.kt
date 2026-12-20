package com.digitalbalance.app.services.accessibility

import com.digitalbalance.app.camera.GuardianAuthorizationState

/**
 * Explicit access-control states for Child Safety enforcement and verification.
 */
enum class AccessControlState {
    IDLE,
    PROTECTED_APP_DETECTED,
    RESTRICTION_DISPLAYED,
    CAMERA_INITIALIZING,
    LIVE_PERSON_CHECK,
    AGE_BAND_ASSESSMENT,
    ADULT_VERIFIED,
    CHILD_DETECTED,
    VERIFICATION_FAILED,
    ACCESS_GRANTED,
    ACCESS_REVOKED
}

enum class ForegroundDecision {
    ALLOW_SELF,
    ALLOW_SYSTEM_EXEMPT,
    ALLOW_AUTHORIZED,
    EVALUATE_PROTECTION
}

data class AuthorizationSession(
    val sessionId: Long,
    val packageName: String,
    val grantedByGuardian: Boolean,
    val grantedAtMs: Long,
    val expiresAtMs: Long,
    val sessionEntered: Boolean
)

data class AuthorizationStatusSnapshot(
    val state: GuardianAuthorizationState,
    val authorizedPackage: String?,
    val expiresAtMs: Long?,
    val remainingMs: Long
)

/**
 * Thread-safe, strictly bounded, guardian-authorized access-control session manager.
 *
 * Security Guarantees:
 * - Only explicit guardian-verified calls (`guardianVerified == true`) can create an active session.
 * - Strictly scoped to one package and one bounded session TTL ([defaultSessionTtlMs]).
 * - Immediately revoked upon expiration (`now >= expiresAtMs`), leaving the app (Home / another app /
 *   DigitalBalance), screen-off, protection toggle/unprotect changes, or process death/reboot.
 * - No cross-package authorization leakage and no permanent whitelisting.
 */
class AccessControlManager(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val defaultSessionTtlMs: Long = DEFAULT_SESSION_TTL_MS
) {
    companion object {
        const val PENDING_HANDOFF_TIMEOUT_MS = 8_000L
        const val DEFAULT_SESSION_TTL_MS = 180_000L
    }

    private val lock = Any()

    @Volatile
    var currentState: AccessControlState = AccessControlState.IDLE
        private set

    private var activeSession: AuthorizationSession? = null
    private var lastTerminalReasonState: GuardianAuthorizationState = GuardianAuthorizationState.NONE
    private var nextSessionId: Long = 1L
    private var lastChildModeEnabled: Boolean? = null
    private var lastProtectedPackages: Set<String> = emptySet()

    fun updateState(newState: AccessControlState) {
        synchronized(lock) {
            currentState = newState
        }
    }

    /**
     * Grants a bounded session ONLY when [guardianVerified] is true.
     * Unverified callers fail closed, clearing any session and returning null.
     */
    fun authorizePackageByGuardian(
        packageName: String,
        guardianVerified: Boolean,
        sessionTtlMs: Long = defaultSessionTtlMs
    ): AuthorizationSession? {
        synchronized(lock) {
            if (!guardianVerified || packageName.isBlank() || sessionTtlMs <= 0L) {
                revokeInternal(GuardianAuthorizationState.REVOKED)
                return null
            }
            val now = clockMs()
            val session = AuthorizationSession(
                sessionId = nextSessionId++,
                packageName = packageName,
                grantedByGuardian = true,
                grantedAtMs = now,
                expiresAtMs = now + sessionTtlMs,
                sessionEntered = false
            )
            activeSession = session
            lastTerminalReasonState = GuardianAuthorizationState.ACTIVE
            currentState = AccessControlState.ACCESS_GRANTED
            return session
        }
    }

    /**
     * Legacy helper constrained to fail closed unless [guardianVerified] is explicitly true.
     */
    fun authorizePackageTemporarily(
        packageName: String,
        guardianVerified: Boolean = false,
        sessionTtlMs: Long = defaultSessionTtlMs
    ): Boolean {
        return authorizePackageByGuardian(packageName, guardianVerified, sessionTtlMs) != null
    }

    fun clearAuthorization() {
        synchronized(lock) {
            revokeInternal(
                if (activeSession != null) GuardianAuthorizationState.REVOKED else lastTerminalReasonState
            )
        }
    }

    fun expireIfNeeded(): Boolean {
        synchronized(lock) {
            val session = activeSession ?: return false
            if (clockMs() >= session.expiresAtMs) {
                revokeInternal(GuardianAuthorizationState.EXPIRED)
                return true
            }
            return false
        }
    }

    fun onProtectionStateChanged(childModeEnabled: Boolean, protectedPackages: Set<String>) {
        synchronized(lock) {
            val prevEnabled = lastChildModeEnabled
            val prevProtected = lastProtectedPackages
            lastChildModeEnabled = childModeEnabled
            lastProtectedPackages = protectedPackages

            val session = activeSession ?: return
            // Revoke authorization when Child Protection Mode toggles off/on or protection state
            // of the authorized package is modified.
            val toggledMode = prevEnabled != null && prevEnabled != childModeEnabled
            val pkgRemovedOrAdded = prevProtected.contains(session.packageName) != protectedPackages.contains(session.packageName)
            if (!childModeEnabled || toggledMode || pkgRemovedOrAdded) {
                revokeInternal(GuardianAuthorizationState.REVOKED)
            }
        }
    }

    fun getAuthorizedPackage(): String? {
        synchronized(lock) {
            expireIfNeededLocked(clockMs())
            return activeSession?.packageName
        }
    }

    fun isSessionActiveFor(packageName: String): Boolean {
        synchronized(lock) {
            expireIfNeededLocked(clockMs())
            val session = activeSession ?: return false
            return session.grantedByGuardian && session.packageName == packageName && session.sessionEntered
        }
    }

    fun getAuthorizationSnapshot(targetPackage: String? = null): AuthorizationStatusSnapshot {
        synchronized(lock) {
            val now = clockMs()
            expireIfNeededLocked(now)
            val session = activeSession
            if (session == null) {
                return AuthorizationStatusSnapshot(
                    state = lastTerminalReasonState,
                    authorizedPackage = null,
                    expiresAtMs = null,
                    remainingMs = 0L
                )
            }
            if (!session.grantedByGuardian) {
                revokeInternal(GuardianAuthorizationState.REVOKED)
                return AuthorizationStatusSnapshot(
                    state = GuardianAuthorizationState.REVOKED,
                    authorizedPackage = null,
                    expiresAtMs = null,
                    remainingMs = 0L
                )
            }
            if (targetPackage != null && session.packageName != targetPackage) {
                return AuthorizationStatusSnapshot(
                    state = GuardianAuthorizationState.WRONG_PACKAGE,
                    authorizedPackage = session.packageName,
                    expiresAtMs = session.expiresAtMs,
                    remainingMs = (session.expiresAtMs - now).coerceAtLeast(0L)
                )
            }
            return AuthorizationStatusSnapshot(
                state = GuardianAuthorizationState.ACTIVE,
                authorizedPackage = session.packageName,
                expiresAtMs = session.expiresAtMs,
                remainingMs = (session.expiresAtMs - now).coerceAtLeast(0L)
            )
        }
    }

    fun onWindowStateChanged(
        packageName: String,
        selfPackage: String,
        launcherPackages: Set<String>,
        isTransientSystemUi: Boolean
    ): ForegroundDecision {
        synchronized(lock) {
            val now = clockMs()
            expireIfNeededLocked(now)

            if (packageName == selfPackage) {
                val session = activeSession
                if (session != null && session.sessionEntered) {
                    revokeInternal(GuardianAuthorizationState.REVOKED)
                }
                return ForegroundDecision.ALLOW_SELF
            }

            if (isTransientSystemUi) {
                return ForegroundDecision.ALLOW_SYSTEM_EXEMPT
            }

            if (launcherPackages.contains(packageName)) {
                val session = activeSession
                if (session != null) {
                    val elapsedSinceGrant = now - session.grantedAtMs
                    if (session.sessionEntered || elapsedSinceGrant > PENDING_HANDOFF_TIMEOUT_MS) {
                        revokeInternal(GuardianAuthorizationState.REVOKED)
                    }
                } else {
                    currentState = AccessControlState.IDLE
                }
                return ForegroundDecision.ALLOW_SYSTEM_EXEMPT
            }

            val session = activeSession
            if (session != null && packageName == session.packageName) {
                if (!session.grantedByGuardian || now >= session.expiresAtMs) {
                    revokeInternal(
                        if (now >= session.expiresAtMs) GuardianAuthorizationState.EXPIRED
                        else GuardianAuthorizationState.REVOKED
                    )
                    return ForegroundDecision.EVALUATE_PROTECTION
                }
                val elapsedSinceGrant = now - session.grantedAtMs
                if (!session.sessionEntered && elapsedSinceGrant > PENDING_HANDOFF_TIMEOUT_MS) {
                    revokeInternal(GuardianAuthorizationState.EXPIRED)
                    return ForegroundDecision.EVALUATE_PROTECTION
                }
                activeSession = session.copy(sessionEntered = true)
                currentState = AccessControlState.ACCESS_GRANTED
                return ForegroundDecision.ALLOW_AUTHORIZED
            }

            // Switching to ANY other app immediately revokes prior package authorization
            if (session != null) {
                revokeInternal(GuardianAuthorizationState.WRONG_PACKAGE)
            }

            return ForegroundDecision.EVALUATE_PROTECTION
        }
    }

    private fun expireIfNeededLocked(now: Long) {
        val session = activeSession ?: return
        if (now >= session.expiresAtMs) {
            revokeInternal(GuardianAuthorizationState.EXPIRED)
        }
    }

    private fun revokeInternal(reasonState: GuardianAuthorizationState) {
        val hadAuth = activeSession != null
        activeSession = null
        lastTerminalReasonState = if (hadAuth) reasonState else GuardianAuthorizationState.NONE
        currentState = if (hadAuth) AccessControlState.ACCESS_REVOKED else AccessControlState.IDLE
    }
}
