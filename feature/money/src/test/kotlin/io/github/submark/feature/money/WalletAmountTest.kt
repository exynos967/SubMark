package io.github.submark.feature.money

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.model.Wallet
import io.github.submark.core.model.WalletKind
import io.github.submark.core.model.WalletTxnType
import io.github.submark.feature.money.ui.wallet.WalletAmountState
import androidx.lifecycle.SavedStateHandle
import io.github.submark.core.ui.navigation.WalletManagementRoute
import io.github.submark.feature.money.ui.wallet.consumeWalletAction
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant

class WalletAmountTest {
    @Test fun overviewActionsOpenOncePerDestinationAndRejectInactiveWallets() = runBlocking {
        val wallet = Wallet(id = "cash", name = "Cash", currencyCode = "USD", createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH)
        for (type in listOf(WalletTxnType.TOP_UP, WalletTxnType.EXPENSE)) {
            val route = WalletManagementRoute(wallet.id, type.name)
            val state = SavedStateHandle()
            val sheet = state.consumeWalletAction(route) { wallet.takeIf { w -> w.id == it } }
            assertThat(sheet?.wallet).isEqualTo(wallet)
            assertThat(sheet?.type).isEqualTo(type)
            assertThat(state.consumeWalletAction(route) { error("already consumed") }).isNull()
            assertThat(SavedStateHandle().consumeWalletAction(route) { wallet.copy(isActive = false) }).isNull()
        }
        assertThat(SavedStateHandle().consumeWalletAction(WalletManagementRoute()) { error("no action") }).isNull()
    }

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
