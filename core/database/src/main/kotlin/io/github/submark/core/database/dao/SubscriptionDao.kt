package io.github.submark.core.database.dao

import androidx.room.Dao
import androidx.room.Query
import io.github.submark.core.model.Subscription
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate

@Dao
interface SubscriptionDao : BaseDao<Subscription> {
    @Query("SELECT * FROM subscriptions ORDER BY name COLLATE NOCASE")
    fun observeAll(): Flow<List<Subscription>>

    @Query("SELECT * FROM subscriptions")
    suspend fun getAll(): List<Subscription>

    @Query("SELECT * FROM subscriptions WHERE id = :id")
    fun observe(id: String): Flow<Subscription?>

    @Query("SELECT * FROM subscriptions WHERE id = :id")
    suspend fun get(id: String): Subscription?

    @Query("SELECT * FROM subscriptions WHERE parentId = :parentId ORDER BY name COLLATE NOCASE")
    fun observeChildren(parentId: String): Flow<List<Subscription>>

    @Query("SELECT * FROM subscriptions WHERE parentId = :parentId")
    suspend fun getChildren(parentId: String): List<Subscription>

    /** Active recurring subscriptions with a due date on or before [date]; drives auto-mark and expiry. */
    @Query(
        """SELECT id FROM subscriptions WHERE status = 'ACTIVE' AND kind = 'REGULAR'
           AND nextPaymentDate IS NOT NULL AND nextPaymentDate <= :date""",
    )
    suspend fun getActiveDueOnOrBefore(date: LocalDate): List<String>

    @Query("SELECT id FROM subscriptions WHERE status = 'ACTIVE' AND endDate IS NOT NULL AND endDate < :today")
    suspend fun getActiveExpired(today: LocalDate): List<String>

    @Query("SELECT * FROM subscriptions WHERE appStoreId = :appStoreId AND id != :excludeId LIMIT 1")
    suspend fun findByAppStoreId(appStoreId: String, excludeId: String): Subscription?

    @Query("UPDATE subscriptions SET categoryId = :toId WHERE categoryId = :fromId")
    suspend fun moveCategory(fromId: String, toId: String)

    @Query("UPDATE subscriptions SET calendarEventId = :eventId WHERE id = :id")
    suspend fun updateCalendarEventId(id: String, eventId: Long?): Int

    @Query("UPDATE subscriptions SET calendarSyncEnabled = :enabled, calendarEventId = :eventId WHERE id = :id")
    suspend fun updateCalendarSync(id: String, enabled: Boolean, eventId: Long?): Int

    @Query("DELETE FROM subscriptions WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM subscriptions")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM subscriptions WHERE currencyCode = :code")
    suspend fun countWithCurrency(code: String): Int

    @Query("UPDATE subscriptions SET paymentMethodId = NULL WHERE paymentMethodId = :methodId")
    suspend fun clearPaymentMethod(methodId: String)

    @Query("UPDATE subscriptions SET paymentMethodId = NULL WHERE paymentMethodId IN (SELECT id FROM payment_methods WHERE isSystem = 0)")
    suspend fun clearCustomPaymentMethods()
}
