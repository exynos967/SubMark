package io.github.submark.feature.overview

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.repository.SubscriptionItem
import io.github.submark.core.domain.CurrencyConverter
import io.github.submark.core.domain.convertedTotal
import io.github.submark.core.model.SystemPaymentMethods
import io.github.submark.core.ui.R
import io.github.submark.feature.overview.ui.search.matchesMetadata
import io.github.submark.feature.overview.ui.search.searchNames
import io.github.submark.core.model.Category
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SystemCategory
import io.github.submark.core.model.Tag
import io.github.submark.feature.overview.ui.overview.lifetimeAmount
import io.github.submark.feature.overview.ui.search.matchesSearch
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

class OverviewLogicTest {
    private val sub = Subscription(
        id = "s", name = "Player", kind = SubscriptionKind.LIFETIME, price = BigDecimal("100"),
        currencyCode = "USD", categoryId = "music", paymentMethodId = "p", isShared = true,
        startDate = LocalDate.ofEpochDay(0), createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )

    @Test fun sharedPurchaseUsesOnlyOwnShareIncludingFreeAndUnknownShares() {
        val currency = CurrencyConverter(mapOf("CNY" to BigDecimal("7")))
        fun amount(share: BigDecimal?) = lifetimeAmount(sub, mapOf("s" to share), currency, "CNY")
        assertThat(amount(BigDecimal.TEN)).isEqualTo(BigDecimal("70"))
        assertThat(amount(BigDecimal.ZERO)).isEqualTo(BigDecimal.ZERO)
        assertThat(amount(null)).isNull()
        assertThat(lifetimeAmount(sub.copy(isShared = false), emptyMap(), currency, "CNY")).isEqualTo(BigDecimal("700"))
    }

    @Test fun lifetimeTotalsDistinguishUnknownFreeAndPartiallyConvertedShares() {
        val currency = CurrencyConverter(emptyMap())
        fun total(vararg shares: BigDecimal?) = convertedTotal(shares.map {
            lifetimeAmount(sub, mapOf(sub.id to it), currency, "USD")
        })
        assertThat(total(null, null).amount).isNull()
        assertThat(total(BigDecimal.ZERO).amount).isEqualTo(BigDecimal.ZERO)
        assertThat(total(null, BigDecimal.TEN).amount).isEqualTo(BigDecimal.TEN)
        assertThat(total(null, BigDecimal.TEN).missing).isEqualTo(1)
    }

    @Test fun presetMethodSearchMatchesLocalizedAndStoredNamesForSubscriptionsAndPayments() {
        val names = mapOf(
            R.string.ui_pm_alipay to "支付宝",
            R.string.ui_pm_wechat_pay to "微信支付",
            R.string.ui_pm_bank_card to "银行卡",
        )
        val methods = SystemPaymentMethods.defaults.associate { method ->
            method.id to method.searchNames { names[it].orEmpty() }
        }
        for ((id, query) in listOf(
            SystemPaymentMethods.ALIPAY to "支付宝",
            SystemPaymentMethods.WECHAT_PAY to "微信支付",
            SystemPaymentMethods.BANK_CARD to "银行卡",
        )) {
            val item = SubscriptionItem(sub.copy(paymentMethodId = id), null, emptyList(), emptyList())
            assertThat(item.matchesSearch(query, methods) { null }).isTrue()
            assertThat(item.matchesMetadata(query, methods) { null }).isTrue()
            assertThat(item.matchesSearch(SystemPaymentMethods.defaults.single { it.id == id }.name, methods) { null }).isTrue()
        }
    }

    @Test fun searchMatchesPresetTranslationTagAndLinkedMethodOnly() {
        val category = Category(id = "music", systemKey = SystemCategory.MUSIC, iconValue = "m", colorHex = "#000000")
        val item = SubscriptionItem(sub, category, listOf(Tag(name = "家庭", createdAt = Instant.EPOCH)), emptyList())
        fun matches(query: String) = item.matchesSearch(query, mapOf("p" to listOf("Visa"), "other" to listOf("现金"))) {
            if (it.systemKey == SystemCategory.MUSIC) "音乐" else null
        }
        assertThat(matches("音乐")).isTrue()
        assertThat(matches("music")).isTrue()
        assertThat(matches("家庭")).isTrue()
        assertThat(matches("visa")).isTrue()
        assertThat(matches("现金")).isFalse()
    }
}
