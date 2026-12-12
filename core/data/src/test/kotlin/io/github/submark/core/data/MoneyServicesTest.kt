package io.github.submark.core.data

import io.github.submark.core.data.service.canManageSharing
import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.currency.CurrencyRepository
import io.github.submark.core.data.currency.ExchangeRateSource
import io.github.submark.core.data.currency.RateSnapshot
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.data.result.TransactionRunner
import io.github.submark.core.data.service.CoverageStatus
import io.github.submark.core.data.service.NewPayment
import io.github.submark.core.data.service.PaymentEdit
import io.github.submark.core.data.service.SubscriptionDraft
import io.github.submark.core.data.service.WalletService
import io.github.submark.core.domain.CurrencyConverter
import io.github.submark.core.model.Currency
import io.github.submark.core.model.DateAdjustmentMode
import io.github.submark.core.model.PaymentKind
import io.github.submark.core.model.PaymentStatus
import io.github.submark.core.model.RateProvider
import io.github.submark.core.model.RenewalType
import io.github.submark.core.model.SplitMode
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import io.github.submark.core.model.WalletKind
import io.github.submark.core.model.WalletTxnStatus
import io.github.submark.core.model.WalletTxnType
import io.github.submark.core.model.PaymentRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import java.math.BigDecimal
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
class MoneyServicesTest {
    private lateinit var h: TestHarness

    @Before fun setUp() = runTest {
        h = TestHarness(LocalDate.of(2026, 3, 15))
        h.seeder.seed()
    }

    @After fun tearDown() = h.close()

    @Test fun addPayment_advancesSchedule_deleteRevertsDatesAndWallet() = runTest {
        val wallet = h.wallets.create("Card", WalletKind.BALANCE_TRACKED, "USD", BigDecimal("100")).orFail()
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 1))))
        val before = h.get(id)
        assertThat(before.nextPaymentDate).isEqualTo(LocalDate.of(2026, 4, 1))

        val outcome = h.payments.add(
            NewPayment(id, BigDecimal("12"), "USD", LocalDate.of(2026, 3, 14), walletId = wallet.id),
        ).orFail()

        assertThat(outcome.nextPaymentDate).isEqualTo(LocalDate.of(2026, 4, 14))
        assertThat(outcome.walletCharged).isTrue()
        assertThat(h.get(id).lastPaymentDate).isEqualTo(LocalDate.of(2026, 3, 14))
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("88"))

        h.payments.delete(outcome.record.id).orFail()

        val reverted = h.get(id)
        assertThat(reverted.nextPaymentDate).isEqualTo(before.nextPaymentDate)
        assertThat(reverted.lastPaymentDate).isNull()
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("100"))
        val txns = h.db.walletDao().getAllTransactions()
        assertThat(txns.single { it.type == WalletTxnType.EXPENSE }.status).isEqualTo(WalletTxnStatus.REVERSED)
        assertThat(txns.single { it.type == WalletTxnType.REFUND }.signedDelta).isEqualTo(BigDecimal("12"))
    }

    @Test fun deleteOlderPayment_doesNotRevertNewerState() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 1))))
        val first = h.payments.add(NewPayment(id, BigDecimal("10"), "USD", LocalDate.of(2026, 3, 1))).orFail()
        h.payments.add(NewPayment(id, BigDecimal("10"), "USD", LocalDate.of(2026, 3, 10))).orFail()
        val beforeDelete = h.get(id)

        h.payments.delete(first.record.id).orFail()

        assertThat(h.get(id).nextPaymentDate).isEqualTo(beforeDelete.nextPaymentDate)
        assertThat(h.get(id).lastPaymentDate).isEqualTo(LocalDate.of(2026, 3, 10))
    }

    @Test fun addPayment_endDateAdjustmentReactivatesPaused() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 1, 1)).copy(endDate = LocalDate.of(2026, 3, 1))))
        h.subscriptions.pause(id).orFail()
        val outcome = h.payments.add(
            NewPayment(
                id, BigDecimal("5"), "USD", LocalDate.of(2026, 3, 15), inAppPurchase = true,
                dateAdjustment = DateAdjustmentMode.END_DATE, adjustmentTargetDate = LocalDate.of(2026, 6, 1),
            ),
        ).orFail()
        assertThat(outcome.reactivated).isTrue()
        assertThat(outcome.record.kind).isEqualTo(PaymentKind.IN_APP_PURCHASE)
        assertThat(h.get(id).endDate).isEqualTo(LocalDate.of(2026, 6, 1))
        assertThat(h.get(id).status).isEqualTo(SubscriptionStatus.ACTIVE)

        val invalid = h.payments.add(
            NewPayment(id, BigDecimal("5"), "USD", LocalDate.of(2026, 3, 15), dateAdjustment = DateAdjustmentMode.END_DATE, adjustmentTargetDate = LocalDate.of(2026, 5, 1)),
        )
        assertThat(invalid.errorOrNull()).isEqualTo(DataError.Invalid(InvalidReason.ADJUSTMENT_TARGET_INVALID))
    }

    @Test fun editPayment_rechargesWallet() = runTest {
        val wallet = h.wallets.create("Card", WalletKind.SETTLEMENT_ONLY, "USD").orFail()
        val id = h.create(SubscriptionDraft(h.subscription()))
        val added = h.payments.add(NewPayment(id, BigDecimal("10"), "USD", LocalDate.of(2026, 3, 15), walletId = wallet.id)).orFail().record
        val edited = h.payments.edit(
            io.github.submark.core.data.service.PaymentEdit(added.id, BigDecimal("4"), "USD", added.paymentDate, added.status, inAppPurchase = false),
        ).orFail()
        assertThat(edited.walletTransactionId).isNotEqualTo(added.walletTransactionId)
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("-4"))
    }

    @Test fun walletKinds_creditLimitAndDeactivationUnlinks() = runTest {
        val credit = h.wallets.create("Credit", WalletKind.CREDIT, "USD", creditLimit = BigDecimal("50")).orFail()
        h.wallets.deduct(credit.id, BigDecimal("40")).orFail()
        assertThat(h.wallets.deduct(credit.id, BigDecimal("20")).errorOrNull()).isInstanceOf(DataError.InsufficientFunds::class.java)
        assertThat(h.wallets.get(credit.id)!!.balance).isEqualTo(BigDecimal("-40"))

        val id = h.create(SubscriptionDraft(h.subscription(walletId = credit.id)))
        h.wallets.deactivate(credit.id).orFail()
        assertThat(h.get(id).walletId).isNull()
        assertThat(h.wallets.deduct(credit.id, BigDecimal("1")).errorOrNull()).isEqualTo(DataError.Invalid(InvalidReason.WALLET_INACTIVE))
    }

    @Test fun sharingRejectsWishlistAndChildrenButExistingSplitsCanBeDisabled() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription()))
        val dao = h.db.subscriptionDao()
        val regular = h.get(id)
        val wishlist = regular.copy(kind = SubscriptionKind.WISHLIST)
        for (blocked in listOf(wishlist, regular.copy(bundleRole = io.github.submark.core.model.BundleRole.CHILD))) {
            dao.upsert(blocked)
            assertThat(blocked.canManageSharing()).isFalse()
            assertThat(h.shared.enable(id, "Me").errorOrNull()).isNotNull()
            assertThat(h.db.sharedDao().getConfig(id)).isNull()
        }
        dao.upsert(regular)
        h.shared.enable(id, "Me").orFail()
        dao.upsert(h.get(id).copy(kind = SubscriptionKind.WISHLIST))
        assertThat(h.get(id).canManageSharing()).isTrue()
        h.shared.disable(id).orFail()
        assertThat(h.get(id).canManageSharing()).isFalse()
    }

    @Test fun sharedSubscription_recordsUserShare() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(price = "10", start = LocalDate.of(2026, 3, 15))))
        h.shared.enable(id, "Me").orFail()
        val other = io.github.submark.core.model.SharedMember(
            subscriptionId = id, name = "Alex", joinedAt = h.time.today, createdAt = h.time.now(), updatedAt = h.time.now(),
        )
        h.shared.addMember(other).orFail()
        h.shared.addMember(other.copy(id = io.github.submark.core.model.newId(), name = "Sam")).orFail()
        assertThat(h.shared.userShare(id)).isEqualTo(BigDecimal("3.34"))

        val outcome = h.subscriptions.markPaid(id, newCycle = false).orFail()
        assertThat(h.db.paymentDao().get(outcome.paymentRecordId!!)!!.amount).isEqualTo(BigDecimal("3.34"))

        h.shared.setSplitMode(id, SplitMode.CREATOR_PAYS).orFail()
        assertThat(h.shared.userShare(id)).isEqualTo(BigDecimal("10"))
        val creator = h.db.sharedDao().getMembers(id).single { it.isCreator }
        assertThat(h.shared.deleteMember(id, creator.id).errorOrNull()).isEqualTo(DataError.Invalid(InvalidReason.CREATOR_CANNOT_BE_DELETED))
        h.shared.disable(id).orFail()
        assertThat(h.db.sharedDao().getMembers(id)).isEmpty()
        assertThat(h.get(id).isShared).isFalse()
    }

    @Test fun failedPendingAndZeroEditsCanChargeAgainAndRollbackOnInsufficientFunds() = runTest {
        val wallet = h.wallets.create("Card", WalletKind.BALANCE_TRACKED, "USD", BigDecimal("30")).orFail()
        val id = h.create(SubscriptionDraft(h.subscription()))
        val paid = h.payments.add(NewPayment(id, BigDecimal("30"), "USD", h.time.today, walletId = wallet.id)).orFail().record
        val edit = PaymentEdit(paid.id, paid.amount, "USD", paid.paymentDate, PaymentStatus.SUCCESS, false)
        for (off in listOf(edit.copy(status = PaymentStatus.FAILED), edit.copy(status = PaymentStatus.PENDING), edit.copy(amount = BigDecimal.ZERO))) {
            val refunded = h.payments.edit(off).orFail()
            assertThat(refunded.walletId).isEqualTo(wallet.id)
            assertThat(refunded.walletTransactionId).isNull()
            assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("30"))
            assertThat(h.payments.edit(edit.copy(amount = BigDecimal("31"))).errorOrNull()).isInstanceOf(DataError.InsufficientFunds::class.java)
            assertThat(h.payments.get(paid.id)).isEqualTo(refunded)
            assertThat(h.payments.edit(edit).orFail().walletTransactionId).isNotNull()
            assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal.ZERO)
        }
    }

    @Test fun topUpEmptyAndMaxedCreditAndPersonalCoverage() = runTest {
        val cash = h.wallets.create("Cash", WalletKind.BALANCE_TRACKED, "USD").orFail()
        val credit = h.wallets.create("Credit", WalletKind.CREDIT, "USD", creditLimit = BigDecimal.TEN).orFail()
        h.wallets.deduct(credit.id, BigDecimal.TEN).orFail()
        for (wallet in listOf(cash, credit)) h.wallets.topUp(wallet.id, BigDecimal.TEN).orFail()
        assertThat(h.wallets.get(credit.id)!!.balance).isEqualTo(BigDecimal.ZERO)
        val funded = h.wallets.get(cash.id)!!
        val sub = h.subscription()
        val rates = CurrencyConverter(emptyMap())
        assertThat(WalletService.coverage(sub, funded, rates, 1, BigDecimal("2")).payableCycles).isEqualTo(5L)
        assertThat(WalletService.coverage(sub, funded, rates, 1, BigDecimal.ZERO).status).isEqualTo(CoverageStatus.FREE)
        assertThat(WalletService.coverage(sub.copy(currencyCode = "XYZ"), funded, rates, 1, BigDecimal.ONE).status)
            .isEqualTo(CoverageStatus.RATE_MISSING)
        assertThat(WalletService.coverage(sub, funded.copy(kind = WalletKind.SETTLEMENT_ONLY), rates, 1, BigDecimal.ONE).status)
            .isEqualTo(CoverageStatus.UNLIMITED)
    }

    @Test fun fixedShareConvertedForDisplayManualAndAutoAndMissingRateBlocksBoth() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)))
        h.shared.enable(id, "Me").orFail()
        h.shared.setSplitMode(id, SplitMode.FIXED_AMOUNT).orFail()
        val creator = h.db.sharedDao().getMembers(id).single().copy(fixedAmount = BigDecimal("12"), paymentCurrencyCode = "XYZ")
        h.shared.updateMember(creator).orFail()
        val missing = h.shared.observeUserShares().first()
        assertThat(missing).containsKey(id)
        assertThat(missing[id]).isNull()
        assertThat(h.shared.userShare(id)).isNull()
        assertThat(h.subscriptions.markPaid(id, false).errorOrNull()).isEqualTo(DataError.RateUnavailable("XYZ"))
        assertThat(h.subscriptions.processDue().walletFailures.single().error).isEqualTo(DataError.RateUnavailable("XYZ"))
        assertThat(h.db.paymentDao().getAll()).isEmpty()
        h.db.currencyDao().upsert(Currency("XYZ", "Test", "X", usdRate = BigDecimal("4")))
        assertThat(h.shared.observeUserShares().first()[id]).isEqualTo(BigDecimal("3.00"))
        h.subscriptions.markPaid(id, false).orFail()
        h.time.today = h.time.today.plusMonths(1)
        assertThat(h.subscriptions.processDue().autoMarkedCount).isEqualTo(1)
        assertThat(h.db.paymentDao().getAll().map { it.amount }).containsExactly(BigDecimal("3.00"), BigDecimal("3.00"))
    }

    @Test fun deletingReanchoredPaymentRestoresJanuary31NotFebruary28() = runTest {
        val jan = LocalDate.of(2026, 1, 31)
        h.time.today = jan
        val id = h.create(SubscriptionDraft(h.subscription()))
        h.subscriptions.markPaid(id, false).orFail()
        h.time.today = jan.plusDays(15)
        val marked = h.subscriptions.markPaid(id, true).orFail()
        assertThat(h.payments.get(marked.paymentRecordId!!)!!.prevCycleAnchorDate).isEqualTo(jan)
        h.payments.delete(marked.paymentRecordId!!).orFail()
        assertThat(h.get(id).cycleAnchorDate).isEqualTo(jan)
        assertThat(h.get(id).nextPaymentDate).isEqualTo(jan.plusMonths(1))
    }

    @Test fun endAdjustmentCapsNextAndSingleCycleCannotClearEnd() = runTest {
        val today = h.time.today
        val id = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)))
        h.subscriptions.markPaid(id, false).orFail()
        val input = NewPayment(id, BigDecimal.ONE, "USD", today, dateAdjustment = DateAdjustmentMode.END_DATE, adjustmentTargetDate = today.plusDays(3))
        assertThat(h.payments.add(input).orFail().nextPaymentDate).isNull()
        val single = h.create(SubscriptionDraft(h.subscription().copy(isSingleCycle = true, endDate = today.plusDays(2))))
        assertThat(h.payments.add(input.copy(subscriptionId = single, dateAdjustment = DateAdjustmentMode.NEXT_BILLING)).errorOrNull())
            .isEqualTo(DataError.Invalid(InvalidReason.ADJUSTMENT_TARGET_INVALID))
        assertThat(h.get(single).endDate).isEqualTo(today.plusDays(2))
    }

    @Test fun changingDefaultPinsLegacyBudgetAndNeverUsesRawForeignAmount() = runTest {
        h.settings.update { it.copy(money = it.money.copy(defaultCurrencyCode = "USD", annualBudget = BigDecimal("1200"))) }
        h.currencies.setDefault("EUR").orFail()
        val money = h.settings.state.value.money
        assertThat(money.budgetCurrencyCode).isEqualTo("USD")
        assertThat(money.budgetInDefault(CurrencyConverter(emptyMap()))).isNull()
        val converted = money.budgetInDefault(CurrencyConverter(mapOf("EUR" to BigDecimal("0.8"))))
        assertThat(converted!!.compareTo(BigDecimal("960"))).isEqualTo(0)
    }

    private fun historyRepository(source: ExchangeRateSource) = CurrencyRepository(
        h.db.currencyDao(), h.db.subscriptionDao(), h.db.paymentDao(), h.db.walletDao(),
        h.settings, listOf(source), h.time, TransactionRunner(h.db),
    )

    private fun foreignPayment() = PaymentRecord(
        subscriptionId = "sub", amount = BigDecimal.TEN, currencyCode = "USD",
        paymentDate = h.time.today.minusDays(1), createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )

    @Test fun overviewAndCalendarRenderBeforeSlowProviderAndRefreshTogether() = runBlocking {
        val payment = foreignPayment()
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val repo = historyRepository(object : ExchangeRateSource {
            override val provider = RateProvider.FRANKFURTER
            override suspend fun latest(): RateSnapshot = error("unexpected latest")
            override suspend fun historical(date: LocalDate): RateSnapshot {
                calls.incrementAndGet()
                started.complete(Unit)
                resume.await()
                return RateSnapshot(provider, date, mapOf("CNY" to BigDecimal("7")))
            }
        })
        h.db.currencyDao().upsert(Currency("CNY", "CNY", "¥", isEnabled = true, usdRate = BigDecimal("6")))
        assertThat(repo.cachedHistoricalConverter(payment.paymentDate).usesFallback("USD", "CNY")).isTrue()
        assertThat(calls.get()).isEqualTo(0)
        val snapshots = repo.observeRatedPayments(flowOf(listOf(payment)), "CNY", h.time.today, this)
        val overview = snapshots.produceIn(this)
        val calendar = snapshots.produceIn(this)
        try {
            withTimeout(10_000) {
                started.await()
                for (screen in listOf(overview, calendar)) {
                    val initial = screen.receive().rates
                    assertThat(initial.amount(payment)).isEqualToIgnoringScale(BigDecimal("60"))
                    assertThat(initial.estimated(payment)).isTrue()
                }
                resume.complete(Unit)
                for (screen in listOf(overview, calendar)) {
                    val refreshed = screen.receive().rates
                    assertThat(refreshed.amount(payment)).isEqualToIgnoringScale(BigDecimal("70"))
                    assertThat(refreshed.estimated(payment)).isFalse()
                }
                assertThat(repo.historicalRateVersion.value).isGreaterThan(0L)
                assertThat(snapshots.first().rates.estimated(payment)).isFalse()
                assertThat(calls.get()).isEqualTo(1)
            }
        } finally {
            resume.complete(Unit)
            overview.cancel()
            calendar.cancel()
        }
    }

    @Test fun offlineMissingRatesStayUnknownAndResubscriptionDoesNotRetryImmediately() = runBlocking {
        val payment = foreignPayment()
        val calls = AtomicInteger()
        val finished = CompletableDeferred<Unit>()
        val repo = historyRepository(object : ExchangeRateSource {
            override val provider = RateProvider.FRANKFURTER
            override suspend fun latest(): RateSnapshot = error("unexpected latest")
            override suspend fun historical(date: LocalDate): RateSnapshot {
                calls.incrementAndGet()
                throw java.io.IOException("offline")
            }
        })
        h.db.currencyDao().upsert(Currency("CNY", "CNY", "¥", isEnabled = true))
        val snapshots = repo.observeRatedPayments(flowOf(listOf(payment)), "CNY", h.time.today, this) {
            if (it == null) finished.complete(Unit)
        }
        withTimeout(10_000) {
            assertThat(snapshots.first().rates.amount(payment)).isNull()
            finished.await()
            assertThat(snapshots.first().rates.amount(payment)).isNull()
            assertThat(calls.get()).isEqualTo(1)
        }
    }

    @Test fun historicalFallbackOnlyFillsMissingCodesAndNeverBackfillsEarlierWeekend() = runTest {
        val monday = LocalDate.of(2026, 3, 9)
        h.time.today = monday.plusDays(2)
        fun source(provider: RateProvider, rates: Map<String, BigDecimal>) = object : ExchangeRateSource {
            override val provider = provider
            override suspend fun latest() = RateSnapshot(provider, monday, rates)
            override suspend fun historical(date: LocalDate) = RateSnapshot(provider, date, rates)
            override suspend fun range(from: LocalDate, to: LocalDate) = listOf(latest())
        }
        val sources = listOf(
            source(RateProvider.FRANKFURTER, mapOf("EUR" to BigDecimal("2"))),
            source(RateProvider.FAWAZ_JSDELIVR, mapOf("EUR" to BigDecimal("9"), "CNY" to BigDecimal("7"))),
        )
        val dao = h.db.currencyDao()
        for (code in listOf("EUR", "CNY", "THB")) {
            dao.upsert(Currency(code, code, code, isEnabled = true, usdRate = BigDecimal("3")))
        }
        val repo = CurrencyRepository(dao, h.db.subscriptionDao(), h.db.paymentDao(), h.db.walletDao(),
            h.settings, sources, h.time, TransactionRunner(h.db))
        val rates = repo.historicalConverter(monday.minusDays(3))
        assertThat(rates.rate("EUR")).isEqualTo(BigDecimal("2"))
        assertThat(rates.rate("CNY")).isEqualTo(BigDecimal("7"))
        assertThat(rates.usesFallback("THB", "USD")).isTrue()
        assertThat(rates.usesFallback("EUR", "CNY")).isFalse()
        val version = repo.historicalRateVersion.value
        repo.preloadRecent(4).orFail()
        assertThat(repo.historicalRateVersion.value).isGreaterThan(version)
        assertThat(dao.getHistorical(monday.minusDays(2), "EUR")).isNull()
        assertThat(dao.getHistorical(monday.minusDays(1), "EUR")).isNull()
        assertThat(dao.getHistorical(monday.plusDays(1), "EUR")!!.usdRate).isEqualTo(BigDecimal("2"))
    }

    @Test fun initiallyUnchargedRecordsRetainWalletAndChargeOnlyOnSuccessfulEdit() = runTest {
        val thirty = BigDecimal("30")
        for (status in PaymentStatus.entries) {
            val wallet = h.wallets.create("Card $status", WalletKind.BALANCE_TRACKED, "USD", BigDecimal.TEN).orFail()
            val id = h.create(SubscriptionDraft(h.subscription()))
            val initial = if (status == PaymentStatus.SUCCESS) BigDecimal.ZERO else thirty
            val record = h.payments.add(NewPayment(id, initial, "USD", h.time.today, status, walletId = wallet.id)).orFail().record
            assertThat(record.walletId).isEqualTo(wallet.id)
            assertThat(record.walletTransactionId).isNull()
            val edit = PaymentEdit(record.id, thirty, "USD", record.paymentDate, PaymentStatus.SUCCESS, false)
            assertThat(h.payments.edit(edit).errorOrNull()).isInstanceOf(DataError.InsufficientFunds::class.java)
            assertThat(h.payments.get(record.id)).isEqualTo(record)
            assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal.TEN)
            h.wallets.topUp(wallet.id, BigDecimal("20")).orFail()
            assertThat(h.payments.edit(edit).orFail().walletTransactionId).isNotNull()
            assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal.ZERO)
        }
    }

    @Test fun coverageUsesJanuaryAnchorAfterFebruaryAndCapsAtEnd() = runTest {
        val wallet = h.wallets.create("Card", WalletKind.BALANCE_TRACKED, "USD", BigDecimal("20")).orFail()
        val anchor = LocalDate.of(2026, 1, 31)
        val sub = h.subscription(start = anchor).copy(cycleAnchorDate = anchor, nextPaymentDate = anchor.plusMonths(1))
        fun until(end: LocalDate?) = WalletService.coverage(sub.copy(endDate = end), wallet, CurrencyConverter(emptyMap()), 1, sub.price).coversUntil
        assertThat(until(null)).isEqualTo(LocalDate.of(2026, 3, 31))
        assertThat(until(h.time.today)).isEqualTo(h.time.today)
        assertThat(until(anchor)).isNull()
    }
}
