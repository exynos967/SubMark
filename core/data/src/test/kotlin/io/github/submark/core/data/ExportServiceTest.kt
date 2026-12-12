package io.github.submark.core.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.data.service.SubscriptionDraft
import io.github.submark.core.domain.CurrencyConverter
import io.github.submark.core.model.Currency
import io.github.submark.core.model.ExportBundle
import io.github.submark.core.model.PaymentKind
import io.github.submark.core.model.RateMode
import io.github.submark.core.model.RestoreMode
import io.github.submark.core.model.SharedMember
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.model.WalletKind
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.math.BigDecimal
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
class ExportServiceTest {
    private lateinit var h: TestHarness

    @Before fun setUp() = runTest {
        h = TestHarness(LocalDate.of(2026, 3, 15))
        h.seeder.seed()
    }

    @After fun tearDown() = h.close()

    private suspend fun populate(): String {
        val tag = h.tags.create("Streaming").orFail()
        val wallet = h.wallets.create("Card", WalletKind.BALANCE_TRACKED, "USD", BigDecimal("100")).orFail()
        val id = h.create(
            SubscriptionDraft(h.subscription(start = LocalDate.of(2026, 1, 10), walletId = wallet.id), tagIds = listOf(tag.id), generateHistory = true),
        )
        h.subscriptions.markPaid(id, newCycle = false).orFail()
        h.shared.enable(id, "Me").orFail()
        h.shared.addMember(SharedMember(subscriptionId = id, name = "Alex", joinedAt = h.time.today, createdAt = h.time.now(), updatedAt = h.time.now())).orFail()
        return id
    }

    @Test fun calendarIdsNeverCrossDevices() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription()))
        h.db.subscriptionDao().upsert(h.get(id).copy(calendarEventId = 42L))
        val exported = h.export.export()
        val row = exported.subscriptions.single()
        assertThat(row.calendarEventId).isNull()
        val foreign = exported.copy(subscriptions = listOf(row.copy(calendarEventId = 99L)))
        for (mode in listOf(RestoreMode.MERGE, RestoreMode.REPLACE_MATCHING)) {
            h.export.import(foreign, mode).orFail()
            assertThat(h.get(id).calendarEventId).isEqualTo(42L)
        }
        h.export.import(foreign, RestoreMode.EXACT).orFail()
        assertThat(h.get(id).calendarEventId).isNull()
    }

    private fun ExportBundle.normalized() = copy(createdAt = java.time.Instant.EPOCH)

    @Test fun exactRoundTrip_restoresIdenticalData() = runTest {
        val id = populate()
        val original = h.export.export()
        val decoded = h.export.decode(h.export.encode(original)).orFail()
        assertThat(decoded).isEqualTo(original)

        // Diverge: delete a subscription, add another one.
        h.subscriptions.delete(id).orFail()
        h.create(SubscriptionDraft(h.subscription(name = "Extra")))
        h.listener.calls.clear()

        val result = h.export.import(decoded, RestoreMode.EXACT).orFail()

        assertThat(result.counts["subscriptions"]).isEqualTo(original.subscriptions.size)
        assertThat(result.counts["paymentRecords"]).isEqualTo(original.paymentRecords.size)
        val restored = h.export.export()
        fun <T> sameRows(a: List<T>, b: List<T>) = assertThat(a).containsExactlyElementsIn(b)
        sameRows(restored.subscriptions, original.subscriptions)
        sameRows(restored.paymentRecords, original.paymentRecords)
        sameRows(restored.walletTransactions, original.walletTransactions)
        sameRows(restored.wallets, original.wallets)
        sameRows(restored.sharedMembers, original.sharedMembers)
        sameRows(restored.subscriptionTags, original.subscriptionTags)
        sameRows(restored.categories, original.categories)
        sameRows(restored.currencies, original.currencies)
        assertThat(h.listener.calls).containsExactly(null)
    }

    @Test fun merge_insertsOnlyMissingIds() = runTest {
        populate()
        val bundle = h.export.export()
        val merged = h.export.import(bundle, RestoreMode.MERGE).orFail()
        assertThat(merged.isEmpty).isTrue()

        val replaced = h.export.import(bundle, RestoreMode.REPLACE_MATCHING).orFail()
        assertThat(replaced.counts["subscriptions"]).isEqualTo(bundle.subscriptions.size)
    }

    @Test fun decode_rejectsNewerVersion() {
        val text = """{"exportVersion":99,"appVersion":"x","createdAt":"2026-01-01T00:00:00Z"}"""
        assertThat(h.export.decode(text).isSuccess).isFalse()
    }

    /** Backups from before stored value and the fixed payment day were removed still restore, converted like the migrations. */
    @Test fun decode_upgradesStoredValueFromOlderVersions() = runTest {
        populate()
        val root = Json.parseToJsonElement(h.export.encode(h.export.export())).jsonObject
        fun JsonElement.withKind(kind: String, vararg extra: Pair<String, JsonElement>) =
            JsonArray(jsonArray.map { JsonObject(it.jsonObject + ("kind" to JsonPrimitive(kind)) + extra) })
        val legacy = JsonObject(
            root + mapOf(
                "subscriptions" to root.getValue("subscriptions").withKind("STORED_VALUE", "storedValueBalance" to JsonPrimitive("30"), "fixedPaymentDay" to JsonPrimitive(1)),
                "paymentRecords" to root.getValue("paymentRecords").withKind("STORED_VALUE_DEPOSIT"),
                "storedValueRecords" to JsonArray(listOf(JsonObject(mapOf("id" to JsonPrimitive("r"))))),
            ),
        )

        val bundle = h.export.decode(legacy.toString()).orFail()

        assertThat(bundle.subscriptions).isNotEmpty()
        assertThat(bundle.subscriptions.map { it.kind }.toSet()).containsExactly(SubscriptionKind.REGULAR)
        assertThat(bundle.paymentRecords).isNotEmpty()
        assertThat(bundle.paymentRecords.map { it.kind }.toSet()).containsExactly(PaymentKind.IN_APP_PURCHASE)
        val scheduled = bundle.subscriptions.filter { it.nextPaymentDate != null }
        assertThat(scheduled).isNotEmpty()
        assertThat(scheduled.all { it.cycleAnchorDate == it.nextPaymentDate }).isTrue()
    }

    @Test fun mergeAndReplace_handleSameTagNameWithDifferentId() = runTest {
        populate()
        val exported = h.export.export()
        val originalTag = exported.tags.single { it.name == "Streaming" }
        val newTagId = io.github.submark.core.model.newId()
        val newSubId = io.github.submark.core.model.newId()
        val clonedSub = exported.subscriptions.first().copy(id = newSubId, name = "Cloned")
        val conflictingBundle = exported.copy(
            tags = listOf(originalTag.copy(id = newTagId)),
            subscriptions = listOf(clonedSub),
            subscriptionTags = listOf(io.github.submark.core.model.SubscriptionTag(newSubId, newTagId)),
            tagFolderTags = emptyList(),
            paymentRecords = emptyList(),
            walletTransactions = emptyList(),
            sharedConfigs = emptyList(),
            sharedMembers = emptyList(),
        )

        h.export.import(conflictingBundle, RestoreMode.MERGE).orFail()
        assertThat(h.db.tagDao().getTagIds(newSubId)).containsExactly(originalTag.id)

        h.export.import(conflictingBundle, RestoreMode.REPLACE_MATCHING).orFail()
        assertThat(h.db.tagDao().getTagIds(newSubId)).containsExactly(originalTag.id)
    }

    @Test fun decimal64CustomRateSurvivesRoomAndBackupRoundTrip() = runTest {
        val rate = CurrencyConverter.usdRateFromDefault(BigDecimal("0.00000123456789"), BigDecimal("1.23456789"))
        assertThat(rate.scale()).isEqualTo(21)
        val currency = Currency(
            code = "XTS", name = "Test", symbol = "X", isCustom = true, usdRate = rate, rateMode = RateMode.MANUAL,
        )
        val dao = h.db.currencyDao()
        dao.upsert(currency)
        assertThat(dao.get(currency.code)).isEqualTo(currency)
        val decoded = h.export.decode(h.export.encode(h.export.export())).orFail()
        assertThat(decoded.currencies.single { it.code == currency.code }).isEqualTo(currency)
    }

    @Test fun expandedRoomPriceCanBeExportedAgain() = runTest {
        val sub = h.subscription(price = "9".repeat(30) + "e18")
        val bundle = h.export.export().copy(subscriptions = listOf(sub))
        h.export.import(bundle, RestoreMode.MERGE).orFail()
        val stored = h.get(sub.id).price
        assertThat(stored.scale()).isEqualTo(0)
        assertThat(stored.precision()).isEqualTo(48)
        assertThat(stored.compareTo(sub.price)).isEqualTo(0)
        val decoded = h.export.decode(h.export.encode(h.export.export())).orFail()
        assertThat(decoded.subscriptions.single().price).isEqualTo(stored)
    }

    @Test fun extremeExponentsFailBeforeRestoreOrDatabaseConversion() = runTest {
        val id = h.create(SubscriptionDraft(h.subscription()))
        val before = h.export.export()
        val encoded = h.export.encode(before)
        val oversized = listOf("1e100000", "1e-100000", "1e80", "1e-79", "-1e79", "1".repeat(81))
        for (price in oversized + "0".repeat(81)) {
            val text = encoded.replace("\"price\":\"10\"", "\"price\":\"$price\"")
            assertThat((h.export.decode(text).errorOrNull() as DataError.Invalid).reason)
                .isEqualTo(InvalidReason.MALFORMED_EXPORT)
        }
        for (price in oversized) {
            val invalid = before.copy(subscriptions = listOf(h.get(id).copy(price = BigDecimal(price))))
            val error = h.export.import(invalid, RestoreMode.EXACT).errorOrNull() as DataError.Invalid
            assertThat(error.reason).isEqualTo(InvalidReason.MALFORMED_EXPORT)
        }
        assertThat(h.get(id)).isEqualTo(before.subscriptions.single())
    }

    @Test fun negativePaymentRejectedBeforeEveryRestoreMode() = runTest {
        populate()
        val before = h.export.export()
        val negative = before.paymentRecords.first().copy(amount = BigDecimal("-0.01"))
        val invalid = before.copy(paymentRecords = listOf(negative))
        val decoded = h.export.decode(h.export.encode(invalid))
        assertThat((decoded.errorOrNull() as DataError.Invalid).reason).isEqualTo(InvalidReason.MALFORMED_EXPORT)
        for (mode in RestoreMode.entries) {
            val result = h.export.import(invalid, mode)
            assertThat((result.errorOrNull() as DataError.Invalid).reason).isEqualTo(InvalidReason.MALFORMED_EXPORT)
            assertThat(h.export.export().normalized()).isEqualTo(before.normalized())
        }
    }
}
