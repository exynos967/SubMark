package io.github.submark.feature.integrations.data.price

import io.github.submark.core.data.settings.PrivateNotifications
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.database.dao.PriceMonitorDao
import io.github.submark.core.ui.navigation.AppLaunchIntents
import io.github.submark.feature.integrations.R
import kotlinx.coroutines.flow.first
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

const val PRICE_DROP_CHANNEL_ID = "price_drop"

/** Periodic App Store price check for all enabled monitors; posts drop notifications. */
@HiltWorker
class PriceCheckWorker @AssistedInject constructor(
    private val notifications: PrivateNotifications,
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val monitorDao: PriceMonitorDao,
    private val checkPrice: CheckPrice,
    private val settings: SettingsRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        ensureChannel(context)
        val current = settings.settings.first()
        if (!current.integrations.priceMonitorEnabled) return Result.success()
        val threshold = current.integrations.priceDropThresholdPercent
        val monitors = monitorDao.getAll().filter { it.enabled }
        for (monitor in monitors) {
            checkPrice.run(monitor) { name, last, record, drop ->
                if (drop >= threshold) {
                    notifyDrop(
                        notifications, context, name, record.region, drop, record.price,
                        record.currencyCode, last.price, record.subscriptionId,
                    )
                }
            }
        }
        return Result.success()
    }

    companion object {
        const val WORK_NAME = "price_monitor_check"
        const val IMMEDIATE = "price_monitor_now"

        /** (Re)schedules the periodic check; cancels it when [enabled] is false. Idempotent. */
        fun schedule(context: Context, enabled: Boolean, intervalHours: Int) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(WORK_NAME)
                wm.cancelUniqueWork(IMMEDIATE)
                return
            }
            val request = PeriodicWorkRequestBuilder<PriceCheckWorker>(intervalHours.coerceAtLeast(1).toLong(), TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun ensureChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(PRICE_DROP_CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        PRICE_DROP_CHANNEL_ID,
                        context.getString(R.string.integrations_price_drop_channel_name),
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ).apply { description = context.getString(R.string.integrations_price_drop_channel_desc) },
                )
            }
        }

        fun hasNotificationPermission(context: Context): Boolean {
            val runtimeGranted = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            return runtimeGranted && NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

        internal suspend fun notifyDrop(
            notifications: PrivateNotifications,
            context: Context,
            appName: String,
            region: String,
            dropPercent: Double,
            price: BigDecimal,
            currency: String,
            was: BigDecimal,
            subscriptionId: String? = null,
        ) {
            if (!hasNotificationPermission(context)) return
            ensureChannel(context)
            val text = context.getString(
                R.string.integrations_price_drop_body,
                appName,
                region,
                dropPercent.toInt(),
                "$currency $price",
                "$currency $was",
            )
            val requestCode = subscriptionId?.hashCode() ?: (appName.hashCode() + region.hashCode())
            val notification = NotificationCompat.Builder(context, PRICE_DROP_CHANNEL_ID)
                .setSmallIcon(io.github.submark.core.ui.R.drawable.ic_stat_submark)
                .setContentTitle(context.getString(R.string.integrations_price_drop_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(
                    AppLaunchIntents.mainActivityPendingIntent(
                        context = context,
                        requestCode = requestCode,
                        subscriptionId = subscriptionId,
                    ),
                )
                .setAutoCancel(true)
                .build()
            notifications.post(appName.hashCode() + region.hashCode(), notification)
        }
    }
}
