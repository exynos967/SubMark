package io.github.submark.core.data.settings

import org.junit.Test
import org.junit.Assert.*

class AuthSessionTest {
    @Test fun lateAuthenticationCannotUnlockANewerSessionEvenIfAlreadyLocked() {
        val session = AuthSession()
        val previous = session.generation
        session.lock()
        assertFalse(session.unlock(previous))
        assertFalse(session.unlocked)
        val current = session.generation
        assertTrue(session.unlock(current))
        session.lock()
        assertFalse(session.unlock(current))
        assertFalse(session.unlocked)
    }
}
