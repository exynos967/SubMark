package io.github.submark.feature.notifications.data

import io.github.submark.core.data.settings.PrivateNotifications
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.AndroidEntryPoint
import io.github.submark.core.data.repository.SubscriptionRepository
import io.github.submark.core.data.service.SubscriptionService
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.model.PaymentSource
import io.github.submark.core.model.RenewalType
import io.github.submark.core.model.SubscriptionStatus
import io.github.submark.core.ui.navigation.AppLaunchIntents
import io.github.submark.feature.notifications.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject
import io.github.submark.core.ui.R as UiR

/**
 * Posts reminder notifications scheduled by [ReminderAlarmScheduler] and marks a subscription paid
 * from the notification action. Not exported; all intents target this component explicitly.
 */
@AndroidEntryPoint
class PaymentReminderReceiver : BroadcastReceiver() {

    @Inject lateinit var notifications: PrivateNotifications
    @Inject lateinit var subscriptionService: SubscriptionService
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var subscriptionRepository: SubscriptionRepository

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SHOW -> postReminder(context, intent)
            ACTION_MARK_PAID -> markPaid(context, intent)
            ACTION_TEST -> goAsync { postTest(context) }
        }
    }

    private fun goAsync(block: suspend () -> Unit) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                block()
            } finally {
                pending.finish()
            }
        }
    }

    private fun postReminder(context: Context, intent: Intent) {
        val subscriptionId = intent.getStringExtra(EXTRA_SUBSCRIPTION_ID).orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val kind = intent.getStringExtra(EXTRA_KIND)?.let { runCatching { ReminderKind.valueOf(it) }.getOrNull() }
            ?: ReminderKind.ADVANCE
        val due = intent.dueDate() ?: return
        val identity = intent.data ?: return
        val days = intent.getIntExtra(EXTRA_DAYS, 0)
        val amount = intent.getStringExtra(EXTRA_AMOUNT).orEmpty()
        val requestCode = intent.getIntExtra(EXTRA_REQUEST_CODE, subscriptionId.hashCode())
        val renewalType = intent.getStringExtra(EXTRA_RENEWAL_TYPE)
            ?.let { runCatching { RenewalType.valueOf(it) }.getOrNull() }
            ?: RenewalType.MANUAL

        goAsync {
            val settings = settingsRepository.settings.first()
            if (!settings.notifications.enabled) return@goAsync
            val sub = subscriptionRepository.get(subscriptionId) ?: return@goAsync
            if (sub.status != SubscriptionStatus.ACTIVE || sub.nextPaymentDate != due) return@goAsync
            NotificationChannels.create(context)
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) return@goAsync

            val (titleRes, body) = titleAndBody(context, kind, renewalType, name, amount, days)
            val markPaid = PendingIntent.getBroadcast(
                context,
                requestCode,
                Intent(context, PaymentReminderReceiver::class.java).apply {
                    action = ACTION_MARK_PAID
                    data = identity
                    putExtra(EXTRA_DUE, due.toString())
                    putExtra(EXTRA_SUBSCRIPTION_ID, subscriptionId)
                    putExtra(EXTRA_NAME, name)
                    putExtra(EXTRA_REQUEST_CODE, requestCode)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, NotificationChannels.PAYMENT_REMINDERS)
                .setSmallIcon(UiR.drawable.ic_stat_submark)
                .setContentTitle(context.getString(titleRes))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(
                    AppLaunchIntents.mainActivityPendingIntent(
                        context = context,
                        requestCode = subscriptionId.hashCode(),
                        subscriptionId = subscriptionId,
                    ),
                )
                .setAutoCancel(true)
                .apply {
                    if (!settings.security.hasPasscode) addAction(0, context.getString(R.string.notifications_action_mark_paid), markPaid)
                }
                .build()
            notifications.post(requestCode, notification, identity.toString())
        }
    }

    private fun titleAndBody(
        context: Context,
        kind: ReminderKind,
        renewalType: RenewalType,
        name: String,
        amount: String,
        days: Int,
    ): Pair<Int, String> =
        when (kind) {
            ReminderKind.ADVANCE, ReminderKind.CUSTOM -> R.string.notifications_reminder_title to when {
                days <= 0 -> context.getString(R.string.notifications_due_today, name, amount)
                days == 1 -> context.getString(R.string.notifications_due_tomorrow, name, amount)
                else -> context.resources.getQuantityString(R.plurals.notifications_due_in_days, days, name, days, amount)
            }
            ReminderKind.PAYDAY_FIRST -> if (renewalType == RenewalType.AUTO) {
                R.string.notifications_auto_title to
                    context.getString(R.string.notifications_auto_body, name, amount)
            } else {
                R.string.notifications_payday_first_title to
                    context.getString(R.string.notifications_payday_first_body, name, amount)
            }
            ReminderKind.PAYDAY_SECOND -> R.string.notifications_payday_second_title to
                context.getString(R.string.notifications_payday_second_body, name, amount)
            ReminderKind.PAYDAY_THIRD -> R.string.notifications_payday_third_title to
                context.getString(R.string.notifications_payday_third_body, name, amount)
        }

    private fun Intent.dueDate(): LocalDate? = getStringExtra(EXTRA_DUE)?.let {
        runCatching { LocalDate.parse(it) }.getOrNull()
    }

    private fun markPaid(context: Context, intent: Intent) {
        val subscriptionId = intent.getStringExtra(EXTRA_SUBSCRIPTION_ID).orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val requestCode = intent.getIntExtra(EXTRA_REQUEST_CODE, subscriptionId.hashCode())
        val due = intent.dueDate() ?: return
        val tag = intent.dataString ?: return
        NotificationManagerCompat.from(context).cancel(tag, requestCode)
        if (subscriptionId.isEmpty()) return
        goAsync {
            if (settingsRepository.settings.first().security.hasPasscode) {
                context.startActivity(AppLaunchIntents.mainActivityIntent(context, subscriptionId))
                return@goAsync
            }
            val result = subscriptionService.markPaid(subscriptionId, newCycle = false, source = PaymentSource.USER_MANUAL, expectedDueDate = due)
            val manager = NotificationManagerCompat.from(context)
            if (manager.areNotificationsEnabled()) {
                NotificationChannels.create(context)
                val text = if (result.isSuccess) {
                    context.getString(R.string.notifications_mark_paid_done, name)
                } else {
                    context.getString(R.string.notifications_mark_paid_failed, name)
                }
                val notification: Notification = NotificationCompat.Builder(context, NotificationChannels.PAYMENT_REMINDERS)
                    .setSmallIcon(UiR.drawable.ic_stat_submark)
                    .setContentTitle(context.getString(R.string.notifications_reminder_title))
                    .setContentText(text)
                    .setContentIntent(
                        AppLaunchIntents.mainActivityPendingIntent(
                            context = context,
                            requestCode = subscriptionId.hashCode(),
                            subscriptionId = subscriptionId,
                        ),
                    )
                    .setAutoCancel(true)
                    .build()
                notifications.post(requestCode, notification, "paid:$tag")
            }
            // The change listener rebuilds reminders; markPaid notifies via the change bus.
        }
    }

    private suspend fun postTest(context: Context) {
        NotificationChannels.create(context)
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        val time = LocalTime.now().format(DateTimeFormatter.ofLocalizedTime(FormatStyle.MEDIUM))
        val notification = NotificationCompat.Builder(context, NotificationChannels.PAYMENT_REMINDERS)
            .setSmallIcon(UiR.drawable.ic_stat_submark)
            .setContentTitle(context.getString(R.string.notifications_test_title))
            .setContentText(context.getString(R.string.notifications_test_body, time))
            .setContentIntent(AppLaunchIntents.mainActivityPendingIntent(context, ReminderAlarmScheduler.TEST_REQUEST_CODE))
            .setAutoCancel(true)
            .build()
        notifications.post(ReminderAlarmScheduler.TEST_REQUEST_CODE, notification)
    }

    companion object {
        const val ACTION_SHOW = "io.github.submark.notifications.SHOW_REMINDER"
        const val ACTION_MARK_PAID = "io.github.submark.notifications.MARK_PAID"
        const val ACTION_TEST = "io.github.submark.notifications.TEST"

        const val EXTRA_SUBSCRIPTION_ID = "submark.notification.subscriptionId"
        const val EXTRA_NAME = "submark.notification.name"
        const val EXTRA_DUE = "submark.notification.cycleDueDate"
        const val EXTRA_KIND = "submark.notification.kind"
        const val EXTRA_DAYS = "submark.notification.daysBefore"
        const val EXTRA_AMOUNT = "submark.notification.amount"
        const val EXTRA_REQUEST_CODE = "submark.notification.requestCode"
        const val EXTRA_RENEWAL_TYPE = "submark.notification.renewalType"
    }
}
