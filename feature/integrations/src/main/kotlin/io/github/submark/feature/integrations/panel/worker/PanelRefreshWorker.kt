package io.github.submark.feature.integrations.panel.worker

import io.github.submark.core.data.settings.PrivateNotifications
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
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
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.data.currency.CurrencyRepository
import io.github.submark.core.model.ApiBudgetConfig
import io.github.submark.core.database.dao.ApiBudgetDao
import io.github.submark.core.database.dao.ServiceConnectionDao
import io.github.submark.core.ui.navigation.AppLaunchIntents
import io.github.submark.feature.integrations.R
import io.github.submark.feature.integrations.panel.data.BudgetComputation
import io.github.submark.feature.integrations.panel.data.BudgetSnapshot
import io.github.submark.feature.integrations.panel.data.BudgetStatus
import io.github.submark.feature.integrations.panel.data.PanelRepository
import java.util.concurrent.TimeUnit

/**
 * Periodic refresh for the service panel and API budget cards.
 *
 * Runs every 30 minutes (WorkManager's floor is 15); each item additionally gates on its own
 * `refreshIntervalMinutes` / enabled flag, so effectively an item refreshes at its configured
 * interval (rounded up to the 30-minute tick). Budget alerts are posted once per threshold
 * crossing per day or calendar month.
 */
@HiltWorker
class PanelRefreshWorker @AssistedInject constructor(
    private val notifications: PrivateNotifications,
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val apiBudgetDao: ApiBudgetDao,
    private val serviceDao: ServiceConnectionDao,
    private val currencies: CurrencyRepository,
    private val repository: PanelRepository,
    private val time: TimeProvider,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val now = time.now()
        refreshServices(now.epochSecond)
        refreshBudgets()
        return Result.success()
    }

    private suspend fun refreshServices(nowEpoch: Long) {
        serviceDao.getAll()
            .filter { it.enabled && it.autoRefresh && it.isDue(nowEpoch, it.lastRefreshAt?.epochSecond, it.refreshIntervalMinutes) }
            .forEach { repository.refreshService(it) }
    }

    private suspend fun refreshBudgets() {
        apiBudgetDao.getAll()
            .filter { it.enabled }
            .forEach { config ->
                val result = repository.refreshBudget(config)
                result.onSuccess { snapshot -> maybeNotify(config, snapshot) }
            }
    }

    private suspend fun maybeNotify(config: ApiBudgetConfig, snapshot: BudgetSnapshot) {
        val date = time.today()
        val computation = BudgetComputation.compute(
            snapshot, config.monthlyBudget, config.dailyBudget, config.alertThreshold,
            config.currencyCode, currencies.converter(), java.time.YearMonth.from(date),
        )
        val alerts = computation.alerts(config.id, date, config.alertThreshold, snapshot.alertScope)
        if (alerts.isEmpty()) return
        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val notificationManager = NotificationManagerCompat.from(applicationContext)
        if (!notificationManager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            applicationContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        ensureChannel()
        for (alert in alerts) {
            if (!alert.shouldPost(prefs::contains)) continue
            val period = if (alert.daily) {
                R.string.panel_budget_daily_enabled
            } else R.string.panel_budget_monthly
            val title = applicationContext.getString(R.string.panel_alert_title, config.name) +
                " · " + applicationContext.getString(period)
            val text = if (alert.level == BudgetStatus.OVER) {
                applicationContext.getString(R.string.panel_alert_over)
            } else {
                applicationContext.getString(R.string.panel_alert_warning, config.alertThreshold)
            }
            val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(io.github.submark.core.ui.R.drawable.ic_stat_submark)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(AppLaunchIntents.mainActivityPendingIntent(applicationContext, config.id.hashCode()))
                .setAutoCancel(true)
                .build()
            notifications.post(alert.key.hashCode(), notification)
            prefs.edit().putBoolean(alert.marker, true).apply()
        }
    }

    private fun ensureChannel() {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, applicationContext.getString(R.string.panel_alert_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    companion object {
        private const val WORK_NAME = "panel_refresh"
        private const val CHANNEL_ID = "api_budget"
        private const val PREFS_NAME = "panel_alerts"
        private const val PERIODIC_INTERVAL_MINUTES = 30L

        /** Idempotent; call once at app start. Requires HiltWorkerFactory in the app. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<PanelRefreshWorker>(PERIODIC_INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}

private fun io.github.submark.core.model.ServiceConnection.isDue(nowEpoch: Long, lastEpoch: Long?, intervalMinutes: Int): Boolean {
    val intervalSeconds = intervalMinutes.coerceAtLeast(15) * 60L
    return lastEpoch == null || nowEpoch - lastEpoch >= intervalSeconds
}
