package io.github.submark.feature.integrations.panel

import com.google.common.truth.Truth.assertThat
import io.github.submark.feature.integrations.panel.data.BudgetComputation
import io.github.submark.feature.integrations.panel.data.BudgetSnapshot
import io.github.submark.feature.integrations.panel.data.BudgetStatus
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.YearMonth
import java.time.LocalDate
import io.github.submark.core.domain.CurrencyConverter
import io.github.submark.feature.integrations.panel.data.SnapshotCodec
import io.github.submark.feature.integrations.panel.ui.panel.RefreshGate

class BudgetStatusTest {

    private val now: Instant = Instant.ofEpochSecond(1_700_000_000)

    private fun snapshot(used: String?, dailySpent: String? = null) = BudgetSnapshot(
        serviceType = "TEST",
        usedAmount = used,
        dailySpentAmount = dailySpent,
        fetchedAt = now,
    )

    @Test fun cooldownExpiresButCannotAdmitAnInFlightItem() {
        val gate = RefreshGate().start("emby", 100)!!
        assertThat(gate.start("emby", 31_000)).isNull()
        val finished = gate.copy(active = emptySet())
        assertThat(finished.start("clash", 101)).isNotNull()
        assertThat(finished.remaining("emby", 30_099)).isEqualTo(1)
        assertThat(finished.start("emby", 30_099)).isNull()
        assertThat(finished.start("emby", 30_100)).isNotNull()
    }

    @Test fun convertsBeforeComparingAndNeverSubtractsWithoutRate() {
        val source = snapshot("10", "2")
        val converted = BudgetComputation.compute(
            source, BigDecimal("100"), BigDecimal.TEN, 70, "CNY",
            CurrencyConverter(mapOf("CNY" to BigDecimal("7"))),
        )
        assertThat(converted.monthlyRemaining).isEqualTo(BigDecimal("30"))
        assertThat(converted.usagePercent).isEqualTo(70)
        assertThat(converted.dailyRemaining).isEqualTo(BigDecimal("-4"))
        val missing = BudgetComputation.compute(source, BigDecimal("100"), BigDecimal.TEN, 70, "CNY")
        assertThat(missing.missingRate).isTrue()
        assertThat(missing.monthlyRemaining).isNull()
        assertThat(missing.dailyRemaining).isNull()
        assertThat(missing.status).isEqualTo(BudgetStatus.NORMAL)
    }

    @Test fun cumulativeQuotaUsesFirstObservationAndResetsAcrossMonthsAccountsAndRollbacks() {
        val month = YearMonth.of(2026, 12)
        val raw = snapshot("100").copy(serviceType = "NEWAPI", usedQuota = 50_000_000, accountId = "1")
        assertThat(raw.monthlyUsage(month)).isNull()
        val first = raw.withBaseline(null, month)
        val restored = SnapshotCodec.decodeBudget(SnapshotCodec.encodeBudget(first))!!
        assertThat(restored.monthlyUsage(month)!!.signum()).isEqualTo(0)
        val next = raw.copy(usedQuota = 51_000_000).withBaseline(restored, month)
        assertThat(next.monthlyUsage(month)!!.compareTo(BigDecimal("2"))).isEqualTo(0)
        assertThat(next.withBaseline(next, month.plusMonths(1)).monthStartUsedQuota).isEqualTo(51_000_000L)
        assertThat(next.copy(accountId = "2").withBaseline(first, month).monthStartUsedQuota).isEqualTo(51_000_000L)
        assertThat(raw.copy(usedQuota = 100).withBaseline(next, month).monthStartUsedQuota).isEqualTo(100L)
    }

    @Test fun dailyAndMonthlyAlertsDeduplicateIndependentlyAndAllowEscalation() {
        val date = LocalDate.of(2026, 12, 10)
        val computation = BudgetComputation.compute(snapshot("9", "12"), BigDecimal.TEN, BigDecimal.TEN, 90)
        val alerts = computation.alerts("a", date, 90)
        assertThat(alerts.map { it.key }).containsExactly("a|DAILY|2026-12-10", "a|MONTHLY|2026-12")
        val sent = alerts.map { it.marker }.toSet()
        assertThat(alerts.filter { it.shouldPost(sent::contains) }).isEmpty()
        val next = computation.alerts("a", date.plusDays(1), 90).filter { it.shouldPost(sent::contains) }
        assertThat(next.single().daily).isTrue()
        val over = computation.copy(monthlyStatus = BudgetStatus.OVER).alerts("a", date, 90)
        assertThat(over.filter { it.shouldPost(sent::contains) }.single().daily).isFalse()
    }

    @Test
    fun normalBelowThreshold() {
        val result = BudgetComputation.compute(snapshot("70"), BigDecimal("100"), null, 90)
        assertThat(result.status).isEqualTo(BudgetStatus.NORMAL)
        assertThat(result.usagePercent).isEqualTo(70)
        assertThat(result.monthlyRemaining!!.compareTo(BigDecimal("30"))).isEqualTo(0)
    }

    @Test
    fun warningAtExactThreshold() {
        val result = BudgetComputation.compute(snapshot("90"), BigDecimal("100"), null, 90)
        assertThat(result.status).isEqualTo(BudgetStatus.WARNING)
        assertThat(result.usagePercent).isEqualTo(90)
    }

    @Test
    fun overWhenRemainingNegative() {
        val result = BudgetComputation.compute(snapshot("120"), BigDecimal("100"), null, 95)
        assertThat(result.status).isEqualTo(BudgetStatus.OVER)
        assertThat(result.monthlyRemaining!!.signum()).isEqualTo(-1)
    }

    @Test
    fun overExactlyAtZeroRemaining() {
        val result = BudgetComputation.compute(snapshot("100"), BigDecimal("100"), null, 95)
        assertThat(result.status).isEqualTo(BudgetStatus.OVER)
    }

    @Test
    fun dailyBudgetOverTriggersOverStatus() {
        val result = BudgetComputation.compute(snapshot("10", dailySpent = "6"), BigDecimal("100"), BigDecimal("5"), 90)
        assertThat(result.status).isEqualTo(BudgetStatus.OVER)
        assertThat(result.dailyRemaining!!.signum()).isEqualTo(-1)
    }

    @Test
    fun noBudgetNoSnapshot_noPercentNormalStatus() {
        val result = BudgetComputation.compute(null, null, null, 90)
        assertThat(result.status).isEqualTo(BudgetStatus.NORMAL)
        assertThat(result.usagePercent).isNull()
        assertThat(result.monthlyRemaining).isNull()
        assertThat(result.dailyRemaining).isNull()
    }

    @Test
    fun percentageRoundsHalfUp() {
        val result = BudgetComputation.compute(snapshot("1"), BigDecimal("3"), null, 50)
        // 1/3*100 = 33.33 -> 33
        assertThat(result.usagePercent).isEqualTo(33)
    }

    @Test
    fun percentRoundingBoundary() {
        // 89.5% at threshold 90 should round to 90 -> warning
        val result = BudgetComputation.compute(snapshot("179"), BigDecimal("200"), null, 90)
        assertThat(result.usagePercent).isEqualTo(90)
        assertThat(result.status).isEqualTo(BudgetStatus.WARNING)
    }
}
