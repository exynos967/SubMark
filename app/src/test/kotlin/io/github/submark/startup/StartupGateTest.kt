package io.github.submark.startup

import org.junit.Test
import org.junit.Assert.*
import kotlinx.coroutines.runBlocking

class StartupGateTest {
    @Test fun failedSeedCanRetryAndHooksOnlyRunOnce() = runBlocking {
        val gate = StartupGate()
        var hooks = 0
        gate.start({ false }) { hooks++ }
        assertEquals(StartupState.FAILED, gate.state.value)
        assertEquals(0, hooks)
        repeat(2) { gate.start({ true }) { hooks++ } }
        assertEquals(StartupState.READY, gate.state.value)
        assertEquals(1, hooks)
    }
}
