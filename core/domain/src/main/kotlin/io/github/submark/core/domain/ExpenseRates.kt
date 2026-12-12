package io.github.submark.core.domain

import io.github.submark.core.model.PaymentRecord
import io.github.submark.core.model.isExpense
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/** One historical lookup per distinct foreign payment date, shared by charts and budget. */
class ExpenseRates private constructor(
    private val code: String,
    private val rates: Map<LocalDate, CurrencyConverter>,
) {
    fun amount(record: PaymentRecord): BigDecimal? =
        if (record.currencyCode == code) record.amount
        else rates[record.paymentDate]?.convert(record.amount, record.currencyCode, code)

    fun estimated(record: PaymentRecord): Boolean =
        rates[record.paymentDate]?.usesFallback(record.currencyCode, code) == true && amount(record) != null

    fun yearToDate(records: List<PaymentRecord>, today: LocalDate): BigDecimal =
        records.asSequence().filter { it.isExpense && it.paymentDate in today.withDayOfYear(1)..today }
            .mapNotNull(::amount).fold(BigDecimal.ZERO, BigDecimal::add)

    companion object {
        suspend fun load(
            records: List<PaymentRecord>,
            code: String,
            historicalConverter: suspend (LocalDate) -> CurrencyConverter,
        ): ExpenseRates {
            val dates = records.filter { it.isExpense && it.currencyCode != code }.map { it.paymentDate }.distinct()
            return ExpenseRates(code, dates.associateWith { historicalConverter(it) })
        }
    }
}

data class BudgetUsage(val percent: BigDecimal, val progress: Float)

fun budgetUsage(spent: BigDecimal, budget: BigDecimal): BudgetUsage {
    require(budget.signum() > 0)
    val ratio = spent.max(BigDecimal.ZERO)
    return BudgetUsage(
        percent = ratio.movePointRight(2).divide(budget, 0, RoundingMode.HALF_UP),
        progress = ratio.min(budget).divide(budget, 8, RoundingMode.HALF_UP).toFloat(),
    )
}
