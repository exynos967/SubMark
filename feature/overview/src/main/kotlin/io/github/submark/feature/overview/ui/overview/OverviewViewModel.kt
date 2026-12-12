package io.github.submark.feature.overview.ui.overview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.submark.core.data.currency.CurrencyRepository
import io.github.submark.core.data.repository.SubscriptionRepository
import io.github.submark.core.data.service.PaymentService
import io.github.submark.core.data.service.WalletService
import io.github.submark.core.data.service.SharedService
import io.github.submark.core.data.service.SubscriptionService
import io.github.submark.core.data.settings.ComponentSetting
import io.github.submark.core.data.settings.ModernOverviewComponent
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.data.settings.SummaryPeriod
import io.github.submark.core.data.settings.SpendingMode
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.domain.ExpenseRates
import io.github.submark.core.domain.ConvertedTotal
import io.github.submark.core.domain.convertedTotal
import io.github.submark.core.domain.CurrencyConverter
import io.github.submark.core.model.isExpense
import io.github.submark.core.model.Currency
import io.github.submark.core.model.PaymentRecord
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import io.github.submark.core.ui.util.SnackbarMessage
import io.github.submark.feature.overview.R
import io.github.submark.feature.overview.data.PriceMonitorReader
import io.github.submark.core.domain.PaymentOccurrence
import io.github.submark.core.domain.PaymentProjection
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import javax.inject.Inject

/** Section visibility + order driven by settings. */
data class OverviewUiState(
    val loading: Boolean = true,
    val period: SummaryPeriod = SummaryPeriod.MONTH,
    val spendingMode: SpendingMode = SpendingMode.SUBSCRIPTIONS,

    // ---- Settings-driven component lists ----
    val modernComponents: List<ComponentSetting<ModernOverviewComponent>> = emptyList(),

    // ---- Currency ----
    val defaultCurrencyCode: String = "USD",
    val currencySymbols: Map<String, String> = emptyMap(),
    val hideDecimalPlaces: Boolean = false,

    // ---- Shared math ----
    val paidThisPeriod: BigDecimal = BigDecimal.ZERO,
    val scheduledThisPeriod: BigDecimal = BigDecimal.ZERO,
    val today: LocalDate = LocalDate.ofEpochDay(0),
    val unconvertedCount: Int = 0,
    val estimatedCount: Int = 0,
    val projectionRateMissing: Boolean = false,
    val periodProjectedTotal: BigDecimal = BigDecimal.ZERO,
    val lifetimeTotal: ConvertedTotal = ConvertedTotal(),

    // ---- Counts ----
    val subscriptionCount: Int = 0,
    val purchaseCount: Int = 0,

    // ---- Coming up ----
    val comingUp: List<PaymentOccurrence> = emptyList(),

    // ---- Recent payments ----
    val recentPayments: List<PaymentOccurrence> = emptyList(),

    // ---- Wallets ----
    val wallets: List<io.github.submark.core.model.Wallet> = emptyList(),

    // ---- Price monitor summary ----
    val wishlistPriceStatus: WishlistPriceState = WishlistPriceState.EMPTY,

    // ---- Mark-paid dialog ----
    val markTarget: MarkTarget? = null,

    // ---- Subscriptions for icon rendering ----
    val subscriptionById: Map<String, Subscription> = emptyMap(),

    /** Days since the first subscription was created (for the "Added N days" hero text). */
    val addedDays: Long = 0,

    /** Count of active recurring subscriptions (for the "Subscriptions: N" hero). */
    val activeCount: Int = 0,

    /** Overview budget fields; null = no budget set. */
    val annualBudget: BigDecimal? = null,
    val budgetRateMissing: Boolean = false,
    val annualSpentYtd: ConvertedTotal = ConvertedTotal(),
)

data class MarkTarget(
    val subscriptionId: String,
    val name: String,
    val amount: BigDecimal?,
    val currencyCode: String,
    val dueDate: LocalDate,
)

sealed interface WishlistPriceState {
    data object EMPTY : WishlistPriceState
    data class Count(val count: Int) : WishlistPriceState
}

@HiltViewModel
class OverviewViewModel @Inject constructor(
    private val subscriptions: SubscriptionRepository,
    private val payments: PaymentService,
    private val shared: SharedService,
    private val subscriptionService: SubscriptionService,
    private val settings: SettingsRepository,
    private val currencies: CurrencyRepository,
    private val walletService: WalletService,
    private val priceMonitors: PriceMonitorReader,
    private val time: TimeProvider,
) : ViewModel() {

    private val markTargetFlow = MutableStateFlow<MarkTarget?>(null)
    @Volatile private var latestUserShares: Map<String, BigDecimal?> = emptyMap()
    private val snackbarChannel = Channel<SnackbarMessage>(Channel.BUFFERED)
    val snackbars: Flow<SnackbarMessage> = snackbarChannel.receiveAsFlow()

    private data class Env(
        val settings: io.github.submark.core.data.settings.AppSettings,
        val today: LocalDate,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<OverviewUiState> = combine(
        settings.settings,
        time.todayFlow(),
    ) { s, today -> Env(s, today) }
        .flatMapLatest { env ->
            val (periodStart, periodEnd) = periodRange(env.settings.overview.period, env.today)
            val paymentFrom = minOf(periodStart.minusMonths(3), LocalDate.of(env.today.year, 1, 1))
            combine(
                subscriptions.observeAll(),
                currencies.observeRatedPayments(
                    payments.observeBetween(paymentFrom, PaymentProjection.windowEnd(periodEnd, env.today)),
                    env.settings.money.defaultCurrencyCode, env.today, viewModelScope,
                ),
                currencies.observeCurrencies(),
                currencies.observeConverter(),
                walletService.observeWallets(),
                priceMonitors.observeSummary(),
                shared.observeUserShares(),
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val subs = values[0] as List<Subscription>
                val rated = values[1] as CurrencyRepository.RatedPayments
                @Suppress("UNCHECKED_CAST")
                val curList = values[2] as List<Currency>
                @Suppress("UNCHECKED_CAST")
                val converter = values[3] as CurrencyConverter
                @Suppress("UNCHECKED_CAST")
                val wallets = values[4] as List<io.github.submark.core.model.Wallet>
                @Suppress("UNCHECKED_CAST")
                val priceSummary = values[5] as io.github.submark.feature.overview.data.PriceMonitorSummary
                @Suppress("UNCHECKED_CAST")
                val userShares = values[6] as Map<String, BigDecimal?>
                latestUserShares = userShares
                buildState(env, subs, rated.records, rated.rates, curList, converter, wallets, priceSummary, userShares)
            }
        }
        .combine(markTargetFlow) { state, mark -> state.copy(markTarget = mark) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OverviewUiState())

    private fun buildState(
        env: Env,
        subs: List<Subscription>,
        payList: List<PaymentRecord>,
        rates: ExpenseRates,
        curList: List<Currency>,
        converter: CurrencyConverter,
        wallets: List<io.github.submark.core.model.Wallet> = emptyList(),
        priceSummary: io.github.submark.feature.overview.data.PriceMonitorSummary? = null,
        userShares: Map<String, BigDecimal?> = emptyMap(),
    ): OverviewUiState {
        val s = env.settings
        val today = env.today
        val includeChildren = s.subscriptions.showChildSubscriptions
        val visible = subs.filter { includeChildren || it.parentId == null }
        val defaultCode = s.money.defaultCurrencyCode

        val (periodStart, periodEnd) = periodRange(s.overview.period, today)

        // Hidden bundle children still cost money, so the
        // projection covers them and only the lists below drop them.
        val projection = PaymentProjection.project(
            subs = subs,
            payments = payList,
            from = periodStart.minusMonths(3),
            to = PaymentProjection.windowEnd(periodEnd, today),
            today = today,
            defaultCode = defaultCode,
            converter = converter,
            paidAmount = rates::amount,
            userShares = userShares,
            includeChildren = true,
        )
        fun shown(occ: PaymentOccurrence) = includeChildren || occ.subscription.parentId == null

        // The projection reaches back three months for recent history; totals cover the period's recurring
        // payments only, the same scope as the subscriptions list and analytics.
        val periodTotals = projection.between(periodStart, periodEnd) { it.subscription.kind == SubscriptionKind.REGULAR }
        val paidThisPeriod = periodTotals.paid
        val scheduledThisPeriod = periodTotals.scheduled
        val comingUp = PaymentProjection.comingUp(projection, today).filter(::shown)
        // Each spending mode lists only its own kind: recurring payments vs one-off lifetime purchases.
        val lifetimeMode = s.overview.mode == SpendingMode.LIFETIME
        val recentPayments = PaymentProjection.recentPaid(projection, today)
            .filter { shown(it) && (it.subscription.kind == SubscriptionKind.LIFETIME) == lifetimeMode }
            .take(5)

        val subById = visible.associateBy { it.id }

        // Wallet balances
        val walletBalances: List<io.github.submark.core.model.Wallet> = wallets

        // Annual budget usage (paid in the current calendar year, default currency).
        val yearStart = LocalDate.of(today.year, 1, 1)
        val annualBudget = s.money.budgetInDefault(converter)
        val annualSpentYtd = rates.yearToDate(payList, today)
        val lifetimeTotal = convertedTotal(visible.filter { it.kind == SubscriptionKind.LIFETIME }.map { sub ->
            lifetimeAmount(sub, userShares, converter, defaultCode)
        })
        // Count each expense once even when it appears in the budget and recent payments.
        val recurringIds = subs.filter { it.kind == SubscriptionKind.REGULAR }.mapTo(mutableSetOf()) { it.id }
        val recentIds = recentPayments.mapNotNull { it.payment?.id }.toSet()
        val relevant = payList.filter { p ->
            p.isExpense && ((annualBudget != null && p.paymentDate in yearStart..today) ||
                (!lifetimeMode && p.paymentDate in periodStart..periodEnd && p.subscriptionId in recurringIds) ||
                p.id in recentIds)
        }
        val missingDues = if (lifetimeMode) 0 else projection.byDate.values.sumOf { rows ->
            rows.count {
                it.scheduled && it.amount == null &&
                    (it.date in periodStart..periodEnd || (shown(it) && it.date <= today.plusDays(7)))
            }
        }

        // Counts
        val subCount = visible.count { it.kind == SubscriptionKind.REGULAR }
        val purchaseCount = visible.count { it.kind == SubscriptionKind.LIFETIME }
        val activeCount = visible.count {
            it.status == SubscriptionStatus.ACTIVE &&
                it.kind == SubscriptionKind.REGULAR
        }
        val firstCreated = visible.minByOrNull { it.createdAt }?.createdAt
        val addedDays = if (firstCreated != null) {
            ChronoUnit.DAYS.between(firstCreated.atZone(time.zone()).toLocalDate(), today)
        } else 0L

        return OverviewUiState(
            loading = false,
            period = s.overview.period,
            spendingMode = s.overview.mode,
            modernComponents = s.overview.modernComponents,
            defaultCurrencyCode = defaultCode,
            currencySymbols = curList.associate { it.code to it.symbol },
            hideDecimalPlaces = s.money.hideDecimalPlaces,
            paidThisPeriod = paidThisPeriod,
            scheduledThisPeriod = scheduledThisPeriod,
            projectionRateMissing = projection.byDate.any { (date, rows) ->
                date in periodStart..periodEnd && rows.any { it.subscription.kind == SubscriptionKind.REGULAR && it.amount == null }
            },
            periodProjectedTotal = paidThisPeriod + scheduledThisPeriod,
            lifetimeTotal = lifetimeTotal,
            today = today,
            unconvertedCount = relevant.count { rates.amount(it) == null } + missingDues +
                (if (lifetimeMode) lifetimeTotal.missing else 0),
            estimatedCount = relevant.count(rates::estimated),
            subscriptionCount = subCount,
            purchaseCount = purchaseCount,
            comingUp = comingUp,
            recentPayments = recentPayments,
            wallets = walletBalances,
            wishlistPriceStatus = when {
                priceSummary == null || priceSummary.monitorCount == 0 -> WishlistPriceState.EMPTY
                else -> WishlistPriceState.Count(priceSummary.monitorCount)
            },
            subscriptionById = subById,
            addedDays = addedDays,
            activeCount = activeCount,
            annualBudget = annualBudget,
            budgetRateMissing = s.money.annualBudget != null && annualBudget == null,
            annualSpentYtd = annualSpentYtd,
        )
    }

    fun setPeriod(period: SummaryPeriod) {
        viewModelScope.launch {
            settings.update { it.copy(overview = it.overview.copy(period = period)) }
        }
    }

    fun setSpendingMode(mode: SpendingMode) {
        viewModelScope.launch {
            settings.update { it.copy(overview = it.overview.copy(mode = mode)) }
        }
    }

    fun requestMarkPaid(occurrence: PaymentOccurrence) {
        if (!occurrence.canMarkPaid) return
        val sub = occurrence.subscription
        markTargetFlow.value = MarkTarget(
            subscriptionId = sub.id,
            name = sub.name,
            amount = latestUserShares.getOrDefault(sub.id, sub.price.takeUnless { sub.isShared }),
            currencyCode = sub.currencyCode,
            dueDate = occurrence.date,
        )
    }

    fun confirmMarkPaid(timing: io.github.submark.core.model.MarkTiming) {
        val target = markTargetFlow.value ?: return
        markTargetFlow.value = null
        viewModelScope.launch {
            val result = subscriptionService.markPaid(
                id = target.subscriptionId,
                expectedDueDate = target.dueDate,
                newCycle = timing == io.github.submark.core.model.MarkTiming.EARLY_NEW_CYCLE ||
                    timing == io.github.submark.core.model.MarkTiming.OVERDUE_NEW_CYCLE,
            )
            when (result) {
                is io.github.submark.core.data.result.DataResult.Success -> snackbarChannel.send(
                    SnackbarMessage(io.github.submark.core.ui.format.UiText.res(R.string.overview_mark_paid_success, target.name)),
                )
                is io.github.submark.core.data.result.DataResult.Failure ->
                    snackbarChannel.send(SnackbarMessage(result.error.toOverviewUiText()))
            }
        }
    }

    fun dismissMarkPaid() {
        markTargetFlow.value = null
    }

    fun pauseSubscription(subscriptionId: String) {
        viewModelScope.launch {
            val result = subscriptionService.pause(subscriptionId)
            if (result is io.github.submark.core.data.result.DataResult.Success) {
                snackbarChannel.send(
                    SnackbarMessage(io.github.submark.core.ui.format.UiText.res(R.string.overview_paused_success)),
                )
            }
        }
    }
}

fun periodRange(period: SummaryPeriod, today: LocalDate): Pair<LocalDate, LocalDate> = when (period) {
    SummaryPeriod.MONTH -> YearMonth.from(today).let { it.atDay(1) to it.atEndOfMonth() }
    SummaryPeriod.QUARTER -> {
        val q = (today.monthValue - 1) / 3
        val start = LocalDate.of(today.year, q * 3 + 1, 1)
        start to start.plusMonths(3).minusDays(1)
    }
    SummaryPeriod.YEAR -> LocalDate.of(today.year, 1, 1) to LocalDate.of(today.year, 12, 31)
}

internal fun lifetimeAmount(
    sub: Subscription,
    shares: Map<String, BigDecimal?>,
    converter: CurrencyConverter,
    code: String,
): BigDecimal? {
    val ownPrice = shares.getOrDefault(sub.id, sub.price.takeUnless { sub.isShared }) ?: return null
    return converter.convert(ownPrice, sub.currencyCode, code)
}

// Extension for OverviewError resolution (shared with search screen)
@get:androidx.annotation.StringRes
private val io.github.submark.core.data.result.InvalidReason.messageRes: Int
    get() = when (this) {
        io.github.submark.core.data.result.InvalidReason.NOT_MARKABLE -> R.string.overview_invalid_not_markable
        io.github.submark.core.data.result.InvalidReason.BLANK_NAME -> R.string.overview_invalid_blank_name
        else -> R.string.overview_invalid_generic
    }

fun io.github.submark.core.data.result.DataError.toOverviewUiText(): io.github.submark.core.ui.format.UiText = when (this) {
    io.github.submark.core.data.result.DataError.NotFound ->
        io.github.submark.core.ui.format.UiText.res(R.string.overview_error_not_found)
    is io.github.submark.core.data.result.DataError.Invalid ->
        io.github.submark.core.ui.format.UiText.res(reason.messageRes)
    is io.github.submark.core.data.result.DataError.InUse ->
        io.github.submark.core.ui.format.UiText.res(R.string.overview_error_in_use)
    is io.github.submark.core.data.result.DataError.DuplicateAppStoreId ->
        io.github.submark.core.ui.format.UiText.res(R.string.overview_error_duplicate_app)
    is io.github.submark.core.data.result.DataError.InsufficientFunds ->
        io.github.submark.core.ui.format.UiText.res(R.string.overview_error_insufficient_funds)
    is io.github.submark.core.data.result.DataError.RateUnavailable ->
        io.github.submark.core.ui.format.UiText.res(R.string.overview_error_rate_unavailable, currencyCode)
    is io.github.submark.core.data.result.DataError.UnsupportedCurrency ->
        io.github.submark.core.ui.format.UiText.res(R.string.overview_error_unsupported_currency, currencyCode)
    io.github.submark.core.data.result.DataError.Stale ->
        io.github.submark.core.ui.format.UiText.res(R.string.overview_error_stale)
    is io.github.submark.core.data.result.DataError.Storage -> io.github.submark.core.ui.format.UiText.res(io.github.submark.core.ui.R.string.ui_error_title)
    is io.github.submark.core.data.result.DataError.Network ->
        io.github.submark.core.ui.format.UiText.res(R.string.overview_error_network)
}
