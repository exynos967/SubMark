package io.github.submark.feature.money

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.model.Wallet
import io.github.submark.core.model.WalletKind
import io.github.submark.core.model.WalletTxnType
import io.github.submark.feature.money.ui.wallet.WalletAmountState
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant

class WalletAmountTest {
    @Test fun exhaustedFundsOnlyBlockExpenses() {
        val empty = Wallet(name = "Cash", currencyCode = "USD", createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH)
        val maxed = empty.copy(kind = WalletKind.CREDIT, creditLimit = BigDecimal.TEN, balance = -BigDecimal.TEN)
        for (wallet in listOf(empty, maxed)) {
            val sheet = WalletAmountState(wallet, WalletTxnType.TOP_UP, "5")
            assertThat(sheet.balanceProblem).isNull()
            assertThat(sheet.copy(type = WalletTxnType.EXPENSE).balanceProblem).isNotNull()
        }
    }
}
