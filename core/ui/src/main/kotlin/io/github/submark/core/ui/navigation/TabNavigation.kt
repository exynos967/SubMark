package io.github.submark.core.ui.navigation

import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination

/**
 * Switches to a top-level tab route ([OverviewRoute], [SubscriptionsRoute], …).
 * Always use this instead of a plain `navigate(tabRoute)`: pushing a tab onto another tab's back stack
 * makes the start tab restore that stack when it is selected again, so the user can never get back to it.
 */
fun NavController.navigateToTab(route: Any) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

/**
 * Pops [entry] only while it is still the current top back-stack entry, using [NavController.navigateUp]
 * so rapid double-taps or duplicate close events during exit transitions can never pop an underlying
 * destination or empty the root NavHost into a blank white screen.
 */
fun NavController.navigateBack(entry: NavBackStackEntry) {
    if (currentBackStackEntry?.id == entry.id) {
        navigateUp()
    }
}
