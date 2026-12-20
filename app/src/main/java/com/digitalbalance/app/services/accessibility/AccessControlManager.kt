package com.digitalbalance.app.services.accessibility

import com.digitalbalance.app.camera.AgeBandCategory
import com.digitalbalance.app.camera.AuthorizationMethod
import com.digitalbalance.app.camera.FinalAccessDecision
import com.digitalbalance.app.camera.GuardianAuthorizationState
import com.digitalbalance.app.camera.PadLivenessResult
import com.digitalbalance.app.camera.VerificationResult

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
    val authorizationMethod: AuthorizationMethod,
    val grantedAtMs: Long,
    val expiresAtMs: Long,
    val sessionEntered: Boolean
)

data class AuthorizationStatusSnapshot(
    val state: GuardianAuthorizationState,
    val authorizedPackage: String?,
    val authorizationMethod: AuthorizationMethod,
    val expiresAtMs: Long?,
    val remainingMs: Long
)

/**
 * Thread-safe, package-scoped, strictly bounded access-control session manager.
 *
 * Security Guarantees:
 * - Supports ONLY two explicit, evidence-verified authorization entry points:
 *   1. [authorizePackageFromPermittedFaceVerification] — requires valid, current-session
 *      [FinalAccessDecision.ALLOW_PERMITTED_FACE] with `LIVE` PAD and `PERMITTED_AGE_BAND_15_PLUS`.
 *   2. [authorizePackageFromGuardianPin] — requires verified PBKDF2 Guardian PIN, non-rate-limited,
 *      and NOT bypassing a confirmed [FinalAccessDecision.CHILD_DENIED] or [FinalAccessDecision.SPOOF_DENIED].
 * - Enforces bounded session TTL ([defaultSessionTtlMs]) and launch handoff timeout ([PENDING_HANDOFF_TIMEOUT_MS]).
 * - Immediately revoked upon expiration, leaving the protected app, switching apps, screen-off,
 *   shutdown, Child Mode or protected-app toggle, or process restart.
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
     * Explicit automatic authorization path following a valid PERMITTED (15+) + LIVE PAD
     * face-verification decision matching the active session token and target package.
     */
    fun authorizePackageFromPermittedFaceVerification(
        packageName: String,
        verificationResult: VerificationResult,
        expectedSessionToken: Long,
        currentSessionToken: Long,
        sessionTtlMs: Long = defaultSessionTtlMs
    ): AuthorizationSession? {
        synchronized(lock) {
            val validEvidence = packageName.isNotBlank() &&
                sessionTtlMs > 0L &&
                expectedSessionToken > 0L &&
                expectedSessionToken == currentSessionToken &&
                verificationResult.sessionIsCurrent &&
                verificationResult.packageMatches &&
                verificationResult.finalDecision == FinalAccessDecision.ALLOW_PERMITTED_FACE &&
                verificationResult.facePresent &&
                verificationResult.faceQualityPassed &&
                verificationResult.livenessResult == PadLivenessResult.LIVE &&
                verificationResult.ageBand == AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS

            if (!validEvidence) {
                revokeInternal(GuardianAuthorizationState.REVOKED)
                return null
            }

            return createBoundedSessionLocked(
                packageName = packageName,
                method = AuthorizationMethod.LIVE_PERMITTED_FACE_VERIFICATION,
                sessionTtlMs = sessionTtlMs
            )
        }
    }

    /**
     * Explicit fallback authorization path following a verified PBKDF2 Guardian PIN check
     * for inconclusive/uncertain sessions. Strictly rejects bypass of confirmed CHILD_DENIED or SPOOF_DENIED.
     */
    fun authorizePackageFromGuardianPin(
        packageName: String,
        pinVerified: Boolean,
        rateLimited: Boolean,
        priorDecision: FinalAccessDecision?,
        sessionTtlMs: Long = defaultSessionTtlMs
    ): AuthorizationSession? {
        synchronized(lock) {
            if (!pinVerified ||
                rateLimited ||
                packageName.isBlank() ||
                sessionTtlMs <= 0L ||
                priorDecision == FinalAccessDecision.CHILD_DENIED ||
                priorDecision == FinalAccessDecision.SPOOF_DENIED
            ) {
                revokeInternal(GuardianAuthorizationState.REVOKED)
                return null
            }

            return createBoundedSessionLocked(
                packageName = packageName,
                method = AuthorizationMethod.GUARDIAN_PIN_FALLBACK,
                sessionTtlMs = sessionTtlMs
            )
        }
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
            val toggledMode = prevEnabled != null && prevEnabled != childModeEnabled
            val pkgRemovedOrAdded = prevEnabled != null &&
                (prevProtected.contains(session.packageName) != protectedPackages.contains(session.packageName))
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
            return session.authorizationMethod != AuthorizationMethod.NONE &&
                session.packageName == packageName &&
                session.sessionEntered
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
                    authorizationMethod = AuthorizationMethod.NONE,
                    expiresAtMs = null,
                    remainingMs = 0L
                )
            }
            if (session.authorizationMethod == AuthorizationMethod.NONE) {
                revokeInternal(GuardianAuthorizationState.REVOKED)
                return AuthorizationStatusSnapshot(
                    state = GuardianAuthorizationState.REVOKED,
                    authorizedPackage = null,
                    authorizationMethod = AuthorizationMethod.NONE,
                    expiresAtMs = null,
                    remainingMs = 0L
                )
            }
            if (targetPackage != null && session.packageName != targetPackage) {
                return AuthorizationStatusSnapshot(
                    state = GuardianAuthorizationState.WRONG_PACKAGE,
                    authorizedPackage = session.packageName,
                    authorizationMethod = session.authorizationMethod,
                    expiresAtMs = session.expiresAtMs,
                    remainingMs = (session.expiresAtMs - now).coerceAtLeast(0L)
                )
            }
            return AuthorizationStatusSnapshot(
                state = GuardianAuthorizationState.ACTIVE,
                authorizedPackage = session.packageName,
                authorizationMethod = session.authorizationMethod,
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
                if (session.authorizationMethod == AuthorizationMethod.NONE || now >= session.expiresAtMs) {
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

            if (session != null) {
                revokeInternal(GuardianAuthorizationState.WRONG_PACKAGE)
            }

            return ForegroundDecision.EVALUATE_PROTECTION
        }
    }

    private fun createBoundedSessionLocked(
        packageName: String,
        method: AuthorizationMethod,
        sessionTtlMs: Long
    ): AuthorizationSession {
        val now = clockMs()
        val session = AuthorizationSession(
            sessionId = nextSessionId++,
            packageName = packageName,
            authorizationMethod = method,
            grantedAtMs = now,
            expiresAtMs = now + sessionTtlMs,
            sessionEntered = false
        )
        activeSession = session
        lastTerminalReasonState = GuardianAuthorizationState.ACTIVE
        currentState = AccessControlState.ACCESS_GRANTED
        return session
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
