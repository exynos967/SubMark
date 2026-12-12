package io.github.submark.core.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.currency.FawazSource
import io.github.submark.core.data.currency.FrankfurterSource
import io.github.submark.core.model.RateProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test
import java.io.IOException
import java.time.LocalDate

class ExchangeRateSourceTest {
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
