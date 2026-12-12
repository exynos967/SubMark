package io.github.submark.feature.integrations.panel.data

import io.github.submark.core.data.network.HostRules
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.map
import io.github.submark.core.data.secret.SecretStore
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.database.dao.ApiBudgetDao
import io.github.submark.core.database.dao.ServiceConnectionDao
import io.github.submark.core.model.ApiBudgetConfig
import io.github.submark.core.model.ApiServiceType
import io.github.submark.core.model.SecretKeys
import io.github.submark.core.model.ServiceConnection
import io.github.submark.core.model.ServiceType
import io.github.submark.core.model.newId
import io.github.submark.feature.integrations.panel.data.budget.DeepSeekClient
import io.github.submark.feature.integrations.panel.data.budget.NewApiClient
import io.github.submark.feature.integrations.panel.data.budget.PackyClient
import io.github.submark.feature.integrations.panel.data.budget.ZaiClient
import io.github.submark.feature.integrations.panel.data.service.ClashClient
import io.github.submark.feature.integrations.panel.data.service.EmbyClient
import kotlinx.coroutines.flow.Flow
import java.math.BigDecimal
import javax.inject.Inject
import javax.inject.Singleton

/** Form fields for creating/updating an API budget config (secret handled separately). */
data class ApiBudgetForm(
    val id: String? = null,
    val name: String,
    val serviceType: ApiServiceType,
    val apiKey: String,
    val baseUrl: String?,
    val userId: String?,
    val currencyCode: String,
    val monthlyBudget: BigDecimal?,
    val dailyBudget: BigDecimal?,
    val alertThreshold: Int,
    val enabled: Boolean,
)

/** Form fields for creating/updating a service connection (secrets handled separately). */
data class ServiceConnectionForm(
    val id: String? = null,
    val name: String,
    val type: ServiceType,
    val url: String,
    val username: String?,
    val password: String?,
    val apiKey: String?,
    val enabled: Boolean,
    val autoRefresh: Boolean,
    val refreshIntervalMinutes: Int,
    val colorHex: String?,
    val useApiKey: Boolean,
)

internal fun ApiBudgetForm.matches(old: ApiBudgetConfig?) =
    old != null && old.serviceType == serviceType && HostRules.target(old.baseUrl) == HostRules.target(baseUrl) &&
        old.userId.orEmpty().trim() == userId.orEmpty().trim()

internal fun ApiBudgetForm.retainedSnapshot(old: ApiBudgetConfig?, storedKey: String?): String? =
    old?.takeIf { matches(it) && (apiKey.isBlank() || apiKey.trim() == storedKey) }?.snapshotJson

internal fun ServiceConnectionForm.matches(old: ServiceConnection?) =
    old != null && old.type == type && old.username.orEmpty().trim() == username.orEmpty().trim() &&
        HostRules.target(old.url, type != ServiceType.CLASH) == HostRules.target(url, type != ServiceType.CLASH)

internal fun ServiceConnectionForm.obsoleteSecrets(id: String, sameTarget: Boolean) = buildSet {
    if (!sameTarget || type != ServiceType.EMBY || useApiKey) add(SecretKeys.servicePassword(id))
    if (!sameTarget || type != ServiceType.EMBY || !useApiKey) add(SecretKeys.serviceApiKey(id))
    if (!sameTarget) add(SecretKeys.serviceUrl(id))
}

internal fun ServiceConnection.redacted() = copy(url = HostRules.redacted(url, type == ServiceType.CLASH))

/**
 * Panel data access: budget configs + service connections, their secrets, and live refresh
 * against providers. Secrets never enter the database or the snapshot JSON.
 */
@Singleton
class PanelRepository @Inject constructor(
    private val apiBudgetDao: ApiBudgetDao,
    private val serviceDao: ServiceConnectionDao,
    private val secretStore: SecretStore,
    private val time: TimeProvider,
    private val deepSeek: DeepSeekClient,
    private val newApi: NewApiClient,
    private val packy: PackyClient,
    private val zai: ZaiClient,
    private val clash: ClashClient,
    private val emby: EmbyClient,
) {
    private val credentials = Mutex()

    fun observeBudgets(): Flow<List<ApiBudgetConfig>> = apiBudgetDao.observeAll()
    fun observeServices(): Flow<List<ServiceConnection>> = serviceDao.observeAll().map { rows ->
        rows.map { row ->
            if (row.redacted().url != row.url) getService(row.id)
            row.redacted()
        }
    }

    suspend fun getBudget(id: String): ApiBudgetConfig? = apiBudgetDao.get(id)
    suspend fun getService(id: String): ServiceConnection? = credentials.withLock { loadService(id) }

    private suspend fun loadService(id: String): ServiceConnection? {
        val row = serviceDao.get(id) ?: return null
        val safe = row.redacted()
        if (safe.url != row.url) {
            secretStore.put(SecretKeys.serviceUrl(id), row.url)
            return row.takeIf { serviceDao.redactUrl(id, row.url, safe.url) == 1 }
        }
        val url = secretStore.get(SecretKeys.serviceUrl(id)) ?: return row
        return row.copy(url = url).takeIf { it.redacted().url == row.url } ?: row
    }

    suspend fun budgetSecret(id: String): String? = secretStore.get(SecretKeys.apiBudget(id))
    suspend fun servicePassword(id: String): String? = secretStore.get(SecretKeys.servicePassword(id))
    suspend fun serviceApiKey(id: String): String? = secretStore.get(SecretKeys.serviceApiKey(id))

    /** Creates or updates a budget config; stores the secret when non-blank (blank keeps the old one). */
    suspend fun saveBudget(form: ApiBudgetForm): ApiBudgetConfig = credentials.withLock {
        require(form.baseUrl.isNullOrBlank() || HostRules.allowedBudgetBase(form.baseUrl))
        val existing = form.id?.let { apiBudgetDao.get(it) }
        require(form.apiKey.isNotBlank() || (existing != null && form.matches(existing) && !budgetSecret(existing.id).isNullOrBlank()))
        val now = time.now()
        // One config per service type (also enforced by the unique index).
        if (existing == null || existing.serviceType != form.serviceType) {
            val clashing = apiBudgetDao.getAll().firstOrNull { it.serviceType == form.serviceType && it.id != form.id }
            if (clashing != null) throw DuplicateServiceTypeException(form.serviceType)
        }
        // Dropping the snapshot rotates both the month baseline and the notification scope.
        val retained = form.retainedSnapshot(existing, existing?.let { budgetSecret(it.id) })
        val config = ApiBudgetConfig(
            id = existing?.id ?: newId(),
            name = form.name.trim(),
            serviceType = form.serviceType,
            baseUrl = form.baseUrl?.trim()?.ifBlank { null },
            userId = form.userId?.trim()?.ifBlank { null },
            currencyCode = form.currencyCode.trim().uppercase().ifBlank { "USD" },
            monthlyBudget = form.monthlyBudget,
            dailyBudget = form.dailyBudget,
            alertThreshold = form.alertThreshold,
            enabled = form.enabled,
            lastUpdatedAt = existing?.lastUpdatedAt,
            lastError = existing?.lastError,
            snapshotJson = retained,
            createdAt = existing?.createdAt ?: now,
        )
        if (!form.matches(existing)) secretStore.remove(SecretKeys.apiBudget(config.id))
        if (existing == null) apiBudgetDao.upsert(config) else check(apiBudgetDao.update(config) == 1)
        if (form.apiKey.isNotBlank()) secretStore.put(SecretKeys.apiBudget(config.id), form.apiKey.trim())
        return config
    }

    suspend fun deleteBudget(id: String) {
        apiBudgetDao.get(id)?.let { apiBudgetDao.delete(it) }
        secretStore.remove(SecretKeys.apiBudget(id))
    }

    /** Only the selected method can reuse a secret for the same target. */
    suspend fun saveService(form: ServiceConnectionForm): ServiceConnection = credentials.withLock {
        require(HostRules.allowed(form.url))
        val existing = form.id?.let { loadService(it) }
        val now = time.now()
        val connection = ServiceConnection(
            id = existing?.id ?: newId(),
            name = form.name.trim(),
            type = form.type,
            url = form.url.trim(),
            username = form.username?.trim()?.ifBlank { null },
            enabled = form.enabled,
            autoRefresh = form.autoRefresh,
            refreshIntervalMinutes = form.refreshIntervalMinutes.coerceAtLeast(15),
            colorHex = form.colorHex,
            lastRefreshAt = existing?.lastRefreshAt,
            lastError = existing?.lastError,
            snapshotJson = existing?.takeIf(form::matches)?.snapshotJson,
            sortOrder = existing?.sortOrder ?: 0,
            createdAt = existing?.createdAt ?: now,
        )
        val id = connection.id
        val password = SecretKeys.servicePassword(id)
        val apiKey = SecretKeys.serviceApiKey(id)
        val same = form.matches(existing)
        val emby = form.type == ServiceType.EMBY
        if (emby) {
            val (pass, key) = resolveEmby(form, existing)
            require(!key.isNullOrBlank() || (!pass.isNullOrBlank() && !form.username.isNullOrBlank()))
        }
        val remove = form.obsoleteSecrets(id, same)
        if (remove.isNotEmpty()) secretStore.removeAll(remove)
        val safe = connection.redacted()
        if (existing == null) serviceDao.upsert(safe) else check(serviceDao.update(safe) == 1)
        secretStore.put(SecretKeys.serviceUrl(id), connection.url)
        if (emby && form.useApiKey && !form.apiKey.isNullOrBlank()) secretStore.put(apiKey, form.apiKey.trim())
        if (emby && !form.useApiKey && !form.password.isNullOrBlank()) secretStore.put(password, form.password)
        return connection
    }

    suspend fun deleteService(id: String) {
        serviceDao.get(id)?.let { serviceDao.delete(it) }
        secretStore.remove(SecretKeys.serviceUrl(id))
        secretStore.remove(SecretKeys.servicePassword(id))
        secretStore.remove(SecretKeys.serviceApiKey(id))
    }

    suspend fun setBudgetEnabled(id: String, enabled: Boolean) {
        apiBudgetDao.setEnabled(id, enabled)
    }

    suspend fun setServiceEnabled(id: String, enabled: Boolean) {
        serviceDao.setEnabled(id, enabled)
    }

    /** Fetches the provider payload for [config] and persists the snapshot (or the error). */
    suspend fun refreshBudget(config: ApiBudgetConfig): Result<BudgetSnapshot> {
        val key = credentials.withLock {
            if (apiBudgetDao.get(config.id) != config) return Result.failure(PanelFetchException(PanelErrorReason.MISSING_CONFIG))
            budgetSecret(config.id)
        }
        if (key.isNullOrBlank()) {
            val err = PanelFetchException(PanelErrorReason.MISSING_CONFIG)
            recordBudgetError(config, key, err)
            return Result.failure(err)
        }
        return try {
            val snapshot = fetchBudgetSnapshot(config, key).withBaseline(
                config.snapshotJson?.let(SnapshotCodec::decodeBudget), java.time.YearMonth.from(time.today()),
            )
            if (!updateBudget(config, key, config.copy(
                snapshotJson = SnapshotCodec.encodeBudget(snapshot),
                lastUpdatedAt = snapshot.fetchedAt,
                lastError = null,
            ))) return Result.failure(PanelFetchException(PanelErrorReason.MISSING_CONFIG))
            Result.success(snapshot)
        } catch (e: PanelFetchException) {
            recordBudgetError(config, key, e)
            Result.failure(e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val err = PanelFetchException(PanelErrorReason.UNKNOWN, e.message, e)
            recordBudgetError(config, key, err)
            Result.failure(err)
        }
    }

    /** Fetch without persisting — used by the edit screen's "Test connection". */
    suspend fun testBudget(form: ApiBudgetForm): BudgetSnapshot {
        require(form.baseUrl.isNullOrBlank() || HostRules.allowedBudgetBase(form.baseUrl))
        val key = form.apiKey.ifBlank {
            credentials.withLock { form.id?.takeIf { form.matches(apiBudgetDao.get(it)) }?.let { budgetSecret(it) } }
        }
        if (key.isNullOrBlank()) throw PanelFetchException(PanelErrorReason.MISSING_CONFIG)
        val probe = ApiBudgetConfig(
            id = form.id ?: "probe",
            name = form.name,
            serviceType = form.serviceType,
            baseUrl = form.baseUrl?.trim()?.ifBlank { null },
            userId = form.userId?.trim()?.ifBlank { null },
            currencyCode = form.currencyCode,
            monthlyBudget = form.monthlyBudget,
            dailyBudget = form.dailyBudget,
            alertThreshold = form.alertThreshold,
            enabled = form.enabled,
            createdAt = time.now(),
        )
        return fetchBudgetSnapshot(probe, key)
    }

    private suspend fun fetchBudgetSnapshot(config: ApiBudgetConfig, key: String): BudgetSnapshot {
        if (!config.baseUrl.isNullOrBlank() && !HostRules.allowedBudgetBase(config.baseUrl.orEmpty())) {
            throw PanelFetchException(PanelErrorReason.MISSING_CONFIG)
        }
        val now = time.now()
        return when (config.serviceType) {
            ApiServiceType.DEEPSEEK -> deepSeek.fetch(key, now)
            ApiServiceType.NEWAPI -> {
                val base = config.baseUrl ?: throw PanelFetchException(PanelErrorReason.MISSING_CONFIG)
                newApi.fetch(key, base, config.userId, now)
            }
            ApiServiceType.VAPI -> {
                val base = config.baseUrl ?: NewApiClient.VAPI_DEFAULT_BASE_URL
                newApi.fetch(key, base, config.userId, now).copy(serviceType = "VAPI")
            }
            ApiServiceType.PACKY -> packy.fetch(key, config.baseUrl, now)
            ApiServiceType.ZAI -> zai.fetch(key, now).snapshot
        }
    }

    /** Fetches the service connection payload and persists it (or the error). */
    suspend fun refreshService(row: ServiceConnection): Result<ServiceSnapshot> {
        val (connection, password, key) = credentials.withLock {
            val current = loadService(row.id) ?: return Result.failure(PanelFetchException(PanelErrorReason.MISSING_CONFIG))
            Triple(current, servicePassword(row.id), serviceApiKey(row.id))
        }
        return try {
            val snapshot = fetchServiceSnapshot(connection, password, key)
            if (!updateService(connection, password, key, connection.copy(
                snapshotJson = when (snapshot) {
                    is ClashSnapshot -> SnapshotCodec.encodeClash(snapshot)
                    is EmbySnapshot -> SnapshotCodec.encodeEmby(snapshot)
                },
                lastRefreshAt = when (snapshot) {
                    is ClashSnapshot -> snapshot.fetchedAt
                    is EmbySnapshot -> snapshot.fetchedAt
                },
                lastError = null,
            ))) return Result.failure(PanelFetchException(PanelErrorReason.MISSING_CONFIG))
            Result.success(snapshot)
        } catch (e: PanelFetchException) {
            recordServiceError(connection, password, key, e)
            Result.failure(e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val err = PanelFetchException(PanelErrorReason.UNKNOWN, e.message, e)
            recordServiceError(connection, password, key, err)
            Result.failure(err)
        }
    }

    /** Fetch without persisting — used for the manual cooldown-aware Ping test and edit "Test". */
    suspend fun testService(form: ServiceConnectionForm): ServiceSnapshot {
        val id = form.id ?: "probe"
        val (password, apiKey) = credentials.withLock {
            resolveEmby(form, form.id?.let { loadService(it) })
        }
        val probe = ServiceConnection(
            id = id,
            name = form.name,
            type = form.type,
            url = form.url.trim(),
            username = form.username?.trim()?.ifBlank { null },
            createdAt = time.now(),
        )
        return fetchServiceSnapshot(probe, password, apiKey)
    }

    private suspend fun resolveEmby(form: ServiceConnectionForm, existing: ServiceConnection?): Pair<String?, String?> {
        if (form.type != ServiceType.EMBY) return null to null
        val stored = existing?.takeIf(form::matches)
        if (form.useApiKey) {
            return null to (form.apiKey?.takeIf { it.isNotBlank() } ?: stored?.let { serviceApiKey(it.id) })
        }
        // Older rows can contain both secrets; Emby always preferred the API key.
        val password = form.password?.takeIf { it.isNotBlank() } ?: stored
            ?.takeIf { serviceApiKey(it.id).isNullOrBlank() }?.let { servicePassword(it.id) }
        return password to null
    }

    private suspend fun fetchServiceSnapshot(
        connection: ServiceConnection,
        password: String? = null,
        apiKey: String? = null,
    ): ServiceSnapshot {
        val now = time.now()
        return when (connection.type) {
            ServiceType.CLASH -> clash.fetch(connection.url, now)
            ServiceType.EMBY -> emby.fetch(
                connection.url,
                connection.username,
                password,
                apiKey,
                now,
            )
        }
    }

    // Never let an in-flight response restore a previous target under newly saved credentials.
    private suspend fun updateBudget(before: ApiBudgetConfig, key: String?, after: ApiBudgetConfig) = credentials.withLock {
        budgetSecret(before.id) == key && apiBudgetDao.refreshIfCurrent(before, after)
    }

    private suspend fun updateService(
        before: ServiceConnection,
        password: String?,
        key: String?,
        after: ServiceConnection,
    ) = credentials.withLock {
        loadService(before.id) == before && servicePassword(before.id) == password && serviceApiKey(before.id) == key &&
            serviceDao.refreshIfCurrent(before.redacted(), after.redacted())
    }

    private suspend fun recordBudgetError(config: ApiBudgetConfig, key: String?, e: PanelFetchException) {
        updateBudget(config, key, config.copy(lastError = e.reason.name, lastUpdatedAt = time.now()))
    }

    private suspend fun recordServiceError(connection: ServiceConnection, password: String?, key: String?, e: PanelFetchException) {
        updateService(connection, password, key, connection.copy(lastError = e.reason.name, lastRefreshAt = time.now()))
    }

    companion object {
        const val MIN_REFRESH_INTERVAL_MINUTES = 15
        const val DEFAULT_REFRESH_INTERVAL_MINUTES = 15
    }
}
