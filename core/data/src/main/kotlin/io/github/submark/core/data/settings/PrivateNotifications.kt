package io.github.submark.core.data.settings

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.data.R
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Singleton
class PrivateNotifications @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
) {
    private val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
    private val publishing = Mutex()

    // Serialize the final policy check and post with cancellation when the PIN becomes active.
    @SuppressLint("MissingPermission")
    suspend fun post(id: Int, original: Notification, tag: String? = null) = publishing.withLock {
        val notification = if (settings.settings.first().security.hasPasscode) {
            // Rebuilding also drops big text, subtext, actions and other provider extras.
            Notification.Builder(context, original.channelId)
                .setSmallIcon(original.smallIcon)
                .setContentTitle(context.getString(R.string.private_notification_title))
                .setContentText(context.getString(R.string.private_notification_body))
                .setContentIntent(original.contentIntent)
                .setAutoCancel(true)
                .build()
        } else original
        manager.notify(tag, id, notification)
    }

    suspend fun clearOnLockEnabled() = publishing.withLock { manager.cancelAll() }
}
