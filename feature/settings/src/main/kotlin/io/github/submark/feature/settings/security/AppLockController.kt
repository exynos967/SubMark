package io.github.submark.feature.settings.security

import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.data.time.TimeProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

sealed interface VerifyResult {
    data object Success : VerifyResult
    data class Wrong(val attemptsLeft: Int) : VerifyResult
    data class LockedOut(val until: Instant) : VerifyResult
}

/**
 * App lock state and passcode operations shared by the lock screen, the security settings and the app shell.
 * The app shell locks on cold start and when [shouldLock] says the background grace period has passed,
 * provided [isLockEnabled] is true.
 */
@Singleton
class AppLockController internal constructor(
    private val settings: SettingsRepository,
    private val time: TimeProvider,
    private val hashDispatcher: CoroutineDispatcher,
) {
    @Inject constructor(settings: SettingsRepository, time: TimeProvider) : this(settings, time, Dispatchers.Default)

    val isLockEnabled: Flow<Boolean> = settings.settings.map { it.security.hasPasscode }.distinctUntilChanged()

    /** Biometric unlock is only honoured while a passcode exists. */
    val isBiometricEnabled: Flow<Boolean> =
        settings.settings.map { it.security.hasPasscode && it.security.biometricEnabled }.distinctUntilChanged()


    suspend fun lockedUntil(): Instant? =
        LockoutPolicy.lockedUntil(settings.settings.first().security, time.now(), time.elapsedRealtimeMs())

    suspend fun verify(code: String): VerifyResult {
        val security = settings.settings.first().security
        val now = time.now()
        LockoutPolicy.lockedUntil(security, now, time.elapsedRealtimeMs())?.let { return VerifyResult.LockedOut(it) }
        check(!security.recoveryRequired)
        val hash = security.passcodeHash ?: return VerifyResult.Success
        val salt = security.passcodeSalt.orEmpty()
        val ok = withContext(hashDispatcher) { PasscodeHasher.verify(code, hash, salt) }
        if (ok) {
            settings.updateSecurity(LockoutPolicy::afterSuccess)
            return VerifyResult.Success
        }
        settings.updateSecurity { LockoutPolicy.afterFailure(it, now, time.elapsedRealtimeMs()) }
        val updated = settings.settings.first().security
        return LockoutPolicy.lockedUntil(updated, now, time.elapsedRealtimeMs())?.let { VerifyResult.LockedOut(it) }
            ?: VerifyResult.Wrong(LockoutPolicy.MAX_ATTEMPTS - updated.failedAttempts)
    }

    suspend fun setPasscode(code: String, beforeWrite: () -> Boolean) {
        val hashed = withContext(hashDispatcher) { PasscodeHasher.hash(code) }
        if (!beforeWrite()) return
        settings.updateSecurity {
            LockoutPolicy.afterSuccess(it).copy(passcodeHash = hashed.hash, passcodeSalt = hashed.salt)
        }
    }

    suspend fun removePasscode() {
        settings.updateSecurity { io.github.submark.core.data.settings.SecuritySettings() }
    }

    suspend fun setBiometricEnabled(enabled: Boolean) {
        settings.updateSecurity { it.copy(biometricEnabled = enabled && it.hasPasscode) }
    }

    suspend fun onBiometricSuccess() {
        settings.updateSecurity(LockoutPolicy::afterSuccess)
    }

    companion object {
        fun shouldLock(backgroundedAt: Long, now: Long): Boolean =
            now < backgroundedAt || now - backgroundedAt >= GRACE_PERIOD.toMillis()

        val GRACE_PERIOD: Duration = Duration.ofSeconds(30)
    }
}
