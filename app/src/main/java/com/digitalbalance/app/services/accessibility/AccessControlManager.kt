package com.digitalbalance.app.services.accessibility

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

/**
 * Thread-safe, package-specific temporary authorization and state machine manager.
 * Guarantees:
 * - No global or permanent whitelisting
 * - No cross-package authorization leakage
 * - Immediate revocation on leaving the authorized app (to Home or another app)
 * - Fail-closed behavior on timeout, error, or process restart
 */
class AccessControlManager(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val PENDING_HANDOFF_TIMEOUT_MS = 8_000L
    }

    private val lock = Any()

    @Volatile
    var currentState: AccessControlState = AccessControlState.IDLE
        private set

    private var authorizedPackage: String? = null
    private var sessionEntered: Boolean = false
    private var grantedAtMs: Long = 0L

    fun updateState(newState: AccessControlState) {
        synchronized(lock) {
            currentState = newState
        }
    }

    fun authorizePackageTemporarily(packageName: String) {
        if (packageName.isBlank()) return
        synchronized(lock) {
            authorizedPackage = packageName
            sessionEntered = false
            grantedAtMs = clockMs()
            currentState = AccessControlState.ACCESS_GRANTED
        }
    }

    fun clearAuthorization() {
        synchronized(lock) {
            val hadAuth = authorizedPackage != null
            authorizedPackage = null
            sessionEntered = false
            grantedAtMs = 0L
            currentState = if (hadAuth) AccessControlState.ACCESS_REVOKED else AccessControlState.IDLE
        }
    }

    fun getAuthorizedPackage(): String? {
        synchronized(lock) {
            return authorizedPackage
        }
    }

    fun isSessionActiveFor(packageName: String): Boolean {
        synchronized(lock) {
            return authorizedPackage == packageName && sessionEntered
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

            if (packageName == selfPackage) {
                // If user returned to DigitalBalance after already entering the unlocked app,
                // revoke that app's session immediately.
                if (authorizedPackage != null && sessionEntered) {
                    authorizedPackage = null
                    sessionEntered = false
                    grantedAtMs = 0L
                    currentState = AccessControlState.ACCESS_REVOKED
                }
                return ForegroundDecision.ALLOW_SELF
            }

            if (isTransientSystemUi) {
                return ForegroundDecision.ALLOW_SYSTEM_EXEMPT
            }

            if (launcherPackages.contains(packageName)) {
                if (authorizedPackage != null) {
                    val elapsedSinceGrant = now - grantedAtMs
                    if (sessionEntered || elapsedSinceGrant > PENDING_HANDOFF_TIMEOUT_MS) {
                        authorizedPackage = null
                        sessionEntered = false
                        grantedAtMs = 0L
                        currentState = AccessControlState.ACCESS_REVOKED
                    }
                } else {
                    currentState = AccessControlState.IDLE
                }
                return ForegroundDecision.ALLOW_SYSTEM_EXEMPT
            }

            // Switching to the authorized app itself
            if (packageName == authorizedPackage) {
                val elapsedSinceGrant = now - grantedAtMs
                if (!sessionEntered && elapsedSinceGrant > PENDING_HANDOFF_TIMEOUT_MS) {
                    // Handoff window expired before the target app opened
                    authorizedPackage = null
                    sessionEntered = false
                    grantedAtMs = 0L
                    currentState = AccessControlState.ACCESS_REVOKED
                    return ForegroundDecision.EVALUATE_PROTECTION
                }
                sessionEntered = true
                currentState = AccessControlState.ACCESS_GRANTED
                return ForegroundDecision.ALLOW_AUTHORIZED
            }

            // Switching to ANY different app immediately revokes prior package authorization
            if (authorizedPackage != null) {
                authorizedPackage = null
                sessionEntered = false
                grantedAtMs = 0L
                currentState = AccessControlState.ACCESS_REVOKED
            }

            return ForegroundDecision.EVALUATE_PROTECTION
        }
    }
}
