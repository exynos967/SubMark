package io.github.submark.feature.widget

import io.github.submark.core.domain.BillingCalculator
import io.github.submark.core.domain.CostCalculator
import io.github.submark.core.model.RenewalType
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Relative due label — Today / Tomorrow / In N days / Overdue by N days / Unknown. */
sealed interface DueLabel {
    data object Unknown : DueLabel
    data object Today : DueLabel
    data object Tomorrow : DueLabel
    data class InDays(val days: Int) : DueLabel
    data class Overdue(val days: Int) : DueLabel
}

/** One row of the upcoming widget. */
data class UpcomingRow(
    val id: String,
    val name: String,
    /** First letter fallback when no icon is available. */
    val fallbackLetter: String,
    val amount: BigDecimal?,
    val currencyCode: String,
    val dueLabel: DueLabel,
    val overdue: Boolean,
    val canMarkPaid: Boolean = true,
)

data class UpcomingWidgetState(
    val rows: List<UpcomingRow>,
    val subscriptionCount: Int,
    /** Total of the upcoming recurring subscriptions converted to the default currency. */
    val total: BigDecimal?,
    /** Currency the [total] is expressed in. */
    val defaultCurrencyCode: String,
)

data class SpendingSummaryState(
    val projectedThisMonth: BigDecimal?,
    val activeCount: Int,
    /** Fraction of the monthly budget used (null = no budget or unavailable rate). */
    val budgetUsage: BigDecimal?,
    val overBudget: Boolean,
    val spendingRateMissing: Boolean = false,
    val budgetRateMissing: Boolean = false,
    val defaultCurrencyCode: String = "USD",
)

/** Data shaping for the Glance widgets; pure so it is unit-testable. */
object WidgetData {

    /** Monogram fallback for a row, matching the in-app icon fallback. */
    fun fallbackLetterOf(name: String): String = name.trim().firstOrNull()?.uppercase() ?: "?"

    fun dueLabel(dueDate: LocalDate?, today: LocalDate): DueLabel {
        if (dueDate == null) return DueLabel.Unknown
        val days = ChronoUnit.DAYS.between(today, dueDate).toInt()
        return when {
            days < 0 -> DueLabel.Overdue(-days)
            days == 0 -> DueLabel.Today
            days == 1 -> DueLabel.Tomorrow
            else -> DueLabel.InDays(days)
        }
    }

    /**
     * Eligible rows: active recurring subscriptions with a due date, overdue first then by date. Amounts are the
     * user's share ([userShares]) of shared subscriptions.
     */
    fun upcoming(
        subs: List<Subscription>,
        today: LocalDate,
        limit: Int,
        convert: (BigDecimal, String) -> BigDecimal?,
        defaultCurrencyCode: String = "USD",
        userShares: Map<String, BigDecimal?> = emptyMap(),
    ): UpcomingWidgetState {
        val eligible = subs
            .filter {
                it.status == SubscriptionStatus.ACTIVE &&
                    it.kind == SubscriptionKind.REGULAR &&
                    it.nextPaymentDate != null
            }
            .sortedWith(
                compareBy<Subscription> { BillingCalculator.isOverdue(it, today) }.reversed()
                    .thenBy { it.nextPaymentDate },
            )
        val rows = eligible.take(limit).map { sub ->
            UpcomingRow(
                id = sub.id,
                name = sub.name,
                fallbackLetter = fallbackLetterOf(sub.name),
                amount = userShares.getOrDefault(sub.id, sub.price),
                currencyCode = sub.currencyCode,
                dueLabel = dueLabel(sub.nextPaymentDate, today),
                overdue = BillingCalculator.isOverdue(sub, today),
                canMarkPaid = sub.renewalType != RenewalType.TRIAL && BillingCalculator.cycleLength(sub) != null,
            )
        }
        val total = eligible
            .mapNotNull { sub -> userShares.getOrDefault(sub.id, sub.price)?.let { convert(it, sub.currencyCode) } }
            .fold(null as BigDecimal?) { acc, v -> (acc ?: BigDecimal.ZERO) + v }
            ?.setScale(2, RoundingMode.HALF_UP)
        return UpcomingWidgetState(rows = rows, subscriptionCount = eligible.size, total = total, defaultCurrencyCode = defaultCurrencyCode)
    }

    /**
     * Projected spending for the current month: remaining due dates of every active recurring
     * subscription (including overdue) inside the current calendar month, converted. Shared subscriptions count
     * only the user's share ([userShares]).
     */
    fun spendingSummary(
        subs: List<Subscription>,
        today: LocalDate,
        annualBudget: BigDecimal?,
        convert: (BigDecimal, String) -> BigDecimal?,
        defaultCurrencyCode: String = "USD",
        userShares: Map<String, BigDecimal?> = emptyMap(),
        budgetCurrencyCode: String? = null,
    ): SpendingSummaryState {
        val monthEnd = today.withDayOfMonth(today.lengthOfMonth())
        val active = subs.filter { sub ->
            sub.status == SubscriptionStatus.ACTIVE &&
                sub.kind == SubscriptionKind.REGULAR
        }
        var missing = false
        var projected: BigDecimal? = null
        for (sub in active) {
            val occurrenceCount = occurrencesLeftInMonth(sub, today, monthEnd).size
            if (occurrenceCount == 0) continue
            val converted = userShares.getOrDefault(sub.id, sub.price)?.let { convert(it, sub.currencyCode) }
            if (converted == null) {
                missing = true
                continue
            }
            projected = (projected ?: BigDecimal.ZERO) + converted.multiply(BigDecimal(occurrenceCount))
        }
        projected = projected?.setScale(2, RoundingMode.HALF_UP)
        val budget = annualBudget?.let { if (budgetCurrencyCode == null || budgetCurrencyCode == defaultCurrencyCode) it else convert(it, budgetCurrencyCode) }
        val monthlyBudget = budget?.divide(BigDecimal(12), 2, RoundingMode.HALF_UP)
        val usage = if ((!missing || projected != null) && monthlyBudget != null && monthlyBudget.signum() > 0) {
            (projected ?: BigDecimal.ZERO).divide(monthlyBudget, 4, RoundingMode.HALF_UP)
        } else {
            null
        }
        return SpendingSummaryState(
            projectedThisMonth = projected,
            activeCount = active.size,
            budgetUsage = usage,
            spendingRateMissing = missing,
            budgetRateMissing = annualBudget != null && budget == null,
            overBudget = usage != null && usage > BigDecimal.ONE,
            defaultCurrencyCode = defaultCurrencyCode,
        )
    }

    private fun occurrencesLeftInMonth(sub: Subscription, today: LocalDate, monthEnd: LocalDate): List<LocalDate> {
        val next = sub.nextPaymentDate ?: return emptyList()
        if (next > monthEnd) return emptyList()
        val cycle = BillingCalculator.cycleLength(sub)
        val anchor = sub.cycleAnchorDate
        val from = if (next < today) today else next
        val monthStart = today.withDayOfMonth(1)
        if (cycle == null || anchor == null) return if (next >= monthStart) listOf(next) else emptyList()
        val list = mutableListOf<LocalDate>()
        if (next >= monthStart && next < today) list += next // overdue still falls inside this month
        list += BillingCalculator.occurrencesBetween(anchor, cycle, from, monthEnd)
        return list.filter { sub.endDate == null || it <= sub.endDate }.distinct().sorted()
    }
}
