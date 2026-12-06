package io.github.submark.feature.analytics

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.github.submark.core.ui.navigation.AnalyticsCustomizationRoute as AnalyticsCustomizationDest
import io.github.submark.core.ui.navigation.AnalyticsRoute as AnalyticsDest
import io.github.submark.core.ui.navigation.FinancialDetailRoute
import io.github.submark.core.ui.navigation.SubscriptionAnalyticsRoute as SubscriptionAnalyticsDest
import io.github.submark.core.ui.navigation.TabDestination
import io.github.submark.core.ui.navigation.navigateBack
import io.github.submark.feature.analytics.ui.AnalyticsCustomizationRoute
import io.github.submark.feature.analytics.ui.AnalyticsRoute
import io.github.submark.feature.analytics.ui.SubscriptionAnalyticsRoute

/** Registers every screen owned by feature:analytics. */
fun NavGraphBuilder.analyticsGraph(navController: NavController) {
    composable<AnalyticsDest> {
        TabDestination {
            AnalyticsRoute(
                onCustomize = { navController.navigate(AnalyticsCustomizationDest) },
                onFinancialDetail = { navController.navigate(FinancialDetailRoute) },
            )
        }
    }

    composable<AnalyticsCustomizationDest> { entry ->
        AnalyticsCustomizationRoute(onBack = { navController.navigateBack(entry) })
    }

    composable<SubscriptionAnalyticsDest> { entry ->
        SubscriptionAnalyticsRoute(onBack = { navController.navigateBack(entry) })
    }
}
