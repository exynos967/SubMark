package io.github.submark.core.data.backup

import io.github.submark.core.data.change.ChangeNotifier
import io.github.submark.core.data.currency.CurrencyCatalog
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.DataResult
import io.github.submark.core.data.secret.SecretStore
import io.github.submark.core.data.seed.DataSeeder
import io.github.submark.core.data.settings.AppSettings
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.database.SubMarkDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** "Delete all data": every table, secrets and settings (keeping onboarding state and the default currency). */
@Singleton
class DataResetService @Inject constructor(
    private val database: SubMarkDatabase,
    private val secrets: SecretStore,
    private val settings: SettingsRepository,
    private val seeder: DataSeeder,
    private val notifier: ChangeNotifier,
) {
    suspend fun clearAll(): DataResult<Unit> = try {
        withContext(Dispatchers.IO) { database.clearAllTables() }
        secrets.clear()
        settings.update { old ->
            AppSettings(
                onboardingCompleted = old.onboardingCompleted,
                money = AppSettings().money.copy(defaultCurrencyCode = old.money.defaultCurrencyCode),
            )
        }
        seeder.seed()
        val dao = database.currencyDao()
        val code = settings.settings.first().money.defaultCurrencyCode
        if (dao.get(code)?.isEnabled != true) {
            val fallback = CurrencyCatalog.localeCurrencyCode().takeIf { dao.get(it)?.isEnabled == true } ?: "USD"
            check(dao.get(fallback)?.isEnabled == true)
            settings.update { it.copy(money = it.money.copy(defaultCurrencyCode = fallback)) }
        }
        notifier.notifyChanged(null)
        DataResult.Success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DataResult.Failure(DataError.Storage(e.message))
    }
}
