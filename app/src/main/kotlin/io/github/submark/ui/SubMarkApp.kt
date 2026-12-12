package io.github.submark.ui

import io.github.submark.core.ui.component.LocalAppLocked
import io.github.submark.core.ui.component.LocalSecurePolicy
import io.github.submark.core.ui.component.LocalHapticsEnabled
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.submark.startup.StartupState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import io.github.submark.MainUiState
import io.github.submark.R
import io.github.submark.StartupAlerts
import io.github.submark.core.ui.component.LoadingState
import io.github.submark.core.ui.component.LocalMoneyDisplayOptions
import io.github.submark.core.ui.component.MoneyDisplayOptions
import io.github.submark.core.ui.navigation.AiRecognitionRoute
import io.github.submark.core.ui.navigation.SubscriptionDetailRoute
import io.github.submark.core.ui.theme.SubMarkTheme
import io.github.submark.feature.settings.ui.onboarding.OnboardingScreenRoute
import io.github.submark.feature.settings.AppLockScreen
import io.github.submark.feature.settings.theme.toThemeConfig

/** Pending navigation requested by an incoming intent (notification, widget, deep link). */
sealed interface LaunchRequest : java.io.Serializable {
    data class OpenSubscription(val id: String) : LaunchRequest
    data class OpenAiRecognition(val token: String) : LaunchRequest
    data class DeepLink(val uri: String) : LaunchRequest
}

@Composable
fun SubMarkApp(
    state: MainUiState,
    onRetry: () -> Unit,
    launchRequest: LaunchRequest?,
    onLaunchRequestHandled: () -> Unit,
    isUnlocked: () -> Boolean,
    onUnlocked: (Long) -> Unit,
    onDismissAlerts: () -> Unit,
) {
    val settings = state.settings
    if (settings == null) {
        SubMarkTheme(config = io.github.submark.core.ui.theme.ThemeConfig()) { LoadingState() }
        return
    }
    SubMarkTheme(config = settings.toThemeConfig()) {
        CompositionLocalProvider(
            LocalAppLocked provides state.locked,
            io.github.submark.core.ui.component.LocalIsUnlocked provides isUnlocked,
            LocalHapticsEnabled provides settings.display.haptics,
            LocalSecurePolicy provides if (settings.security.hasPasscode) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
            LocalMoneyDisplayOptions provides MoneyDisplayOptions(hideDecimals = settings.money.hideDecimalPlaces),
        ) {
            when {
                settings.security.recoveryRequired -> Text(stringResource(R.string.security_recovery))
                state.startup == StartupState.FAILED -> Column {
                    Text(stringResource(R.string.startup_failed))
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.startup_retry)) }
                }
                state.startup != StartupState.READY -> LoadingState()
                state.locked && !settings.onboardingCompleted -> AppLockScreen(onUnlocked = onUnlocked)
                !settings.onboardingCompleted -> OnboardingScreenRoute(onFinished = {})
                else -> {
                    var unlockedOnce by rememberSaveable { mutableStateOf(!state.locked) }
                    LaunchedEffect(state.locked) { if (!state.locked) unlockedOnce = true }
                    val showContent = unlockedOnce || !state.locked
                    Box(Modifier.fillMaxSize()) {
                        if (showContent) {
                            val navController = rememberNavController()
                            // Start tab is fixed for the lifetime of the NavHost; changing it applies on next launch.
                            val startTab = rememberSaveable { settings.startTab() }
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .graphicsLayer { alpha = if (state.locked) 0f else 1f }
                                    .then(if (state.locked) Modifier.clearAndSetSemantics { } else Modifier),
                            ) {
                                SubMarkNavHost(navController, settings, startTab)
                            }
                            if (!state.locked) {
                                LaunchRequestHandler(navController, launchRequest, onLaunchRequestHandled)
                                state.alerts?.let { StartupAlertDialog(it, navController, onDismissAlerts) }
                            }
                        }
                        if (state.locked) {
                            AppLockScreen(onUnlocked = onUnlocked)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LaunchRequestHandler(navController: NavHostController, request: LaunchRequest?, onHandled: () -> Unit) {
    LaunchedEffect(request) {
        when (request) {
            is LaunchRequest.OpenSubscription -> navController.navigate(SubscriptionDetailRoute(request.id))
            is LaunchRequest.OpenAiRecognition -> navController.navigate(AiRecognitionRoute(request.token))
            is LaunchRequest.DeepLink -> navController.navigate(AiRecognitionRoute())
            null -> return@LaunchedEffect
        }
        onHandled()
    }
}

@Composable
private fun StartupAlertDialog(alerts: StartupAlerts, navController: NavHostController, onDismiss: () -> Unit) {
    AlertDialog(
        properties = androidx.compose.ui.window.DialogProperties(securePolicy = LocalSecurePolicy.current),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.startup_alert_title)) },
        text = {
            Column {
                if (alerts.expiredNames.isNotEmpty()) {
                    Text(
                        pluralStringResource(
                            R.plurals.startup_alert_expired,
                            alerts.expiredNames.size,
                            alerts.expiredNames.size,
                            alerts.expiredNames.joinToString(stringResource(R.string.list_separator)),
                        ),
                    )
                }
                if (alerts.endedTrials.isNotEmpty()) {
                    Text(
                        stringResource(
                            R.string.startup_alert_trials,
                            alerts.endedTrials.joinToString(stringResource(R.string.list_separator)) { it.second },
                        ),
                    )
                }
                if (alerts.walletFailureNames.isNotEmpty()) {
                    Text(
                        stringResource(
                            R.string.startup_alert_wallet,
                            alerts.walletFailureNames.joinToString(stringResource(R.string.list_separator)),
                        ),
                    )
                }
            }
        },
        confirmButton = {
            val firstTrial = alerts.endedTrials.firstOrNull()
            if (firstTrial != null) {
                TextButton(onClick = { onDismiss(); navController.navigate(SubscriptionDetailRoute(firstTrial.first)) }) {
                    Text(stringResource(R.string.startup_alert_review_trial))
                }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
            }
        },
        dismissButton = if (alerts.endedTrials.isNotEmpty()) {
            { TextButton(onClick = onDismiss) { Text(stringResource(R.string.startup_alert_later)) } }
        } else {
            null
        },
    )
}
