package io.github.submark.feature.analytics.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.submark.core.data.currency.CurrencyRepository
import io.github.submark.core.data.repository.CategoryRepository
import io.github.submark.core.data.repository.SubscriptionRepository
import io.github.submark.core.data.service.PaymentService
import io.github.submark.core.data.settings.AnalyticsComponent
import io.github.submark.core.data.settings.AppSettings
import io.github.submark.core.data.settings.ComponentSetting
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.data.settings.SpendingMode
import io.github.submark.core.data.settings.SummaryPeriod
import io.github.submark.core.data.settings.TrendPeriod
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.domain.ExpenseRates
import io.github.submark.core.model.Category
import io.github.submark.core.ui.format.UiText
import io.github.submark.core.ui.format.displayName
import io.github.submark.feature.analytics.R
import io.github.submark.core.model.PaymentRecord
import io.github.submark.core.model.isExpense
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import io.github.submark.feature.analytics.data.CategoryTotal
import io.github.submark.feature.analytics.data.HeatmapCell
import io.github.submark.feature.analytics.data.PaidAmount
import io.github.submark.feature.analytics.data.RadarMetrics
import io.github.submark.feature.analytics.data.TrendBucket
import io.github.submark.feature.analytics.data.categoryTotals
import io.github.submark.feature.analytics.data.foldTail
import io.github.submark.feature.analytics.data.heatmap
import io.github.submark.feature.analytics.data.heatmapStats
import io.github.submark.feature.analytics.data.yearHeatmapDays
import io.github.submark.feature.analytics.data.monthlyTrend
import io.github.submark.feature.analytics.data.radarMetrics
import io.github.submark.feature.analytics.data.trendStats
import io.github.submark.feature.analytics.data.yearlyTrend
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.inject.Inject

data class AnalyticsUiState(
    val loading: Boolean = true,
    /** Historical-rate preload progress 0..100 while warming the cache, null when done. */
    val rateProgress: Int? = null,
    val mode: SpendingMode = SpendingMode.SUBSCRIPTIONS,
    val components: List<ComponentSetting<AnalyticsComponent>> = emptyList(),
    val period: SummaryPeriod = SummaryPeriod.MONTH,
    val trendPeriod: TrendPeriod = TrendPeriod.MONTHLY,
    val defaultCurrencyCode: String = "USD",
    val currencySymbols: Map<String, String> = emptyMap(),
    val hideDecimalPlaces: Boolean = false,

    val unconvertedCount: Int = 0,
    val estimatedCount: Int = 0,
    val categoryExpanded: Boolean = false,
    /** Any successful payments at all in the current mode (drives the no-data state). */
    val hasAnyPayments: Boolean = false,

    // Financial overview
    val totalSpending: BigDecimal = BigDecimal.ZERO,
    val activeCount: Int = 0,
    val lifetimeCount: Int = 0,
    val dailyAverage: BigDecimal = BigDecimal.ZERO,
    val annualBudget: BigDecimal? = null,
    val budgetRateMissing: Boolean = false,
    val spentYearToDate: BigDecimal = BigDecimal.ZERO,

    // Trend
    val trendBuckets: List<TrendBucket> = emptyList(),
    val trendTotal: BigDecimal = BigDecimal.ZERO,
    val trendAverage: BigDecimal = BigDecimal.ZERO,
    val trendPeakIndex: Int? = null,

    // Heatmap
    val heatmapCells: List<HeatmapCell> = emptyList(),
    val heatmapTotal: Int = 0,
    val heatmapAverage: BigDecimal = BigDecimal.ZERO,
    val heatmapPeakIndex: Int? = null,

    // Category
    val categoryTotals: List<CategoryTotal> = emptyList(),
    val categoryNames: Map<String, UiText> = emptyMap(),
    /** Total number of distinct categories before top-7 folding. */
    val categoryShownCount: Int = 0,

    // Radar
    val radarAxes: List<UiText> = emptyList(),
    val radar: RadarMetrics? = null,
)

internal data class ModeSpending(
    val paid: List<PaidAmount>,
    val hasPayments: Boolean,
    val spentYearToDate: BigDecimal,
    val unconvertedCount: Int,
    val estimatedCount: Int,
)

internal fun spendingForMode(
    payments: List<PaymentRecord>,
    subs: Map<String, Subscription>,
    mode: SpendingMode,
    today: LocalDate,
    rates: ExpenseRates,
    hasBudget: Boolean,
): ModeSpending {
    val spentYtd = rates.yearToDate(payments, today)
    val kind = if (mode == SpendingMode.LIFETIME) SubscriptionKind.LIFETIME else SubscriptionKind.REGULAR
    fun belongsToMode(sub: Subscription?): Boolean = when {
        sub == null -> false
        sub.parentId != null -> belongsToMode(subs[sub.parentId])
        else -> sub.kind == kind
    }
    val paid = mutableListOf<PaidAmount>()
    var hasPayments = false
    var missing = 0
    var estimated = 0
    for (record in payments) {
        if (!record.isExpense) continue
        val sub = subs[record.subscriptionId]
        val inMode = belongsToMode(sub)
        if (!inMode && !(hasBudget && record.paymentDate in today.withDayOfYear(1)..today)) continue
        if (inMode) hasPayments = true
        val amount = rates.amount(record)
        if (amount == null) {
            missing++
            continue
        }
        if (rates.estimated(record)) estimated++
        if (inMode && sub != null) {
            val category = if (sub.kind == SubscriptionKind.LIFETIME) "lifetime" else sub.categoryId
            paid += PaidAmount(record.paymentDate, amount, category)
        }
    }
    return ModeSpending(paid, hasPayments, spentYtd, missing, estimated)
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class AnalyticsViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val subscriptions: SubscriptionRepository,
    private val payments: PaymentService,
    private val categories: CategoryRepository,
    private val currencies: CurrencyRepository,
    private val time: TimeProvider,
) : ViewModel() {

    private val modeFlow = MutableStateFlow<SpendingMode?>(null)
    private val categoryExpandedFlow = MutableStateFlow(false)
    private val rateProgressFlow = MutableStateFlow<Int?>(null)

    init {
        // Warm the historical-rate cache in the background so per-payment conversion hits cache.
        // Progress is surfaced as a percent in the header while it runs.
        viewModelScope.launch {
            rateProgressFlow.value = 0
            currencies.preloadRecent(days = 365 * 3) { done, total ->
                rateProgressFlow.value = if (total > 0) (done * 100 / total).coerceIn(0, 100) else null
            }
            rateProgressFlow.value = null
        }
    }

    private data class Loaded(
        val settings: AppSettings,
        val mode: SpendingMode,
        val today: LocalDate,
        val subs: List<Subscription>,
        val cats: List<Category>,
        val pays: List<PaymentRecord>,
        val curs: List<io.github.submark.core.model.Currency>,
        val categoryExpanded: Boolean,
    )

    private val baseState: Flow<AnalyticsUiState> =
        time.todayFlow().flatMapLatest { today ->
            combine(
                subscriptions.observeAll(),
                categories.observeAll(),
                payments.observeBetween(LocalDate.of(today.year - 2, 1, 1), today),
                currencies.observeCurrencies(),
                combine(settings.settings, modeFlow, categoryExpandedFlow) { s, m, expanded -> Triple(s, m, expanded) },
            ) { subs, cats, pays, curs, (s, modeOverride, expanded) ->
                Loaded(
                    settings = s,
                    mode = modeOverride ?: s.overview.mode,
                    today = today,
                    subs = subs,
                    cats = cats,
                    pays = pays,
                    curs = curs,
                    categoryExpanded = expanded,
                )
            }
        }.flatMapLatest { loaded -> flow { emit(buildState(loaded)) } }

    val uiState: StateFlow<AnalyticsUiState> = combine(baseState, rateProgressFlow) { state, progress ->
        state.copy(rateProgress = progress)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AnalyticsUiState())

    private suspend fun buildState(loaded: Loaded): AnalyticsUiState {
        val s = loaded.settings
        val mode = loaded.mode
        val today = loaded.today
        val components = if (mode == SpendingMode.SUBSCRIPTIONS) s.analytics.subscriptionComponents else s.analytics.lifetimeComponents
        val subsById = loaded.subs.associateBy { it.id }
        val defaultCode = s.money.defaultCurrencyCode
        val rates = ExpenseRates.load(loaded.pays, defaultCode, currencies::historicalConverter)
        val spending = spendingForMode(loaded.pays, subsById, mode, today, rates, s.money.annualBudget != null)
        val paid = spending.paid

        // Financial overview --------------------------------------------------
        val (periodStart, periodEnd) = periodRange(s.analytics.defaultPeriod, today)
        val inPeriod = paid.filter { it.date in periodStart..periodEnd }
        val totalSpending = inPeriod.fold(BigDecimal.ZERO) { a, b -> a + b.amount }
        val periodDays = ChronoUnit.DAYS.between(periodStart, minOf(periodEnd, today)) + 1
        val dailyAverage = if (periodDays > 0) {
            totalSpending.divide(BigDecimal(periodDays), java.math.MathContext.DECIMAL64)
        } else BigDecimal.ZERO

        val activeCount = loaded.subs.count {
            it.parentId == null && it.status == SubscriptionStatus.ACTIVE &&
                it.kind == SubscriptionKind.REGULAR
        }
        val lifetimeCount = loaded.subs.count { it.parentId == null && it.kind == SubscriptionKind.LIFETIME }

        // Trend ----------------------------------------------------------------
        val buckets = if (s.analytics.trendPeriod == TrendPeriod.MONTHLY) monthlyTrend(paid, today) else yearlyTrend(paid, today)
        val tStats = trendStats(buckets)

        // Heatmap ----------------------------------------------------------------
        val cells = heatmap(paid, today, yearHeatmapDays(today))
        val hStats = heatmapStats(cells)

        // Category ----------------------------------------------------------------
        val totals = categoryTotals(paid.filter { it.date in periodStart..periodEnd })
        val other = UiText.res(R.string.analytics_category_other)
        val names: Map<String, UiText> = buildMap {
            loaded.cats.forEach { c -> this[c.id] = c.displayName() }
            this["lifetime"] = UiText.res(R.string.analytics_mode_lifetime)
            this["other"] = other
            this["@other"] = other
        }
        val shown = if (loaded.categoryExpanded) totals else foldTail(totals, 7)

        // Radar over the same period, top 7 named categories ----------------------
        val radarTotals = totals.filter { it.categoryKey != "@other" && it.categoryKey != "other" }.take(7)
        val metrics = radarMetrics(radarTotals)

        val annualBudget = s.money.budgetInDefault(currencies.converter())
        return AnalyticsUiState(
            loading = false,
            rateProgress = null,
            mode = mode,
            components = components,
            period = s.analytics.defaultPeriod,
            trendPeriod = s.analytics.trendPeriod,
            defaultCurrencyCode = defaultCode,
            currencySymbols = loaded.curs.associate { it.code to it.symbol },
            hideDecimalPlaces = s.money.hideDecimalPlaces,
            hasAnyPayments = spending.hasPayments,
            unconvertedCount = spending.unconvertedCount,
            estimatedCount = spending.estimatedCount,
            categoryExpanded = loaded.categoryExpanded,
            totalSpending = totalSpending,
            activeCount = activeCount,
            lifetimeCount = lifetimeCount,
            dailyAverage = dailyAverage,
            annualBudget = annualBudget,
            budgetRateMissing = s.money.annualBudget != null && annualBudget == null,
            spentYearToDate = spending.spentYearToDate,
            trendBuckets = buckets,
            trendTotal = tStats.total,
            trendAverage = tStats.average,
            trendPeakIndex = tStats.peakIndex,
            heatmapCells = cells,
            heatmapTotal = hStats.total,
            heatmapAverage = hStats.averagePerDay,
            heatmapPeakIndex = hStats.peakIndex,
            categoryTotals = shown,
            categoryNames = names,
            categoryShownCount = totals.size,
            radarAxes = radarTotals.map { names[it.categoryKey] ?: UiText.raw(it.categoryKey) },
            radar = metrics,
        )
    }

    fun setMode(mode: SpendingMode) {
        modeFlow.value = mode
    }

    fun setCategoryExpanded(expanded: Boolean) {
        categoryExpandedFlow.value = expanded
    }

    fun setPeriod(period: SummaryPeriod) {
        viewModelScope.launch {
            settings.update { it.copy(analytics = it.analytics.copy(defaultPeriod = period)) }
        }
    }

    fun setTrendPeriod(period: TrendPeriod) {
        viewModelScope.launch {
            settings.update { it.copy(analytics = it.analytics.copy(trendPeriod = period)) }
        }
    }

    companion object {
        fun periodRange(period: SummaryPeriod, today: LocalDate): Pair<LocalDate, LocalDate> = when (period) {
            SummaryPeriod.MONTH -> today.withDayOfMonth(1) to today.withDayOfMonth(today.lengthOfMonth())
            SummaryPeriod.QUARTER -> {
                val firstMonth = today.month.firstMonthOfQuarter()
                val start = LocalDate.of(today.year, firstMonth, 1)
                start to start.plusMonths(3).minusDays(1)
            }
            SummaryPeriod.YEAR -> LocalDate.of(today.year, 1, 1) to LocalDate.of(today.year, 12, 31)
        }
    }
}
