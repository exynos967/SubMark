package io.github.submark.core.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.time.TimeProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class TodayFlowTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun ticksAtLocalMidnightAcrossShortDstDay() = runTest {
        val start = Instant.parse("2026-03-08T04:59:59Z")
        val clock = object : TimeProvider {
            override fun now() = start.plusMillis(testScheduler.currentTime)
            override fun zone() = ZoneId.of("America/New_York")
            override fun today() = LocalDate.ofInstant(now(), zone())
        }
        val days = clock.todayFlow().take(3).toList()
        assertThat(days.map { it.dayOfMonth }).containsExactly(7, 8, 9).inOrder()
        assertThat(testScheduler.currentTime).isEqualTo(1000L + 23 * 3600000L)
    }
}
