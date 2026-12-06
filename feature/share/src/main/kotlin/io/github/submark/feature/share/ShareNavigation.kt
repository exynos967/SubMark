package io.github.submark.feature.share

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.navDeepLink
import io.github.submark.core.ui.navigation.FinancialReportPosterRoute as FinancialReportPosterDest
import io.github.submark.core.ui.navigation.QrImportRoute as QrImportDest
import io.github.submark.core.ui.navigation.ShareSubscriptionRoute as ShareSubscriptionDest
import io.github.submark.core.ui.navigation.SubscriptionEditRoute
import io.github.submark.core.ui.navigation.navigateBack
import io.github.submark.feature.share.ui.qrimport.QrImportRoute
import io.github.submark.feature.share.ui.report.FinancialReportPosterRoute
import io.github.submark.feature.share.ui.share.ShareSubscriptionRoute

/** Registers every screen owned by feature:share. */
fun NavGraphBuilder.shareGraph(navController: NavController) {
    composable<ShareSubscriptionDest> { entry ->
        ShareSubscriptionRoute(onBack = { navController.navigateBack(entry) })
    }

    composable<FinancialReportPosterDest> { entry ->
        FinancialReportPosterRoute(onBack = { navController.navigateBack(entry) })
    }

    composable<QrImportDest>(
        deepLinks = listOf(navDeepLink<QrImportDest>(basePath = "submark://import")),
    ) { entry ->
        QrImportRoute(
            onBack = { navController.navigateBack(entry) },
            onImport = { prefillJson ->
                navController.navigate(SubscriptionEditRoute(prefillJson = prefillJson)) {
                    popUpTo<QrImportDest> { inclusive = true }
                }
            },
        )
    }
}
