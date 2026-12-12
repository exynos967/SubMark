package io.github.submark.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import io.github.submark.core.model.PriceCheckResult
import java.time.Instant
import androidx.room.Upsert
import io.github.submark.core.model.ApiBudgetConfig
import io.github.submark.core.model.IconRepository
import io.github.submark.core.model.PopularRepository
import io.github.submark.core.model.PriceMonitor
import io.github.submark.core.model.PriceRecord
import io.github.submark.core.model.ServiceConnection
import kotlinx.coroutines.flow.Flow

@Dao
interface PriceMonitorDao : BaseDao<PriceMonitor> {
    @Query("SELECT * FROM price_monitors")
    fun observeAll(): Flow<List<PriceMonitor>>

    @Query("SELECT * FROM price_monitors")
    suspend fun getAll(): List<PriceMonitor>

    @Query("SELECT * FROM price_monitors WHERE subscriptionId = :subscriptionId")
    fun observe(subscriptionId: String): Flow<PriceMonitor?>

    @Query("SELECT * FROM price_records WHERE subscriptionId = :subscriptionId ORDER BY checkedAt DESC")
    fun observeRecords(subscriptionId: String): Flow<List<PriceRecord>>

    @Query("SELECT * FROM price_records")
    suspend fun getAllRecords(): List<PriceRecord>

    @Query("SELECT * FROM price_records WHERE subscriptionId = :subscriptionId AND region = :region ORDER BY checkedAt DESC LIMIT 1")
    suspend fun latestRecord(subscriptionId: String, region: String): PriceRecord?

    @Query("SELECT * FROM price_monitors WHERE subscriptionId = :id")
    suspend fun get(id: String): PriceMonitor?

    @Query("UPDATE price_monitors SET enabled = 0 WHERE subscriptionId = :id")
    suspend fun disable(id: String)

    @Query("""UPDATE price_monitors SET lastCheckAt = :now, lastCheckResult = :result
        WHERE subscriptionId = :id AND enabled = 1 AND appStoreId = :appId
        AND EXISTS (SELECT 1 FROM subscriptions WHERE id = :id AND kind = 'WISHLIST' AND appStoreId = :appId)""")
    suspend fun updateCheck(id: String, appId: String, now: Instant, result: PriceCheckResult): Int

    @Transaction
    suspend fun finishCheck(before: PriceMonitor, now: Instant, result: PriceCheckResult, records: List<PriceRecord>): Boolean {
        if (get(before.subscriptionId) != before) return false
        if (updateCheck(before.subscriptionId, before.appStoreId, now, result) != 1) return false
        upsertRecords(records)
        return true
    }

    @Upsert suspend fun upsertRecords(items: List<PriceRecord>)

    @Query("SELECT COUNT(*) FROM price_records")
    fun observeRecordCount(): Flow<Int>

    @Query("DELETE FROM price_records")
    suspend fun clearRecords()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoreRecords(items: List<PriceRecord>): List<Long>

    @Query("DELETE FROM price_monitors")
    suspend fun deleteAll()
}

@Dao
interface PopularRepositoryDao : BaseDao<PopularRepository> {
    @Query("SELECT * FROM popular_repositories ORDER BY sortOrder ASC, id ASC")
    fun observeAll(): Flow<List<PopularRepository>>

    @Query("SELECT * FROM popular_repositories ORDER BY sortOrder ASC, id ASC")
    suspend fun getAll(): List<PopularRepository>

    @Query("""UPDATE popular_repositories SET lastFetchedAt = :now, lastError = :error,
        entryCount = COALESCE(:count, entryCount) WHERE id = :id AND url = :url AND enabled = 1""")
    suspend fun recordFetch(id: String, url: String, now: Instant, count: Int?, error: String?): Int

    @Query("UPDATE popular_repositories SET lastFetchedAt = NULL, lastError = NULL")
    suspend fun clearFetchState()

    @Query("DELETE FROM popular_repositories")
    suspend fun deleteAll()
}

@Dao
interface IconRepositoryDao : BaseDao<IconRepository> {
    @Query("SELECT * FROM icon_repositories ORDER BY name COLLATE NOCASE")
    fun observeAll(): Flow<List<IconRepository>>

    @Query("SELECT * FROM icon_repositories")
    suspend fun getAll(): List<IconRepository>

    @Query("UPDATE icon_repositories SET lastFetchedAt = :now, iconCount = :count WHERE id = :id AND url = :url")
    suspend fun recordFetch(id: String, url: String, now: Instant, count: Int): Int

    @Query("DELETE FROM icon_repositories")
    suspend fun deleteAll()
}

@Dao
interface ApiBudgetDao : BaseDao<ApiBudgetConfig> {
    @Update suspend fun update(item: ApiBudgetConfig): Int

    @Query("UPDATE api_budget_configs SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("UPDATE api_budget_configs SET snapshotJson = :snapshot, lastUpdatedAt = :now, lastError = :error WHERE id = :id")
    suspend fun recordRefresh(id: String, snapshot: String?, now: Instant?, error: String?): Int

    @Transaction
    suspend fun refreshIfCurrent(before: ApiBudgetConfig, after: ApiBudgetConfig): Boolean =
        get(before.id) == before && recordRefresh(before.id, after.snapshotJson, after.lastUpdatedAt, after.lastError) == 1

    @Query("SELECT * FROM api_budget_configs ORDER BY createdAt")
    fun observeAll(): Flow<List<ApiBudgetConfig>>

    @Query("SELECT * FROM api_budget_configs")
    suspend fun getAll(): List<ApiBudgetConfig>

    @Query("SELECT * FROM api_budget_configs WHERE id = :id")
    suspend fun get(id: String): ApiBudgetConfig?

    @Query("DELETE FROM api_budget_configs")
    suspend fun deleteAll()
}

@Dao
interface ServiceConnectionDao : BaseDao<ServiceConnection> {
    @Update suspend fun update(item: ServiceConnection): Int

    @Query("UPDATE service_connections SET url = :safe WHERE id = :id AND url = :original")
    suspend fun redactUrl(id: String, original: String, safe: String): Int

    @Query("UPDATE service_connections SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("UPDATE service_connections SET snapshotJson = :snapshot, lastRefreshAt = :now, lastError = :error WHERE id = :id")
    suspend fun recordRefresh(id: String, snapshot: String?, now: Instant?, error: String?): Int

    @Transaction
    suspend fun refreshIfCurrent(before: ServiceConnection, after: ServiceConnection): Boolean =
        get(before.id) == before && recordRefresh(before.id, after.snapshotJson, after.lastRefreshAt, after.lastError) == 1

    @Query("SELECT * FROM service_connections ORDER BY sortOrder, createdAt")
    fun observeAll(): Flow<List<ServiceConnection>>

    @Query("SELECT * FROM service_connections")
    suspend fun getAll(): List<ServiceConnection>

    @Query("SELECT * FROM service_connections WHERE id = :id")
    suspend fun get(id: String): ServiceConnection?

    @Query("DELETE FROM service_connections")
    suspend fun deleteAll()
}
