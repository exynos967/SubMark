package io.github.submark.feature.subscriptions

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.github.submark.core.ui.navigation.ArchiveRoute
import io.github.submark.core.ui.navigation.CategoryManagementRoute
import io.github.submark.core.ui.navigation.CustomFieldManagementRoute
import io.github.submark.core.ui.navigation.SubscriptionDetailRoute
import io.github.submark.core.ui.navigation.SubscriptionEditRoute
import io.github.submark.core.ui.navigation.SubscriptionsRoute
import io.github.submark.core.ui.navigation.TabDestination
import io.github.submark.core.ui.navigation.TagFolderRoute
import io.github.submark.core.ui.navigation.TagManagementRoute
import io.github.submark.core.ui.navigation.navigateBack
import io.github.submark.feature.subscriptions.ui.archive.ArchiveScreenRoute
import io.github.submark.feature.subscriptions.ui.detail.SubscriptionDetailScreenRoute
import io.github.submark.feature.subscriptions.ui.edit.SubscriptionEditScreenRoute
import io.github.submark.feature.subscriptions.ui.folder.TagFolderScreenRoute
import io.github.submark.feature.subscriptions.ui.list.SubscriptionListScreenRoute
import io.github.submark.feature.subscriptions.ui.manage.category.CategoryManagementScreenRoute
import io.github.submark.feature.subscriptions.ui.manage.field.CustomFieldManagementScreenRoute
import io.github.submark.feature.subscriptions.ui.manage.tag.TagManagementScreenRoute

/** Registers every destination owned by the subscriptions feature, including the Subscriptions tab. */
fun NavGraphBuilder.subscriptionsGraph(navController: NavController) {
    val navigate: (Any) -> Unit = { route -> navController.navigate(route) }

    composable<SubscriptionsRoute> {
        TabDestination {
            SubscriptionListScreenRoute(onNavigate = navigate)
        }
    }
    composable<SubscriptionDetailRoute> { entry ->
        SubscriptionDetailScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate)
    }
    composable<SubscriptionEditRoute> { entry ->
        SubscriptionEditScreenRoute(backStackEntry = entry, onBack = { navController.navigateBack(entry) }, onNavigate = navigate)
    }
    composable<ArchiveRoute> { entry ->
        ArchiveScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate)
    }
    composable<TagFolderRoute> { entry ->
        TagFolderScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate)
    }
    composable<CategoryManagementRoute> { entry ->
        CategoryManagementScreenRoute(backStackEntry = entry, onBack = { navController.navigateBack(entry) }, onNavigate = navigate)
    }
    composable<TagManagementRoute> { entry ->
        TagManagementScreenRoute(backStackEntry = entry, onBack = { navController.navigateBack(entry) }, onNavigate = navigate)
    }
    composable<CustomFieldManagementRoute> { entry ->
        CustomFieldManagementScreenRoute(onBack = { navController.navigateBack(entry) })
    }
}
