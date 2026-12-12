package io.github.submark.feature.integrations.ui.iconpicker

import android.net.Uri
import io.github.submark.feature.integrations.data.icons.IconPreview
import kotlinx.coroutines.Job
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.model.IconRepository
import io.github.submark.core.model.IconType
import io.github.submark.core.ui.format.UiText
import io.github.submark.core.ui.icon.IconCatalog
import io.github.submark.core.ui.icon.IconChoice
import io.github.submark.core.ui.icon.IconEntry
import io.github.submark.core.ui.navigation.IconPickerRoute
import io.github.submark.core.ui.util.SnackbarMessage
import io.github.submark.feature.integrations.R
import io.github.submark.feature.integrations.data.CountryCatalog
import io.github.submark.feature.integrations.data.icons.IconPackIcon
import io.github.submark.feature.integrations.data.icons.IconPackService
import io.github.submark.feature.integrations.data.icons.LocalIconStorage
import io.github.submark.feature.integrations.data.icons.WebsiteIconService
import io.github.submark.feature.integrations.data.itunes.ItunesResult
import io.github.submark.feature.integrations.data.itunes.ItunesService
import io.github.submark.feature.integrations.data.rawg.RawgGame
import io.github.submark.feature.integrations.data.rawg.RawgService
import io.github.submark.feature.integrations.ui.common.uiMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

enum class IconPickerTab { SYSTEM, EMOJI, APP_STORE, WEBSITE, REPOSITORY, GAMES, PHOTO }

data class IconPickerUiState(
    val tab: IconPickerTab = IconPickerTab.SYSTEM,
    /** System tab. */
    val systemQuery: String = "",
    val systemIcons: List<IconEntry> = IconCatalog.all,
    /** App Store tab. */
    val storeQuery: String = "",
    val storeRegion: String = "US",
    val storeSearching: Boolean = false,
    val storeResults: List<ItunesResult> = emptyList(),
    val storeSearched: Boolean = false,
    val showRegionPicker: Boolean = false,
    /** Website tab. */
    val domain: String = "",
    val resolving: Boolean = false,
    val recentDomains: List<String> = emptyList(),
    /** Repository tab. */
    val iconRepos: List<IconRepository> = emptyList(),
    val repoQuery: String = "",
    val repoLoading: Boolean = false,
    val packs: List<IconPackIcon> = emptyList(),
    val repoError: UiText? = null,
    val showRepoAdd: Boolean = false,
    /** Games tab. */
    val gamesQuery: String = "",
    val gamesSearching: Boolean = false,
    val gamesResults: List<RawgGame> = emptyList(),
    val gamesSearched: Boolean = false,
    val rawgConfigured: Boolean = false,
    /** Photo tab. */
    val saving: Boolean = false,
    /** Preview / confirm. */
    val previewFile: java.io.File? = null,
    val picked: IconChoice? = null,
    val completed: Boolean = false,
)

/** A trimmed emoji palette covering common subscription categories; free input is supported too. */
val EMOJI_GRID: List<String> = (
    "🎬 🎵 🎮 📚 📰 💼 🛠 🛒 💳 🏦 ✈️ 🏠 🚗 🍔 ☕ 🍺 💊 🏋 🧘 🐶 " +
        "👶 👔 💄 🎓 💻 📱 🎧 📷 🎨 🎲 ⚽ 🏀 🎾 🚴 🏊 🎤 🎹 🎸 🎻 " +
        "📺 💡 🔒 🔧 ⏰ 📅 💰 💎 🎁 🚀 🌍 ❤️ ⭐ 🔥 ✅ ⚡ 🌙 ☀️ 🌈 " +
        "☁️ 🌧 ❄️ 🌊 🌳 🌸 🍎 🍕 🍜 🍷 🥗 🧋 🧼 🪥 💉 🩹 🧠 👀 🦷"
    ).split(" ").filter { it.isNotEmpty() }

internal class LatestRequest<T> {
    class Token<T>(val key: T)
    private var current: Token<T>? = null
    var job: Job? = null

    fun reset() {
        current = null
        job?.cancel()
        job = null
    }

    fun begin(key: T): Token<T> {
        reset()
        return Token(key).also { current = it }
    }

    fun matches(token: Token<T>, key: T) = token === current && token.key == key

    fun remove(key: T): Boolean {
        if (current?.key != key) return false
        reset()
        return true
    }
}

@HiltViewModel
class IconPickerViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val itunes: ItunesService,
    private val websiteIcons: WebsiteIconService,
    private val packs: IconPackService,
    private val rawg: RawgService,
    private val photos: LocalIconStorage,
    private val settings: SettingsRepository,
) : ViewModel() {

    private val seedQuery = savedStateHandle.toRoute<IconPickerRoute>().query.orEmpty()

    private val local = MutableStateFlow(IconPickerUiState(storeQuery = seedQuery, gamesQuery = seedQuery, systemQuery = seedQuery))

    val state: StateFlow<IconPickerUiState> =
        combine(local, packs.observeRepositories()) { l, repos -> l.copy(iconRepos = repos) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), local.value)

    private val messagesCh = Channel<SnackbarMessage>(Channel.BUFFERED)
    val messages = messagesCh.receiveAsFlow()

    private val resultCh = Channel<IconChoice>(Channel.BUFFERED)
    val result = resultCh.receiveAsFlow()

    private val store = LatestRequest<Pair<String, String>>()
    private val games = LatestRequest<Pair<String, String>>()
    private var regionChosen = false
    private var configJob: Job? = null

    fun refreshRawg() {
        configJob?.cancel()
        configJob = viewModelScope.launch {
            val configured = rawg.apiKey() != null
            set { copy(rawgConfigured = configured) }
        }
    }

    init {
        viewModelScope.launch {
            val region = settings.settings.first().integrations.storeRegion?.uppercase()
                ?: Locale.getDefault().country.uppercase().ifBlank { "US" }
            if (!regionChosen && region != local.value.storeRegion) changeRegion(region)
        }
    }

    fun setTab(tab: IconPickerTab) = set { copy(tab = tab) }

    private inline fun set(transform: IconPickerUiState.() -> IconPickerUiState) {
        local.value = local.value.transform()
    }

    fun setSystemQuery(query: String) = set { copy(systemQuery = query, systemIcons = IconCatalog.search(query)) }

    fun pickSystem(name: String) = confirm(IconChoice(IconType.SYMBOL, name))

    fun pickEmoji(emoji: String) {
        if (emoji.isBlank()) return
        confirm(IconChoice(IconType.EMOJI, emoji.trim()))
    }

    // ---- App Store ----

    fun setStoreQuery(query: String) {
        store.reset()
        set { copy(storeQuery = query, storeResults = emptyList(), storeSearching = false, storeSearched = false) }
    }

    fun setRegionPicker(show: Boolean) = set { copy(showRegionPicker = show) }

    private fun changeRegion(code: String) {
        store.reset()
        games.reset()
        set {
            copy(
                storeRegion = code, showRegionPicker = false, storeResults = emptyList(),
                storeSearching = false, storeSearched = false, gamesSearching = false,
                gamesResults = emptyList(), gamesSearched = false,
            )
        }
    }

    fun setStoreRegion(code: String) {
        regionChosen = true
        changeRegion(code)
        viewModelScope.launch {
            settings.update { it.copy(integrations = it.integrations.copy(storeRegion = code.lowercase())) }
        }
    }

    fun searchStore() {
        val s = local.value
        if (s.storeQuery.isBlank()) return
        val token = store.begin(s.storeQuery to s.storeRegion)
        set { copy(storeSearching = true, storeResults = emptyList(), storeSearched = false) }
        store.job = viewModelScope.launch {
            val response = itunes.searchApps(s.storeQuery, s.storeRegion)
            if (!store.matches(token, local.value.storeQuery to local.value.storeRegion)) return@launch
            set { copy(storeSearching = false, storeResults = response.getOrNull().orEmpty(), storeSearched = true) }
            response.exceptionOrNull()?.let { messagesCh.send(SnackbarMessage(it.uiMessage())) }
        }
    }

    fun pickStoreApp(app: ItunesResult) {
        val url = app.artworkUrl512 ?: app.artworkUrl100
        if (url == null) {
            viewModelScope.launch { messagesCh.send(SnackbarMessage(UiText.res(R.string.integrations_icon_no_artwork))) }
            return
        }
        confirm(IconChoice(IconType.URL, url), local.value.storeQuery.takeIf { it.isBlank() }?.let { app.trackName })
    }

    // ---- Website ----

    fun setDomain(domain: String) = set { copy(domain = domain) }

    fun resolveDomain() {
        val s = local.value
        val domain = websiteIcons.normalizeDomain(s.domain) ?: run {
            viewModelScope.launch { messagesCh.send(SnackbarMessage(UiText.res(R.string.integrations_icon_invalid_domain))) }
            return
        }
        if (s.resolving) return
        viewModelScope.launch {
            set { copy(resolving = true) }
            val url = websiteIcons.resolve(domain)
            set {
                copy(
                    resolving = false,
                    recentDomains = (listOf(domain) + recentDomains.filterNot { it == domain }).take(8),
                )
            }
            if (url == null) {
                messagesCh.send(SnackbarMessage(UiText.res(R.string.integrations_icon_no_website)))
            } else {
                confirm(IconChoice(IconType.URL, url))
            }
        }
    }

    // ---- Repository ----

    fun setRepoQuery(query: String) = set { copy(repoQuery = query) }

    fun setRepoAdd(show: Boolean) = set { copy(showRepoAdd = show) }

    fun addRepo(name: String, url: String) {
        if (name.isBlank() || url.isBlank()) return
        if (!io.github.submark.core.data.network.HostRules.allowed(url)) {
            messagesCh.trySend(SnackbarMessage(UiText.res(R.string.integrations_error_invalid_url)))
            return
        }
        viewModelScope.launch {
            set { copy(repoLoading = true, repoError = null, showRepoAdd = false) }
            val repo = packs.add(name, url)
            loadPack(repo)
        }
    }

    private val packLoad = LatestRequest<String>()

    fun deleteRepo(repo: IconRepository) {
        if (packLoad.remove(repo.id)) {
            set { copy(packs = emptyList(), repoLoading = false, repoError = null) }
        }
        viewModelScope.launch {
            packs.delete(repo)
        }
    }

    fun loadPack(repo: IconRepository) {
        val token = packLoad.begin(repo.id)
        set { copy(repoLoading = true, packs = emptyList(), repoError = null) }
        packLoad.job = viewModelScope.launch {
            val response = packs.fetch(repo)
            if (!packLoad.matches(token, repo.id)) return@launch
            response.onSuccess { pack -> set { copy(repoLoading = false, packs = pack.icons) } }
                .onFailure { e -> set { copy(repoLoading = false, repoError = e.uiMessage()) } }
        }
    }

    fun pickPackIcon(icon: IconPackIcon) = confirm(IconChoice(IconType.URL, icon.url))

    // ---- Games (RAWG) ----

    fun setGamesQuery(query: String) {
        games.reset()
        set { copy(gamesQuery = query, gamesResults = emptyList(), gamesSearching = false, gamesSearched = false) }
    }

    fun searchGames() {
        val s = local.value
        if (s.gamesQuery.isBlank()) return
        val token = games.begin(s.gamesQuery to s.storeRegion)
        set { copy(gamesSearching = true, gamesResults = emptyList(), gamesSearched = false) }
        games.job = viewModelScope.launch {
            val response = rawg.search(s.gamesQuery)
            if (!games.matches(token, local.value.gamesQuery to local.value.storeRegion)) return@launch
            set { copy(gamesSearching = false, gamesResults = response.getOrNull().orEmpty(), gamesSearched = true) }
            response.exceptionOrNull()?.let { messagesCh.send(SnackbarMessage(it.uiMessage())) }
        }
    }

    fun pickGame(game: RawgGame) {
        val url = game.backgroundImage ?: run {
            viewModelScope.launch { messagesCh.send(SnackbarMessage(UiText.res(R.string.integrations_icon_no_cover))) }
            return
        }
        confirm(IconChoice(IconType.URL, url))
    }

    // ---- Photo ----

    private var preview: IconPreview? = null

    fun onPhotoPicked(uri: Uri) {
        if (local.value.saving || local.value.completed) return
        dismissPicked()
        viewModelScope.launch {
            set { copy(saving = true) }
            val pending = photos.preview()
            try {
                if (!photos.prepare(uri, pending)) {
                    messagesCh.send(SnackbarMessage(UiText.res(R.string.integrations_icon_photo_failed)))
                } else if (!local.value.completed && local.value.picked == null) {
                    preview = pending
                    set { copy(picked = IconChoice(IconType.FILE, pending.file.name), previewFile = pending.file) }
                }
            } finally {
                if (preview !== pending) pending.discard()
                set { copy(saving = false) }
            }
        }
    }

    // ---- Confirm ----

    /** Finalize: show a small confirm when the choice is remote/photo; symbols/emoji finish right away. */
    private fun confirm(choice: IconChoice, unused: String? = null) {
        if (local.value.completed) return
        dismissPicked()
        when (choice.type) {
            IconType.SYMBOL, IconType.EMOJI -> {
                set { copy(completed = true) }
                viewModelScope.launch { resultCh.send(choice) }
            }
            else -> set { copy(picked = choice) }
        }
    }

    fun confirmPicked() {
        if (local.value.completed) return
        val choice = local.value.picked ?: return
        if (choice.type == IconType.FILE && preview?.persist() != true) {
            dismissPicked()
            messagesCh.trySend(SnackbarMessage(UiText.res(R.string.integrations_icon_photo_failed)))
            return
        }
        preview = null
        set { copy(picked = null, previewFile = null, completed = true) }
        viewModelScope.launch { resultCh.send(choice) }
    }

    fun dismissPicked() {
        preview?.discard()
        preview = null
        set { copy(picked = null, previewFile = null) }
    }

    override fun onCleared() {
        preview?.discard()
    }

    fun countryName(code: String): String = CountryCatalog.nameOf(code)
}
