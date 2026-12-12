package io.github.submark.feature.settings.security

import io.github.submark.core.data.settings.SecuritySettings
import java.time.Duration
import java.time.Instant

/** Pure rules for failed passcode attempts: 5 wrong entries lock input for 30 seconds. */
object LockoutPolicy {
    const val MAX_ATTEMPTS = 5
    val LOCKOUT: Duration = io.github.submark.core.data.settings.PIN_PENALTY

    fun lockedUntil(security: SecuritySettings, now: Instant, elapsed: Long): Instant? {
        val until = security.lockoutUntil ?: return null
        val start = security.lockoutStartedMs ?: return until.takeIf { it > now }?.coerceAtMost(now.plus(LOCKOUT))
        // A reboot can reset elapsedRealtime; never shorten the penalty on a negative delta.
        val age = elapsed - start
        val remaining = if (age < 0) LOCKOUT.toMillis() - elapsed else LOCKOUT.toMillis() - age
        return if (remaining > 0) now.plusMillis(remaining) else null
    }

    fun afterFailure(security: SecuritySettings, now: Instant, elapsed: Long): SecuritySettings {
        val attempts = security.failedAttempts + 1
        return if (attempts >= MAX_ATTEMPTS) {
            security.copy(failedAttempts = 0, lockoutUntil = now.plus(LOCKOUT), lockoutStartedMs = elapsed)
        } else {
            security.copy(failedAttempts = attempts, lockoutUntil = null, lockoutStartedMs = null)
        }
    }

    fun afterSuccess(security: SecuritySettings): SecuritySettings =
        security.copy(failedAttempts = 0, lockoutUntil = null, lockoutStartedMs = null)
}
