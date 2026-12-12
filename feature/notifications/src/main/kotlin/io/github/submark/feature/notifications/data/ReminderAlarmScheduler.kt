package io.github.submark.feature.notifications.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.AlarmManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** Schedules/cancels the alarms that fire [PaymentReminderReceiver]. */
@Singleton
class ReminderAlarmScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val alarmManager: AlarmManager? get() = context.getSystemService(AlarmManager::class.java)
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pendingTestJob = AtomicReference<Job?>(null)

    fun canScheduleExact(): Boolean = alarmManager?.let(::canExact) ?: false

    private fun canExact(manager: AlarmManager): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()

    /** Exact alarm when allowed, otherwise an idle-capable inexact wakeup alarm. */
    fun schedule(trigger: ReminderTrigger, triggerAtMillis: Long) {
        val manager = alarmManager ?: return
        val pending = pendingIntent(trigger, triggerAtMillis)
        if (canExact(manager)) {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pending)
        } else {
            AlarmManagerCompat.setAndAllowWhileIdle(manager, AlarmManager.RTC_WAKEUP, triggerAtMillis, pending)
        }
    }

    fun cancel(item: ScheduledReminder) {
        val uri = if (item.hasDataUri) {
            reminderUri(item.subscriptionId, item.cycleDueDate, item.kind, item.triggerAtMillis)
        } else null
        createPendingIntent(item.requestCode, uri)?.let {
            alarmManager?.cancel(it)
            it.cancel()
        }
    }

    /** One-shot test notification [delayMillis] from now — same receiver, no persisted state. */
    fun scheduleTest(subscriptionId: String, name: String, delayMillis: Long) {
        pendingTestJob.getAndSet(null)?.cancel()
        val manager = alarmManager
        if (manager != null && canExact(manager)) {
            val trigger = ReminderTrigger(
                subscriptionId = subscriptionId,
                subscriptionName = name,
                cycleDueDate = java.time.LocalDate.ofEpochDay(0),
                triggerAt = java.time.LocalDateTime.now(),
                kind = ReminderKind.CUSTOM,
                daysBefore = 0,
                amount = "",
                currencyCode = "",
                renewalType = io.github.submark.core.model.RenewalType.MANUAL,
                requestCode = TEST_REQUEST_CODE,
            )
            val at = System.currentTimeMillis() + delayMillis
            val pending = pendingIntent(trigger, null)
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        } else {
            val job = testScope.launch {
                delay(delayMillis)
                context.sendBroadcast(
                    Intent(context, PaymentReminderReceiver::class.java).apply {
                        action = PaymentReminderReceiver.ACTION_TEST
                    },
                )
            }
            pendingTestJob.getAndSet(job)?.cancel()
        }
    }

    private fun createPendingIntent(requestCode: Int, uri: Uri?): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, PaymentReminderReceiver::class.java).apply {
                action = PaymentReminderReceiver.ACTION_SHOW
                data = uri
            },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun pendingIntent(trigger: ReminderTrigger, millis: Long?): PendingIntent {
        val intent = Intent(context, PaymentReminderReceiver::class.java).apply {
            if (millis != null) {
                val due = trigger.cycleDueDate.toString()
                data = reminderUri(trigger.subscriptionId, due, trigger.kind.name, millis)
                putExtra(PaymentReminderReceiver.EXTRA_DUE, due)
                action = PaymentReminderReceiver.ACTION_SHOW
                putExtra(PaymentReminderReceiver.EXTRA_SUBSCRIPTION_ID, trigger.subscriptionId)
                putExtra(PaymentReminderReceiver.EXTRA_NAME, trigger.subscriptionName)
                putExtra(PaymentReminderReceiver.EXTRA_KIND, trigger.kind.name)
                putExtra(PaymentReminderReceiver.EXTRA_DAYS, trigger.daysBefore)
                putExtra(PaymentReminderReceiver.EXTRA_AMOUNT, trigger.amount)
                putExtra(PaymentReminderReceiver.EXTRA_REQUEST_CODE, trigger.requestCode)
                putExtra(PaymentReminderReceiver.EXTRA_RENEWAL_TYPE, trigger.renewalType.name)
            } else {
                action = PaymentReminderReceiver.ACTION_TEST
            }
        }
        return PendingIntent.getBroadcast(
            context,
            trigger.requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun reminderUri(id: String, due: String, kind: String, millis: Long): Uri =
        Uri.parse("submark://reminder").buildUpon().appendPath(id).appendPath(due)
            .appendPath(kind).appendPath(millis.toString()).build()

    companion object {
        const val TEST_REQUEST_CODE = 999_000_001
        const val TEST_DELAY_MILLIS = 5_000L
    }
}
