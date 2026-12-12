package io.github.submark.core.data.di

import org.junit.Test
import org.junit.Assert.*
import java.io.IOException
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class TransportSecurityTest {
    private val request = Request.Builder().url("https://example.org/api")
        .header("Authorization", "Bearer credential").header("X-Emby-Token", "credential").build()

    @Test fun redirectsCheckTransportAndOriginIncludingPort() {
        fun redirect(url: String) = NetworkModule.followUp(request, request.newBuilder().url(url).build(), "SubMark/test")
        assertThrows(IOException::class.java) { redirect("http://public.example.org") }
        assertEquals("credential", redirect("https://example.org/path").header("X-Emby-Token"))
        for (url in listOf("https://example.org:8443", "https://other.example.org", "http://192.168.1.1")) {
            val next = redirect(url)
            assertNull(next.header("Authorization"))
            assertNull(next.header("X-Emby-Token"))
        }
    }

    @Test fun clashHeaderSurvivesActualNetworkRequestAndRedirect() {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                first.enqueue(MockResponse().setResponseCode(302).addHeader("Location", second.url("/feed")))
                second.enqueue(MockResponse().setBody("ok"))
                val clash = request.newBuilder().url(first.url("/")).header("User-Agent", "clash.meta").build()
                NetworkModule.client("SubMark/test").newCall(clash).execute().use { assertTrue(it.isSuccessful) }
                assertEquals("clash.meta", first.takeRequest().getHeader("User-Agent"))
                val redirected = second.takeRequest()
                assertEquals("clash.meta", redirected.getHeader("User-Agent"))
                assertNull(redirected.getHeader("X-Emby-Token"))
            }
        }
        assertEquals("SubMark/test", NetworkModule.prepare(request, "SubMark/test").header("User-Agent"))
    }
}
