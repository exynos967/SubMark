package io.github.submark.feature.share.ui

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Test

class PosterTaskTest {
    @Test fun relockCancelsPendingCaptureEvenIfUserUnlocksBeforeItReturns() = runTest {
        var unlocked = true
        val task = PosterTask(this) { unlocked }
        val started = CompletableDeferred<Unit>()
        val capture = CompletableDeferred<Unit>()
        var shared = false
        task.launch {
            started.complete(Unit)
            // A capture API may catch cancellation and return a cached result.
            runCatching { capture.await() }
            task.ensureUnlocked()
            shared = true
        }
        started.await()
        unlocked = false
        task.cancel()
        unlocked = true
        capture.complete(Unit)
        testScheduler.runCurrent()
        assertThat(shared).isFalse()
        task.launch { shared = true }
        testScheduler.runCurrent()
        assertThat(shared).isTrue()
    }

    @Test fun finalCheckBlocksDeliveryBeforeRecompositionAndRejectsNewWorkWhileLocked() = runTest {
        var unlocked = true
        val task = PosterTask(this) { unlocked }
        val ready = CompletableDeferred<Unit>()
        val result = CompletableDeferred<Unit>()
        var delivered = false
        task.launch {
            ready.complete(Unit)
            result.await()
            task.ensureUnlocked()
            delivered = true
        }
        ready.await()
        unlocked = false
        result.complete(Unit)
        testScheduler.runCurrent()
        assertThat(delivered).isFalse()
        task.launch { delivered = true }
        testScheduler.runCurrent()
        assertThat(delivered).isFalse()
    }
}
