package io.github.submark

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.SideEffect
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.os.Build
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.github.submark.core.ui.navigation.AppLaunchIntents
import io.github.submark.core.ui.navigation.DEEP_LINK_SCHEME
import io.github.submark.ui.LaunchRequest
import io.github.submark.ui.SubMarkApp

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        protectWindow(true)
        if (savedInstanceState == null) viewModel.enqueue(intent.toLaunchRequest())
        // Navigation must never parse arbitrary extras or deep-link IDs on its own.
        setIntent(Intent(this, MainActivity::class.java))
        setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val launchRequest by viewModel.request.collectAsStateWithLifecycle()
            SideEffect { protectWindow(state.settings?.security?.hasPasscode != false) }
            SubMarkApp(
                onRetry = viewModel::retry,
                state = state,
                launchRequest = launchRequest,
                onLaunchRequestHandled = { viewModel.handled(launchRequest) },
                isUnlocked = viewModel::isUnlocked,
                onUnlocked = viewModel::onUnlocked,
                onDismissAlerts = viewModel::dismissAlerts,
            )
        }
    }

    override fun onStart() {
        // ActivityResultRegistry can deliver pending files before the process ON_START callback.
        viewModel.checkGrace()
        super.onStart()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        viewModel.enqueue(intent.toLaunchRequest())
    }

    private fun protectWindow(enabled: Boolean) {
        if (enabled) window.addFlags(FLAG_SECURE) else window.clearFlags(FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!enabled)
    }

    private fun Intent.toLaunchRequest(): LaunchRequest? {
        getStringExtra(AppLaunchIntents.EXTRA_SUBSCRIPTION_ID)?.takeIf {
            it.matches(Regex("[a-zA-Z0-9_-]{1,128}"))
        }?.let { return LaunchRequest.OpenSubscription(it) }
        getStringExtra(AppLaunchIntents.EXTRA_AI_TOKEN)?.takeIf {
            it.matches(Regex("[a-f0-9-]{36}"))
        }?.let { return LaunchRequest.OpenAiRecognition(it) }
        if (action == Intent.ACTION_VIEW && dataString == "$DEEP_LINK_SCHEME://ai-recognize") {
            return LaunchRequest.DeepLink(requireNotNull(dataString))
        }
        return null
    }

    companion object {
        /** Set by notifications and widgets to open a subscription's detail page. */
        const val EXTRA_SUBSCRIPTION_ID = AppLaunchIntents.EXTRA_SUBSCRIPTION_ID
    }
}
