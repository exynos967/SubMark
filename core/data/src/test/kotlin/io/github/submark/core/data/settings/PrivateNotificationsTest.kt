package io.github.submark.core.data.settings

import org.junit.Test
import org.junit.Assert.*
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PrivateNotificationsTest {
    @Test fun enablingLockRemovesOldAlertsAndDropsPrivateExtrasAndActions() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("test", "test", NotificationManager.IMPORTANCE_DEFAULT))
        val repository = object : SettingsRepository {
            override val settings = MutableStateFlow(AppSettings())
            override suspend fun update(transform: (AppSettings) -> AppSettings) { settings.value = transform(settings.value) }
        }
        val publisher = PrivateNotifications(context, repository)
        val raw = Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("private account").setContentText("private price")
            .setSubText("private service").setStyle(Notification.BigTextStyle().bigText("private details"))
            .addAction(0, "paid", null).build()
        publisher.post(42, raw)
        assertEquals("private account", manager.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TITLE))
        repository.updateSecurity { SecuritySettings(passcodeHash = "configured") }
        publisher.clearOnLockEnabled()
        assertTrue(manager.activeNotifications.isEmpty())
        publisher.post(43, raw)
        val safe = manager.activeNotifications.single().notification
        assertTrue(safe.actions.isNullOrEmpty())
        assertNull(safe.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertNull(safe.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        for (key in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT)) {
            val text = safe.extras.getCharSequence(key).toString()
            assertFalse(text.contains("private"))
        }
        manager.cancelAll()
    }
}
