package io.github.submark

import org.junit.Test
import org.junit.Assert.*
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil.request.ImageRequest
import io.github.submark.core.data.di.NetworkModule
import io.github.submark.core.data.network.AppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ImageTransportTest {
    @org.junit.Before fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)
    @org.junit.After fun tearDown() = Dispatchers.resetMain()

    @Test fun coilUsesApplicationClientForRemoteIcons() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = protectedImageLoader(context, NetworkModule.okHttpClient(AppInfo(context)))
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(404))
                val request = ImageRequest.Builder(context).data(server.url("/icon.png").toString()).size(32).build()
                withTimeout(10_000) { loader.execute(request) }
                val sent = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS))
                assertTrue(sent.getHeader("User-Agent").orEmpty().startsWith("SubMark/"))
            }
        } finally {
            loader.shutdown()
        }
    }
}
