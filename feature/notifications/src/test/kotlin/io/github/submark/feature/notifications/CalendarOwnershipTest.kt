package io.github.submark.feature.notifications

import android.database.sqlite.SQLiteDatabase
import io.github.submark.feature.notifications.data.CalendarSyncManager
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.google.common.truth.Truth.assertThat

@RunWith(RobolectricTestRunner::class)
class CalendarOwnershipTest {
    @Test fun onlyMatchingUnmarkedLocalEventCanBeClaimed() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE events (_id INTEGER, calendar_id INTEGER, title TEXT, customAppPackage TEXT, customAppUri TEXT)")
            db.execSQL("INSERT INTO events VALUES (9, 3, 'Music', NULL, NULL)")
            val marker = android.content.ContentValues().apply {
                put("customAppPackage", "app")
                put("customAppUri", "submark://subscription/A")
            }
            fun claim(calendar: String, id: String, title: String) = db.update(
                "events", marker, CalendarSyncManager.LEGACY_SELECTION, arrayOf(calendar, id, title),
            )
            assertThat(claim("4", "9", "Music")).isEqualTo(0)
            assertThat(claim("3", "8", "Music")).isEqualTo(0)
            assertThat(claim("3", "9", "Manual")).isEqualTo(0)
            assertThat(claim("3", "9", "Music")).isEqualTo(1)
            assertThat(claim("3", "9", "Music")).isEqualTo(0)
            assertThat(db.delete("events", CalendarSyncManager.EVENT_SELECTION,
                arrayOf("3", "app", "9", "submark://subscription/A"))).isEqualTo(1)
        }
    }

    @Test fun mutationsRequireCalendarPackageAndSubscription() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE events (_id INTEGER, calendar_id INTEGER, customAppPackage TEXT, customAppUri TEXT)")
            db.execSQL("INSERT INTO events VALUES (9, 3, 'app', 'submark://subscription/A')")
            fun delete(calendar: String, pkg: String, sub: String) = db.delete(
                "events", CalendarSyncManager.EVENT_SELECTION,
                arrayOf(calendar, pkg, "9", "submark://subscription/$sub"),
            )
            assertThat(delete("4", "app", "A")).isEqualTo(0)
            assertThat(delete("3", "other", "A")).isEqualTo(0)
            assertThat(delete("3", "app", "B")).isEqualTo(0)
            assertThat(delete("3", "app", "A")).isEqualTo(1)
        }
    }
}
