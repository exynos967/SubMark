package io.github.submark.feature.overview

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.github.submark.core.ui.navigation.AnalyticsRoute
import io.github.submark.core.ui.navigation.CategoryManagementRoute
import io.github.submark.core.ui.navigation.FinancialDetailRoute
import io.github.submark.core.ui.navigation.FinancialReportPosterRoute
import io.github.submark.core.ui.navigation.GlobalSearchRoute as GlobalSearchDest
import io.github.submark.core.ui.navigation.OverviewCustomizationRoute as OverviewCustomizeDest
import io.github.submark.core.ui.navigation.OverviewRoute as OverviewDest
import io.github.submark.core.ui.navigation.PaymentRecordRoute
import io.github.submark.core.ui.navigation.SubscriptionDetailRoute
import io.github.submark.core.ui.navigation.SubscriptionEditRoute
import io.github.submark.core.ui.navigation.SubscriptionsRoute
import io.github.submark.core.ui.navigation.TabDestination
import io.github.submark.core.model.WalletTxnType
import io.github.submark.core.ui.navigation.WalletManagementRoute
import io.github.submark.core.ui.navigation.navigateBack
import io.github.submark.core.ui.navigation.navigateToTab
import io.github.submark.feature.overview.ui.customize.OverviewCustomizationRoute
import io.github.submark.feature.overview.ui.overview.OverviewRoute
import io.github.submark.feature.overview.ui.search.GlobalSearchRoute

/** Registers every screen owned by feature:overview. */
fun NavGraphBuilder.overviewGraph(navController: NavController) {
    composable<OverviewDest> {
        TabDestination {
            OverviewRoute(
                onSearch = { navController.navigate(GlobalSearchDest) },
                onCustomize = { navController.navigate(OverviewCustomizeDest) },
                onAddSubscription = { navController.navigate(SubscriptionEditRoute()) },
                onSubscriptions = { navController.navigateToTab(SubscriptionsRoute) },
                onAnalytics = { navController.navigateToTab(AnalyticsRoute) },
                onWalletManagement = { navController.navigate(WalletManagementRoute()) },
                onWalletTopUp = { navController.navigate(WalletManagementRoute(it, WalletTxnType.TOP_UP.name)) },
                onWalletExpense = { navController.navigate(WalletManagementRoute(it, WalletTxnType.EXPENSE.name)) },
                onFinancialDetail = { navController.navigate(FinancialDetailRoute) },
                onFinancialReport = { navController.navigate(FinancialReportPosterRoute) },
                onPriceMonitor = { navController.navigate(io.github.submark.core.ui.navigation.PriceMonitorSettingsRoute) },
            )
        }
    }
    composable<OverviewCustomizeDest> { entry ->
        OverviewCustomizationRoute(onBack = { navController.navigateBack(entry) })
    }
    composable<GlobalSearchDest> { entry ->
        GlobalSearchRoute(
            onBack = { navController.navigateBack(entry) },
            onOpenSubscription = { navController.navigate(SubscriptionDetailRoute(it)) },
            onOpenPayment = { navController.navigate(PaymentRecordRoute(it)) },
            onOpenCategory = { navController.navigate(CategoryManagementRoute) },
        )
    }
}
