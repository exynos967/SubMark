package io.github.submark.feature.backup.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.model.BackupProfile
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
            repeat(4) { server.enqueue(MockResponse().setResponseCode(200)) }
            val results = client.testConnection(profile, "test")
            assertThat(results.map { it.ok }).containsExactly(true, true, true, true, true)
            assertThat(server.takeRequest().path).isEqualTo("/dav/")
            assertThat(server.takeRequest().path).isEqualTo("/dav/SubMark")
            assertThat(server.takeRequest().method).isEqualTo("MKCOL")
            server.enqueue(MockResponse().setChunkedBody("a".repeat(ExportImport.MAX_TEXT + 1), 4096))
            val error = runCatching { client.getText(profile, "test", base) }.exceptionOrNull()
            assertThat(error).isInstanceOf(WebDavException::class.java)
        }
    }
}
