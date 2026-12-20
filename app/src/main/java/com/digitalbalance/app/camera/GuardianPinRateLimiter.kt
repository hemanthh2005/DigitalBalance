package com.digitalbalance.app.camera

/**
 * Progressive brute-force protection for Guardian PIN fallback attempts.
 * Tracks consecutive failures and enforces escalating cooldown lockouts without storing
 * or logging any PIN values.
 */
class GuardianPinRateLimiter(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onPersist: ((failedAttempts: Int, lockedUntilMs: Long) -> Unit)? = null,
    initialFailedAttempts: Int = 0,
    initialLockedUntilMs: Long = 0L
) {
    companion object {
        const val FREE_ATTEMPTS = 3
        const val FIRST_LOCKOUT_MS = 30_000L
        const val SECOND_LOCKOUT_MS = 120_000L
        const val MAX_LOCKOUT_MS = 300_000L
    }

    private var failedAttempts: Int = initialFailedAttempts.coerceAtLeast(0)
    private var lockedUntilMs: Long = initialLockedUntilMs.coerceAtLeast(0L)

    fun isLockedOut(): Boolean {
        return getRemainingLockoutSeconds() > 0L
    }

    fun getRemainingLockoutSeconds(): Long {
        val remainingMs = lockedUntilMs - clockMs()
        if (remainingMs <= 0L) return 0L
        return ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
    }

    fun getFailedAttemptCount(): Int = failedAttempts

    fun recordFailure(): Long {
        failedAttempts++
        val lockoutMs = when {
            failedAttempts >= 7 -> MAX_LOCKOUT_MS
            failedAttempts >= 5 -> SECOND_LOCKOUT_MS
            failedAttempts >= FREE_ATTEMPTS -> FIRST_LOCKOUT_MS
            else -> 0L
        }
        lockedUntilMs = if (lockoutMs > 0L) clockMs() + lockoutMs else 0L
        onPersist?.invoke(failedAttempts, lockedUntilMs)
        return getRemainingLockoutSeconds()
    }

    fun recordSuccess() {
        failedAttempts = 0
        lockedUntilMs = 0L
        onPersist?.invoke(0, 0L)
    }
}
