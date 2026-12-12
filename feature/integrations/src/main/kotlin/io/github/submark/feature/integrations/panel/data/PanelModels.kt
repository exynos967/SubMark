package io.github.submark.feature.integrations.panel.data

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import io.github.submark.core.domain.CurrencyConverter
import io.github.submark.feature.integrations.panel.data.budget.NewApiClient

/** Fetch outcome class, used to map provider errors to localized UI text. */
enum class PanelErrorReason {
    /** 401/403 — bad key, token or credentials. */
    AUTH,
    /** 429 — rate limited. */
    RATE_LIMITED,
    /** 404 — bad base URL / subscription link. */
    NOT_FOUND,
    /** 5xx — remote server error. */
    SERVER_ERROR,
    TOO_LARGE,
    TIMEOUT,
    NETWORK,
    /** Response could not be parsed. */
    PARSE,
    /** Required form field missing (e.g. base URL). */
    MISSING_CONFIG,
    UNKNOWN,
}

class PanelFetchException(
    val reason: PanelErrorReason,
    message: String? = null,
    cause: Throwable? = null,
) : Exception(message ?: reason.name, cause)

/** Thrown when saving a budget config whose service type already has one (one per type). */
class DuplicateServiceTypeException(val serviceType: io.github.submark.core.model.ApiServiceType) : Exception("duplicate $serviceType")

/**
 * Normalized provider payload, persisted as JSON in `ApiBudgetConfig.snapshotJson`.
 * Amounts are decimal strings to keep BigDecimal precision through serialization.
 */
data class BudgetSnapshot(
    val serviceType: String,
    /** Balance info per currency (DeepSeek-style). */
    val balances: List<Balance> = emptyList(),
    /** Opaque notification scope, rotated with the provider identity, never derived from secrets. */
    val alertScope: String? = null,
    val usedQuota: Long? = null,
    val monthStartUsedQuota: Long? = null,
    val baselineMonth: String? = null,
    /** Provider amount, cumulative for New API and V-API. */
    val usedAmount: String? = null,
    /** Total quota/budget in the current period, in [currencyCode], when reported. */
    val limitAmount: String? = null,
    val currencyCode: String = "USD",
    /** Provider-reported daily spent, when available (Packy). */
    val dailySpentAmount: String? = null,
    val totalRequests: Long? = null,
    val totalTokens: Long? = null,
    /** Quota windows (Z.ai-style: 5-hour / weekly / web search). */
    val quotas: List<QuotaWindow> = emptyList(),
    /** Subscription/plan expiry, when reported. */
    val expiryAt: Instant? = null,
    val accessUntil: Instant? = null,
    val accessUnlimited: Boolean = false,
    /** Account meta for cards that show it (NewAPI role/status, z.ai plan name, user id). */
    val planName: String? = null,
    val userRole: String? = null,
    val userStatus: String? = null,
    val accountId: String? = null,
    val fetchedAt: Instant,
    /** DeepSeek: whether the account can still make API calls. */
    val isBalanceAvailable: Boolean = true,
) {
    data class Balance(
        val currencyCode: String,
        /** Total = granted + topped-up. */
        val total: String,
        val granted: String? = null,
        val toppedUp: String? = null,
    ) {
        val totalDecimal: BigDecimal get() = total.toBigDecimalOrNull() ?: BigDecimal.ZERO
    }

    data class QuotaWindow(
        /** Free-form label key: SESSION_5H, WEEKLY, WEB_SEARCH_MONTHLY (see QuotaKind). */
        val kind: String,
        val used: Long,
        val limit: Long,
        val percentageUsed: Int? = null,
        val resetAt: Instant? = null,
        /** True when this is a count quota (requests/searches), false for tokens. */
        val isCount: Boolean = false,
    )

    fun withBaseline(previous: BudgetSnapshot?, month: YearMonth): BudgetSnapshot {
        val sameAccount = previous?.takeIf { it.serviceType == serviceType && it.accountId == accountId }
        val scoped = copy(alertScope = sameAccount?.alertScope ?: io.github.submark.core.model.newId())
        if (serviceType != "NEWAPI" && serviceType != "VAPI") return scoped

        val prior = sameAccount?.takeIf { it.baselineMonth == month.toString() }
        val current = usedQuota
        if (current == null) {
            // A remaining-quota-only response is not a reset of the cumulative counter.
            if (prior?.usedQuota == null) return scoped
            return scoped.copy(
                usedQuota = prior.usedQuota, usedAmount = prior.usedAmount,
                baselineMonth = prior.baselineMonth, monthStartUsedQuota = prior.monthStartUsedQuota,
            )
        }
        val baseline = prior?.takeIf { it.usedQuota != null && current >= it.usedQuota }
            ?.monthStartUsedQuota?.takeIf { it in 0..current } ?: current
        return scoped.copy(monthStartUsedQuota = baseline, baselineMonth = month.toString())
    }

    fun monthlyUsage(month: YearMonth): BigDecimal? {
        if (serviceType != "NEWAPI" && serviceType != "VAPI") return usedDecimal
        val current = usedQuota ?: return null
        val baseline = monthStartUsedQuota ?: return null
        if (month.toString() != baselineMonth || baseline !in 0..current) return null
        return NewApiClient.unitsToUsd(current - baseline)
    }

    val usedDecimal: BigDecimal? get() = usedAmount?.toBigDecimalOrNull()
    val limitDecimal: BigDecimal? get() = limitAmount?.toBigDecimalOrNull()
}

enum class BudgetStatus { NORMAL, WARNING, OVER }

/** Usage math vs the user-configured budget (snapshot stays provider truth; budget is ours). */
data class BudgetComputation(
    val monthlyStatus: BudgetStatus,
    val dailyStatus: BudgetStatus,
    val usagePercent: Int?,
    val monthlyRemaining: BigDecimal?,
    val dailyRemaining: BigDecimal?,
    val monthlySpent: BigDecimal?,
    val missingRate: Boolean,
) {
    val status get() = maxOf(monthlyStatus, dailyStatus)

    fun alerts(id: String, date: LocalDate, threshold: Int, scope: String? = null): List<BudgetAlert> = buildList {
        fun addAlert(period: String, stamp: String, level: BudgetStatus) {
            if (level == BudgetStatus.NORMAL) return
            val key = "$id|$period|$stamp"
            val marker = if (scope == null) key else "$key|$scope"
            add(BudgetAlert(key, period == "DAILY", level, "$marker|WARNING|$threshold", "$marker|OVER"))
        }
        addAlert("DAILY", date.toString(), dailyStatus)
        addAlert("MONTHLY", YearMonth.from(date).toString(), monthlyStatus)
    }

    companion object {
        fun compute(
            snapshot: BudgetSnapshot?,
            monthlyBudget: BigDecimal?,
            dailyBudget: BigDecimal?,
            alertThresholdPercent: Int,
            currency: String = snapshot?.currencyCode ?: "USD",
            converter: CurrencyConverter = CurrencyConverter(emptyMap()),
            month: YearMonth = YearMonth.now(),
        ): BudgetComputation {
            val source = snapshot?.currencyCode ?: currency
            val monthly = snapshot?.monthlyUsage(month)
            val daily = snapshot?.dailySpentAmount?.toBigDecimalOrNull()
            val spent = monthly?.let { converter.convert(it, source, currency) }
            val today = daily?.let { converter.convert(it, source, currency) }
            fun percent(amount: BigDecimal?, budget: BigDecimal?): Int? {
                if (amount == null || budget == null || budget.signum() <= 0) return null
                return amount.multiply(BigDecimal(100)).divide(budget, 0, java.math.RoundingMode.HALF_UP)
                    .min(Int.MAX_VALUE.toBigDecimal()).toInt()
            }
            fun level(left: BigDecimal?, usage: Int?) = when {
                left != null && left.signum() <= 0 -> BudgetStatus.OVER
                usage != null && usage >= alertThresholdPercent -> BudgetStatus.WARNING
                else -> BudgetStatus.NORMAL
            }
            val monthlyLeft = spent?.let { monthlyBudget?.minus(it) }
            val dailyLeft = today?.let { dailyBudget?.minus(it) }
            val usage = percent(spent, monthlyBudget)
            return BudgetComputation(
                level(monthlyLeft, usage), level(dailyLeft, percent(today, dailyBudget)),
                usage, monthlyLeft, dailyLeft, spent,
                (monthly != null && spent == null) || (daily != null && today == null),
            )
        }
    }
}

data class BudgetAlert(
    val key: String,
    val daily: Boolean,
    val level: BudgetStatus,
    val warningKey: String,
    val overKey: String,
) {
    val marker get() = if (level == BudgetStatus.OVER) overKey else warningKey
    fun shouldPost(sent: (String) -> Boolean) = !sent(overKey) && (level == BudgetStatus.OVER || !sent(warningKey))
}

/** Normalized service panel snapshot, persisted as JSON in `ServiceConnection.snapshotJson`. */
sealed interface ServiceSnapshot

/** Parsed `subscription-userinfo` values + derived display numbers. */
data class ClashSnapshot(
    /** Has server-provided traffic stats; false = link valid but no stats. */
    val hasTrafficInfo: Boolean = true,
    val uploadBytes: Long = 0,
    val downloadBytes: Long = 0,
    /** null = no cap reported. */
    val totalBytes: Long? = null,
    /** null = no expiry reported. */
    val expireAt: Instant? = null,
    val fetchedAt: Instant,
) : ServiceSnapshot {
    val usedBytes: Long get() = uploadBytes + downloadBytes
    val remainingBytes: Long? get() = totalBytes?.let { (it - usedBytes).coerceAtLeast(0) }
    val usagePercent: Int? get() = totalBytes?.takeIf { it > 0 }?.let {
        ((usedBytes * 100) / it).toInt().coerceIn(0, 100)
    }
    val expired: Boolean get() = expireAt != null && expireAt <= fetchedAt
}

data class EmbySnapshot(
    val serverName: String? = null,
    val version: String? = null,
    val operatingSystem: String? = null,
    val userName: String? = null,
    val isAdmin: Boolean = false,
    val lastActiveAt: Instant? = null,
    val latencyMs: Long? = null,
    val reachable: Boolean = true,
    val fetchedAt: Instant,
) : ServiceSnapshot
