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
        assertThat(h.db.apiBudgetDao().get("b")!!.enabled).isFalse()
        val restored = h.db.serviceConnectionDao().get("s")!!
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
        assertThat(h.db.serviceConnectionDao().get("new")!!.enabled).isFalse()
        val changed = same.copy(
            apiBudgetConfigs = listOf(budget.copy(baseUrl = "https://example.org/api")),
            serviceConnections = listOf(service.copy(url = "http://example.org:8080")),
        )
        h.export.import(changed, RestoreMode.EXACT).orFail()
        assertThat(h.secrets.values).isEmpty()
        assertThat(h.db.apiBudgetDao().get("b")!!.enabled).isFalse()
        assertThat(h.db.serviceConnectionDao().get("s")!!.autoRefresh).isFalse()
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
            child.copy(parentId = "missing"), third, main.copy(bundleRole = BundleRole.NONE), child.copy(bundleRole = BundleRole.NONE),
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
