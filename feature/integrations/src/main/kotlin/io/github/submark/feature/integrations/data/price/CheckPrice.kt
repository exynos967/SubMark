package io.github.submark.feature.integrations.data.price

import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.database.dao.PriceMonitorDao
import io.github.submark.core.database.dao.SubscriptionDao
import io.github.submark.core.model.PriceCheckResult
import io.github.submark.core.model.PriceMonitor
import io.github.submark.core.model.PriceRecord
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.feature.integrations.data.itunes.ItunesService
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CheckPrice @Inject constructor(
    private val monitors: PriceMonitorDao,
    private val subscriptions: SubscriptionDao,
    private val itunes: ItunesService,
    private val time: TimeProvider,
) {
    private val active = ConcurrentHashMap.newKeySet<String>()

    data class Outcome(val succeeded: Int, val failed: Int)

    suspend fun run(
        monitor: PriceMonitor,
        onDrop: suspend (String, PriceRecord, PriceRecord, Double) -> Unit = { _, _, _, _ -> },
    ): Outcome? {
        val id = monitor.subscriptionId
        if (!active.add(id)) return null
        try {
            if (!monitor.enabled || monitors.get(id) != monitor) return null
            val sub = subscriptions.get(id) ?: return null
            if (sub.kind != SubscriptionKind.WISHLIST || sub.appStoreId != monitor.appStoreId ||
                (monitor.appStoreId.toLongOrNull() ?: 0) <= 0
            ) return null
            val regions = monitor.regions.map { it.uppercase() }.distinct()
            val records = regions.mapNotNull { region ->
                val price = itunes.lookupPrice(monitor.appStoreId, region).getOrNull() ?: return@mapNotNull null
                PriceRecord(
                    subscriptionId = id, region = region, price = price.price, currencyCode = price.currency,
                    formattedPrice = price.formattedPrice, checkedAt = time.now(),
                )
            }
            val result = when {
                records.isEmpty() -> PriceCheckResult.FAILED
                records.size < regions.size -> PriceCheckResult.PARTIAL
                else -> PriceCheckResult.SUCCESS
            }
            val previous = records.associateWith { monitors.latestRecord(id, it.region) }
            if (!monitors.finishCheck(monitor, time.now(), result, records)) return null
            for (record in records) {
                val last = previous[record] ?: continue
                val drop = PriceCheck.dropPercent(last, record) ?: continue
                onDrop(sub.name, last, record, drop)
            }
            return Outcome(records.size, regions.size - records.size)
        } finally {
            active.remove(id)
        }
    }
}
