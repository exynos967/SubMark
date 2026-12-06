package io.github.submark.feature.money

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.github.submark.core.ui.navigation.AddPaymentRoute as AddPaymentDest
import io.github.submark.core.ui.navigation.BudgetSettingsRoute as BudgetDest
import io.github.submark.core.ui.navigation.CurrencyManagementRoute as CurrencyDest
import io.github.submark.core.ui.navigation.FinancialDetailRoute as FinancialDest
import io.github.submark.core.ui.navigation.HistoricalRatesRoute as HistoricalDest
import io.github.submark.core.ui.navigation.PaymentHistoryRoute as PaymentHistoryDest
import io.github.submark.core.ui.navigation.PaymentMethodManagementRoute as PaymentMethodDest
import io.github.submark.core.ui.navigation.PaymentRecordRoute as PaymentRecordDest
import io.github.submark.core.ui.navigation.SharedSettingsRoute as SharedSettingsDest
import io.github.submark.core.ui.navigation.WalletActivityRoute as WalletActivityDest
import io.github.submark.core.ui.navigation.WalletManagementRoute as WalletManagementDest
import io.github.submark.core.ui.navigation.navigateBack
import io.github.submark.feature.money.ui.addpayment.AddPaymentRoute
import io.github.submark.feature.money.ui.budget.BudgetSettingsRoute
import io.github.submark.feature.money.ui.currency.CurrencyManagementRoute
import io.github.submark.feature.money.ui.financial.FinancialDetailRoute
import io.github.submark.feature.money.ui.historical.HistoricalRatesRoute
import io.github.submark.feature.money.ui.history.PaymentHistoryRoute
import io.github.submark.feature.money.ui.paymentmethod.PaymentMethodManagementRoute
import io.github.submark.feature.money.ui.record.PaymentRecordRoute
import io.github.submark.feature.money.ui.shared.SharedSettingsRoute
import io.github.submark.feature.money.ui.wallet.WalletActivityRoute
import io.github.submark.feature.money.ui.wallet.WalletManagementRoute

/** Registers every screen owned by feature:money. */
fun NavGraphBuilder.moneyGraph(navController: NavController) {
    composable<PaymentHistoryDest> { entry ->
        PaymentHistoryRoute(
            onBack = { navController.navigateBack(entry) },
            onOpenRecord = { navController.navigate(PaymentRecordDest(it)) },
            onAddPayment = { navController.navigate(AddPaymentDest(it)) },
        )
    }
    composable<PaymentRecordDest> { entry ->
        PaymentRecordRoute(
            onBack = { navController.navigateBack(entry) },
            onEdit = { subscriptionId, paymentId -> navController.navigate(AddPaymentDest(subscriptionId, paymentId)) },
            onOpenWalletActivity = { navController.navigate(WalletActivityDest(it)) },
        )
    }
    composable<AddPaymentDest> { entry -> AddPaymentRoute(onBack = { navController.navigateBack(entry) }) }

    composable<SharedSettingsDest> { entry -> SharedSettingsRoute(onBack = { navController.navigateBack(entry) }) }

    composable<CurrencyDest> { entry ->
        CurrencyManagementRoute(
            onBack = { navController.navigateBack(entry) },
            onOpenHistoricalRates = { navController.navigate(HistoricalDest) },
        )
    }
    composable<HistoricalDest> { entry -> HistoricalRatesRoute(onBack = { navController.navigateBack(entry) }) }

    composable<PaymentMethodDest> { entry -> PaymentMethodManagementRoute(onBack = { navController.navigateBack(entry) }) }

    composable<WalletManagementDest> { entry ->
        WalletManagementRoute(
            onBack = { navController.navigateBack(entry) },
            onOpenActivity = { id -> navController.navigate(WalletActivityDest(id)) },
        )
    }
    composable<WalletActivityDest> { entry -> WalletActivityRoute(onBack = { navController.navigateBack(entry) }) }

    composable<BudgetDest> { entry -> BudgetSettingsRoute(onBack = { navController.navigateBack(entry) }) }
    composable<FinancialDest> { entry -> FinancialDetailRoute(onBack = { navController.navigateBack(entry) }) }
}
