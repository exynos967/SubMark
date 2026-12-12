package io.github.submark.feature.integrations.data.popular

import io.github.submark.feature.integrations.data.catchingFailure
import io.github.submark.core.data.network.LARGE_JSON_LIMIT
import io.github.submark.core.data.network.executeBounded
import io.github.submark.core.data.network.ResponseTooLarge
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.database.dao.PopularRepositoryDao
import io.github.submark.core.model.PopularRepository
import io.github.submark.core.model.newId
import io.github.submark.core.data.time.TimeProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString.Companion.encodeUtf8
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton

/** Errors surfaced by [PopularService]; mapping to localized strings happens in the UI layer. */
sealed interface CatalogError {
    data object InvalidUrl : CatalogError
    data class Http(val code: Int) : CatalogError
    data object Network : CatalogError
    data object Parse : CatalogError
}

typealias CatalogResult<T> = Result<T>

/** Fetches, caches (raw JSON on disk, 24 h TTL) and merges popular-subscription catalogues. */
@Singleton
class PopularService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: PopularRepositoryDao,
    private val client: OkHttpClient,
    private val time: TimeProvider,
) {
    // Serialize the short DB/cache transitions, never the network request.
    private val cacheLock = Mutex()

    fun observeRepositories() = dao.observeAll()

    suspend fun getRepository(id: String): PopularRepository? = dao.getAll().firstOrNull { it.id == id }

    suspend fun addRepository(name: String, url: String, description: String?): PopularRepository {
        val order = (dao.getAll().maxOfOrNull { it.sortOrder } ?: -1) + 1
        val repo = PopularRepository(id = newId(), name = name.trim(), url = url.trim(), description = description?.trim()?.takeIf { it.isNotEmpty() }, sortOrder = order)
        dao.upsert(repo)
        return repo
    }

    suspend fun updateRepository(repo: PopularRepository): PopularRepository = withContext(Dispatchers.IO) {
        cacheLock.withLock {
            val current = checkNotNull(getRepository(repo.id))
            val edited = current.copy(name = repo.name, url = repo.url, description = repo.description)
            val updated = if (current.url == repo.url) edited else {
                invalidate(current)
                edited.copy(entryCount = 0, lastFetchedAt = null, lastError = null)
            }
            dao.upsert(updated)
            updated
        }
    }

    suspend fun setEnabled(repo: PopularRepository, enabled: Boolean) = cacheLock.withLock {
        getRepository(repo.id)?.let { dao.upsert(it.copy(enabled = enabled)) }
    }

    suspend fun reorder(orderedIds: List<String>) = cacheLock.withLock {
        val existing = dao.getAll().associateBy { it.id }
        orderedIds.mapIndexedNotNull { index, id -> existing[id]?.copy(sortOrder = index) }
            .takeIf { it.isNotEmpty() }?.let { dao.upsertAll(it) }
    }

    suspend fun deleteRepository(repo: PopularRepository) = withContext(Dispatchers.IO) {
        cacheLock.withLock {
            val current = getRepository(repo.id) ?: return@withLock
            dao.delete(current)
            invalidate(current)
        }
    }

    suspend fun clearCaches() = withContext(Dispatchers.IO) {
        cacheLock.withLock {
            cacheDir().listFiles()?.forEach { it.delete() }
            dao.clearFetchState()
        }
    }

    /** Fetches [url] and parses it; used both by "validate URL" and by refresh. */
    suspend fun fetchAndParse(url: String): CatalogResult<PopularCatalog> = withContext(Dispatchers.IO) {
        if (!io.github.submark.core.data.network.HostRules.allowed(url)) {
            return@withContext Result.failure(CatalogFetchException(CatalogError.InvalidUrl))
        }
        val body = try {
            client.executeBounded(Request.Builder().url(url).get().build(), limit = LARGE_JSON_LIMIT).let { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(CatalogFetchException(CatalogError.Http(resp.code)))
                }
                resp.body ?: return@withContext Result.failure(CatalogFetchException(CatalogError.Parse))
            }
        } catch (e: ResponseTooLarge) {
            return@withContext Result.failure(e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext Result.failure(CatalogFetchException(CatalogError.Network))
        }
        val catalog = CatalogParser.parse(body)
            ?: return@withContext Result.failure(CatalogFetchException(CatalogError.Parse))
        Result.success(catalog)
    }

    private fun readCache(repo: PopularRepository): String? {
        val file = cacheFile(repo)
        if (!file.exists() || Duration.ofMillis(System.currentTimeMillis() - file.lastModified()) > TTL) return null
        return catchingFailure { file.readText() }.getOrNull()
    }

    /**
     * Loads the merged catalogue of all enabled repositories.
     * Fresh disk cache wins; per-repository failures are recorded on the row and skipped.
     * @return entries merged (first repository wins per id) + count of repositories that failed to load.
     */
    suspend fun loadCatalog(forceRefresh: Boolean = false): LoadedCatalog = withContext(Dispatchers.IO) {
        val repos = dao.getAll().filter { it.enabled }
        val catalogs = mutableMapOf<Pair<String, String>, PopularCatalog>()
        var failures = 0
        for (repo in repos) {
            val identity = repo.id to repo.url
            val cached = if (forceRefresh) null else cacheLock.withLock { readCache(repo) }
            val parsed = cached?.let(CatalogParser::parse)
            if (parsed != null) {
                catalogs[identity] = parsed
                continue
            }
            fetchAndParse(repo.url)
                .onSuccess { catalog ->
                    cacheLock.withLock {
                        if (dao.recordFetch(repo.id, repo.url, time.now(), catalog.subscriptions.size, null) == 1) {
                            catalogs[identity] = catalog
                            catchingFailure { cacheFile(repo).writeText(serialize(catalog)) }
                        }
                    }
                }
                .onFailure { e ->
                    failures++
                    val message = (e as? CatalogFetchException)?.error?.let { it.toString() } ?: if (e is ResponseTooLarge) "ResponseTooLarge" else "Network"
                    dao.recordFetch(repo.id, repo.url, time.now(), null, message)
                }
        }
        val current = dao.getAll().filter { it.enabled }
        val ordered = current.mapNotNull { catalogs[it.id to it.url] }
        LoadedCatalog(CatalogParser.merge(ordered), failures, current.isEmpty())
    }

    data class LoadedCatalog(val entries: List<CatalogEntry>, val failures: Int, val noRepositories: Boolean)

    /** Serializes a parsed catalogue back to JSON for the disk cache. */
    fun serialize(catalog: PopularCatalog): String =
        kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(PopularCatalog.serializer(), catalog)

    private fun cacheDir(): File = File(context.filesDir, "popular").apply { mkdirs() }

    private fun cacheFile(repo: PopularRepository): File {
        val id = repo.id.encodeUtf8().sha256().hex()
        val url = repo.url.encodeUtf8().sha256().hex()
        return File(cacheDir(), "$id-$url.json")
    }

    private fun invalidate(repo: PopularRepository) {
        cacheFile(repo).delete()
        // Legacy caches were keyed only by id; never interpret an imported id as a path.
        cacheDir().listFiles()?.firstOrNull { it.name == "${repo.id}.json" }?.delete()
    }

    companion object {
        val TTL: Duration = Duration.ofHours(24)
    }
}

class CatalogFetchException(val error: CatalogError) : Exception(error.toString())
