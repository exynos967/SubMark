package io.github.submark.feature.subscriptions.ui.common

import io.github.submark.core.data.service.PaymentService
import io.github.submark.core.data.settings.AppSettings
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.domain.CurrencyConverter
import io.github.submark.core.model.PaymentKind
import io.github.submark.core.model.PaymentRecord
import io.github.submark.core.model.isExpense
import java.math.BigDecimal
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

typealias Totals = Map<String, BigDecimal>

class PriceExtras(
    private val settings: AppSettings,
    private val converter: CurrencyConverter?,
    payments: List<PaymentRecord>,
) {
    val currency = settings.money.defaultCurrencyCode

    // Keep historical currencies separate: unavailable rates must never imply zero spend.
    private val purchases = if (!settings.list.showIapTotalPrice) emptyMap() else payments
        .filter { it.kind == PaymentKind.IN_APP_PURCHASE && it.isExpense }
        .groupBy { it.subscriptionId }
        .mapValues { (_, rows) -> rows.groupingBy { it.currencyCode }.fold(BigDecimal.ZERO) { sum, row -> sum + row.amount } }

    fun converted(amount: BigDecimal?, from: String): BigDecimal? {
        if (!settings.money.showCurrencyConversion || from == currency || amount == null) return null
        return converter?.convert(amount, from, currency)
    }

    fun iap(id: String): Totals = purchases[id].orEmpty()

    fun summary(ids: Set<String>): Totals = ids.flatMap { iap(it).entries }
        .groupingBy { it.key }.fold(BigDecimal.ZERO) { sum, entry -> sum + entry.value }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun PaymentService.purchases(settings: SettingsRepository) =
    settings.settings.map { it.list.showIapTotalPrice }.distinctUntilChanged().flatMapLatest { enabled ->
        if (enabled) observeAll().map { rows -> rows.filter { it.kind == PaymentKind.IN_APP_PURCHASE } }
        else flowOf(emptyList())
    }
