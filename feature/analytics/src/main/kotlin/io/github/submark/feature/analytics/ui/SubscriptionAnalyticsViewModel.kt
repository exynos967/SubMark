package io.github.submark.feature.analytics.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.submark.core.data.repository.SubscriptionRepository
import io.github.submark.core.data.service.PaymentService
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.domain.BillingCalculator
import io.github.submark.core.domain.CostCalculator
import io.github.submark.core.model.isExpense
import io.github.submark.core.model.RenewalType
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import io.github.submark.core.ui.navigation.SubscriptionAnalyticsRoute
import io.github.submark.feature.analytics.data.LifecycleNumbers
import io.github.submark.feature.analytics.data.paymentPoints
import io.github.submark.core.data.currency.CurrencyRepository
import io.github.submark.core.data.repository.SubscriptionItem
import io.github.submark.core.domain.ExpenseRates
import io.github.submark.feature.analytics.data.lifecycleNumbers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.math.BigDecimal
import java.time.LocalDate
import javax.inject.Inject

data class SubscriptionAnalyticsUiState(
    val loading: Boolean = true,
    val today: LocalDate = LocalDate.EPOCH,
    val unconvertedCount: Int = 0,
    val estimatedCount: Int = 0,
    val notFound: Boolean = false,
    val subscription: Subscription? = null,
    val isLifetime: Boolean = false,
    val lifecycle: LifecycleNumbers? = null,
    // Trial / paused
    val trialActive: Boolean = false,
    val trialEndDate: LocalDate? = null,
    val paused: Boolean = false,
    // Projected spending (subscription currency)
    val projectedCurrentCycle: BigDecimal? = null,
    val projectedWeekly: BigDecimal? = null,
    val projectedMonthly: BigDecimal? = null,
    val projectedQuarterly: BigDecimal? = null,
    val projectedSemiAnnual: BigDecimal? = null,
    val projectedAnnual: BigDecimal? = null,
    // Lifetime
    val daysOwned: Long = 0,
    val dailyHoldingCost: BigDecimal? = null,
)

@HiltViewModel
class SubscriptionAnalyticsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    subscriptions: SubscriptionRepository,
    payments: PaymentService,
    currencies: CurrencyRepository,
    time: TimeProvider,
) : ViewModel() {

    private val route = savedStateHandle.toRoute<SubscriptionAnalyticsRoute>()

    val uiState: StateFlow<SubscriptionAnalyticsUiState> = combine(
        subscriptions.observeItem(route.subscriptionId),
        payments.observeForSubscription(route.subscriptionId),
        time.todayFlow(),
        currencies.observeCurrencies(),
    ) { item, records, today, _ ->
        val sub = item?.subscription ?: return@combine SubscriptionAnalyticsUiState(loading = false, notFound = true)
        val rates = ExpenseRates.load(records, sub.currencyCode, currencies::historicalConverter)
        val points = paymentPoints(records, rates)
        val missing = points.count { it.amount == null } + if (item.ownPrice == null) 1 else 0
        val estimated = records.count { it.isExpense && rates.estimated(it) }

        if (sub.kind == SubscriptionKind.LIFETIME) {
            val daysOwned = (today.toEpochDay() - sub.startDate.toEpochDay()).coerceAtLeast(1)
            SubscriptionAnalyticsUiState(
                loading = false,
                subscription = sub,
                today = today,
                unconvertedCount = missing,
                estimatedCount = estimated,
                isLifetime = true,
                daysOwned = daysOwned,
                dailyHoldingCost = item.dailyHoldingCost(daysOwned),
            )
        } else {
            val cycle = BillingCalculator.cycleLength(sub)
            // A shared subscription costs the user only their share.
            val price = item.ownPrice
            val monthly = if (price == null) null else cycle?.let { CostCalculator.monthly(price, it) }
            val lifecycle = lifecycleNumbers(
                payments = points,
                startDate = sub.startDate,
                today = today,
                price = price,
                nextPaymentDate = sub.nextPaymentDate,
            )
            SubscriptionAnalyticsUiState(
                loading = false,
                subscription = sub,
                today = today,
                unconvertedCount = missing,
                estimatedCount = estimated,
                isLifetime = false,
                lifecycle = lifecycle,
                trialActive = sub.renewalType == RenewalType.TRIAL &&
                    BillingCalculator.trialEndDate(sub)?.let { it >= today } == true,
                trialEndDate = BillingCalculator.trialEndDate(sub),
                paused = sub.status == SubscriptionStatus.PAUSED,
                projectedCurrentCycle = price,
                projectedWeekly = if (price == null) null else cycle?.let { CostCalculator.weekly(price, it) },
                projectedMonthly = monthly,
                projectedQuarterly = monthly?.multiply(BigDecimal(3)),
                projectedSemiAnnual = monthly?.multiply(BigDecimal(6)),
                projectedAnnual = if (price == null) null else cycle?.let { CostCalculator.annualize(price, it) },
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SubscriptionAnalyticsUiState())
}

internal fun SubscriptionItem.dailyHoldingCost(daysOwned: Long): BigDecimal? =
    ownPrice?.let { CostCalculator.lifetimeDailyCost(it, daysOwned) }
