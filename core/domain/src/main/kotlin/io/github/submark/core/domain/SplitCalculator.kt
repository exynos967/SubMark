package io.github.submark.core.domain

import io.github.submark.core.model.MemberStatus
import io.github.submark.core.model.SharedConfig
import io.github.submark.core.model.SharedMember
import io.github.submark.core.model.SplitMode
import io.github.submark.core.model.Subscription
import java.math.BigDecimal
import java.math.RoundingMode

/** Per-member share of a shared subscription's per-cycle price. */
object SplitCalculator {
    private val HUNDRED = BigDecimal(100)
    private val RATIO_TOLERANCE = BigDecimal("0.5")

    /**
     * The user's (creator's) per-cycle share of [sub], in its currency; the full price when it is not shared or the
     * sharing setup is incomplete. Null means a fixed amount could not be converted.
     */
    fun userShare(
        sub: Subscription, config: SharedConfig?, members: List<SharedMember>, converter: CurrencyConverter,
        onMissingRate: (String) -> Unit = {},
    ): BigDecimal? {
        if (!sub.isShared || config == null) return sub.price
        val creator = members.firstOrNull { it.isCreator } ?: return sub.price
        var missing = false
        val normalized = normalizeFixed(members, config.splitMode, sub.currencyCode, converter) {
            missing = true
            onMissingRate(it)
        }
        if (missing) return null
        return shares(sub.price, config.splitMode, normalized)[creator.id] ?: sub.price
    }

    fun normalizeFixed(
        members: List<SharedMember>, mode: SplitMode, currency: String, converter: CurrencyConverter,
        onMissingRate: (String) -> Unit,
    ): List<SharedMember> {
        if (mode != SplitMode.FIXED_AMOUNT) return members
        return members.map { member ->
            val code = member.paymentCurrencyCode ?: return@map member
            val fixed = member.fixedAmount ?: return@map member
            if (member.status != MemberStatus.ACTIVE || code == currency || fixed.signum() == 0) return@map member
            val amount = converter.convert(fixed, code, currency)?.setScale(2, RoundingMode.HALF_UP)
            if (amount == null) onMissingRate(if (converter.rate(code) == null) code else currency)
            member.copy(fixedAmount = amount)
        }
    }

    /**
     * Shares keyed by member id. Inactive members get zero. EQUAL and RATIO round to [scale]
     * and put the rounding remainder on the creator (or first active member) so shares sum to [total].
     * FIXED_AMOUNT values are taken as-is (already in subscription currency).
     */
    fun shares(total: BigDecimal, mode: SplitMode, members: List<SharedMember>, scale: Int = 2): Map<String, BigDecimal> {
        val active = members.filter { it.status == MemberStatus.ACTIVE }
        val result = members.associate { it.id to BigDecimal.ZERO }.toMutableMap()
        if (active.isEmpty()) return result
        when (mode) {
            SplitMode.EQUAL -> {
                val each = total.divide(BigDecimal(active.size), scale, RoundingMode.DOWN)
                active.forEach { result[it.id] = each }
            }
            SplitMode.RATIO -> {
                val sum = ratioSum(active)
                val divisor = if (isRatioValid(active)) sum else HUNDRED
                active.forEach {
                    val ratio = (it.ratioPercent ?: BigDecimal.ZERO).max(BigDecimal.ZERO)
                    result[it.id] = total.multiply(ratio).divide(divisor, scale, RoundingMode.DOWN)
                }
            }
            SplitMode.FIXED_AMOUNT -> active.forEach { result[it.id] = it.fixedAmount ?: BigDecimal.ZERO }
            SplitMode.CREATOR_PAYS -> {
                val payer = active.firstOrNull { it.isCreator } ?: active.first()
                result[payer.id] = total
            }
        }
        if (mode == SplitMode.EQUAL || mode == SplitMode.RATIO) {
            val remainder = total.setScale(scale, RoundingMode.HALF_UP) - active.sumOf { result.getValue(it.id) }
            val payer = active.firstOrNull { it.isCreator } ?: active.first()
            if (mode == SplitMode.EQUAL || isRatioValid(active)) {
                result[payer.id] = result.getValue(payer.id) + remainder
            }
        }
        return result
    }

    fun ratioSum(members: List<SharedMember>): BigDecimal =
        members.filter { it.status == MemberStatus.ACTIVE }.sumOf { it.ratioPercent ?: BigDecimal.ZERO }

    fun isRatioValid(members: List<SharedMember>): Boolean =
        members.none { it.status == MemberStatus.ACTIVE && (it.ratioPercent?.signum() ?: 0) < 0 } &&
            ratioSum(members).subtract(HUNDRED).abs() <= RATIO_TOLERANCE

    /** Positive = members pay more than the price ("excess"), negative = remaining. */
    fun fixedAmountDifference(total: BigDecimal, members: List<SharedMember>): BigDecimal =
        members.filter { it.status == MemberStatus.ACTIVE }.sumOf { it.fixedAmount ?: BigDecimal.ZERO } - total

    /** Equal ratios for active members, rounded to 2 decimals, remainder on the creator (or first active). */
    fun equalRatios(members: List<SharedMember>): Map<String, BigDecimal> {
        val active = members.filter { it.status == MemberStatus.ACTIVE }
        if (active.isEmpty()) return emptyMap()
        val each = HUNDRED.divide(BigDecimal(active.size), 2, RoundingMode.DOWN)
        val map = active.associate { it.id to each }.toMutableMap()
        val payer = active.firstOrNull { it.isCreator } ?: active.first()
        map[payer.id] = each + (HUNDRED - each.multiply(BigDecimal(active.size)))
        return map
    }
}
