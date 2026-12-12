package io.github.submark.feature.widget

import android.content.Context
import android.content.Intent
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import io.github.submark.core.data.currency.CurrencyRepository
import io.github.submark.core.data.repository.SubscriptionRepository
import io.github.submark.core.data.service.SharedService
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.ui.format.MoneyFormatter
import io.github.submark.core.ui.navigation.AppLaunchIntents
import kotlinx.coroutines.flow.first
import java.math.BigDecimal
import java.util.Locale

/** Loads and converts the data the widgets render; reached from Glance receivers and callbacks. */
class WidgetLoader(private val context: Context) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface WidgetEntryPoint {
        fun subscriptionRepository(): SubscriptionRepository
        fun currencyRepository(): CurrencyRepository
        fun settingsRepository(): SettingsRepository
        fun timeProvider(): TimeProvider
        fun sharedService(): SharedService
    }

    private val entry: WidgetEntryPoint by lazy {
        EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java)
    }

    suspend fun isProtected() = entry.settingsRepository().settings.first().security.hasPasscode

    suspend fun upcoming(limit: Int): UpcomingWidgetState {
        val allSettings = entry.settingsRepository().settings.first()
        check(!allSettings.security.hasPasscode)
        val showChildren = allSettings.subscriptions.showChildSubscriptions
        val subs = entry.subscriptionRepository().getAll().filter { it.parentId == null || showChildren }
        val converter = entry.currencyRepository().converter()
        val defaultCode = allSettings.money.defaultCurrencyCode
        val today = entry.timeProvider().today()
        val shares = entry.sharedService().observeUserShares().first()
        return WidgetData.upcoming(subs, today, limit, { amount, code -> converter.convert(amount, code, defaultCode) }, defaultCode, shares)
    }

    suspend fun spendingSummary(): SpendingSummaryState {
        val allSettings = entry.settingsRepository().settings.first()
        check(!allSettings.security.hasPasscode)
        val showChildren = allSettings.subscriptions.showChildSubscriptions
        val subs = entry.subscriptionRepository().getAll().filter { it.parentId == null || showChildren }
        val converter = entry.currencyRepository().converter()
        val money = allSettings.money
        val today = entry.timeProvider().today()
        val shares = entry.sharedService().observeUserShares().first()
        return WidgetData.spendingSummary(
            subs = subs,
            today = today,
            annualBudget = money.annualBudget,
            budgetCurrencyCode = money.budgetCurrencyCode,
            convert = { amount, code -> converter.convert(amount, code, money.defaultCurrencyCode) },
            defaultCurrencyCode = money.defaultCurrencyCode,
            userShares = shares,
        )
    }

    fun format(amount: BigDecimal, code: String, locale: Locale = Locale.getDefault()): String =
        MoneyFormatter.format(amount = amount, currencyCode = code, locale = locale)
}

/** Intent the widgets fire to open the app (and optionally a subscription) in the launcher activity. */
fun openAppIntent(context: Context, subscriptionId: String?): Intent =
    AppLaunchIntents.mainActivityIntent(context, subscriptionId = subscriptionId)

/** Extra the launcher activity reads to route to a subscription detail (shared with notifications). */
const val SUBSCRIPTION_ID_EXTRA = AppLaunchIntents.EXTRA_SUBSCRIPTION_ID
