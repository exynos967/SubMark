package io.github.submark.core.ui.navigation

import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * Explicit launch intents targeting [MAIN_ACTIVITY_CLASS] directly rather than looking up the active
 * launcher `<activity-alias>`, so notifications, widgets and share targets keep working even after the
 * user switches the alternate app icon.
 */
object AppLaunchIntents {
    const val MAIN_ACTIVITY_CLASS = "io.github.submark.MainActivity"
    const val EXTRA_SUBSCRIPTION_ID = "submark.subscriptionId"
    const val EXTRA_AI_TOKEN = "submark.aiToken"

    fun mainActivityIntent(
        context: Context,
        subscriptionId: String? = null,
        aiToken: String? = null,
    ): Intent = Intent().apply {
        setClassName(context.packageName, MAIN_ACTIVITY_CLASS)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (!subscriptionId.isNullOrEmpty()) putExtra(EXTRA_SUBSCRIPTION_ID, subscriptionId)
        if (!aiToken.isNullOrEmpty()) putExtra(EXTRA_AI_TOKEN, aiToken)
    }

    fun mainActivityPendingIntent(
        context: Context,
        requestCode: Int,
        subscriptionId: String? = null,
    ): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        mainActivityIntent(context, subscriptionId = subscriptionId).apply {
            subscriptionId?.let { addCategory("submark.subscription.$it") }
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
