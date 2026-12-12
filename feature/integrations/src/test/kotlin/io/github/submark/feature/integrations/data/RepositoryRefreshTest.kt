package io.github.submark.feature.integrations.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.time.SystemTimeProvider
import io.github.submark.core.database.SubMarkDatabase
import io.github.submark.feature.integrations.data.icons.IconPackService
import io.github.submark.feature.integrations.data.popular.PopularService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class RepositoryRefreshTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, SubMarkDatabase::class.java).allowMainThreadQueries().build()
    private val cache get() = File(context.filesDir, "popular").listFiles().orEmpty()
    private val started = CompletableDeferred<Unit>()
    private val resume = CountDownLatch(1)
    @Volatile private var delayResponse = false
    @Volatile private var unavailable = false
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        if (delayResponse) {
            started.complete(Unit)
            check(resume.await(10, TimeUnit.SECONDS))
        }
        val name = request.url.queryParameter("name")
        val body = if (request.url.encodedPath == "/icons") {
            """{"icons":[{"name":"App","url":"https://example.org/a.png"}]}"""
        } else {
            """{"subscriptions":[{"id":"one","name":"$name"}]}"""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (unavailable) 503 else 200).message("test").body(body.toResponseBody()).build()
    }.build()
    private val service = PopularService(context, db.popularRepositoryDao(), client, SystemTimeProvider(context))

    @After fun close() {
        resume.countDown()
        db.close()
    }

    @Test fun changingUrlIsolatesEvenAReappearingOldFileAndFailedRefresh() = runBlocking {
        val repo = service.addRepository("repo", "https://example.org/catalog?name=old", null)
        assertThat(service.loadCatalog().entries.single().name).isEqualTo("old")
        val oldFile = cache.single()
        val contents = oldFile.readBytes()
        val updated = service.updateRepository(repo.copy(url = "https://example.org/catalog?name=new"))
        assertThat(oldFile.exists()).isFalse()
        assertThat(updated.entryCount).isEqualTo(0)
        oldFile.writeBytes(contents)
        unavailable = true
        assertThat(service.loadCatalog().entries).isEmpty()
        unavailable = false
        assertThat(service.loadCatalog().entries.single().name).isEqualTo("new")
        val newFile = cache.single { it != oldFile }
        service.deleteRepository(updated)
        assertThat(newFile.exists()).isFalse()
    }

    @Test fun oldFetchCannotPublishAfterUrlChange() = runBlocking {
        val repo = service.addRepository("repo", "https://example.org/catalog?name=old", null)
        delayResponse = true
        val old = async { service.loadCatalog() }
        withTimeout(5_000) { started.await() }
        service.updateRepository(repo.copy(url = "https://example.org/catalog?name=new"))
        resume.countDown()
        assertThat(old.await().entries).isEmpty()
        assertThat(cache).isEmpty()
        assertThat(service.loadCatalog().entries.single().name).isEqualTo("new")
    }

    @Test fun successfulResponseAfterIconRepositoryDeletionIsDiscarded() = runBlocking {
        val packs = IconPackService(db.iconRepositoryDao(), client, Json, SystemTimeProvider(context))
        val repo = packs.add("test", "https://example.org/icons")
        delayResponse = true
        val result = async { packs.fetch(repo) }
        withTimeout(5_000) { started.await() }
        packs.delete(repo)
        resume.countDown()
        assertThat(result.await().exceptionOrNull()).isInstanceOf(NoSuchElementException::class.java)
        assertThat(db.iconRepositoryDao().getAll()).isEmpty()
    }
}
