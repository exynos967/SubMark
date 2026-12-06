package io.github.submark.feature.notifications

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.submark.core.model.RenewalType
import io.github.submark.feature.notifications.data.PaymentReminderReceiver
import io.github.submark.feature.notifications.data.ReminderAlarmScheduler
import io.github.submark.feature.notifications.data.ReminderKind
import io.github.submark.feature.notifications.data.ReminderTrigger
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

@RunWith(RobolectricTestRunner::class)
class ReminderAlarmSchedulerTest {

    @Test
    fun `cancel matches ACTION_SHOW PendingIntent and removes scheduled alarm`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val shadowAlarm = shadowOf(alarmManager)
        val scheduler = ReminderAlarmScheduler(context)

        val requestCode = 4242
        val trigger = ReminderTrigger(
            subscriptionId = "sub-1",
            subscriptionName = "Netflix",
            cycleDueDate = LocalDate.of(2026, 12, 20),
            triggerAt = LocalDateTime.of(LocalDate.of(2026, 12, 17), LocalTime.of(9, 0)),
            kind = ReminderKind.ADVANCE,
            daysBefore = 3,
            amount = "$15.99",
            currencyCode = "USD",
            renewalType = RenewalType.AUTO,
            requestCode = requestCode,
        )

        scheduler.schedule(trigger, System.currentTimeMillis() + 60_000L)
        assertThat(shadowAlarm.scheduledAlarms).hasSize(1)

        val existingBefore = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, PaymentReminderReceiver::class.java).apply {
                action = PaymentReminderReceiver.ACTION_SHOW
            },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        assertThat(existingBefore).isNotNull()

        scheduler.cancel(requestCode)

        assertThat(shadowAlarm.scheduledAlarms).isEmpty()
        val existingAfter = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, PaymentReminderReceiver::class.java).apply {
                action = PaymentReminderReceiver.ACTION_SHOW
            },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        assertThat(existingAfter).isNull()
    }
}
