package io.github.submark.core.data.backup

import android.content.Context
import android.database.sqlite.SQLiteException
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.data.change.ChangeNotifier
import io.github.submark.core.data.network.AppInfo
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.DataResult
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.data.result.TransactionRunner
import io.github.submark.core.data.result.abort
import io.github.submark.core.data.secret.SecretStore
import io.github.submark.core.data.seed.DataSeeder
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.database.dao.ApiBudgetDao
import io.github.submark.core.database.dao.CategoryDao
import io.github.submark.core.database.dao.CurrencyDao
import io.github.submark.core.database.dao.CustomFieldDao
import io.github.submark.core.database.dao.IconRepositoryDao
import io.github.submark.core.database.dao.PaymentDao
import io.github.submark.core.database.dao.PaymentMethodDao
import io.github.submark.core.database.dao.PopularRepositoryDao
import io.github.submark.core.database.dao.PriceMonitorDao
import io.github.submark.core.database.dao.ServiceConnectionDao
import io.github.submark.core.database.dao.SharedDao
import io.github.submark.core.database.dao.SubscriptionDao
import io.github.submark.core.database.dao.SubscriptionExtrasDao
import io.github.submark.core.database.dao.TagDao
import io.github.submark.core.database.dao.WalletDao
import io.github.submark.core.model.ApiServiceType
import io.github.submark.core.model.BigDecimalSerializer
import io.github.submark.core.model.BundleRole
import io.github.submark.core.model.ExportBundle
import io.github.submark.core.model.ImportResult
import io.github.submark.core.model.RestoreMode
import io.github.submark.core.model.SecretKeys
import io.github.submark.core.model.ServiceConnection
import io.github.submark.core.model.ServiceType
import io.github.submark.core.model.Wallet
import io.github.submark.core.model.WalletTransaction
import io.github.submark.core.model.WalletTxnStatus
import io.github.submark.core.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.math.BigDecimal
import io.github.submark.core.data.network.HostRules
import io.github.submark.core.data.network.HostRules.target
import java.time.format.DateTimeParseException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds and restores [ExportBundle]s (shared by manual export and WebDAV backup).
 * Excluded: secrets, settings, historical-rate cache and backup profiles/jobs.
 */
@Singleton
class ExportService @Inject internal constructor(
    private val categoryDao: CategoryDao,
    private val tagDao: TagDao,
    private val customFieldDao: CustomFieldDao,
    private val paymentMethodDao: PaymentMethodDao,
    private val currencyDao: CurrencyDao,
    private val walletDao: WalletDao,
    private val subscriptionDao: SubscriptionDao,
    private val extrasDao: SubscriptionExtrasDao,
    private val paymentDao: PaymentDao,
    private val sharedDao: SharedDao,
    private val priceMonitorDao: PriceMonitorDao,
    private val popularRepositoryDao: PopularRepositoryDao,
    private val iconRepositoryDao: IconRepositoryDao,
    private val apiBudgetDao: ApiBudgetDao,
    private val serviceConnectionDao: ServiceConnectionDao,
    private val seeder: DataSeeder,
    private val appInfo: AppInfo,
    private val json: Json,
    private val tx: TransactionRunner,
    private val notifier: ChangeNotifier,
    private val time: TimeProvider,
    private val secrets: SecretStore,
    @ApplicationContext private val context: Context,
) {
    // Room releases its transaction before file rollback and staging cleanup finish.
    private val importMutex = Mutex()

    /** Snapshot of every exported table, read in one transaction for consistency. */
    suspend fun export(): ExportBundle = (tx.run { readBundle().sanitized() } as DataResult.Success).value

    fun encode(bundle: ExportBundle): String = json.encodeToString(ExportBundle.serializer(), bundle.sanitized())

    fun decode(text: String): DataResult<ExportBundle> = decode(json, text)

    companion object {
        fun decode(json: Json, text: String): DataResult<ExportBundle> {
            val bundle = try {
                json.decodeFromJsonElement(ExportBundle.serializer(), LegacyExport.upgrade(json.parseToJsonElement(text)))
            } catch (e: DateTimeParseException) {
                return DataResult.Failure(DataError.Invalid(InvalidReason.MALFORMED_EXPORT, e.message))
            } catch (e: SerializationException) {
                return DataResult.Failure(DataError.Invalid(InvalidReason.MALFORMED_EXPORT, e.message))
            } catch (e: IllegalArgumentException) {
                return DataResult.Failure(DataError.Invalid(InvalidReason.MALFORMED_EXPORT, e.message))
            }
            validateBundle(bundle)?.let { return DataResult.Failure(it) }
            return DataResult.Success(bundle)
        }

        private fun validateBundle(bundle: ExportBundle): DataError? = when {
            !validAmounts(bundle) -> DataError.Invalid(InvalidReason.MALFORMED_EXPORT, "invalid amount")
            bundle.subscriptionPhotos.any { !isSafeFileName(it.fileName) } -> DataError.Invalid(InvalidReason.MALFORMED_EXPORT, "unsafe photo name")
            bundle.paymentRecords.any { it.amount.signum() < 0 } -> DataError.Invalid(InvalidReason.MALFORMED_EXPORT, "negative payment amount")
            bundle.exportVersion > ExportBundle.CURRENT_VERSION -> DataError.Invalid(InvalidReason.UNSUPPORTED_EXPORT_VERSION, bundle.exportVersion.toString())
            else -> null
        }

        // Direct imports may supply a constructed bundle without going through a decoder.
        private fun validAmounts(bundle: ExportBundle): Boolean = try {
            fun check(value: BigDecimal?) { value?.let(BigDecimalSerializer::validate) }
            bundle.currencies.forEach { check(it.usdRate) }
            bundle.wallets.forEach { check(it.balance); check(it.creditLimit) }
            bundle.subscriptions.forEach { check(it.price); check(it.originalPrice) }
            bundle.paymentRecords.forEach { check(it.amount) }
            bundle.walletTransactions.forEach {
                check(it.amount); check(it.signedDelta); check(it.balanceAfter); check(it.sourceAmount)
            }
            bundle.sharedMembers.forEach { check(it.ratioPercent); check(it.fixedAmount) }
            bundle.priceRecords.forEach { check(it.price) }
            bundle.apiBudgetConfigs.forEach { check(it.dailyBudget); check(it.monthlyBudget) }
            true
        } catch (_: SerializationException) {
            false
        }
    }

    /**
     * Restores [bundle] in one transaction. MERGE inserts rows whose ids are missing; REPLACE_MATCHING upserts;
     * EXACT clears every covered table first. Counts are rows written per bundle field.
     */
    suspend fun import(
        bundle: ExportBundle,
        mode: RestoreMode,
        photoBytes: Map<String, ByteArray>? = null,
        beforeCommit: (suspend () -> Unit)? = null,
    ): DataResult<ImportResult> = importMutex.withLock {
        validateBundle(bundle)?.let { return@withLock DataResult.Failure(it) }
        try {
            withContext(Dispatchers.IO) {
                val obsoleteKeys = mutableSetOf<String>()
                val photos = PhotoRestore(context.filesDir, photoBytes)
                var committed = false
                try {
                    val result = tx.run {
                        val safe = protectIntegrations(bundle, mode, obsoleteKeys)
                        val existing = if (mode != RestoreMode.EXACT && bundle.subscriptionPhotos.isNotEmpty()) {
                            extrasDao.getAllPhotos()
                        } else emptyList()
                        val rows = photos.prepare(bundle.subscriptionPhotos, existing, mode)
                        if (mode == RestoreMode.EXACT) clearCoveredTables()
                        val imported = writeBundle(safe.copy(subscriptionPhotos = rows), mode)
                        photos.publish(mode)
                        beforeCommit?.invoke()
                        imported
                    }
                    committed = result.isSuccess
                    if (committed) {
                        if (obsoleteKeys.isNotEmpty()) withContext(NonCancellable) { secrets.removeAll(obsoleteKeys) }
                        seeder.seed()
                        notifier.notifyChanged(null)
                    }
                    result
                } finally {
                    photos.finish(committed)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SQLiteException) {
            DataResult.Failure(DataError.Invalid(InvalidReason.MALFORMED_EXPORT, e.message))
        } catch (e: Exception) {
            DataResult.Failure(DataError.Storage(e.message))
        }
    }

    /** Compare the final destination IDs before EXACT deletes the local identity evidence. */
    private suspend fun protectIntegrations(
        bundle: ExportBundle,
        mode: RestoreMode,
        obsolete: MutableSet<String>,
    ): ExportBundle {
        val budgets = apiBudgetDao.getAll().associateBy { it.id }
        val byType = budgets.values.associateBy { it.serviceType }
        val services = serviceConnectionDao.getAll().associateBy { it.id }
        val exact = mode == RestoreMode.EXACT
        val replace = mode == RestoreMode.REPLACE_MATCHING
        val removedBudgets = if (exact) budgets.keys.toMutableSet() else mutableSetOf()
        val removedServices = if (exact) services.keys.toMutableSet() else mutableSetOf()

        // Backup IDs are untrusted: even an absent row can have orphaned credentials.
        val configs = bundle.apiBudgetConfigs.distinctBy { it.serviceType }.mapNotNull { incoming ->
            val sameType = byType[incoming.serviceType]
            if (mode == RestoreMode.MERGE && (sameType != null || incoming.id in budgets)) return@mapNotNull null
            val old = if (replace && sameType != null) sameType else budgets[incoming.id]
            val base = when (incoming.serviceType) {
                ApiServiceType.NEWAPI, ApiServiceType.VAPI, ApiServiceType.PACKY -> true
                ApiServiceType.DEEPSEEK, ApiServiceType.ZAI -> false
            }
            if (old != null && old.serviceType == incoming.serviceType &&
                target(old.baseUrl, base) == target(incoming.baseUrl, base) &&
                old.userId.orEmpty().trim() == incoming.userId.orEmpty().trim()
            ) {
                removedBudgets.remove(old.id)
                incoming.copy(id = old.id)
            } else {
                if (replace && old != null) {
                    apiBudgetDao.delete(old)
                    removedBudgets += old.id
                }
                incoming.copy(id = newId(), enabled = false)
            }
        }
        val connections = bundle.serviceConnections.distinctBy { it.id }.mapNotNull { incoming ->
            val old = services[incoming.id]
            if (mode == RestoreMode.MERGE && old != null) return@mapNotNull null
            if (old != null && old.type == incoming.type &&
                old.username.orEmpty().trim() == incoming.username.orEmpty().trim() &&
                sameServiceTarget(old, incoming.url)
            ) {
                if (old.type == ServiceType.CLASH && old.url != HostRules.redacted(old.url, hidePath = true)) {
                    // Only the trusted local URL may survive redaction, never a URL from the backup.
                    secrets.put(SecretKeys.serviceUrl(old.id), old.url)
                }
                removedServices.remove(old.id)
                incoming
            } else {
                if (replace && old != null) {
                    serviceConnectionDao.delete(old)
                    removedServices += old.id
                }
                incoming.copy(id = newId(), enabled = false, autoRefresh = false)
            }
        }
        removedBudgets.mapTo(obsolete, SecretKeys::apiBudget)
        for (id in removedServices) {
            obsolete += SecretKeys.serviceUrl(id)
            obsolete += SecretKeys.servicePassword(id)
            obsolete += SecretKeys.serviceApiKey(id)
        }
        return bundle.copy(apiBudgetConfigs = configs, serviceConnections = connections).sanitized()
    }

    private suspend fun sameServiceTarget(old: ServiceConnection, incoming: String): Boolean {
        val base = old.type == ServiceType.EMBY
        if (target(old.url, base) == target(incoming, base)) return true
        if (old.type != ServiceType.CLASH) return false
        // Only accept the exact exported placeholder, not an arbitrary feed on the same host.
        if (incoming.isNotEmpty() && incoming == HostRules.redacted(old.url, hidePath = true)) return true
        // Re-importing a legacy backup after migration must still match the exact private feed.
        val local = secrets.get(SecretKeys.serviceUrl(old.id)) ?: return false
        return HostRules.redacted(local, hidePath = true) == old.url && target(local, false) == target(incoming, false)
    }

    private fun ExportBundle.sanitized() = copy(
        apiBudgetConfigs = apiBudgetConfigs.map { config ->
            val base = config.baseUrl
            if (base.isNullOrBlank() || HostRules.allowedBudgetBase(base)) config.copy(snapshotJson = null)
            else config.copy(baseUrl = HostRules.redacted(base, hidePath = false).ifEmpty { null }, enabled = false, snapshotJson = null)
        },
        serviceConnections = serviceConnections.map {
            it.copy(url = HostRules.redacted(it.url, it.type == ServiceType.CLASH), snapshotJson = null)
        },
    )

    private suspend fun readBundle() = ExportBundle(
        appVersion = appInfo.versionName,
        createdAt = time.now(),
        categories = categoryDao.getAll(),
        tags = tagDao.getAll(),
        tagFolders = tagDao.getFolders(),
        tagFolderTags = tagDao.getFolderTags(),
        customFields = customFieldDao.getDefinitions(),
        customFieldOptions = customFieldDao.getOptions(),
        paymentMethods = paymentMethodDao.getAll(),
        currencies = currencyDao.getAll(),
        wallets = walletDao.getAll(),
        subscriptions = subscriptionDao.getAll().map { it.copy(calendarEventId = null) },
        subscriptionTags = tagDao.getSubscriptionTags(),
        customFieldValues = customFieldDao.getAllValues(),
        subscriptionPhotos = extrasDao.getAllPhotos(),
        customReminders = extrasDao.getAllReminders(),
        paymentRecords = paymentDao.getAll(),
        walletTransactions = walletDao.getAllTransactions(),
        sharedConfigs = sharedDao.getAllConfigs(),
        sharedMembers = sharedDao.getAllMembers(),
        priceMonitors = priceMonitorDao.getAll(),
        priceRecords = priceMonitorDao.getAllRecords(),
        popularRepositories = popularRepositoryDao.getAll(),
        iconRepositories = iconRepositoryDao.getAll(),
        apiBudgetConfigs = apiBudgetDao.getAll(),
        serviceConnections = serviceConnectionDao.getAll(),
    )

    /** Children before parents; subscription deletes cascade to their dependent rows. */
    private suspend fun clearCoveredTables() {
        tagDao.deleteAllFolderTags()
        tagDao.deleteAllSubscriptionTags()
        customFieldDao.deleteAllValues()
        customFieldDao.deleteAllOptions()
        extrasDao.deleteAllPhotos()
        extrasDao.deleteAllReminders()
        paymentDao.deleteAll()
        sharedDao.deleteAllMembers()
        sharedDao.deleteAllConfigs()
        priceMonitorDao.clearRecords()
        priceMonitorDao.deleteAll()
        walletDao.deleteAllTransactions()
        subscriptionDao.deleteAll()
        tagDao.deleteAllFolders()
        tagDao.deleteAll()
        customFieldDao.deleteAll()
        categoryDao.deleteAll()
        paymentMethodDao.deleteAll()
        currencyDao.deleteAll()
        walletDao.deleteAll()
        popularRepositoryDao.deleteAll()
        iconRepositoryDao.deleteAll()
        apiBudgetDao.deleteAll()
        serviceConnectionDao.deleteAll()
    }

    private suspend fun mergeTransactions(items: List<WalletTransaction>, wallets: Map<String, Wallet>): List<Long> {
        val ids = walletDao.insertIgnoreTransactions(items)
        val inserted = items.filterIndexed { index, _ -> ids[index] != -1L }
        val newById = inserted.associateBy { it.id }
        val reversed = inserted.mapNotNullTo(mutableSetOf()) { txn ->
            txn.reversesTransactionId?.takeIf { newById[it]?.walletId == txn.walletId }
        }
        // A later snapshot may supply an original whose compensation is already local.
        if (inserted.any { it.status == WalletTxnStatus.REVERSED && it.id !in reversed && it.walletId in wallets }) {
            for (local in walletDao.getAllTransactions()) {
                val originalId = local.reversesTransactionId ?: continue
                if (newById[originalId]?.walletId == local.walletId) reversed += originalId
            }
        }
        val changes = mutableMapOf<String, BigDecimal>()
        for (txn in inserted) {
            if (txn.walletId !in wallets) continue
            val originalId = txn.reversesTransactionId
            if (originalId != null && originalId in newById) {
                if (newById.getValue(originalId).walletId != txn.walletId) continue
            } else if (originalId != null) {
                val original = walletDao.getTransaction(originalId) ?: continue
                if (original.walletId != txn.walletId || original.status != WalletTxnStatus.COMMITTED) continue
                walletDao.upsertTransaction(original.copy(status = WalletTxnStatus.REVERSED))
            }
            // Sum every link, including reversed intermediates, but not unpaired reversed rows.
            if (txn.status == WalletTxnStatus.REVERSED && txn.id !in reversed) continue
            changes[txn.walletId] = (changes[txn.walletId] ?: BigDecimal.ZERO) + txn.signedDelta
        }
        for ((id, delta) in changes) {
            if (delta.signum() == 0) continue
            val wallet = wallets.getValue(id)
            walletDao.upsert(wallet.copy(balance = wallet.balance + delta, updatedAt = time.now()))
        }
        return ids
    }

    /** Parents before children so foreign keys hold. */
    private suspend fun writeBundle(b: ExportBundle, mode: RestoreMode): ImportResult {
        val counts = linkedMapOf<String, Int>()
        suspend fun <T> put(key: String, items: List<T>, insertIgnore: suspend (List<T>) -> List<Long>, upsert: suspend (List<T>) -> Unit) {
            if (items.isEmpty()) {
                counts[key] = 0
                return
            }
            counts[key] = if (mode == RestoreMode.MERGE) {
                insertIgnore(items).count { it != -1L }
            } else {
                upsert(items)
                items.size
            }
        }
        val existingTagsByName = if (mode == RestoreMode.EXACT) emptyMap() else tagDao.getAll().associateBy { it.name.lowercase() }
        val tagIdRemap = mutableMapOf<String, String>()
        val normalizedTags = buildList {
            val seenNames = mutableSetOf<String>()
            for (tag in b.tags) {
                val key = tag.name.lowercase()
                val existing = existingTagsByName[key]
                if (existing != null && existing.id != tag.id) {
                    tagIdRemap[tag.id] = existing.id
                    if (mode == RestoreMode.REPLACE_MATCHING && seenNames.add(key)) {
                        add(tag.copy(id = existing.id))
                    }
                } else if (seenNames.add(key)) {
                    add(tag)
                }
            }
        }
        val normalizedFolderTags = b.tagFolderTags
            .map { ft -> tagIdRemap[ft.tagId]?.let { ft.copy(tagId = it) } ?: ft }
            .distinctBy { it.folderId to it.tagId }
        val normalizedSubTags = b.subscriptionTags
            .map { st -> tagIdRemap[st.tagId]?.let { st.copy(tagId = it) } ?: st }
            .distinctBy { it.subscriptionId to it.tagId }

        val existingWallets = if (mode == RestoreMode.MERGE && b.walletTransactions.isNotEmpty()) {
            walletDao.getAll().associateBy { it.id }
        } else emptyMap()

        put("categories", b.categories, categoryDao::insertIgnoreAll, categoryDao::upsertAll)
        put("tags", normalizedTags, tagDao::insertIgnoreAll, tagDao::upsertAll)
        put("tagFolders", b.tagFolders, tagDao::insertIgnoreFolders, tagDao::upsertFolders)
        put("tagFolderTags", normalizedFolderTags, tagDao::insertIgnoreFolderTags, tagDao::upsertFolderTags)
        put("customFields", b.customFields, customFieldDao::insertIgnoreAll, customFieldDao::upsertAll)
        put("customFieldOptions", b.customFieldOptions, customFieldDao::insertIgnoreOptions, customFieldDao::upsertOptions)
        put("paymentMethods", b.paymentMethods, paymentMethodDao::insertIgnoreAll, paymentMethodDao::upsertAll)
        put("currencies", b.currencies, currencyDao::insertIgnoreAll, currencyDao::upsertAll)
        put("wallets", b.wallets, walletDao::insertIgnoreAll, walletDao::upsertAll)
        val localEvents = if (mode == RestoreMode.REPLACE_MATCHING) {
            subscriptionDao.getAll().associate { it.id to it.calendarEventId }
        } else emptyMap()
        val incoming = b.subscriptions.map { it.copy(calendarEventId = localEvents[it.id]) }
        put("subscriptions", incoming, subscriptionDao::insertIgnoreAll, subscriptionDao::upsertAll)
        val subscriptions = subscriptionDao.getAll().associateBy { it.id }
        for (sub in subscriptions.values) {
            val parentId = sub.parentId
            if (parentId == null) {
                if (sub.bundleRole == BundleRole.CHILD) abort(InvalidReason.MALFORMED_EXPORT, "missing subscription parent")
                continue
            }
            val parent = subscriptions[parentId]
            if (parentId == sub.id || parent == null || parent.parentId != null ||
                parent.bundleRole != BundleRole.MAIN || sub.bundleRole != BundleRole.CHILD
            ) abort(InvalidReason.MALFORMED_EXPORT, "invalid subscription parent")
        }
        put("subscriptionTags", normalizedSubTags, tagDao::insertIgnoreSubscriptionTags, tagDao::upsertSubscriptionTags)
        put("customFieldValues", b.customFieldValues, customFieldDao::insertIgnoreValues, customFieldDao::upsertValues)
        put("subscriptionPhotos", b.subscriptionPhotos, extrasDao::insertIgnorePhotos, extrasDao::upsertPhotos)
        put("customReminders", b.customReminders, extrasDao::insertIgnoreReminders, extrasDao::upsertReminders)
        put("paymentRecords", b.paymentRecords, paymentDao::insertIgnoreAll, paymentDao::upsertAll)
        put("walletTransactions", b.walletTransactions, { transactions ->
            mergeTransactions(transactions, existingWallets)
        }, walletDao::upsertTransactions)
        put("sharedConfigs", b.sharedConfigs, sharedDao::insertIgnoreConfigs, sharedDao::upsertConfigs)
        put("sharedMembers", b.sharedMembers, sharedDao::insertIgnoreMembers, sharedDao::upsertMembers)
        put("priceMonitors", b.priceMonitors, priceMonitorDao::insertIgnoreAll, priceMonitorDao::upsertAll)
        put("priceRecords", b.priceRecords, priceMonitorDao::insertIgnoreRecords, priceMonitorDao::upsertRecords)
        put("popularRepositories", b.popularRepositories, popularRepositoryDao::insertIgnoreAll, popularRepositoryDao::upsertAll)
        put("iconRepositories", b.iconRepositories, iconRepositoryDao::insertIgnoreAll, iconRepositoryDao::upsertAll)
        put("apiBudgetConfigs", b.apiBudgetConfigs, apiBudgetDao::insertIgnoreAll, apiBudgetDao::upsertAll)
        put("serviceConnections", b.serviceConnections, serviceConnectionDao::insertIgnoreAll, serviceConnectionDao::upsertAll)
        return ImportResult(counts)
    }
}
