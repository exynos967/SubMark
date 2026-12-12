package io.github.submark.feature.share.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import io.github.submark.core.ui.component.LocalAppLocked
import io.github.submark.core.ui.component.LocalIsUnlocked
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun rememberPosterTask(): PosterTask {
    val scope = rememberCoroutineScope()
    val isUnlocked by rememberUpdatedState(LocalIsUnlocked.current)
    val task = remember(scope) { PosterTask(scope) { isUnlocked() } }
    val locked = LocalAppLocked.current
    DisposableEffect(task, locked) {
        if (locked) task.cancel()
        onDispose { task.cancel() }
    }
    return task
}

internal class PosterTask(private val scope: CoroutineScope, private val isUnlocked: () -> Boolean) {
    private var job: Job? = null

    fun launch(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch {
            ensureUnlocked()
            block()
        }
    }

    fun cancel() { job?.cancel() }

    // Cancellation also invalidates a previous job if the app has already been unlocked again.
    suspend fun ensureUnlocked() {
        currentCoroutineContext().ensureActive()
        if (!isUnlocked()) throw CancellationException("App locked")
    }
}
