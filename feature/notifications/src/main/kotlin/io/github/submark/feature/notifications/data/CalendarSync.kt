package io.github.submark.feature.notifications.data

import android.Manifest
import android.net.Uri
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.data.repository.SubscriptionRepository
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.database.dao.SubscriptionDao
import io.github.submark.core.domain.BillingCalculator
import io.github.submark.core.model.CycleUnit
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.SubscriptionStatus
import io.github.submark.core.ui.format.MoneyFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Result of a calendar sync attempt, surfaced on the reminder/settings screens. */
enum class CalendarSyncResult { SYNCED, REMOVED, DISABLED, NO_PERMISSION, FAILED }

/**
 * Syncs subscriptions to an app-owned local "SubMark" calendar (CalendarContract): one recurring
 * event per subscription with an RRULE from the billing cycle; single-cycle subscriptions get one
 * all-day event. Updates on change, deletes when disabled/deleted.
 */
@Singleton
class CalendarSyncManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: SubscriptionRepository,
    private val subscriptionDao: SubscriptionDao,
    private val settings: SettingsRepository,
) {
    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    suspend fun isGloballyEnabled(): Boolean = settings.settings.first().notifications.calendarSyncEnabled

    private val mutex = Mutex()

    suspend fun syncAll() = sync(null)

    private suspend fun <T> serialized(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { mutex.withLock { block() } }

    /** Syncs (or cleans up) the subscriptions with [ids]. [ids] null = everything. */
    suspend fun sync(ids: Set<String>?) = serialized {
        val globallyOn = isGloballyEnabled()
        val subs = if (ids == null) repository.getAll() else ids.mapNotNull { repository.get(it) }
        subs.forEach { syncOne(it, globallyOn) }
        if (ids == null || subs.size < ids.size) {
            removeOrphans(repository.getAll())
        }
    }

    /** Toggles sync for one subscription, applying/removing its event immediately. */
    suspend fun setEnabledFor(subscriptionId: String, enabled: Boolean): CalendarSyncResult = serialized {
        val sub = repository.get(subscriptionId) ?: return@serialized CalendarSyncResult.FAILED
        if (subscriptionDao.updateCalendarSync(sub.id, enabled, sub.calendarEventId) == 0) {
            return@serialized CalendarSyncResult.FAILED
        }
        val result = syncOne(sub.copy(calendarSyncEnabled = enabled), isGloballyEnabled())
        if (!enabled) CalendarSyncResult.REMOVED else result
    }

    private suspend fun syncOne(sub: Subscription, globallyOn: Boolean): CalendarSyncResult = withContext(Dispatchers.IO) {
        val wanted = globallyOn && sub.calendarSyncEnabled && sub.id.isNotEmpty() &&
            sub.status == SubscriptionStatus.ACTIVE &&
            sub.kind != SubscriptionKind.WISHLIST && sub.kind != SubscriptionKind.LIFETIME &&
            (sub.nextPaymentDate != null)
        val existing = sub.calendarEventId
        if (!wanted) {
            if (existing != null) {
                removeEvent(existing, eventUri(sub), legacyTitle = sub.name)
                persistEventId(sub, null)
            }
            return@withContext if (!globallyOn || !sub.calendarSyncEnabled) CalendarSyncResult.DISABLED else CalendarSyncResult.REMOVED
        }
        if (!hasPermission()) return@withContext CalendarSyncResult.NO_PERMISSION
        runCatching {
            val calendarId = ensureCalendar()
            val dayStart = (sub.nextPaymentDate ?: sub.startDate).toEpochDay() * 86_400_000L
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.CUSTOM_APP_PACKAGE, context.packageName)
                put(CalendarContract.Events.CUSTOM_APP_URI, eventUri(sub))
                put(CalendarContract.Events.TITLE, sub.name)
                put(CalendarContract.Events.DESCRIPTION, MoneyFormatter.format(sub.price, sub.currencyCode))
                put(CalendarContract.Events.DTSTART, dayStart)
                put(CalendarContract.Events.DTEND, dayStart + 86_400_000L)
                put(CalendarContract.Events.ALL_DAY, 1)
                put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
                val rrule = rruleOf(sub)
                if (rrule != null) {
                    val fullRrule = sub.endDate?.let {
                        rrule + ";UNTIL=" + it.toString().replace("-", "") + "T235959Z"
                    } ?: rrule
                    put(CalendarContract.Events.RRULE, fullRrule)
                } else {
                    putNull(CalendarContract.Events.RRULE)
                }
            }
            val updated = existing != null && mutateOwned(calendarId, existing, eventUri(sub), sub.name) { args ->
                context.contentResolver.update(CalendarContract.Events.CONTENT_URI, values, EVENT_SELECTION, args)
            }
            if (!updated) {
                val eventId = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
                    ?.lastPathSegment?.toLongOrNull() ?: return@withContext CalendarSyncResult.FAILED
                if (!persistEventId(sub, eventId)) {
                    removeEvent(eventId, eventUri(sub), calendarId)
                    return@withContext CalendarSyncResult.REMOVED
                }
            }
            CalendarSyncResult.SYNCED
        }.getOrElse { CalendarSyncResult.FAILED }
    }

    private fun rruleOf(sub: Subscription): String? {
        if (sub.isSingleCycle) return null
        val cycle = BillingCalculator.cycleLength(sub.billingCycle, sub.customCycleCount, sub.customCycleUnit) ?: return null
        val freq = when (cycle.unit) {
            CycleUnit.DAY -> "DAILY"
            CycleUnit.WEEK -> "WEEKLY"
            CycleUnit.MONTH -> "MONTHLY"
            CycleUnit.YEAR -> "YEARLY"
        }
        val base = "FREQ=$freq"
        return if (cycle.count > 1) "$base;INTERVAL=${cycle.count}" else base
    }

    private suspend fun persistEventId(sub: Subscription, eventId: Long?): Boolean =
        subscriptionDao.updateCalendarEventId(sub.id, eventId) > 0

    private fun eventUri(sub: Subscription) = EVENT_PREFIX + Uri.encode(sub.id)

    private fun mutateOwned(
        calendarId: Long, eventId: Long, uri: String, legacyTitle: String?, mutate: (Array<String>) -> Int,
    ): Boolean {
        val args = arrayOf(calendarId.toString(), context.packageName, eventId.toString(), uri)
        if (mutate(args) > 0) return true
        // Claim only an unmarked legacy row referenced by this subscription. Orphans never qualify.
        if (legacyTitle == null) return false
        val markers = ContentValues().apply {
            put(CalendarContract.Events.CUSTOM_APP_PACKAGE, context.packageName)
            put(CalendarContract.Events.CUSTOM_APP_URI, uri)
        }
        val claimed = context.contentResolver.update(
            CalendarContract.Events.CONTENT_URI, markers, LEGACY_SELECTION,
            arrayOf(calendarId.toString(), eventId.toString(), legacyTitle),
        )
        return claimed == 1 && mutate(args) > 0
    }

    private fun removeEvent(eventId: Long, uri: String, calendarId: Long? = null, legacyTitle: String? = null) {
        if (!hasPermission()) return
        runCatching {
            val owner = calendarId ?: findCalendarId() ?: return
            mutateOwned(owner, eventId, uri, legacyTitle) { args ->
                context.contentResolver.delete(CalendarContract.Events.CONTENT_URI, EVENT_SELECTION, args)
            }
        }
    }

    private fun removeOrphans(current: List<Subscription>) {
        if (!hasPermission()) return
        val keep = current.associate { eventUri(it) to it.calendarEventId }
        runCatching {
            val calendarId = findCalendarId() ?: return
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID, CalendarContract.Events.CUSTOM_APP_URI),
                OWNER_SELECTION,
                arrayOf(calendarId.toString(), context.packageName),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val uri = cursor.getString(1) ?: continue
                    if (uri.startsWith(EVENT_PREFIX) && uri.length > EVENT_PREFIX.length && keep[uri] != id) {
                        removeEvent(id, uri, calendarId)
                    }
                }
            }
        }
    }

    private fun findCalendarId(): Long? {
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
            arrayOf(ACCOUNT_NAME, CalendarContract.ACCOUNT_TYPE_LOCAL),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getLong(0)
        }
        return null
    }

    /** Id of the app-owned local calendar, creating it when missing. */
    @Suppress("SameParameterValue")
    private fun ensureCalendar(): Long {
        findCalendarId()?.let { return it }
        val values = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT_NAME)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, "SubMark")
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CALENDAR_DISPLAY)
            put(CalendarContract.Calendars.CALENDAR_COLOR, 0xFF3F51B5.toInt())
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, ACCOUNT_NAME)
            put(CalendarContract.Calendars.SYNC_EVENTS, 0)
            put(CalendarContract.Calendars.VISIBLE, 1)
        }
        val insertUri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT_NAME)
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            .build()
        val uri = context.contentResolver.insert(insertUri, values)
            ?: error("could not create SubMark calendar")
        return uri.lastPathSegment!!.toLong()
    }

    companion object {
        private const val EVENT_PREFIX = "submark://subscription/"
        private const val OWNER_SELECTION =
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.CUSTOM_APP_PACKAGE} = ?"
        internal const val EVENT_SELECTION =
            "$OWNER_SELECTION AND ${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.CUSTOM_APP_URI} = ?"
        internal const val LEGACY_SELECTION =
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events._ID} = ? AND " +
                "${CalendarContract.Events.CUSTOM_APP_PACKAGE} IS NULL AND ${CalendarContract.Events.CUSTOM_APP_URI} IS NULL AND " +
                "${CalendarContract.Events.TITLE} = ?"
        const val ACCOUNT_NAME = "submark_local"
        const val CALENDAR_DISPLAY = "SubMark"
    }
}
