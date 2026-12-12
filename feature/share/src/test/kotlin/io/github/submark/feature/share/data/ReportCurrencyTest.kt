package io.github.submark.feature.share.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.model.PaymentRecord
import io.github.submark.feature.share.ui.report.ReportPayment
import io.github.submark.feature.share.ui.report.detailAmount
import io.github.submark.feature.share.ui.report.reportMonth
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import org.junit.Test

class ReportCurrencyTest {
    @Test fun originalAmountKeepsCurrencyAndUnknownRatesInvalidateSubtotal() {
        val payment = PaymentRecord(subscriptionId = "sub", amount = BigDecimal.TEN, currencyCode = "USD",
            paymentDate = LocalDate.of(2026, 3, 10), createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH)
        val converted = ReportPayment(payment, BigDecimal("70"))
        val month = YearMonth.from(payment.paymentDate)
        assertThat(converted.detailAmount(Locale.US)).isEqualTo("USD 10.00")
        assertThat(reportMonth(month, listOf(converted)).subtotal).isEqualTo(BigDecimal("70"))
        val unknown = ReportPayment(payment.copy(currencyCode = "EUR"), null)
        assertThat(unknown.detailAmount(Locale.US)).isEqualTo("* EUR 10.00")
        assertThat(reportMonth(month, listOf(converted, unknown)).subtotal).isNull()
    }
}
