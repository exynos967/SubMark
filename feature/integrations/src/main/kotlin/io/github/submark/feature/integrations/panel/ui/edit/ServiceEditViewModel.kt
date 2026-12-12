package io.github.submark.feature.integrations.panel.ui.edit

import io.github.submark.core.data.network.HostRules
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.submark.core.model.ServiceType
import io.github.submark.core.ui.navigation.ServiceConnectionEditRoute
import io.github.submark.feature.integrations.panel.data.PanelErrorReason
import io.github.submark.feature.integrations.panel.data.PanelFetchException
import io.github.submark.feature.integrations.panel.data.PanelRepository
import io.github.submark.feature.integrations.panel.data.ServiceConnectionForm
import io.github.submark.feature.integrations.panel.data.service.EmbyClient
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.inject.Inject

data class ServiceEditUiState(
    val loading: Boolean = true,
    val id: String? = null,
    val type: ServiceType = ServiceType.CLASH,
    val name: String = "",
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val apiKey: String = "",
    val useApiKey: Boolean = false,
    val hasStoredPassword: Boolean = false,
    val hasStoredApiKey: Boolean = false,
    val enabled: Boolean = true,
    val autoRefresh: Boolean = false,
    val intervalMinutes: String = "15",
    val colorHex: String? = null,
    val createdAtSeconds: Long? = null,
    val lastRefreshSeconds: Long? = null,
    val lastError: String? = null,
    val saving: Boolean = false,
    val deleting: Boolean = false,
    val completed: Boolean = false,
    val testing: Boolean = false,
    val fieldError: ServiceFieldError? = null,
) {
    val isEdit: Boolean get() = id != null

    internal fun edited(next: ServiceEditUiState): ServiceEditUiState {
        val same = type == next.type && useApiKey == next.useApiKey && username.trim() == next.username.trim() &&
            HostRules.target(url, type != ServiceType.CLASH) == HostRules.target(next.url, next.type != ServiceType.CLASH)
        if (same) return next
        val cleared = next.copy(password = "", apiKey = "", hasStoredPassword = false, hasStoredApiKey = false)
        return when {
            type != next.type -> cleared.copy(url = "", username = "", useApiKey = false)
            type == ServiceType.CLASH -> cleared.copy(url = editedFeedUrl(url, next.url))
            else -> cleared
        }
    }

    internal val credentialsReady: Boolean get() = when {
        type != ServiceType.EMBY -> true
        useApiKey -> apiKey.isNotBlank() || hasStoredApiKey
        else -> username.isNotBlank() && (password.isNotBlank() || hasStoredPassword)
    }

    fun form(): ServiceConnectionForm = ServiceConnectionForm(
        id = id,
        name = name,
        type = type,
        url = url,
        useApiKey = useApiKey,
        username = if (useApiKey) null else username.ifBlank { null },
        password = password.ifBlank { null },
        apiKey = apiKey.ifBlank { null },
        enabled = enabled,
        autoRefresh = autoRefresh,
        refreshIntervalMinutes = intervalMinutes.toIntOrNull() ?: PanelRepository.DEFAULT_REFRESH_INTERVAL_MINUTES,
        colorHex = colorHex,
    )
}

/** Editing the authority of a feed must not forward its private suffix to a different origin. */
private fun editedFeedUrl(previous: String, input: String): String {
    val old = previous.toHttpUrlOrNull() ?: return input
    val origin = HostRules.redacted(input, hidePath = true)
    if (origin == HostRules.redacted(previous, hidePath = true)) return input

    val privateParts = old.privateFeedParts()
    if (privateParts.isEmpty()) return input
    val next = input.toHttpUrlOrNull() ?: return ""
    return if (next.privateFeedParts().any { it in privateParts }) origin else input
}

// A feed token can be a path segment or a query value; compare decoded parts, not raw strings.
private fun HttpUrl.privateFeedParts(): Set<String> = buildSet {
    add(username)
    add(password)
    add(fragment.orEmpty())
    addAll(pathSegments)
    for (index in 0 until querySize) {
        add(queryParameterValue(index)?.takeIf { it.isNotEmpty() } ?: queryParameterName(index))
    }
    remove("")
}

enum class ServiceFieldError { NAME_REQUIRED, URL_REQUIRED, URL_INVALID, AUTH_REQUIRED, INTERVAL_INVALID }

sealed interface ServiceEditEvent {
    data object Saved : ServiceEditEvent
    data class Message(val reason: PanelErrorReason) : ServiceEditEvent
    data object TestSuccess : ServiceEditEvent
}

@HiltViewModel
class ServiceEditViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: PanelRepository,
) : ViewModel() {

    private val route: ServiceConnectionEditRoute = savedStateHandle.toRoute()

    private val _state = MutableStateFlow(ServiceEditUiState())
    val state: StateFlow<ServiceEditUiState> = _state.asStateFlow()

    private val _events = Channel<ServiceEditEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    init {
        viewModelScope.launch {
            val id = route.id
            _state.value = if (id == null) {
                ServiceEditUiState(loading = false)
            } else {
                val connection = repository.getService(id)
                if (connection == null) {
                    _events.send(ServiceEditEvent.Saved)
                    return@launch
                }
                val useKey = !repository.serviceApiKey(id).isNullOrBlank()
                ServiceEditUiState(
                    loading = false,
                    id = connection.id,
                    type = connection.type,
                    name = connection.name,
                    url = connection.url,
                    username = connection.username.orEmpty(),
                    password = "",
                    apiKey = "",
                    hasStoredPassword = !useKey && !repository.servicePassword(id).isNullOrBlank(),
                    useApiKey = useKey,
                    hasStoredApiKey = useKey,
                    enabled = connection.enabled,
                    autoRefresh = connection.autoRefresh,
                    intervalMinutes = connection.refreshIntervalMinutes.toString(),
                    colorHex = connection.colorHex,
                    createdAtSeconds = connection.createdAt.epochSecond,
                    lastRefreshSeconds = connection.lastRefreshAt?.epochSecond,
                    lastError = connection.lastError,
                )
            }
        }
    }

    fun update(transform: (ServiceEditUiState) -> ServiceEditUiState) {
        val current = _state.value
        _state.value = current.edited(transform(current)).copy(fieldError = null)
    }

    fun testConnection() {
        val s = _state.value
        val error = validate(s, forTest = true)
        if (error != null) {
            _state.value = s.copy(fieldError = error)
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(testing = true)
            try {
                repository.testService(s.form())
                _events.send(ServiceEditEvent.TestSuccess)
            } catch (e: PanelFetchException) {
                _events.send(ServiceEditEvent.Message(e.reason))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.send(ServiceEditEvent.Message(PanelErrorReason.UNKNOWN))
            } finally {
                _state.value = _state.value.copy(testing = false)
            }
        }
    }

    fun save() {
        val s = _state.value
        if (s.loading || s.saving || s.deleting || s.completed) return
        val error = validate(s, forTest = false)
        if (error != null) {
            _state.value = s.copy(fieldError = error)
            return
        }
        _state.value = s.copy(saving = true)
        viewModelScope.launch {
            try {
                repository.saveService(s.form())
                _state.value = _state.value.copy(saving = false, completed = true)
                _events.send(ServiceEditEvent.Saved)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _events.send(ServiceEditEvent.Message(PanelErrorReason.UNKNOWN))
            } finally {
                _state.value = _state.value.copy(saving = false)
            }
        }
    }

    fun delete() {
        val s = _state.value
        if (s.saving || s.deleting || s.completed) return
        val id = s.id ?: return
        _state.value = s.copy(deleting = true)
        viewModelScope.launch {
            try {
                repository.deleteService(id)
                _state.value = _state.value.copy(deleting = false, completed = true)
                _events.send(ServiceEditEvent.Saved)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _events.send(ServiceEditEvent.Message(PanelErrorReason.UNKNOWN))
            } finally {
                _state.value = _state.value.copy(deleting = false)
            }
        }
    }

    private fun validate(s: ServiceEditUiState, forTest: Boolean): ServiceFieldError? {
        if (!forTest && s.name.isBlank()) return ServiceFieldError.NAME_REQUIRED
        if (s.url.isBlank()) return ServiceFieldError.URL_REQUIRED
        val normalized = when (s.type) {
            ServiceType.CLASH -> s.url.trim()
            ServiceType.EMBY -> EmbyClient.normalizeBase(s.url)
        } ?: return ServiceFieldError.URL_INVALID
        if (!HostRules.allowed(normalized)) return ServiceFieldError.URL_INVALID
        if (!s.credentialsReady) return ServiceFieldError.AUTH_REQUIRED
        val interval = s.intervalMinutes.toIntOrNull()
        if (!forTest && s.autoRefresh && (interval == null || interval < PanelRepository.MIN_REFRESH_INTERVAL_MINUTES)) {
            return ServiceFieldError.INTERVAL_INVALID
        }
        return null
    }
}
