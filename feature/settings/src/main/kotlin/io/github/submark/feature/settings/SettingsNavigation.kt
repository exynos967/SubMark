package io.github.submark.feature.settings

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.github.submark.core.ui.navigation.AboutRoute
import io.github.submark.core.ui.navigation.AppIconRoute
import io.github.submark.core.ui.navigation.AppearanceSettingsRoute
import io.github.submark.core.ui.navigation.CustomizationRoute
import io.github.submark.core.ui.navigation.DeveloperOptionsRoute
import io.github.submark.core.ui.navigation.DocumentRoute
import io.github.submark.core.ui.navigation.FontSettingsRoute
import io.github.submark.core.ui.navigation.InterfaceSettingsRoute
import io.github.submark.core.ui.navigation.OnboardingRoute
import io.github.submark.core.ui.navigation.RegionCurrencySettingsRoute
import io.github.submark.core.ui.navigation.SecuritySettingsRoute
import io.github.submark.core.ui.navigation.SettingsRoute
import io.github.submark.core.ui.navigation.TabDestination
import io.github.submark.core.ui.navigation.navigateBack
import io.github.submark.feature.settings.ui.about.AboutScreenRoute
import io.github.submark.feature.settings.ui.appearance.AppearanceScreenRoute
import io.github.submark.feature.settings.ui.appicon.AppIconScreenRoute
import io.github.submark.feature.settings.ui.customization.CustomizationScreenRoute
import io.github.submark.feature.settings.ui.developer.DeveloperOptionsScreenRoute
import io.github.submark.feature.settings.ui.document.DocumentScreenRoute
import io.github.submark.feature.settings.ui.font.FontSettingsScreenRoute
import io.github.submark.feature.settings.ui.interfaces.InterfaceSettingsScreenRoute
import io.github.submark.feature.settings.ui.onboarding.OnboardingScreenRoute
import io.github.submark.feature.settings.ui.region.RegionCurrencyScreenRoute
import io.github.submark.feature.settings.ui.root.SettingsRootScreenRoute
import io.github.submark.feature.settings.ui.security.SecuritySettingsScreenRoute

/**
 * Registers the Settings tab and every settings page owned by this module.
 * [OnboardingRoute] pops itself when finished; the app shell decides when to show it
 * (e.g. `navigate(OnboardingRoute) { popUpTo(...) }` while `onboardingCompleted` is false).
 */
fun NavGraphBuilder.settingsGraph(navController: NavController) {
    val navigate: (Any) -> Unit = { route -> navController.navigate(route) }

    composable<SettingsRoute> { TabDestination { SettingsRootScreenRoute(onNavigate = navigate) } }
    composable<AppearanceSettingsRoute> { entry -> AppearanceScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate) }
    composable<FontSettingsRoute> { entry -> FontSettingsScreenRoute(onBack = { navController.navigateBack(entry) }) }
    composable<AppIconRoute> { entry -> AppIconScreenRoute(onBack = { navController.navigateBack(entry) }) }
    composable<InterfaceSettingsRoute> { entry -> InterfaceSettingsScreenRoute(onBack = { navController.navigateBack(entry) }) }
    composable<CustomizationRoute> { entry -> CustomizationScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate) }
    composable<RegionCurrencySettingsRoute> { entry -> RegionCurrencyScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate) }
    composable<SecuritySettingsRoute> { entry -> SecuritySettingsScreenRoute(onBack = { navController.navigateBack(entry) }) }
    composable<DeveloperOptionsRoute> { entry -> DeveloperOptionsScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate) }
    composable<AboutRoute> { entry -> AboutScreenRoute(onBack = { navController.navigateBack(entry) }, onNavigate = navigate) }
    composable<DocumentRoute> { entry -> DocumentScreenRoute(onBack = { navController.navigateBack(entry) }) }
    composable<OnboardingRoute> { entry -> OnboardingScreenRoute(onFinished = { navController.navigateBack(entry) }) }
}
