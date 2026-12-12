package io.github.submark.core.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.DataResult
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.data.service.ExtendBy
import io.github.submark.core.data.service.NewPayment
import io.github.submark.core.data.service.PaymentEdit
import io.github.submark.core.data.service.SubscriptionDraft
import io.github.submark.core.database.dao.SubscriptionDao
import io.github.submark.core.model.BundlePaymentSyncMode
import io.github.submark.core.model.BundleRole
import io.github.submark.core.model.CustomFieldDefinition
import io.github.submark.core.model.CustomFieldOption
import io.github.submark.core.model.CustomFieldType
import io.github.submark.core.model.MarkTiming
import io.github.submark.core.model.PaymentKind
import io.github.submark.core.model.PaymentRecord
import io.github.submark.core.model.PaymentSource
import io.github.submark.core.model.PaymentStatus
import io.github.submark.core.model.RenewalType
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import io.github.submark.core.model.WalletKind
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import java.math.BigDecimal
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
class SubscriptionServiceTest {
    private lateinit var h: TestHarness

    @Before fun setUp() = runTest {
        h = TestHarness(LocalDate.of(2026, 3, 15))
        h.seeder.seed()
    }

    @After fun tearDown() = h.close()

    @Test fun editingOutOfWishlistDisablesPriceMonitorButRenamingKeepsIt() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(kind = SubscriptionKind.WISHLIST).copy(appStoreId = "42")))
        val monitors = h.db.priceMonitorDao()
        monitors.upsert(io.github.submark.core.model.PriceMonitor(id, true, "42", listOf("us")))
        h.subscriptions.update(SubscriptionDraft(h.get(id).copy(name = "Renamed"))).orFail()
        assertThat(monitors.get(id)?.enabled).isTrue()
        h.subscriptions.update(SubscriptionDraft(h.get(id).copy(kind = SubscriptionKind.REGULAR))).orFail()
        assertThat(h.get(id).kind).isEqualTo(SubscriptionKind.REGULAR)
        assertThat(monitors.get(id)?.enabled).isFalse()
    }

    @Test fun pastStartWithoutHistory_nextIsFirstOccurrenceFromToday() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 1, 31))))
        val sub = h.get(id)
        assertThat(sub.cycleAnchorDate).isEqualTo(LocalDate.of(2026, 1, 31))
        assertThat(sub.nextPaymentDate).isEqualTo(LocalDate.of(2026, 3, 31))
        assertThat(h.db.paymentDao().getForSubscription(id)).isEmpty()
    }

    @Test fun historyGeneration_recordsEveryPastOccurrence() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 1, 10)), generateHistory = true))
        val records = h.db.paymentDao().getForSubscription(id)
        assertThat(records.map { it.paymentDate }).containsExactly(
            LocalDate.of(2026, 1, 10), LocalDate.of(2026, 2, 10), LocalDate.of(2026, 3, 10),
        )
        assertThat(records.map { it.source }.toSet()).containsExactly(PaymentSource.HISTORY_GENERATED)
        val sub = h.get(id)
        assertThat(sub.lastPaymentDate).isEqualTo(LocalDate.of(2026, 3, 10))
        assertThat(sub.nextPaymentDate).isEqualTo(LocalDate.of(2026, 4, 10))
    }

    @Test fun delayedCalendarWritesCannotUndoPaymentOrResurrectDeletedSubscription() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription()))
        val dao = h.db.subscriptionDao()
        val snapshot = h.get(id)
        h.subscriptions.markPaid(id, false).orFail()
        val paid = h.get(id)
        assertThat(paid.nextPaymentDate).isNotEqualTo(snapshot.nextPaymentDate)
        dao.updateCalendarSync(id, true, snapshot.calendarEventId)
        dao.updateCalendarEventId(id, 17)
        assertThat(h.get(id)).isEqualTo(paid.copy(calendarSyncEnabled = true, calendarEventId = 17))
        dao.deleteById(id)
        assertThat(dao.updateCalendarEventId(id, 18)).isEqualTo(0)
        assertThat(dao.updateCalendarSync(id, false, null)).isEqualTo(0)
        assertThat(dao.get(id)).isNull()
    }

    @Test fun staleReminderCannotPayAnotherCycle() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription()))
        val due = requireNotNull(h.get(id).nextPaymentDate)
        h.subscriptions.markPaid(id, false, expectedDueDate = due).orFail()
        val after = h.get(id)
        val duplicate = h.subscriptions.markPaid(id, false, expectedDueDate = due)
        assertThat(duplicate.errorOrNull()).isEqualTo(DataError.Stale)
        assertThat(h.get(id)).isEqualTo(after)
        assertThat(h.db.paymentDao().getForSubscription(id)).hasSize(1)
    }

    @Test fun markPaidEarly_originalCycleKeepsSchedule() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 20))))
        val outcome = h.subscriptions.markPaid(id, newCycle = false).orFail()
        assertThat(outcome.timing).isEqualTo(MarkTiming.EARLY_ORIGINAL_CYCLE)
        val sub = h.get(id)
        assertThat(sub.cycleAnchorDate).isEqualTo(LocalDate.of(2026, 3, 20))
        assertThat(sub.nextPaymentDate).isEqualTo(LocalDate.of(2026, 4, 20))
        assertThat(sub.lastPaymentDate).isEqualTo(LocalDate.of(2026, 3, 15))
        val record = h.db.paymentDao().get(outcome.paymentRecordId!!)!!
        assertThat(record.paymentDate).isEqualTo(LocalDate.of(2026, 3, 15))
        assertThat(record.originalDueDate).isEqualTo(LocalDate.of(2026, 3, 20))
        assertThat(record.amount).isEqualTo(BigDecimal("10"))
        assertThat(record.prevNextPaymentDate).isEqualTo(LocalDate.of(2026, 3, 20))
    }

    @Test fun markPaidOverdue_newCycleRebasesOnToday() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 1))))
        h.time.today = LocalDate.of(2026, 4, 10)
        val outcome = h.subscriptions.markPaid(id, newCycle = true).orFail()
        assertThat(outcome.timing).isEqualTo(MarkTiming.OVERDUE_NEW_CYCLE)
        val sub = h.get(id)
        assertThat(sub.cycleAnchorDate).isEqualTo(LocalDate.of(2026, 4, 10))
        assertThat(sub.nextPaymentDate).isEqualTo(LocalDate.of(2026, 5, 10))
    }

    @Test fun markPaidOverdue_originalCycleMayStayOverdue() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 1))))
        h.time.today = LocalDate.of(2026, 5, 10)
        // Due 4/1 (first occurrence on/after creation day 3/15); ORIGINAL_CYCLE moves to 5/1, still before today.
        h.subscriptions.markPaid(id, newCycle = false).orFail()
        val sub = h.get(id)
        assertThat(sub.nextPaymentDate).isEqualTo(LocalDate.of(2026, 5, 1))
        assertThat(io.github.submark.core.domain.BillingCalculator.isOverdue(sub, h.time.today)).isTrue()
    }

    @Test fun processDue_backfillsMissedAutoOccurrences() = runTest {
        h.time.today = LocalDate.of(2026, 1, 10)
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 1, 15), renewal = RenewalType.AUTO)))
        h.time.today = LocalDate.of(2026, 3, 15)
        h.listener.calls.clear()

        val summary = h.subscriptions.processDue()

        assertThat(summary.autoMarkedCount).isEqualTo(3)
        val records = h.db.paymentDao().getForSubscription(id).sortedBy { it.paymentDate }
        assertThat(records.map { it.paymentDate to it.source }).containsExactly(
            LocalDate.of(2026, 1, 15) to PaymentSource.SYSTEM_OVERDUE,
            LocalDate.of(2026, 2, 15) to PaymentSource.SYSTEM_OVERDUE,
            LocalDate.of(2026, 3, 15) to PaymentSource.SYSTEM_AUTO,
        ).inOrder()
        assertThat(h.get(id).nextPaymentDate).isEqualTo(LocalDate.of(2026, 4, 15))
        assertThat(h.listener.calls).containsExactly(setOf(id))
        // Running again is a no-op.
        assertThat(h.subscriptions.processDue().autoMarkedCount).isEqualTo(0)
    }

    @Test fun processDue_manualStaysOverdue_trialReported_expiredPaused() = runTest {
        h.time.today = LocalDate.of(2026, 1, 1)
        val manual = h.create(SubscriptionDraft(h.subscription(name = "Manual", start = LocalDate.of(2026, 1, 5))))
        val trial = h.create(
            SubscriptionDraft(
                h.subscription(name = "Trial", start = LocalDate.of(2026, 1, 1), renewal = RenewalType.TRIAL)
                    .copy(trialStartDate = LocalDate.of(2026, 1, 1), trialDays = 14),
            ),
        )
        val expiring = h.create(SubscriptionDraft(h.subscription(name = "Old", start = LocalDate.of(2026, 1, 2)).copy(endDate = LocalDate.of(2026, 2, 1))))
        h.time.today = LocalDate.of(2026, 3, 15)

        val summary = h.subscriptions.processDue()

        assertThat(summary.autoMarkedCount).isEqualTo(0)
        assertThat(h.db.paymentDao().getForSubscription(manual)).isEmpty()
        assertThat(summary.trialEndedIds).containsExactly(trial)
        assertThat(summary.expiredNames).containsExactly("Old")
        assertThat(h.get(expiring).status).isEqualTo(SubscriptionStatus.PAUSED)

        val resolved = h.subscriptions.resolveTrial(trial, RenewalType.MANUAL).orFail()
        assertThat(resolved.nextPaymentDate).isEqualTo(LocalDate.of(2026, 2, 15))
        val record = h.db.paymentDao().getForSubscription(trial).single()
        assertThat(record.source).isEqualTo(PaymentSource.TRIAL_EXPIRED)
        assertThat(record.paymentDate).isEqualTo(LocalDate.of(2026, 1, 15))
        assertThat(h.get(trial).renewalType).isEqualTo(RenewalType.MANUAL)
    }

    @Test fun walletChargeInsufficient_nothingSaved() = runTest {
        val wallet = h.wallets.create("Card", io.github.submark.core.model.WalletKind.BALANCE_TRACKED, "USD", BigDecimal("5")).orFail()
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 15), walletId = wallet.id)))
        val before = h.get(id)

        val result = h.subscriptions.markPaid(id, newCycle = false)

        val error = (result as DataResult.Failure).error
        assertThat(error).isInstanceOf(DataError.InsufficientFunds::class.java)
        assertThat(h.db.paymentDao().getForSubscription(id)).isEmpty()
        assertThat(h.get(id)).isEqualTo(before)
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("5"))
        assertThat(h.db.walletDao().countTransactions(wallet.id)).isEqualTo(1) // opening balance only
    }

    @Test fun walletCharge_successDebitsWalletAndLinksRecord() = runTest {
        val wallet = h.wallets.create("Card", io.github.submark.core.model.WalletKind.BALANCE_TRACKED, "USD", BigDecimal("25")).orFail()
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 15), walletId = wallet.id)))
        val outcome = h.subscriptions.markPaid(id, newCycle = false).orFail()
        val record = h.db.paymentDao().get(outcome.paymentRecordId!!)!!
        assertThat(record.walletTransactionId).isNotNull()
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("15"))
    }

    @Test fun processDue_walletFailureStopsBackfillAndReports() = runTest {
        val wallet = h.wallets.create("Card", io.github.submark.core.model.WalletKind.BALANCE_TRACKED, "USD", BigDecimal("15")).orFail()
        h.time.today = LocalDate.of(2026, 1, 10)
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 1, 15), renewal = RenewalType.AUTO, walletId = wallet.id)))
        h.time.today = LocalDate.of(2026, 3, 15)

        val summary = h.subscriptions.processDue()

        assertThat(summary.autoMarkedCount).isEqualTo(1)
        assertThat(summary.walletFailures.map { it.subscriptionId }).containsExactly(id)
        assertThat(h.get(id).nextPaymentDate).isEqualTo(LocalDate.of(2026, 2, 15))
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("5"))
    }

    @Test fun bundleSmartSync_marksOnlyChildrenDueNearMain() = runTest {
        h.settings.update { it.copy(subscriptions = it.subscriptions.copy(bundlePaymentSyncMode = BundlePaymentSyncMode.SMART)) }
        val near = SubscriptionDraft(h.subscription(name = "Near", start = LocalDate.of(2026, 3, 17)))
        val far = SubscriptionDraft(h.subscription(name = "Far", start = LocalDate.of(2026, 3, 28)))
        val mainId = h.create(SubscriptionDraft(h.subscription(name = "Main", start = LocalDate.of(2026, 3, 15)), children = listOf(near, far)))
        val children = h.db.subscriptionDao().getChildren(mainId)
        assertThat(h.get(mainId).bundleRole).isEqualTo(BundleRole.MAIN)
        assertThat(children.map { it.bundleRole }.toSet()).containsExactly(BundleRole.CHILD)

        val outcome = h.subscriptions.markPaid(mainId, newCycle = false).orFail()

        val nearId = children.first { it.name == "Near" }.id
        assertThat(outcome.syncedChildIds).containsExactly(nearId)
        val synced = h.db.paymentDao().getForSubscription(nearId).single()
        assertThat(synced.source).isEqualTo(PaymentSource.BUNDLE_SYNC)
        assertThat(synced.bundleParentPaymentId).isEqualTo(outcome.paymentRecordId)
    }

    @Test fun deleteMain_cascadesChildren_andReversesWallet() = runTest {
        val wallet = h.wallets.create("Card", io.github.submark.core.model.WalletKind.BALANCE_TRACKED, "USD", BigDecimal("50")).orFail()
        val mainId = h.create(
            SubscriptionDraft(
                h.subscription(name = "Main", start = LocalDate.of(2026, 3, 15), walletId = wallet.id),
                children = listOf(SubscriptionDraft(h.subscription(name = "Child"))),
            ),
        )
        h.subscriptions.markPaid(mainId, newCycle = false).orFail()
        assertThat(h.subscriptions.hasWalletCharges(mainId)).isTrue()

        val outcome = h.subscriptions.delete(mainId, reverseWalletCharges = true).orFail()

        assertThat(outcome.deletedIds).hasSize(2)
        assertThat(h.db.subscriptionDao().getAll()).isEmpty()
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("50"))
        assertThat(h.db.walletDao().getAllTransactions().all { it.subscriptionId == null }).isTrue()
    }

    @Test fun extend_requiresSingleCycle_andDetectsStale() = runTest {
        val id = h.create(
            SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 1)).copy(isSingleCycle = true, endDate = LocalDate.of(2026, 4, 1), billingCycle = null)),
        )
        val sub = h.get(id)
        val stale = h.subscriptions.extend(id, ExtendBy.Days(10), null, sub.updatedAt.minusSeconds(1))
        assertThat(stale.errorOrNull()).isEqualTo(DataError.Stale)

        val newEnd = h.subscriptions.extend(id, ExtendBy.Months(1), BigDecimal("3"), sub.updatedAt).orFail()

        assertThat(newEnd).isEqualTo(LocalDate.of(2026, 5, 1))
        val record = h.db.paymentDao().getForSubscription(id).single()
        assertThat(record.kind).isEqualTo(PaymentKind.EXTENSION)
        assertThat(record.extensionFrom).isEqualTo(LocalDate.of(2026, 4, 1))
        assertThat(record.amount).isEqualTo(BigDecimal("3"))
    }

    @Test fun update_startDateLockedOncePaymentsExist() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 3, 15))))
        h.subscriptions.markPaid(id, newCycle = false).orFail()
        val sub = h.get(id)
        val result = h.subscriptions.update(SubscriptionDraft(sub.copy(startDate = LocalDate.of(2026, 3, 1))))
        assertThat(result.errorOrNull()).isEqualTo(DataError.Invalid(InvalidReason.START_DATE_LOCKED))
    }

    @Test fun duplicateAppStoreId_isReportedUnlessAllowed() = runTest {
        h.create(SubscriptionDraft(h.subscription(name = "A").copy(appStoreId = "123")))
        val dup = h.subscriptions.create(SubscriptionDraft(h.subscription(name = "B").copy(appStoreId = "123")))
        assertThat(dup.errorOrNull()).isInstanceOf(DataError.DuplicateAppStoreId::class.java)
        assertThat(h.subscriptions.create(SubscriptionDraft(h.subscription(name = "B").copy(appStoreId = "123"), allowDuplicateAppStoreId = true)).isSuccess).isTrue()
    }

    @Test fun lifetime_recordsPurchase_andWishlistActivation() = runTest {
        val lifetime = h.create(SubscriptionDraft(h.subscription(kind = SubscriptionKind.LIFETIME, cycle = null, price = "99")))
        assertThat(h.db.paymentDao().getForSubscription(lifetime).single().kind).isEqualTo(PaymentKind.LIFETIME_PURCHASE)
        assertThat(h.get(lifetime).nextPaymentDate).isNull()

        val wish = h.create(SubscriptionDraft(h.subscription(kind = SubscriptionKind.WISHLIST, start = LocalDate.of(2026, 1, 1))))
        assertThat(h.get(wish).status).isEqualTo(SubscriptionStatus.PAUSED)
        h.db.priceMonitorDao().upsert(io.github.submark.core.model.PriceMonitor(wish, true, "123", listOf("us")))
        h.subscriptions.activateWishlist(wish, toLifetime = false).orFail()
        assertThat(h.db.priceMonitorDao().get(wish)?.enabled).isFalse()
        val activated = h.get(wish)
        assertThat(activated.kind).isEqualTo(SubscriptionKind.REGULAR)
        assertThat(activated.status).isEqualTo(SubscriptionStatus.ACTIVE)
        assertThat(activated.startDate).isEqualTo(LocalDate.of(2026, 3, 15))
        assertThat(activated.nextPaymentDate).isEqualTo(LocalDate.of(2026, 3, 15))
    }

    @Test fun restoreFromArchive_restartsCycleToday() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 1, 1)).copy(endDate = LocalDate.of(2026, 3, 1))))
        h.subscriptions.pause(id).orFail()
        h.subscriptions.restoreFromArchive(id).orFail()
        val sub = h.get(id)
        assertThat(sub.status).isEqualTo(SubscriptionStatus.ACTIVE)
        assertThat(sub.cycleAnchorDate).isEqualTo(LocalDate.of(2026, 3, 15))
        assertThat(sub.nextPaymentDate).isEqualTo(LocalDate.of(2026, 3, 15))
        assertThat(sub.endDate).isNull()
    }

    @Test fun invalidAndOutOfTermCandidatesDoNotStopOrChargeOtherRows() = runTest {
        val bad = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)))
        h.db.subscriptionDao().upsert(h.get(bad).copy(isSingleCycle = true, endDate = null))
        val expired = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)))
        h.db.subscriptionDao().upsert(h.get(expired).copy(endDate = h.time.today.minusDays(1)))
        val valid = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)))
        val negative = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)))
        h.db.subscriptionDao().upsert(h.get(negative).copy(price = BigDecimal("-1")))
        val result = h.subscriptions.processDue()
        assertThat(result.autoMarkedCount).isEqualTo(1)
        assertThat(result.walletFailures.map { it.subscriptionId }).containsExactly(bad, negative)
        assertThat(h.db.paymentDao().getAll().single().subscriptionId).isEqualTo(valid)
        assertThat(h.get(expired).status).isEqualTo(SubscriptionStatus.PAUSED)
    }

    @Test fun editActivationSkipsPausedMonthsAndRestorePreservesSingleSpan() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)))
        val single = h.create(SubscriptionDraft(h.subscription().copy(isSingleCycle = true, endDate = h.time.today.plusDays(7))))
        h.subscriptions.pause(id).orFail()
        h.subscriptions.pause(single).orFail()
        h.time.today = h.time.today.plusMonths(4).plusDays(1)
        h.subscriptions.update(SubscriptionDraft(h.get(id).copy(status = SubscriptionStatus.ACTIVE))).orFail()
        assertThat(h.get(id).nextPaymentDate).isGreaterThan(h.time.today)
        h.subscriptions.restoreFromArchive(single).orFail()
        assertThat(h.get(single).startDate).isEqualTo(h.time.today)
        assertThat(h.get(single).endDate).isEqualTo(h.time.today.plusDays(7))
        assertThat(h.subscriptions.processDue().autoMarkedCount).isEqualTo(0)
    }

    @Test fun pastTrialSkipsHistoryAndLegacyTrialPaymentIsNotRepeated() = runTest {
        val start = h.time.today.minusMonths(3)
        val id = h.create(SubscriptionDraft(h.subscription(start = start, renewal = RenewalType.TRIAL)
            .copy(trialStartDate = start, trialDays = 7), generateHistory = true))
        assertThat(h.db.paymentDao().getAll()).isEmpty()
        assertThat(h.subscriptions.processDue().trialEndedIds).containsExactly(id)
        val end = start.plusDays(7)
        val legacy = PaymentRecord(subscriptionId = id, amount = BigDecimal.TEN, currencyCode = "USD", paymentDate = end,
            source = PaymentSource.HISTORY_GENERATED, createdAt = h.time.now(), updatedAt = h.time.now())
        h.db.paymentDao().upsert(legacy)
        val later = end.plusMonths(3)
        h.db.subscriptionDao().upsert(h.get(id).copy(lastPaymentDate = end.plusMonths(2), nextPaymentDate = later))
        val result = h.subscriptions.resolveTrial(id, RenewalType.AUTO).orFail()
        assertThat(result.paymentRecordId).isEqualTo(legacy.id)
        assertThat(result.nextPaymentDate).isEqualTo(later)
        assertThat(h.db.paymentDao().getAll()).containsExactly(legacy)
    }

    @Test fun bundleDeletionRevertsOnlyUntouchedSchedulesAndNotifiesChildren() = runTest {
        val main = h.create(SubscriptionDraft(h.subscription(), children = listOf(
            SubscriptionDraft(h.subscription("First")), SubscriptionDraft(h.subscription("Second")),
        )))
        val outcome = h.subscriptions.markPaid(main, false).orFail()
        val (first, second) = outcome.syncedChildIds
        h.subscriptions.markPaid(second, false).orFail()
        val newer = h.get(second).nextPaymentDate
        h.listener.calls.clear()
        h.payments.delete(outcome.paymentRecordId!!).orFail()
        assertThat(h.get(first).nextPaymentDate).isEqualTo(h.time.today)
        assertThat(h.get(second).nextPaymentDate).isEqualTo(newer)
        assertThat(h.db.paymentDao().getAll().single().subscriptionId).isEqualTo(second)
        assertThat(h.listener.calls).containsExactly(setOf(main, first, second))
        for (id in listOf(main, first)) {
            for (kind in listOf(SubscriptionKind.LIFETIME, SubscriptionKind.WISHLIST)) {
                val changed = h.get(id).copy(kind = kind, bundleRole = BundleRole.NONE)
                assertThat(h.subscriptions.update(SubscriptionDraft(changed)).isSuccess).isFalse()
            }
        }
    }

    @Test fun photoChangesCommitOnlyWithSuccessfulEdit() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription(), addedPhotos = listOf("old.jpg")))
        val original = h.db.subscriptionExtrasDao().getAllPhotos().single()
        val draft = SubscriptionDraft(h.get(id).copy(name = ""), addedPhotos = listOf("new.jpg"), removedPhotoIds = setOf(original.id))
        assertThat(h.subscriptions.update(draft).isSuccess).isFalse()
        assertThat(h.db.subscriptionExtrasDao().getAllPhotos()).containsExactly(original)
        h.subscriptions.update(draft.copy(subscription = h.get(id))).orFail()
        assertThat(h.db.subscriptionExtrasDao().getAllPhotos().single().fileName).isEqualTo("new.jpg")
    }

    @Test fun dropdownRemovesOnlyInvalidatedValuesAndClearsIdsOnTypeChange() = runTest {
        val field = CustomFieldDefinition(name = "Tier", type = CustomFieldType.DROPDOWN, createdAt = h.time.now())
        val a = CustomFieldOption(fieldId = field.id, label = "A")
        val b = CustomFieldOption(fieldId = field.id, label = "B")
        h.customFields.saveField(field, listOf(a, b)).orFail()
        val one = h.create(SubscriptionDraft(h.subscription(), customFieldValues = mapOf(field.id to a.id)))
        val two = h.create(SubscriptionDraft(h.subscription(), customFieldValues = mapOf(field.id to b.id)))
        h.customFields.saveField(field, listOf(b)).orFail()
        assertThat(h.db.customFieldDao().getValues(one)).isEmpty()
        assertThat(h.db.customFieldDao().getValues(two).single().value).isEqualTo(b.id)
        h.customFields.saveField(field.copy(type = CustomFieldType.TEXT)).orFail()
        assertThat(h.db.customFieldDao().getAllValues()).isEmpty()
    }

    @Test fun processDueRechecksConcurrentPaymentAndExpiryExtension() = runTest {
        val today = h.time.today
        val id = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)))
        val expired = h.create(SubscriptionDraft(h.subscription(start = today.minusMonths(1)).copy(endDate = today.minusDays(1))))
        val dao = h.db.subscriptionDao()
        val concurrent = object : SubscriptionDao by dao {
            override suspend fun getActiveDueOnOrBefore(date: LocalDate): List<String> {
                val candidates = dao.getActiveDueOnOrBefore(date)
                h.subscriptions.markPaid(id, false).orFail()
                return candidates
            }

            override suspend fun getActiveExpired(today: LocalDate): List<String> {
                val candidates = dao.getActiveExpired(today)
                dao.upsert(h.get(expired).copy(endDate = today.plusMonths(3), name = "Extended"))
                return candidates
            }
        }
        val result = h.subscriptionService(concurrent).processDue()
        assertThat(result.autoMarkedCount).isEqualTo(0)
        assertThat(h.db.paymentDao().getForSubscription(id)).hasSize(1)
        assertThat(result.expiredIds).isEmpty()
        assertThat(h.get(expired).name).isEqualTo("Extended")
        assertThat(h.get(expired).status).isEqualTo(SubscriptionStatus.ACTIVE)
    }

    @Test fun trialOutsideTermOrPausedCannotCharge() = runTest {
        val start = LocalDate.of(2026, 1, 1)
        val wallet = h.wallets.create("Trial", WalletKind.BALANCE_TRACKED, "USD", BigDecimal("50")).orFail()
        val trial = h.subscription(start = start, renewal = RenewalType.TRIAL, walletId = wallet.id)
            .copy(trialStartDate = start, trialDays = 7)
        val expired = h.create(SubscriptionDraft(trial.copy(endDate = start.plusDays(4))))
        val paused = h.create(SubscriptionDraft(trial))
        h.subscriptions.pause(paused).orFail()
        for (id in listOf(expired, paused)) {
            assertThat(h.subscriptions.resolveTrial(id, RenewalType.AUTO).errorOrNull()).isEqualTo(DataError.Invalid(InvalidReason.NOT_IN_TRIAL))
            assertThat(h.get(id).renewalType).isEqualTo(RenewalType.TRIAL)
        }
        assertThat(h.db.paymentDao().getAll()).isEmpty()
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("50"))
    }

    @Test fun editedTrialPaymentAdvancesStaleDueDateWithoutChargingTwice() = runTest {
        val end = LocalDate.of(2026, 1, 31)
        h.time.today = end
        val wallet = h.wallets.create("Trial", WalletKind.BALANCE_TRACKED, "USD", BigDecimal("50")).orFail()
        val id = h.create(SubscriptionDraft(h.subscription(start = end.minusDays(7), renewal = RenewalType.TRIAL, walletId = wallet.id)
            .copy(trialStartDate = end.minusDays(7), trialDays = 7)))
        val failed = h.payments.add(NewPayment(id, BigDecimal.TEN, "USD", end, PaymentStatus.FAILED, walletId = wallet.id)).orFail().record
        val paid = h.payments.edit(PaymentEdit(failed.id, failed.amount, "USD", end, PaymentStatus.SUCCESS, inAppPurchase = false)).orFail()
        assertThat(h.get(id).nextPaymentDate).isEqualTo(end)
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("40"))

        val result = h.subscriptions.resolveTrial(id, RenewalType.AUTO).orFail()
        assertThat(result.paymentRecordId).isEqualTo(paid.id)
        assertThat(result.nextPaymentDate).isEqualTo(LocalDate.of(2026, 2, 28))
        assertThat(h.subscriptions.processDue().autoMarkedCount).isEqualTo(0)
        val sub = h.get(id)
        assertThat(sub.lastPaymentDate).isEqualTo(end)
        assertThat(sub.nextPaymentDate).isEqualTo(result.nextPaymentDate)
        assertThat(h.db.paymentDao().getForSubscription(id)).containsExactly(paid)
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("40"))
    }

    @Test fun laterRegularPaymentResolvesTrialWithoutRewindingOrChargingAgain() = runTest {
        val end = LocalDate.of(2026, 1, 1)
        h.time.today = end.plusMonths(1)
        val wallet = h.wallets.create("Trial", WalletKind.BALANCE_TRACKED, "USD", BigDecimal("50")).orFail()
        val id = h.create(SubscriptionDraft(h.subscription(start = end.minusDays(7), renewal = RenewalType.TRIAL, walletId = wallet.id)
            .copy(trialStartDate = end.minusDays(7), trialDays = 7)))
        val paid = h.payments.add(NewPayment(id, BigDecimal.TEN, "USD", h.time.today, walletId = wallet.id)).orFail().record
        val before = h.get(id)
        val result = h.subscriptions.resolveTrial(id, RenewalType.AUTO).orFail()
        assertThat(result.paymentRecordId).isEqualTo(paid.id)
        assertThat(result.nextPaymentDate).isEqualTo(end.plusMonths(2))
        assertThat(h.subscriptions.processDue().autoMarkedCount).isEqualTo(0)
        val after = h.get(id)
        assertThat(after).isEqualTo(before.copy(renewalType = RenewalType.AUTO, updatedAt = after.updatedAt))
        assertThat(h.db.paymentDao().getAll()).containsExactly(paid)
        assertThat(h.wallets.get(wallet.id)!!.balance).isEqualTo(BigDecimal("40"))
    }

    @Test fun expiredSingleCycleRestartsOnBothActivationPaths() = runTest {
        val start = h.time.today
        val ids = List(2) {
            val id = h.create(SubscriptionDraft(h.subscription(renewal = RenewalType.AUTO)
                .copy(isSingleCycle = true, endDate = start.plusDays(10))))
            h.subscriptions.pause(id).orFail()
            id
        }
        h.time.today = start.plusMonths(1)
        h.subscriptions.activate(ids.first()).orFail()
        h.subscriptions.update(SubscriptionDraft(h.get(ids.last()).copy(status = SubscriptionStatus.ACTIVE))).orFail()
        for (id in ids) {
            val sub = h.get(id)
            assertThat(sub.startDate).isEqualTo(h.time.today)
            assertThat(sub.cycleAnchorDate).isEqualTo(h.time.today)
            assertThat(sub.endDate).isEqualTo(h.time.today.plusDays(10))
            assertThat(sub.nextPaymentDate).isEqualTo(sub.endDate)
        }
        assertThat(h.subscriptions.processDue().autoMarkedCount).isEqualTo(0)
        assertThat(h.db.paymentDao().getAll()).isEmpty()
    }
}
