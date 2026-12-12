package io.github.submark.feature.settings.security

import org.junit.Test
import org.junit.Assert.*
import io.github.submark.core.data.settings.SecuritySettings
import java.time.Instant

class AppLockTimingTest {
    @Test fun graceExpiresAtBoundaryAndOnClockReset() {
        assertFalse(AppLockController.shouldLock(1000, 30999))
        assertTrue(AppLockController.shouldLock(1000, 31000))
        assertTrue(AppLockController.shouldLock(1000, 999))
    }

    @Test fun persistedPenaltyFollowsElapsedTimeEvenIfWallClockChanges() {
        val now = Instant.EPOCH
        var state = SecuritySettings()
        repeat(LockoutPolicy.MAX_ATTEMPTS) { state = LockoutPolicy.afterFailure(state, now, 100000) }
        for (wall in listOf(now.minusSeconds(3600), now.plusSeconds(3600))) {
            assertEquals(wall.plusMillis(1), LockoutPolicy.lockedUntil(state, wall, 129999))
            assertNull(LockoutPolicy.lockedUntil(state, wall, 130000))
        }
        assertNotNull(LockoutPolicy.lockedUntil(state, now, 1000))
    }
}
