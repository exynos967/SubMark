package io.github.submark.core.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.currency.CurrencyRepository
import io.github.submark.core.data.currency.ExchangeRateSource
import io.github.submark.core.data.currency.RateSnapshot
import io.github.submark.core.data.result.TransactionRunner
import io.github.submark.core.model.ApiBudgetConfig
import io.github.submark.core.model.ApiServiceType
import io.github.submark.core.model.Currency
import io.github.submark.core.model.IconRepository
import io.github.submark.core.model.PopularRepository
import io.github.submark.core.model.PriceCheckResult
import io.github.submark.core.model.PriceMonitor
import io.github.submark.core.model.PriceRecord
import io.github.submark.core.model.RateMode
import io.github.submark.core.model.RateProvider
import io.github.submark.core.model.ServiceConnection
import io.github.submark.core.model.ServiceType
import io.github.submark.core.model.SubscriptionKind
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.math.BigDecimal
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class RefreshWriteTest {
    private val h = TestHarness()
    private val now = Instant.ofEpochSecond(30)

    @After fun close() = h.close()

    @Test fun panelRejectsStaleSnapshotsAndDeletedRows() = runTest {
        val budgets = h.db.apiBudgetDao()
        val budget = ApiBudgetConfig(name = "A", serviceType = ApiServiceType.NEWAPI, createdAt = now)
        budgets.upsert(budget)
        val fetched = budget.copy(snapshotJson = "result", lastUpdatedAt = now)
        budgets.setEnabled(budget.id, false)
        assertThat(budgets.refreshIfCurrent(budget, fetched)).isFalse()
        assertThat(budgets.get(budget.id)).isEqualTo(budget.copy(enabled = false))
        budgets.delete(budget)
        assertThat(budgets.recordRefresh(budget.id, "late", now, null)).isEqualTo(0)
        assertThat(budgets.getAll()).isEmpty()

        val services = h.db.serviceConnectionDao()
        val service = ServiceConnection(name = "S", type = ServiceType.EMBY, url = "https://example.org", createdAt = now)
        services.upsert(service)
        services.update(service.copy(url = "https://new.example.org"))
        assertThat(services.refreshIfCurrent(service, service.copy(snapshotJson = "late"))).isFalse()
        assertThat(services.get(service.id)?.url).isEqualTo("https://new.example.org")
        services.delete(service)
        assertThat(services.recordRefresh(service.id, null, now, "failure")).isEqualTo(0)
        assertThat(services.getAll()).isEmpty()
    }

    @Test fun priceHistoryAndCheckStateCommitTogetherOnlyForCurrentEnabledWishlist() = runTest {
        h.seeder.seed()
        val sub = h.subscription(kind = SubscriptionKind.WISHLIST).copy(appStoreId = "42")
        h.db.subscriptionDao().upsert(sub)
        val dao = h.db.priceMonitorDao()
        val monitor = PriceMonitor(sub.id, true, "42", listOf("us"))
        dao.upsert(monitor)
        val record = PriceRecord(subscriptionId = sub.id, region = "US", currencyCode = "USD", price = BigDecimal.ONE, checkedAt = now)
        suspend fun finish() = dao.finishCheck(monitor, now, PriceCheckResult.SUCCESS, listOf(record))
        dao.disable(sub.id)
        assertThat(finish()).isFalse()
        dao.upsert(monitor.copy(regions = listOf("cn")))
        assertThat(finish()).isFalse()
        assertThat(dao.get(sub.id)?.regions).containsExactly("cn")
        dao.delete(monitor)
        assertThat(finish()).isFalse()
        assertThat(dao.get(sub.id)).isNull()
        assertThat(dao.getAllRecords()).isEmpty()
        dao.upsert(monitor)
        assertThat(finish()).isTrue()
        assertThat(finish()).isFalse()
        assertThat(dao.getAllRecords()).containsExactly(record)
    }

    @Test fun repositoryRefreshPreservesEditsOrderAndDeletion() = runTest {
        val popular = h.db.popularRepositoryDao()
        val repo = PopularRepository(id = "a", name = "A", url = "https://a")
        popular.upsertAll(listOf(repo, repo.copy(id = "c"), repo.copy(id = "b")))
        popular.upsert(repo.copy(name = "Edited", sortOrder = 2))
        popular.recordFetch("a", repo.url, now, 3, null)
        assertThat(popular.getAll().map { it.id }).containsExactly("b", "c", "a").inOrder()
        assertThat(popular.getAll().last().name).isEqualTo("Edited")
        popular.delete(repo)
        assertThat(popular.recordFetch("a", repo.url, now, null, "late")).isEqualTo(0)
        assertThat(popular.getAll()).hasSize(2)

        val icons = h.db.iconRepositoryDao()
        val pack = IconRepository(name = "A", url = "https://a")
        icons.upsert(pack)
        icons.upsert(pack.copy(name = "Edited"))
        icons.recordFetch(pack.id, pack.url, now, 3)
        assertThat(icons.getAll().single()).isEqualTo(pack.copy(name = "Edited", lastFetchedAt = now, iconCount = 3))
        icons.delete(pack)
        assertThat(icons.recordFetch(pack.id, pack.url, now, 1)).isEqualTo(0)
        assertThat(icons.getAll()).isEmpty()
    }

    @Test fun changesDuringProviderRequestAreSkippedEvenIfModeStaysAuto() = runTest {
        val dao = h.db.currencyDao()
        val codes = listOf("EDIT", "DISABLE", "DELETE", "UNCHANGED")
        val rows = codes.map { Currency(it, it, it, isCustom = true, isEnabled = true) }
        dao.upsertAll(rows)
        val provider = object : ExchangeRateSource {
            override val provider = RateProvider.FRANKFURTER
            override suspend fun historical(date: java.time.LocalDate): RateSnapshot = error("unused")
            override suspend fun latest(): RateSnapshot {
                dao.upsert(rows[0].copy(usdRate = BigDecimal.ONE))
                dao.upsert(rows[1].copy(isEnabled = false))
                dao.delete(rows[2])
                return RateSnapshot(provider, h.time.today(), codes.associateWith { BigDecimal.TEN })
            }
        }
        val repository = CurrencyRepository(
            dao, h.db.subscriptionDao(), h.db.paymentDao(), h.db.walletDao(),
            h.settings, listOf(provider), h.time, TransactionRunner(h.db),
        )
        assertThat(repository.refreshRates().orFail()).isEqualTo(1)
        assertThat(dao.get("EDIT")?.usdRate).isEqualTo(BigDecimal.ONE)
        assertThat(dao.get("DISABLE")).isEqualTo(rows[1].copy(isEnabled = false))
        assertThat(dao.get("DELETE")).isNull()
        assertThat(dao.get("UNCHANGED")?.usdRate).isEqualTo(BigDecimal.TEN)
    }

    @Test fun automaticRateCannotUndoManualRateDisableOrDeletion() = runTest {
        val dao = h.db.currencyDao()
        val row = Currency("TEST", "Test", "T", isCustom = true, isEnabled = true)
        dao.upsert(row)
        suspend fun finish() = dao.updateAutoRate(row.code, BigDecimal.TEN, RateProvider.FRANKFURTER, now)
        val manual = row.copy(rateMode = RateMode.MANUAL, usdRate = BigDecimal.ONE)
        dao.upsert(manual)
        assertThat(finish()).isEqualTo(0)
        assertThat(dao.get(row.code)).isEqualTo(manual)
        dao.upsert(row.copy(isEnabled = false))
        assertThat(finish()).isEqualTo(1)
        assertThat(dao.get(row.code)?.isEnabled).isFalse()
        dao.delete(row)
        assertThat(finish()).isEqualTo(0)
        assertThat(dao.get(row.code)).isNull()
    }
}
