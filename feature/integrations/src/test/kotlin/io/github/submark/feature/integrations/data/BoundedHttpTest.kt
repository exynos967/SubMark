package io.github.submark.feature.integrations.data

import io.github.submark.core.data.network.LARGE_JSON_LIMIT
import io.github.submark.core.data.network.ResponseTooLarge
import io.github.submark.core.data.network.executeBounded
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Test

class BoundedHttpTest {
    private val request = Request.Builder().url("https://example.org").build()
    private val client = OkHttpClient()

    private fun factory(create: () -> Call) = object : Call.Factory {
        override fun newCall(request: Request) = create()
    }

    @Test fun cancellationReachesPendingCall() = runBlocking {
        val pending = object : Call by client.newCall(request) {
            override fun enqueue(responseCallback: Callback) = Unit
        }
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            factory { pending }.executeBounded(request)
        }
        job.cancelAndJoin()
        assertThat(pending.isCanceled()).isTrue()
    }

    @Test fun unknownLengthsStopEarlyAndCloseForSuccessAndError() = runBlocking {
        for (code in listOf(200, 500)) {
            val input = Buffer().write(ByteArray(200_000))
            var closed = false
            val stream = object : ForwardingSource(input) {
                override fun close() { closed = true }
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source() = stream
            }
            val factory = factory {
                object : Call by client.newCall(request) {
                    override fun enqueue(responseCallback: Callback) {
                        val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(code).message("test").body(body).build()
                        responseCallback.onResponse(this, response)
                    }
                }
            }
            val result = catchingFailure { factory.executeBounded(request, if (code == 200) 100 else LARGE_JSON_LIMIT) }
            assertThat(result.exceptionOrNull()).isInstanceOf(ResponseTooLarge::class.java)
            assertThat(input.size).isGreaterThan(100_000L)
            assertThat(closed).isTrue()
        }
    }
}
