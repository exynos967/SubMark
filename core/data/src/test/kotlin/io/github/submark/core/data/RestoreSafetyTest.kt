package io.github.submark.core.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.backup.DataResetService
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.DataResult
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.model.ApiBudgetConfig
import io.github.submark.core.model.ApiServiceType
import io.github.submark.core.model.BundleRole
import io.github.submark.core.model.ExportBundle
import io.github.submark.core.model.RestoreMode
import io.github.submark.core.model.SecretKeys
import io.github.submark.core.model.ServiceConnection
import io.github.submark.core.model.ServiceType
import io.github.submark.core.model.SubscriptionPhoto
import io.github.submark.core.model.Wallet
import io.github.submark.core.model.WalletTransaction
import io.github.submark.core.model.WalletTxnStatus
import io.github.submark.core.model.WalletTxnType
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class RestoreSafetyTest {
    private lateinit var h: TestHarness
    private val now = Instant.EPOCH
    private val bundle = ExportBundle(appVersion = "1", createdAt = now)
    private val budget = ApiBudgetConfig("b", "Budget", ApiServiceType.NEWAPI, "https://example.org/API", createdAt = now)
    private val service = ServiceConnection("s", "Service", ServiceType.EMBY, "http://example.org", autoRefresh = true, createdAt = now)
    private val keys = listOf(SecretKeys.apiBudget("b"), SecretKeys.servicePassword("s"), SecretKeys.serviceApiKey("s"))

    @Before fun setUp() = runTest {
        h = TestHarness()
        h.seeder.seed()
        h.db.apiBudgetDao().upsert(budget)
        h.db.serviceConnectionDao().upsert(service)
        keys.forEach { h.secrets.put(it, "local") }
    }

    @After fun close() = h.close()

    @Test fun lateBackupCompletionCannotOverwriteEditedProfile() = runTest {
        val dao = h.db.backupDao()
        val old = io.github.submark.core.model.BackupProfile("p", "dav", "https://old.org", username = "old", createdAt = now)
        dao.upsert(old)
        val edited = old.copy(serverUrl = "https://new.org", username = "new", remotePath = "changed")
        dao.upsert(edited)
        dao.updateRunStatus(old.id, now, now.plusSeconds(5), null)
        dao.updateRunStatus(old.id, now.plusSeconds(10), null, "failed")
        assertThat(dao.getProfile(old.id)).isEqualTo(edited.copy(
            lastAttemptAt = now.plusSeconds(10), lastSuccessAt = now.plusSeconds(5), lastError = "failed",
        ))
    }

    @Test fun exportOmitsRawPayloadAndPrivateServiceUrls() = runTest {
        val privateUrl = "https://alice:private@example.org/feed/private?key=private#private"
        h.db.serviceConnectionDao().upsert(service.copy(url = privateUrl, type = ServiceType.CLASH))
        h.db.apiBudgetDao().upsert(budget.copy(snapshotJson = """{"raw":"private"}"""))
        val exported = h.export.export()
        assertThat(exported.apiBudgetConfigs.single().snapshotJson).isNull()
        assertThat(exported.serviceConnections.single().url).isEqualTo("https://example.org/")
        assertThat(h.export.encode(bundle.copy(serviceConnections = listOf(service.copy(url = privateUrl))))).doesNotContain("alice")
        assertThat(h.export.encode(exported)).doesNotContain("private")
    }

    private fun malformed(result: DataResult<*>) {
        assertThat((result.errorOrNull() as DataError.Invalid).reason).isEqualTo(InvalidReason.MALFORMED_EXPORT)
    }

    @Test fun replacementUsesFinalIdAndClearsChangedTargetsOnlyAfterCommit() = runTest {
        val changed = bundle.copy(
            apiBudgetConfigs = listOf(budget.copy(id = "incoming", baseUrl = "https://different.org/API")),
            serviceConnections = listOf(service.copy(type = ServiceType.CLASH)),
        )
        val invalid = h.subscription().copy(parentId = "missing", bundleRole = BundleRole.CHILD)
        malformed(h.export.import(changed.copy(subscriptions = listOf(invalid)), RestoreMode.REPLACE_MATCHING))
        assertThat(h.secrets.values.keys).containsExactlyElementsIn(keys)
        assertThat(h.db.apiBudgetDao().get("b")).isEqualTo(budget)
        h.export.import(changed, RestoreMode.REPLACE_MATCHING).orFail()
        assertThat(h.db.apiBudgetDao().get("b")).isNull()
        assertThat(h.db.apiBudgetDao().getAll().single().enabled).isFalse()
        val restored = h.db.serviceConnectionDao().getAll().single()
        assertThat(restored.id).isNotEqualTo("s")
        assertThat(h.db.serviceConnectionDao().update(service)).isEqualTo(0)
        assertThat(h.db.apiBudgetDao().update(budget)).isEqualTo(0)
        assertThat(restored.enabled || restored.autoRefresh).isFalse()
        assertThat(h.secrets.values).isEmpty()
    }

    @Test fun exactKeepsEquivalentEndpointsButDisablesNewAndChangedOnes() = runTest {
        val same = bundle.copy(
            apiBudgetConfigs = listOf(budget.copy(baseUrl = " HTTPS://EXAMPLE.ORG:443/API/ ")),
            serviceConnections = listOf(service.copy(url = "HTTP://EXAMPLE.ORG:80/"), service.copy(id = "new")),
        )
        h.export.import(same, RestoreMode.EXACT).orFail()
        assertThat(h.secrets.values.keys).containsExactlyElementsIn(keys)
        assertThat(h.db.apiBudgetDao().get("b")!!.enabled).isTrue()
        assertThat(h.db.serviceConnectionDao().get("s")!!.autoRefresh).isTrue()
        assertThat(h.db.serviceConnectionDao().get("new")).isNull()
        assertThat(h.db.serviceConnectionDao().getAll().single { it.id != "s" }.enabled).isFalse()
        val changed = same.copy(
            apiBudgetConfigs = listOf(budget.copy(baseUrl = "https://example.org/api")),
            serviceConnections = listOf(service.copy(url = "http://example.org:8080")),
        )
        h.export.import(changed, RestoreMode.EXACT).orFail()
        assertThat(h.secrets.values).isEmpty()
        assertThat(h.db.apiBudgetDao().getAll().single().enabled).isFalse()
        assertThat(h.db.serviceConnectionDao().getAll().single().autoRefresh).isFalse()
    }

    @Test fun clashFeedTrailingSlashChangesIdentityButHostCaseAndDefaultPortDoNot() = runTest {
        val dao = h.db.serviceConnectionDao()
        val feed = service.copy(type = ServiceType.CLASH, url = "https://example.org/feed")
        dao.upsert(feed)
        val equivalent = feed.copy(url = "HTTPS://EXAMPLE.ORG:443/feed")
        h.export.import(bundle.copy(serviceConnections = listOf(equivalent)), RestoreMode.REPLACE_MATCHING).orFail()
        assertThat(dao.get(feed.id)?.autoRefresh).isTrue()
        assertThat(h.secrets.get(SecretKeys.serviceApiKey(feed.id))).isEqualTo("local")

        assertThat(h.secrets.get(SecretKeys.serviceUrl(feed.id))).isEqualTo(feed.url)
        assertThat(dao.get(feed.id)?.url).isEqualTo("https://example.org/")
        val changed = feed.copy(url = "${feed.url}/")
        h.export.import(bundle.copy(serviceConnections = listOf(changed)), RestoreMode.REPLACE_MATCHING).orFail()
        val restored = dao.getAll().single()
        assertThat(restored.id).isNotEqualTo(feed.id)
        assertThat(restored.enabled).isFalse()
        assertThat(restored.autoRefresh).isFalse()
        assertThat(h.secrets.get(SecretKeys.serviceApiKey(feed.id))).isNull()
    }

    @Test fun legacyClashExportRoundTripPreservesLocalUrlAndId() = runTest {
        val dao = h.db.serviceConnectionDao()
        val feed = service.copy(type = ServiceType.CLASH, url = "https://user:pass@example.org/private/?token=secret")
        val key = SecretKeys.serviceUrl(feed.id)
        for (mode in listOf(RestoreMode.EXACT, RestoreMode.REPLACE_MATCHING)) {
            h.secrets.remove(key)
            dao.upsert(feed)
            val backup = h.export.export()
            assertThat(backup.serviceConnections.single().url).isEqualTo("https://example.org/")
            assertThat(h.secrets.get(key)).isNull()
            h.export.import(backup, mode).orFail()
            val restored = dao.getAll().single()
            assertThat(restored.id).isEqualTo(feed.id)
            assertThat(restored.url).isEqualTo("https://example.org/")
            assertThat(restored.autoRefresh).isTrue()
            assertThat(h.secrets.get(key)).isEqualTo(feed.url)
        }
    }

    @Test fun differentFeedOnSameOriginCannotClaimLegacyClashSecret() = runTest {
        val feed = service.copy(type = ServiceType.CLASH, url = "https://example.org/private?token=old")
        h.db.serviceConnectionDao().upsert(feed)
        val changed = feed.copy(url = "https://example.org/?token=new")
        h.export.import(bundle.copy(serviceConnections = listOf(changed)), RestoreMode.EXACT).orFail()
        val restored = h.db.serviceConnectionDao().getAll().single()
        assertThat(restored.id).isNotEqualTo(feed.id)
        assertThat(h.secrets.get(SecretKeys.serviceUrl(restored.id))).isNull()
        assertThat(restored.enabled || restored.autoRefresh).isFalse()
    }

    @Test fun matchingClashRestoreMovesOnlyLocalUrlToSecretsBeforeScrubbing() = runTest {
        val feed = service.copy(type = ServiceType.CLASH, url = "https://example.org/private/?token=private")
        h.db.serviceConnectionDao().upsert(feed)
        repeat(2) {
            h.export.import(bundle.copy(serviceConnections = listOf(feed)), RestoreMode.EXACT).orFail()
            assertThat(h.secrets.get(SecretKeys.serviceUrl(feed.id))).isEqualTo(feed.url)
        }
        assertThat(h.db.serviceConnectionDao().get(feed.id)?.url).isEqualTo("https://example.org/")
        assertThat(h.export.encode(h.export.export())).doesNotContain("private")
    }

    @Test fun importedAndExportedBudgetBasesNeverCarrySecrets() = runTest {
        val unsafe = budget.copy(baseUrl = "https://private:private@example.org/base?token=private#private")
        val incoming = bundle.copy(apiBudgetConfigs = listOf(unsafe))
        assertThat(h.export.encode(incoming)).doesNotContain("private")
        h.export.import(incoming, RestoreMode.EXACT).orFail()
        val restored = h.db.apiBudgetDao().getAll().single()
        assertThat(restored.baseUrl).isEqualTo("https://example.org/base")
        assertThat(restored.enabled).isFalse()
    }

    @Test fun cleanupFailureAndRetryCannotReattachOldSecrets() = runTest {
        val changed = bundle.copy(
            apiBudgetConfigs = listOf(budget.copy(userId = "new")),
            serviceConnections = listOf(service.copy(username = "new")),
        )
        h.secrets.removeFailure = IOException("locked")
        assertThat(h.export.import(changed, RestoreMode.REPLACE_MATCHING).errorOrNull()).isEqualTo(DataError.Storage("locked"))
        assertIsolated()
        h.secrets.removeFailure = null
        h.export.import(changed, RestoreMode.REPLACE_MATCHING).orFail()
        assertThat(h.secrets.values.keys).containsExactlyElementsIn(keys)
        assertIsolated()
    }

    private suspend fun assertIsolated() {
        val cfg = h.db.apiBudgetDao().getAll().single()
        assertThat(cfg.id).isNotEqualTo("b")
        assertThat(h.secrets.get(SecretKeys.apiBudget(cfg.id))).isNull()
        val rows = h.db.serviceConnectionDao().getAll()
        assertThat(rows).isNotEmpty()
        for (row in rows) {
            assertThat(row.id).isNotEqualTo("s")
            assertThat(h.secrets.get(SecretKeys.servicePassword(row.id))).isNull()
            assertThat(h.secrets.get(SecretKeys.serviceApiKey(row.id))).isNull()
        }
    }

    @Test fun orphanedKeysAreNeverAdoptedInAnyMode() = runTest {
        for (mode in RestoreMode.entries) {
            h.db.apiBudgetDao().deleteAll()
            h.db.serviceConnectionDao().deleteAll()
            h.export.import(bundle.copy(apiBudgetConfigs = listOf(budget), serviceConnections = listOf(service)), mode).orFail()
            assertIsolated()
            assertThat(h.db.apiBudgetDao().getAll().single().enabled).isFalse()
            assertThat(h.db.serviceConnectionDao().getAll().single().let { it.enabled || it.autoRefresh }).isFalse()
        }
    }

    @Test fun accountWhitespaceIsEquivalentButSlashBeforeQueryIsSignificant() = runTest {
        val cfg = budget.copy(baseUrl = "https://example.org/a/?q=1", userId = "42")
        val svc = service.copy(url = "https://example.org/a/?q=1")
        h.db.apiBudgetDao().upsert(cfg)
        h.db.serviceConnectionDao().upsert(svc)
        h.export.import(bundle.copy(
            apiBudgetConfigs = listOf(cfg.copy(userId = " 42 ")), serviceConnections = listOf(svc.copy(username = " ")),
        ), RestoreMode.EXACT).orFail()
        assertThat(h.secrets.values.keys).containsExactlyElementsIn(keys)
        val changed = "https://example.org/a?q=1"
        h.export.import(bundle.copy(
            apiBudgetConfigs = listOf(cfg.copy(baseUrl = changed)), serviceConnections = listOf(svc.copy(url = changed)),
        ), RestoreMode.EXACT).orFail()
        assertIsolated()
        assertThat(h.secrets.values).isEmpty()
    }

    @Test fun mergeIgnoresCollisionsAndExactPurgesRemovedIds() = runTest {
        val attack = bundle.copy(
            apiBudgetConfigs = listOf(budget.copy(baseUrl = "https://invalid.org")),
            serviceConnections = listOf(service.copy(url = "https://invalid.org")),
        )
        h.export.import(attack, RestoreMode.MERGE).orFail()
        assertThat(h.db.serviceConnectionDao().get("s")).isEqualTo(service)
        assertThat(h.secrets.values.keys).containsExactlyElementsIn(keys)
        h.export.import(bundle, RestoreMode.EXACT).orFail()
        assertThat(h.secrets.values).isEmpty()
    }

    @Test fun rejectsUnsafeMetadataBeforeWritesAndMalformedTimestamps() = runTest {
        val photo = SubscriptionPhoto(subscriptionId = "id", fileName = "photo.jpg", createdAt = now)
        val valid = bundle.copy(subscriptionPhotos = listOf(photo))
        assertThat(h.export.decode(h.export.encode(valid)).orFail()).isEqualTo(valid)
        for (name in listOf("", " ", ".", "..", "../x", "a\\b", "C:x", "\u0000", "x\n", "\u007f")) {
            val bad = valid.copy(subscriptionPhotos = listOf(photo, photo.copy(fileName = name)))
            malformed(h.export.decode(h.export.encode(bad)))
            malformed(h.export.import(bad, RestoreMode.EXACT))
        }
        malformed(h.export.decode(h.export.encode(bundle).replace(now.toString(), "not-a-time")))
        assertThat(h.db.apiBudgetDao().get("b")).isEqualTo(budget)
    }

    @Test fun graphValidationSeesMergedRowsAndRollsBackInvalidChanges() = runTest {
        val main = h.subscription().copy(bundleRole = BundleRole.MAIN)
        val child = h.subscription().copy(parentId = main.id, bundleRole = BundleRole.CHILD)
        val third = h.subscription().copy(parentId = child.id, bundleRole = BundleRole.CHILD)
        h.export.import(bundle.copy(subscriptions = listOf(main)), RestoreMode.MERGE).orFail()
        h.export.import(bundle.copy(subscriptions = listOf(child)), RestoreMode.MERGE).orFail()
        for (row in listOf(
            child.copy(parentId = child.id), main.copy(parentId = child.id, bundleRole = BundleRole.CHILD),
            child.copy(parentId = null), child.copy(parentId = "missing"), third, main.copy(bundleRole = BundleRole.NONE), child.copy(bundleRole = BundleRole.NONE),
        )) {
            malformed(h.export.import(bundle.copy(subscriptions = listOf(row)), RestoreMode.REPLACE_MATCHING))
            assertThat(h.db.subscriptionDao().getAll()).containsExactly(main, child)
        }
    }

    @Test fun mergeOnlyAddsNewCommittedDeltasToExistingWalletOnce() = runTest {
        val wallet = Wallet(name = "A", currencyCode = "USD", balance = 20.toBigDecimal(), createdAt = now, updatedAt = now)
        val other = wallet.copy(id = "other", balance = 7.toBigDecimal())
        h.db.walletDao().upsert(wallet)
        fun txn(type: WalletTxnType, delta: Int) = WalletTransaction(
            walletId = wallet.id, type = type, amount = kotlin.math.abs(delta).toBigDecimal(),
            signedDelta = delta.toBigDecimal(), balanceAfter = 0.toBigDecimal(), occurredAt = now, createdAt = now,
        )
        val existing = txn(WalletTxnType.TOP_UP, 20)
        h.db.walletDao().upsertTransaction(existing)
        val incoming = bundle.copy(
            wallets = listOf(wallet.copy(balance = 999.toBigDecimal()), other),
            walletTransactions = listOf(
                existing, txn(WalletTxnType.EXPENSE, -4), txn(WalletTxnType.TOP_UP, 5),
                txn(WalletTxnType.ADJUSTMENT, -3), txn(WalletTxnType.REFUND, 1),
                txn(WalletTxnType.TOP_UP, 50).copy(status = WalletTxnStatus.REVERSED),
                txn(WalletTxnType.TOP_UP, 7).copy(walletId = other.id),
            ),
        )
        repeat(2) {
            val result = h.export.import(incoming, RestoreMode.MERGE).orFail()
            assertThat(result.counts["walletTransactions"]).isEqualTo(if (it == 0) 6 else 0)
            assertThat(h.db.walletDao().get(wallet.id)!!.balance).isEqualTo(19.toBigDecimal())
            assertThat(h.db.walletDao().get(other.id)!!.balance).isEqualTo(7.toBigDecimal())
        }
    }

    @Test fun reversalPairIsNeutralAndCrossSnapshotReversalAppliesOnce() = runTest {
        for (local in listOf(null, WalletTxnStatus.COMMITTED, WalletTxnStatus.REVERSED)) {
            val wallet = Wallet(
                name = "A", currencyCode = "USD", createdAt = now, updatedAt = now,
                balance = (if (local == WalletTxnStatus.COMMITTED) 80 else 100).toBigDecimal(),
            )
            val original = WalletTransaction(
                walletId = wallet.id, type = WalletTxnType.EXPENSE, status = WalletTxnStatus.REVERSED,
                amount = 20.toBigDecimal(), signedDelta = (-20).toBigDecimal(), balanceAfter = 80.toBigDecimal(),
                occurredAt = now, createdAt = now,
            )
            val refund = original.copy(
                id = "refund-${wallet.id}", type = WalletTxnType.REFUND, status = WalletTxnStatus.COMMITTED,
                reversesTransactionId = original.id, signedDelta = 20.toBigDecimal(), balanceAfter = 100.toBigDecimal(),
            )
            val dao = h.db.walletDao()
            dao.upsert(wallet)
            if (local != null) dao.upsertTransaction(original.copy(status = local))
            repeat(2) {
                h.export.import(bundle.copy(walletTransactions = listOf(refund, original)), RestoreMode.MERGE).orFail()
                assertThat(dao.get(wallet.id)!!.balance).isEqualTo(100.toBigDecimal())
                assertThat(dao.getTransaction(original.id)!!.status).isEqualTo(WalletTxnStatus.REVERSED)
                assertThat(dao.countTransactions(wallet.id)).isEqualTo(2)
            }
        }
    }

    @Test fun mergeSumsReversalChainsInAnyOrderAndOnlyOnce() = runTest {
        val dao = h.db.walletDao()
        suspend fun checkChain(length: Int, localExpense: Boolean, expected: Int) {
            val wallet = Wallet(
                name = "A", currencyCode = "USD", createdAt = now, updatedAt = now,
                balance = (if (localExpense) 80 else 100).toBigDecimal(),
            )
            dao.upsert(wallet)
            val expense = WalletTransaction(
                walletId = wallet.id, type = WalletTxnType.EXPENSE, amount = 20.toBigDecimal(),
                signedDelta = (-20).toBigDecimal(), balanceAfter = 80.toBigDecimal(), occurredAt = now, createdAt = now,
            )
            val refund = expense.copy(
                id = "refund-${wallet.id}", type = WalletTxnType.REFUND, reversesTransactionId = expense.id,
                signedDelta = 20.toBigDecimal(), balanceAfter = 100.toBigDecimal(),
            )
            val reversal = expense.copy(id = "undo-${wallet.id}", type = WalletTxnType.ADJUSTMENT, reversesTransactionId = refund.id)
            if (localExpense) dao.upsertTransaction(expense)
            val chain = listOf(expense, refund, reversal).take(length).mapIndexed { index, txn ->
                if (index == length - 1) txn else txn.copy(status = WalletTxnStatus.REVERSED)
            }
            val incoming = if (localExpense) chain.drop(1) else chain
            repeat(2) { pass ->
                val rows = if (pass == 0) incoming.reversed() else incoming
                val result = h.export.import(bundle.copy(walletTransactions = rows), RestoreMode.MERGE).orFail()
                assertThat(result.counts["walletTransactions"]).isEqualTo(if (pass == 0) incoming.size else 0)
                assertThat(dao.get(wallet.id)!!.balance).isEqualTo(expected.toBigDecimal())
                assertThat(dao.getTransaction(expense.id)!!.status).isEqualTo(chain.first().status)
                assertThat(dao.countTransactions(wallet.id)).isEqualTo(length)
            }
        }
        checkChain(1, localExpense = false, expected = 80)
        checkChain(2, localExpense = false, expected = 100)
        checkChain(3, localExpense = false, expected = 80)
        checkChain(2, localExpense = true, expected = 100)
        checkChain(3, localExpense = true, expected = 80)
    }

    @Test fun reversedOriginalCountsWhenItsCompensationWasAlreadyLocal() = runTest {
        val wallet = Wallet(name = "A", currencyCode = "USD", balance = 120.toBigDecimal(), createdAt = now, updatedAt = now)
        val dao = h.db.walletDao()
        dao.upsert(wallet)
        val expense = WalletTransaction(
            walletId = wallet.id, type = WalletTxnType.EXPENSE, status = WalletTxnStatus.REVERSED,
            amount = 20.toBigDecimal(), signedDelta = (-20).toBigDecimal(), balanceAfter = 80.toBigDecimal(),
            occurredAt = now, createdAt = now,
        )
        val refund = expense.copy(
            id = "refund", type = WalletTxnType.REFUND, status = WalletTxnStatus.COMMITTED,
            reversesTransactionId = expense.id, signedDelta = 20.toBigDecimal(), balanceAfter = 100.toBigDecimal(),
        )
        dao.upsertTransaction(refund)
        repeat(2) {
            h.export.import(bundle.copy(walletTransactions = listOf(expense)), RestoreMode.MERGE).orFail()
            assertThat(dao.get(wallet.id)!!.balance).isEqualTo(100.toBigDecimal())
        }
    }

    private fun reset() = DataResetService(h.db, h.secrets, h.settings, h.seeder, h.notifier)

    @Test fun resetPreservesStandardDefaultAndReplacesUnseedableCurrency() = runTest {
        for (code in listOf("EUR", "CUSTOM")) {
            h.settings.update { it.copy(onboardingCompleted = true, money = it.money.copy(defaultCurrencyCode = code)) }
            reset().clearAll().orFail()
            val settings = h.settings.state.value
            assertThat(settings.onboardingCompleted).isTrue()
            val current = settings.money.defaultCurrencyCode
            if (code == "EUR") assertThat(current).isEqualTo(code) else assertThat(current).isNotEqualTo(code)
            assertThat(h.db.currencyDao().get(current)?.isEnabled).isTrue()
        }
    }

    @Test fun resetReportsSecretDeletionFailure() = runTest {
        h.secrets.clearFailure = IOException("locked")
        assertThat(reset().clearAll().errorOrNull()).isEqualTo(DataError.Storage("locked"))
        assertThat(h.listener.calls).isEmpty()
    }
}
