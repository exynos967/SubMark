package io.github.submark.feature.notifications

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.submark.core.model.RenewalType
import io.github.submark.feature.notifications.data.ReminderAlarmScheduler
import io.github.submark.feature.notifications.data.ReminderKind
import io.github.submark.feature.notifications.data.ReminderTrigger
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import io.github.submark.feature.notifications.data.toScheduled
import java.time.ZoneOffset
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
            subscriptionId = "Aa",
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

        val other = trigger.copy(subscriptionId = "BB")
        val item = trigger.toScheduled(ZoneOffset.UTC)
        scheduler.schedule(trigger, item.triggerAtMillis)
        scheduler.schedule(other, item.triggerAtMillis)
        assertThat(shadowAlarm.scheduledAlarms).hasSize(2)
        scheduler.cancel(item)
        assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
        val remaining = shadowOf(shadowAlarm.scheduledAlarms.single().operation).savedIntent
        assertThat(remaining.data?.pathSegments?.first()).isEqualTo("BB")
        assertThat(remaining.getStringExtra("submark.notification.cycleDueDate")).isEqualTo(item.cycleDueDate)
        scheduler.cancel(other.toScheduled(ZoneOffset.UTC))
        assertThat(shadowAlarm.scheduledAlarms).isEmpty()
    }
}
