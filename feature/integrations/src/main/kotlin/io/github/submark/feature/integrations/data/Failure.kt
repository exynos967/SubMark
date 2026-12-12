package io.github.submark.feature.integrations.data

import kotlinx.coroutines.CancellationException

/** Preserve cancellation across parsing and storage result boundaries. */
internal inline fun <T> catchingFailure(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

internal inline fun <T, R> Result<T>.mapFailureSafe(transform: (T) -> R): Result<R> =
    catchingFailure { transform(getOrThrow()) }
