package io.github.submark.core.domain

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.model.BillingCycle
import io.github.submark.core.model.PaymentKind
import io.github.submark.core.model.PaymentRecord
import io.github.submark.core.model.PaymentStatus
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

class PaymentProjectionTest {

    private val today = LocalDate.of(2026, 10, 8)
    private val identity = CurrencyConverter(mapOf("USD" to BigDecimal.ONE))

    private fun sub(
        id: String = "s1",
        name: String = "Test",
        price: BigDecimal = BigDecimal("9.99"),
        cycle: BillingCycle? = BillingCycle.MONTHLY,
        anchor: LocalDate = LocalDate.of(2026, 8, 1),
        next: LocalDate? = LocalDate.of(2026, 10, 1),
        status: SubscriptionStatus = SubscriptionStatus.ACTIVE,
        kind: SubscriptionKind = SubscriptionKind.REGULAR,
        parentId: String? = null,
        isSingleCycle: Boolean = false,
        endDate: LocalDate? = null,
        currencyCode: String = "USD",
    ) = Subscription(
        id = id, name = name, price = price, currencyCode = currencyCode,
        billingCycle = cycle, cycleAnchorDate = anchor, nextPaymentDate = next,
        lastPaymentDate = anchor, status = status, kind = kind, parentId = parentId,
        isSingleCycle = isSingleCycle, endDate = endDate,
        categoryId = "c1", startDate = anchor, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )

    private fun payment(subId: String, date: LocalDate, amount: BigDecimal = BigDecimal("9.99")) = PaymentRecord(
        subscriptionId = subId, amount = amount, currencyCode = "USD", paymentDate = date,
        status = PaymentStatus.SUCCESS, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )

    @Test fun onlyCurrentUnpaidNonTrialCanBeMarked() {
        val sub = sub(next = today)
        val due = PaymentOccurrence(sub, today, sub.price, scheduled = true)
        assertThat(due.canMarkPaid).isTrue()
        assertThat(due.copy(date = today.plusWeeks(1)).canMarkPaid).isFalse()
        assertThat(due.copy(payment = payment(sub.id, today)).canMarkPaid).isFalse()
        assertThat(due.copy(subscription = sub.copy(renewalType = io.github.submark.core.model.RenewalType.TRIAL)).canMarkPaid).isFalse()
    }

    @Test fun comingUpCrossesYearBoundaryWithoutIncreasingPeriodTotal() {
        val end = LocalDate.of(2026, 12, 31)
        val due = end.plusDays(7)
        val report = PaymentProjection.project(
            listOf(sub(next = due)), emptyList(), end, PaymentProjection.windowEnd(end, end), end, "USD", identity,
        )
        assertThat(PaymentProjection.comingUp(report, end).single().date).isEqualTo(due)
        assertThat(report.between(end.withDayOfYear(1), end).scheduled).isEqualTo(BigDecimal.ZERO)
        assertThat(PaymentProjection.windowEnd(end, today)).isEqualTo(end)
    }

    @Test fun historicalPaidAndCurrentForecastUseDifferentRates() {
        val sub = sub(next = today.plusDays(1), price = BigDecimal.TEN)
        val report = PaymentProjection.project(
            listOf(sub), listOf(payment(sub.id, today, BigDecimal.TEN)), today, today.plusDays(1), today,
            "CNY", CurrencyConverter(mapOf("CNY" to BigDecimal("8"))),
            paidAmount = { CurrencyConverter(mapOf("CNY" to BigDecimal("7"))).convert(it.amount, it.currencyCode, "CNY") },
        )
        assertThat(report.paid).isEqualToIgnoringScale(BigDecimal("70"))
        assertThat(report.scheduled).isEqualToIgnoringScale(BigDecimal("80"))
    }

    @Test fun recentFiveAreOrderedByDayThenCreationTime() {
        val records = (1L..6L).map {
            payment("s1", if (it == 6L) today.minusDays(1) else today).copy(createdAt = Instant.ofEpochSecond(it))
        }
        val report = PaymentProjection.project(listOf(sub()), records, today.minusWeeks(1), today, today, "USD", identity)
        assertThat(PaymentProjection.recentPaid(report, today).take(5).map { it.payment?.createdAt?.epochSecond })
            .containsExactly(5L, 4L, 3L, 2L, 1L).inOrder()
    }

    @Test fun budgetKeepsExactPercentAndClampsOnlyTheBar() {
        val budget = BigDecimal("1000")
        val normal = budgetUsage(BigDecimal("530"), budget)
        assertThat(normal.percent.toPlainString()).isEqualTo("53")
        assertThat(normal.progress).isEqualTo(0.53f)
        val large = budgetUsage(BigDecimal("30000000000"), budget)
        assertThat(large.percent.toPlainString()).isEqualTo("3000000000")
        assertThat(large.progress).isEqualTo(1f)
        assertThat(budgetUsage(BigDecimal("-10"), budget).progress).isEqualTo(0f)
    }

    // ---- Occurrence projection ----

    @Test
    fun `active recurring subscription projects from its next date forward`() {
        val s = sub(anchor = LocalDate.of(2026, 9, 1), next = LocalDate.of(2026, 10, 1))
        val report = PaymentProjection.project(
            subs = listOf(s), payments = emptyList(),
            from = LocalDate.of(2026, 9, 1), to = LocalDate.of(2026, 12, 31), today = today,
            defaultCode = "USD", converter = identity,
        )
        assertThat(report.byDate.keys).containsExactly(
            LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 1), LocalDate.of(2026, 12, 1),
        )
    }

    @Test
    fun `paused and wishlist subscriptions produce no occurrences`() {
        val paused = sub(status = SubscriptionStatus.PAUSED)
        val wishlist = sub(kind = SubscriptionKind.WISHLIST, cycle = BillingCycle.MONTHLY)
        val report = PaymentProjection.project(
            subs = listOf(paused, wishlist), payments = emptyList(),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 12, 31), today = today,
            defaultCode = "USD", converter = identity,
        )
        assertThat(report.byDate).isEmpty()
        assertThat(report.scheduled.compareTo(BigDecimal.ZERO)).isEqualTo(0)
    }

    @Test
    fun `end date stops the projection`() {
        val s = sub(anchor = LocalDate.of(2026, 9, 1), next = LocalDate.of(2026, 10, 1), endDate = LocalDate.of(2026, 10, 15))
        val report = PaymentProjection.project(
            subs = listOf(s), payments = emptyList(),
            from = LocalDate.of(2026, 9, 1), to = LocalDate.of(2026, 12, 31), today = today,
            defaultCode = "USD", converter = identity,
        )
        assertThat(report.byDate.keys).containsExactly(LocalDate.of(2026, 10, 1))
    }

    @Test
    fun `single cycle subscription contributes its sole due date`() {
        val s = sub(
            anchor = LocalDate.of(2026, 10, 1), next = LocalDate.of(2026, 11, 1),
            isSingleCycle = true, endDate = LocalDate.of(2026, 11, 1),
        )
        val report = PaymentProjection.project(
            subs = listOf(s), payments = emptyList(),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 12, 31), today = today,
            defaultCode = "USD", converter = identity,
        )
        assertThat(report.byDate.keys).containsExactly(LocalDate.of(2026, 11, 1))
    }

    // ---- Period paid/scheduled split ----

    @Test
    fun `between limits paid and scheduled totals to the period`() {
        // The overview loads three months of history, but this month's totals must ignore September's payment.
        val s = sub(anchor = LocalDate.of(2026, 9, 15), next = LocalDate.of(2026, 10, 15))
        val report = PaymentProjection.project(
            subs = listOf(s), payments = listOf(payment(s.id, LocalDate.of(2026, 9, 15))),
            from = LocalDate.of(2026, 7, 1), to = LocalDate.of(2026, 10, 31), today = today,
            defaultCode = "USD", converter = identity,
        ).between(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31))
        assertThat(report.paid.compareTo(BigDecimal.ZERO)).isEqualTo(0)
        assertThat(report.scheduled.compareTo(BigDecimal("9.99"))).isEqualTo(0)
    }

    @Test
    fun `between can keep recurring payments only`() {
        val s = sub(anchor = LocalDate.of(2026, 9, 15), next = LocalDate.of(2026, 10, 15))
        val lifetime = sub(id = "life", kind = SubscriptionKind.LIFETIME, cycle = null, next = null)
        val report = PaymentProjection.project(
            subs = listOf(s, lifetime), payments = listOf(payment(lifetime.id, LocalDate.of(2026, 10, 2), BigDecimal("50"))),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 10, 31), today = today,
            defaultCode = "USD", converter = identity,
        )
        val october = LocalDate.of(2026, 10, 1) to LocalDate.of(2026, 10, 31)
        assertThat(report.between(october.first, october.second).paid.compareTo(BigDecimal("50"))).isEqualTo(0)
        val recurring = report.between(october.first, october.second) { it.subscription.kind == SubscriptionKind.REGULAR }
        assertThat(recurring.paid.signum()).isEqualTo(0)
        assertThat(recurring.scheduled.compareTo(BigDecimal("9.99"))).isEqualTo(0)
    }

    @Test
    fun `paid and scheduled totals separate actual records from projected dues`() {
        val s = sub(anchor = LocalDate.of(2026, 9, 1), next = LocalDate.of(2026, 11, 1))
        val record = payment(s.id, LocalDate.of(2026, 10, 1))
        val report = PaymentProjection.project(
            subs = listOf(s), payments = listOf(record),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 12, 31), today = today,
            defaultCode = "USD", converter = identity,
        )
        assertThat(report.paid.compareTo(BigDecimal("9.99"))).isEqualTo(0)
        // Nov 1 + Dec 1 = 19.98
        assertThat(report.scheduled.compareTo(BigDecimal("19.98"))).isEqualTo(0)
        assertThat(report.projectedTotal.compareTo(BigDecimal("29.97"))).isEqualTo(0)
    }

    @Test
    fun `failed and pending payment records are excluded from paid totals`() {
        val s = sub()
        val failed = PaymentRecord(
            subscriptionId = s.id, amount = BigDecimal("9.99"), currencyCode = "USD",
            paymentDate = LocalDate.of(2026, 10, 1), status = PaymentStatus.FAILED,
            createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
        )
        val report = PaymentProjection.project(
            subs = listOf(s), payments = listOf(failed),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 10, 31), today = today,
            defaultCode = "USD", converter = identity,
        )
        assertThat(report.paid.compareTo(BigDecimal.ZERO)).isEqualTo(0)
    }

    @Test
    fun `currency conversion normalizes amounts to the default currency`() {
        val converter = CurrencyConverter(mapOf("USD" to BigDecimal.ONE, "EUR" to BigDecimal("0.90")))
        val s = sub(next = LocalDate.of(2026, 10, 10), currencyCode = "EUR", price = BigDecimal("10.00"))
        val report = PaymentProjection.project(
            subs = listOf(s), payments = emptyList(),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 10, 31), today = today,
            defaultCode = "USD", converter = converter,
        )
        val usd = report.scheduled
        // 10 EUR * (rate(USD)/rate(EUR)) = 10 / 0.9 = 11.1111...
        assertThat(usd.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).isEqualTo("11.11")
    }

    // ---- Coming up ----

    @Test
    fun `coming up is limited to overdue plus the next seven days window`() {
        val overdue = sub(id = "a", anchor = LocalDate.of(2026, 9, 8), next = LocalDate.of(2026, 10, 8))
        val inWindow = sub(id = "b", anchor = LocalDate.of(2026, 9, 12), next = LocalDate.of(2026, 10, 12))
        val beyond = sub(id = "c", anchor = LocalDate.of(2026, 9, 20), next = LocalDate.of(2026, 10, 20))
        val report = PaymentProjection.project(
            subs = listOf(overdue, inWindow, beyond), payments = emptyList(),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 11, 30), today = today,
            defaultCode = "USD", converter = identity,
        )
        val list = PaymentProjection.comingUp(report, today)
        assertThat(list.map { it.subscription.id }).containsExactly("a", "b")
    }

    @Test
    fun `coming up excludes occurrences already paid`() {
        val s = sub(id = "a", anchor = LocalDate.of(2026, 9, 10), next = LocalDate.of(2026, 10, 10))
        val record = payment(s.id, LocalDate.of(2026, 10, 10))
        val report = PaymentProjection.project(
            subs = listOf(s), payments = listOf(record),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 11, 30), today = today,
            defaultCode = "USD", converter = identity,
        )
        assertThat(PaymentProjection.comingUp(report, today)).isEmpty()
    }

    @Test
    fun `recent paid returns only payments within the past seven days`() {
        val s = sub(next = LocalDate.of(2026, 12, 1))
        val recent = PaymentProjection.project(
            subs = listOf(s),
            payments = listOf(
                payment(s.id, LocalDate.of(2026, 10, 5)),
                payment(s.id, LocalDate.of(2026, 9, 25)),
            ),
            from = LocalDate.of(2026, 9, 1), to = LocalDate.of(2026, 12, 31), today = today,
            defaultCode = "USD", converter = identity,
        )
        val list = PaymentProjection.recentPaid(recent, today)
        assertThat(list).hasSize(1)
        assertThat(list.first().date).isEqualTo(LocalDate.of(2026, 10, 5))
    }

    // ---- Monthly points ----

    @Test
    fun `monthly points total paid amounts per calendar month`() {
        val s = sub(next = LocalDate.of(2026, 12, 1))
        val report = PaymentProjection.project(
            subs = listOf(s),
            payments = listOf(
                payment(s.id, LocalDate.of(2026, 10, 1), BigDecimal("9.99")),
                payment(s.id, LocalDate.of(2026, 10, 15), BigDecimal("9.99")),
                payment(s.id, LocalDate.of(2026, 11, 1), BigDecimal("9.99")),
            ),
            from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 11, 30), today = today,
            defaultCode = "USD", converter = identity,
        )
        val points = PaymentProjection.monthlyPoints(report)
        assertThat(points).hasSize(2)
        assertThat(points[0].total.compareTo(BigDecimal("19.98"))).isEqualTo(0)
        assertThat(points[1].total.compareTo(BigDecimal("9.99"))).isEqualTo(0)
    }

    @Test
    fun `bundle child payments are excluded when includeChildren is false`() {
        val main = sub(id = "main", price = BigDecimal("19.95"), next = LocalDate.of(2026, 11, 1))
        val child = sub(id = "child", price = BigDecimal("9.99"), parentId = "main", next = LocalDate.of(2026, 11, 1))
        val mainPay = payment("main", LocalDate.of(2026, 10, 1), BigDecimal("19.95"))
        val childPay = payment("child", LocalDate.of(2026, 10, 1), BigDecimal("9.99"))
            .copy(source = io.github.submark.core.model.PaymentSource.BUNDLE_SYNC)

        val report = PaymentProjection.project(
            subs = listOf(main, child),
            payments = listOf(mainPay, childPay),
            from = LocalDate.of(2026, 10, 1),
            to = LocalDate.of(2026, 10, 31),
            today = today,
            defaultCode = "USD",
            converter = identity,
            includeChildren = false,
        )
        assertThat(report.paid.compareTo(BigDecimal("19.95"))).isEqualTo(0)
    }

    @Test
    fun `subscription with null nextPaymentDate does not re-project historical occurrences`() {
        val finished = sub(
            id = "fin",
            anchor = LocalDate.of(2026, 8, 1),
            next = null,
            endDate = LocalDate.of(2026, 10, 31),
        )
        val report = PaymentProjection.project(
            subs = listOf(finished),
            payments = emptyList(),
            from = LocalDate.of(2026, 8, 1),
            to = LocalDate.of(2026, 10, 31),
            today = today,
            defaultCode = "USD",
            converter = identity,
        )
        assertThat(report.byDate).isEmpty()
        assertThat(report.scheduled.compareTo(BigDecimal.ZERO)).isEqualTo(0)
    }

    @Test
    fun `coming up includes genuinely overdue occurrences before today`() {
        val pastOverdue = sub(id = "late", anchor = LocalDate.of(2026, 9, 5), next = LocalDate.of(2026, 10, 5))
        val report = PaymentProjection.project(
            subs = listOf(pastOverdue),
            payments = emptyList(),
            from = LocalDate.of(2026, 10, 1),
            to = LocalDate.of(2026, 11, 30),
            today = today,
            defaultCode = "USD",
            converter = identity,
        )
        val list = PaymentProjection.comingUp(report, today)
        assertThat(list.map { it.subscription.id }).containsExactly("late")
    }

    @Test fun onlyRegularPaymentSettlesSameDayDue() {
        val s = sub(anchor = today, next = today)
        val extras = listOf(PaymentKind.IN_APP_PURCHASE, PaymentKind.EXTENSION).map { payment(s.id, today).copy(kind = it) }
        fun day(records: List<PaymentRecord>) = PaymentProjection.project(listOf(s), records, today, today, today, "USD", identity).byDate
            .getValue(today)
        assertThat(day(extras)).hasSize(3)
        assertThat(day(extras).count { it.scheduled && !it.paid }).isEqualTo(1)
        assertThat(day(extras + payment(s.id, today)).all { it.paid }).isTrue()
    }

    @Test fun independentChildPaymentsCountRegardlessOfVisibility() {
        val child = sub(id = "child", parentId = "main", next = null)
        val own = payment(child.id, today)
        val sync = own.copy(source = io.github.submark.core.model.PaymentSource.BUNDLE_SYNC)
        for (show in listOf(false, true)) {
            val report = PaymentProjection.project(listOf(child), listOf(own, sync), today, today, today, "USD", identity, includeChildren = show)
            assertThat(report.paid).isEqualTo(own.amount)
            assertThat(report.byDate.getValue(today).single().payment).isEqualTo(own)
        }
    }

    @Test fun missingShareIsNeitherFreeNorTheFullSubscriptionPrice() {
        val shared = sub(anchor = today, next = today).copy(isShared = true)
        fun due(share: BigDecimal?) = PaymentProjection.project(
            listOf(shared), emptyList(), today, today, today, "USD", identity, mapOf(shared.id to share),
        ).byDate.getValue(today).single()
        assertThat(due(null).amount).isNull()
        assertThat(due(BigDecimal.ZERO).amount).isEqualTo(BigDecimal.ZERO)
        assertThat(due(BigDecimal.ONE).amount).isEqualTo(BigDecimal.ONE)
    }
}
