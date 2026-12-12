package io.github.submark.feature.integrations.panel.ui.panel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.submark.core.data.settings.ServicePanelTab
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.data.currency.CurrencyRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.transformLatest
import io.github.submark.feature.integrations.panel.data.BudgetComputation
import io.github.submark.feature.integrations.panel.data.BudgetSnapshot
import io.github.submark.feature.integrations.panel.data.PanelFetchException
import io.github.submark.feature.integrations.panel.data.PanelErrorReason
import io.github.submark.feature.integrations.panel.data.PanelRepository
import io.github.submark.feature.integrations.panel.data.ServiceSnapshot
import io.github.submark.feature.integrations.panel.data.SnapshotCodec
import io.github.submark.core.model.ApiBudgetConfig
import io.github.submark.core.model.ServiceConnection
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class BudgetItem(
    val config: ApiBudgetConfig,
    val snapshot: BudgetSnapshot?,
    val computation: BudgetComputation,
    val refreshing: Boolean,
    val refreshCooldownSeconds: Int,
)

data class ServiceItem(
    val connection: ServiceConnection,
    val snapshot: ServiceSnapshot?,
    val refreshing: Boolean,
    /** Seconds until manual refresh is allowed again (0 = allowed). */
    val refreshCooldownSeconds: Int,
)

data class PanelUiState(
    val loading: Boolean = true,
    val tab: ServicePanelTab = ServicePanelTab.SERVICE,
    val budgets: List<BudgetItem> = emptyList(),
    val services: List<ServiceItem> = emptyList(),
    val refreshingAll: Boolean = false,
    val nowEpochSeconds: Long = 0,
)

internal data class RefreshGate(
    val active: Set<String> = emptySet(),
    val deadlines: Map<String, Long> = emptyMap(),
) {
    fun remaining(key: String, now: Long) =
        (((deadlines[key] ?: now) - now + 999) / 1000).coerceAtLeast(0).toInt()

    fun start(key: String, now: Long): RefreshGate? {
        if (key in active || remaining(key, now) > 0) return null
        return RefreshGate(active + key, deadlines.filterValues { it > now } + (key to (now + 30_000)))
    }
}

@HiltViewModel
class PanelViewModel @Inject constructor(
    currencies: CurrencyRepository,
    private val repository: PanelRepository,
    private val settings: SettingsRepository,
    private val time: TimeProvider,
) : ViewModel() {

    private val gate = MutableStateFlow(RefreshGate())
    private val refreshingAll = MutableStateFlow(false)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val countdown = gate.transformLatest { current ->
        do {
            val now = time.elapsedRealtimeMs()
            emit(current to now)
            if (current.deadlines.values.none { it > now }) break
            delay(1000)
        } while (true)
    }

    private val _messages = Channel<PanelErrorReason>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    val state: StateFlow<PanelUiState> = combine(
        combine(
            repository.observeBudgets(),
            repository.observeServices(),
            settings.settings,
        ) { budgets, services, s -> Triple(budgets, services, s.integrations.servicePanelTab) },
        countdown,
        refreshingAll,
        currencies.observeConverter(),
    ) { data, clock, all, converter ->
        val (gate, elapsed) = clock
        val (budgets, services, tab) = data
        val now = time.now().epochSecond
        PanelUiState(
            loading = false,
            tab = tab,
            budgets = budgets.map { config ->
                val snapshot = config.snapshotJson?.let(SnapshotCodec::decodeBudget)
                BudgetItem(
                    config = config,
                    snapshot = snapshot,
                    computation = BudgetComputation.compute(
                        snapshot, config.monthlyBudget, config.dailyBudget, config.alertThreshold,
                        config.currencyCode, converter, java.time.YearMonth.from(time.today()),
                    ),
                    refreshing = "budget:${config.id}" in gate.active,
                    refreshCooldownSeconds = gate.remaining("budget:${config.id}", elapsed),
                )
            },
            services = services.map { connection ->
                val snapshot = connection.snapshotJson?.let(SnapshotCodec::decodeService)
                val key = "service:${connection.id}"
                ServiceItem(
                    connection = connection,
                    snapshot = snapshot,
                    refreshing = key in gate.active,
                    refreshCooldownSeconds = gate.remaining(key, elapsed),
                )
            },
            refreshingAll = all,
            nowEpochSeconds = now,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), PanelUiState())

    fun selectTab(tab: ServicePanelTab) {
        viewModelScope.launch {
            settings.update { it.copy(integrations = it.integrations.copy(servicePanelTab = tab)) }
        }
    }

    fun refreshBudget(id: String) {
        viewModelScope.launch { refreshOne(id, budget = true) }
    }

    fun refreshService(id: String) {
        viewModelScope.launch { refreshOne(id, budget = false) }
    }

    // All entry points run on viewModelScope's main dispatcher, with no suspension before admission.
    private suspend fun refreshOne(id: String, budget: Boolean, enabledOnly: Boolean = false) {
        val key = if (budget) "budget:$id" else "service:$id"
        gate.value = gate.value.start(key, time.elapsedRealtimeMs()) ?: return
        try {
            if (budget) {
                val row = repository.getBudget(id) ?: return
                if (!enabledOnly || row.enabled) repository.refreshBudget(row).onFailure(::notifyError)
            } else {
                val row = repository.getService(id) ?: return
                if (!enabledOnly || row.enabled) repository.refreshService(row).onFailure(::notifyError)
            }
        } finally {
            gate.value = gate.value.copy(active = gate.value.active - key)
        }
    }

    fun refreshAll() {
        if (refreshingAll.value) return
        viewModelScope.launch {
            refreshingAll.value = true
            try {
                val current = state.value
                current.budgets.filter { it.config.enabled }.forEach { refreshOne(it.config.id, true, true) }
                current.services.filter { it.connection.enabled }.forEach { refreshOne(it.connection.id, false, true) }
            } finally {
                refreshingAll.value = false
            }
        }
    }

    fun setBudgetEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch { repository.setBudgetEnabled(id, enabled) }
    }

    fun setServiceEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch { repository.setServiceEnabled(id, enabled) }
    }

    private fun notifyError(error: Throwable) {
        val reason = (error as? PanelFetchException)?.reason ?: PanelErrorReason.UNKNOWN
        _messages.trySend(reason)
    }
}
