package io.github.submark.core.data.time

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/** Single source of "now" so billing logic is testable. Never call `LocalDate.now()` directly. */
interface TimeProvider {
    fun elapsedRealtimeMs(): Long = android.os.SystemClock.elapsedRealtime()
    fun today(): LocalDate
    fun todayFlow(): Flow<LocalDate> = midnightTicks()
    fun now(): Instant
    fun zone(): ZoneId
}

@Singleton
class SystemTimeProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : TimeProvider {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun todayFlow(): Flow<LocalDate> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { trySend(Unit) }
        }
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) { trySend(Unit) }
        }
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(observer)
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
        trySend(Unit)
        awaitClose {
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
        }
    }.flowOn(Dispatchers.Main.immediate)
        .flatMapLatest { midnightTicks() }
        .distinctUntilChanged()

    override fun zone(): ZoneId = ZoneId.systemDefault()
    override fun now(): Instant = Instant.now()
    override fun today(): LocalDate = LocalDate.now(zone())
}

// Recompute local midnight on every tick: DST days need not last 24 hours.
private fun TimeProvider.midnightTicks(): Flow<LocalDate> = flow {
    while (true) {
        val day = today()
        emit(day)
        val midnight = day.plusDays(1).atStartOfDay(zone()).toInstant()
        delay(Duration.between(now(), midnight).toMillis().coerceAtLeast(1))
    }
}
