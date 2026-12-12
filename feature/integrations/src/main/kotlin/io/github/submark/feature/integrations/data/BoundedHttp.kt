package io.github.submark.feature.integrations.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import kotlin.coroutines.resumeWithException

internal const val CATALOG_LIMIT = 8L * 1024 * 1024
internal class ResponseTooLarge(limit: Long) : IOException("Response exceeds $limit bytes")
internal data class HttpPayload(val code: Int, val headers: Headers, val body: String?) {
    val isSuccessful get() = code in 200..299
}

internal inline fun <T> catchingFailure(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

internal inline fun <T, R> Result<T>.mapFailureSafe(transform: (T) -> R): Result<R> =
    catchingFailure { transform(getOrThrow()) }

internal suspend fun Call.Factory.executeBounded(
    request: Request,
    limit: Long = 2L * 1024 * 1024,
    headersOnly: Boolean = false,
): HttpPayload = suspendCancellableCoroutine { continuation ->
    val call = newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) {
            // Keep cancellation attached until the last byte has been read and the body closed.
            val result = try {
                response.use {
                    val max = if (it.isSuccessful) limit else 64L * 1024
                    val text = if (headersOnly) null else it.body?.let { body ->
                        if (body.contentLength() > max) throw ResponseTooLarge(max)
                        val buffer = Buffer()
                        val source = body.source()
                        while (source.read(buffer, minOf(8192L, max - buffer.size + 1)) != -1L) {
                            if (buffer.size > max) throw ResponseTooLarge(max)
                        }
                        buffer.readString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
                            .removePrefix("\uFEFF")
                    }
                    Result.success(HttpPayload(it.code, it.headers, text))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
            continuation.resumeWith(result)
        }
    })
}
