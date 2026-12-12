package io.github.submark.core.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.currency.FawazSource
import io.github.submark.core.data.currency.FrankfurterSource
import io.github.submark.core.model.RateProvider
import io.github.submark.core.data.network.ResponseTooLarge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.mockwebserver.SocketPolicy
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test
import java.io.IOException
import java.time.LocalDate

class ExchangeRateSourceTest {
    @Test fun chunkedResponsesHaveDifferentDailyAndRangeLimits() = runBlocking {
        MockWebServer().use { server ->
            val client = OkHttpClient()
            val base = server.url("/").toString().trimEnd('/')
            val frank = FrankfurterSource(client, Json, base)
            val day = LocalDate.parse("2026-03-15")
            fun enqueue(bytes: Int) {
                val body = """{"rates":{}}""" + " ".repeat(bytes)
                server.enqueue(MockResponse().setChunkedBody(body, 8192))
            }
            enqueue(2 * 1024 * 1024)
            assertThat(runCatching { frank.latest() }.exceptionOrNull()).isInstanceOf(ResponseTooLarge::class.java)
            enqueue(2 * 1024 * 1024)
            assertThat(frank.range(day, day)).isEmpty()
            enqueue(8 * 1024 * 1024)
            assertThat(runCatching { frank.range(day, day) }.exceptionOrNull()).isInstanceOf(ResponseTooLarge::class.java)
        }
    }

    @Test fun cancellingRateFetchCancelsTheCall() = runBlocking {
        MockWebServer().use { server ->
            val started = CompletableDeferred<Call>()
            val client = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun callStart(call: Call) { started.complete(call) }
            }).build()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val source = FrankfurterSource(client, Json, server.url("/").toString().trimEnd('/'))
            val job = launch { source.latest() }
            val call = withTimeout(5_000) { started.await() }
            job.cancelAndJoin()
            assertThat(call.isCanceled()).isTrue()
        }
    }

    @Test fun badDatesAndFieldTypesBecomeIoFailures() = runTest {
        MockWebServer().use { server ->
            val base = server.url("/").toString().trimEnd('/')
            val client = OkHttpClient()
            val frank = FrankfurterSource(client, Json, base)
            val fawaz = FawazSource(client, Json, RateProvider.FAWAZ_JSDELIVR, base) { base }
            val day = LocalDate.parse("2026-03-15")
            suspend fun fails(body: String, request: suspend () -> Any) {
                server.enqueue(MockResponse().setBody(body))
                assertThat(runCatching { request() }.exceptionOrNull()).isInstanceOf(IOException::class.java)
            }
            fails("""{"date":"2026-02-31","rates":{}}""") { frank.latest() }
            fails("""{"date":[],"rates":{}}""") { frank.historical(day) }
            fails("""{"rates":{"bad":{}}}""") { frank.range(day, day) }
            fails("""{"rates":{"2026-03-15":[]}}""") { frank.range(day, day) }
            fails("""{"date":"invalid","usd":{}}""") { fawaz.latest() }
            fails("""{"date":"2026-03-15","usd":[]}""") { fawaz.historical(day) }
            fails("""{"date":"2026-03-15","usd":{"eur":{}}}""") { fawaz.latest() }
            server.enqueue(MockResponse().setBody("""{"date":"2026-03-15","usd":{"eur":0.92}}"""))
            assertThat(fawaz.latest().usdRates["EUR"]).isEqualTo("0.92".toBigDecimal())
        }
    }
}
