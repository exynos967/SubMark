package io.github.submark.feature.notifications

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.github.submark.core.ui.navigation.NotificationDiagnosticsRoute
import io.github.submark.core.ui.navigation.NotificationSettingsRoute
import io.github.submark.core.ui.navigation.SubscriptionRemindersRoute
import io.github.submark.core.ui.navigation.navigateBack
import io.github.submark.feature.notifications.ui.diagnostics.NotificationDiagnosticsScreenRoute
import io.github.submark.feature.notifications.ui.reminders.SubscriptionRemindersScreenRoute
import io.github.submark.feature.notifications.ui.settings.NotificationSettingsScreenRoute

/** Registers every notification route owned by this module. */
fun NavGraphBuilder.notificationsGraph(navController: NavController) {
    val navigate: (Any) -> Unit = { route -> navController.navigate(route) }

    composable<NotificationSettingsRoute> { entry ->
        NotificationSettingsScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate)
    }
    composable<SubscriptionRemindersRoute> { entry ->
        SubscriptionRemindersScreenRoute(onBack = { navController.navigateBack(entry) })
    }
    composable<NotificationDiagnosticsRoute> { entry ->
        NotificationDiagnosticsScreenRoute(onBack = { navController.navigateBack(entry) })
    }
}
