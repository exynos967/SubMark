package io.github.submark.feature.settings.ui.root

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.data.settings.AppLanguage
import io.github.submark.core.data.settings.FontTheme
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.data.settings.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject

data class SettingsRootUiState(
    val loading: Boolean = true,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val language: AppLanguage = AppLanguage.SYSTEM,
    val fontTheme: FontTheme = FontTheme.MODERN,
    val defaultCurrency: String = "",
    val notificationsEnabled: Boolean = false,
    val appLockEnabled: Boolean = false,
    val developerOptionsUnlocked: Boolean = false,
)

@HiltViewModel
class SettingsRootViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    settings: SettingsRepository,
) : ViewModel() {
    private val refreshTick = MutableStateFlow(0)

    val state: StateFlow<SettingsRootUiState> = combine(settings.settings, refreshTick) { s, _ ->
        SettingsRootUiState(
            loading = false,
            theme = s.display.theme,
            language = s.display.language,
            fontTheme = s.font.theme,
            defaultCurrency = s.money.defaultCurrencyCode,
            notificationsEnabled = s.notifications.enabled && NotificationManagerCompat.from(context).areNotificationsEnabled(),
            appLockEnabled = s.security.hasPasscode,
            developerOptionsUnlocked = s.developerOptionsUnlocked,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRootUiState())

    /** Re-reads system notification permission state when returning from system settings or sub-screens. */
    fun refreshSystemStatus() {
        refreshTick.update { it + 1 }
    }
}
