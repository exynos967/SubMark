package io.github.submark.feature.backup.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.model.BackupProfile
import kotlinx.serialization.json.Json
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class WebDavSafetyTest {
    @Test fun connectionProbesBaseBeforeCreatingDefaultFolderAndBoundsChunkedText() = runBlocking {
        MockWebServer().use { server ->
            val base = server.url("/dav/")
            val profile = BackupProfile(name = "test", username = "user", serverUrl = base.toString(),
                allowHttpLocal = true, createdAt = Instant.EPOCH)
            val client = WebDavClient(OkHttpClient())
            server.enqueue(MockResponse().setResponseCode(207).setBody(
                """<multistatus><response><href>/dav/</href></response></multistatus>"""))
            server.enqueue(MockResponse().setResponseCode(404))
            repeat(2) { server.enqueue(MockResponse()) }
            server.enqueue(MockResponse().setBody("submark-probe"))
            server.enqueue(MockResponse())
            val results = client.testConnection(profile, "test")
            assertThat(results.map { it.ok }).containsExactly(true, true, true, true, true)
            assertThat(server.takeRequest().path).isEqualTo("/dav/")
            assertThat(server.takeRequest().path).isEqualTo("/dav/SubMark")
            assertThat(server.takeRequest().method).isEqualTo("MKCOL")
            server.enqueue(MockResponse().setChunkedBody("a".repeat(ExportImport.MAX_TEXT + 1), 4096))
            val error = runCatching { client.getText(profile, "test", base) }.exceptionOrNull()
            assertThat((error as WebDavException).error).isEqualTo(WebDavError.PayloadTooLarge)
        }
    }
    @Test fun failedVerificationAlwaysDeletesProbeAndRetainsFirstFailure() = runBlocking {
        MockWebServer().use { server ->
            val base = server.url("/dav/")
            val profile = BackupProfile(name = "test", username = "user", serverUrl = base.toString(), remotePath = "",
                allowHttpLocal = true, createdAt = Instant.EPOCH)
            val client = WebDavClient(OkHttpClient())
            val responses = listOf(
                MockResponse().setBody("submark-probe\n") to WebDavError.MalformedResponse,
                MockResponse().setResponseCode(403).setStatus("HTTP/1.1 403 Forbidden") to WebDavError.Http(403, "Forbidden"),
                MockResponse().setChunkedBody("x".repeat(ExportImport.MAX_TEXT + 1), 4096) to WebDavError.PayloadTooLarge,
            )
            for ((response, expected) in responses) {
                server.enqueue(MockResponse().setResponseCode(207).setBody(
                    """<multistatus><response><href>/dav/</href></response></multistatus>"""))
                server.enqueue(MockResponse())
                server.enqueue(response)
                server.enqueue(MockResponse().setResponseCode(500))
                val results = client.testConnection(profile, "test")
                assertThat(results.first { !it.ok }.error).isEqualTo(expected)
                assertThat(results.last().step).isEqualTo(WebDavClient.TestStep.DELETE_PROBE)
                assertThat(List(4) { server.takeRequest().method }).containsExactly("PROPFIND", "PUT", "GET", "DELETE").inOrder()
            }
        }
    }

    @Test fun manifestLimitIsNotSwallowedAsCorruptEntry() = runBlocking {
        MockWebServer().use { server ->
            val root = server.url("/dav/")
            val profile = BackupProfile(name = "test", username = "user", serverUrl = root.toString(),
                allowHttpLocal = true, createdAt = Instant.EPOCH)
            server.enqueue(MockResponse().setResponseCode(207).setBody(
                """<multistatus><response><href>/dav/a.manifest.json</href></response></multistatus>"""))
            server.enqueue(MockResponse().setChunkedBody("a".repeat(ExportImport.MAX_TEXT + 1), 4096))
            val result = listManifests(WebDavClient(OkHttpClient()), profile, "test", root, Json)
            assertThat(result.errorOrNull()).isEqualTo(DataError.Invalid(InvalidReason.PAYLOAD_TOO_LARGE))
        }
    }
}
