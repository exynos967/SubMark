package io.github.submark.feature.backup

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.github.submark.core.ui.navigation.DataManagementRoute
import io.github.submark.core.ui.navigation.WebDavProfileRoute
import io.github.submark.core.ui.navigation.WebDavProfilesRoute
import io.github.submark.core.ui.navigation.navigateBack
import io.github.submark.feature.backup.ui.datamanage.DataManagementRoute as DataManagementDestination
import io.github.submark.feature.backup.ui.editor.ProfileEditorRoute
import io.github.submark.feature.backup.ui.profiles.WebDavProfilesRoute as WebDavProfilesDestination

/**
 * Registers every route owned by feature:backup: Data Management, the WebDAV profiles list and the
 * profile editor (which also hosts the per-profile detail sections).
 */
fun NavGraphBuilder.backupGraph(navController: NavController) {
    composable<DataManagementRoute> { entry ->
        DataManagementDestination(
            onBack = { navController.navigateBack(entry) },
            onNavigate = { route -> navController.navigate(route) },
        )
    }
    composable<WebDavProfilesRoute> { entry ->
        WebDavProfilesDestination(
            onBack = { navController.navigateBack(entry) },
            onNavigate = { route -> navController.navigate(route) },
        )
    }
    composable<WebDavProfileRoute> { entry ->
        ProfileEditorRoute(onBack = { navController.navigateBack(entry) })
    }
}
