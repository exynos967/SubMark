package io.github.submark.feature.subscriptions.ui.common

import org.junit.Test
import org.junit.Assert.*
import io.github.submark.core.data.settings.*
import io.github.submark.core.domain.CurrencyConverter
import io.github.submark.core.model.*
import java.time.Instant
import java.time.LocalDate

class PriceExtrasTest {
    private val converter = CurrencyConverter(mapOf("CNY" to 7.toBigDecimal()))
    private val settings = AppSettings(list = ListSettings(showIapTotalPrice = true))

    @Test fun conversionIsOptionalAndUnknownRatesStayUnknown() {
        val extras = PriceExtras(settings, converter, emptyList())
        assertEquals(2.toBigDecimal(), extras.converted(14.toBigDecimal(), "CNY"))
        assertNull(extras.converted(14.toBigDecimal(), "USD"))
        assertNull(extras.converted(14.toBigDecimal(), "EUR"))
        val off = settings.copy(money = MoneySettings(showCurrencyConversion = false))
        assertNull(PriceExtras(off, converter, emptyList()).converted(14.toBigDecimal(), "CNY"))
    }

    @Test fun annualEstimateRespectsConversionSwitchAndUsesThePersonalShare() {
        val sub = Subscription(name = "Shared", price = 140.toBigDecimal(), currencyCode = "CNY",
            billingCycle = BillingCycle.MONTHLY, categoryId = "c", startDate = LocalDate.ofEpochDay(0),
            createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH)
        val annual = io.github.submark.core.domain.CostCalculator.annualOf(sub, 14.toBigDecimal())
        val visible = PriceExtras(settings, converter, emptyList())
        assertEquals(0, requireNotNull(visible.converted(annual, sub.currencyCode)).compareTo(24.toBigDecimal()))
        val off = settings.copy(money = MoneySettings(showCurrencyConversion = false))
        assertNull(PriceExtras(off, converter, emptyList()).converted(annual, sub.currencyCode))
    }

    @Test fun purchasesIncludePriorYearsButNoFailuresOrBundleCopies() {
        val row = PaymentRecord(subscriptionId = "a", amount = 5.toBigDecimal(), currencyCode = "USD",
            paymentDate = LocalDate.of(2020, 1, 1), kind = PaymentKind.IN_APP_PURCHASE,
            createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH)
        val payments = listOf(row, row.copy(status = PaymentStatus.FAILED), row.copy(status = PaymentStatus.PENDING),
            row.copy(source = PaymentSource.BUNDLE_SYNC), row.copy(kind = PaymentKind.REGULAR),
            row.copy(currencyCode = "CNY"), row.copy(subscriptionId = "b"))
        val extras = PriceExtras(settings, converter, payments)
        assertEquals(mapOf("USD" to row.amount, "CNY" to row.amount), extras.iap("a"))
        assertEquals(10.toBigDecimal(), extras.summary(setOf("a", "b"))["USD"])
        assertTrue(PriceExtras(AppSettings(), converter, payments).iap("a").isEmpty())
    }

    @Test fun sharedSubscriptionsRemainManageable() {
        val minimal = AddFormSettings.MINIMAL
        assertTrue(minimal.showSharing(true))
        assertFalse(minimal.showSharing(false))
        assertTrue(AddFormSettings.FULL.showSharing(false))
    }
}
