package io.github.submark.feature.overview.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.submark.core.data.repository.CategoryRepository
import io.github.submark.core.data.repository.PaymentMethodRepository
import io.github.submark.core.data.repository.SubscriptionRepository
import io.github.submark.core.data.service.PaymentService
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.data.repository.SubscriptionItem
import io.github.submark.core.model.Category
import io.github.submark.core.ui.format.displayName
import io.github.submark.core.ui.format.labelRes
import io.github.submark.core.data.settings.SearchSettings
import io.github.submark.core.data.settings.SettingsRepository
import io.github.submark.core.model.IconType
import io.github.submark.core.model.PaymentRecord
import io.github.submark.core.model.PaymentMethod
import io.github.submark.core.ui.format.presetNameRes
import io.github.submark.core.model.PaymentStatus
import io.github.submark.core.model.Subscription
import io.github.submark.core.model.SubscriptionKind
import io.github.submark.core.ui.util.SnackbarMessage
import io.github.submark.feature.overview.R
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class SearchScope(val labelRes: Int) {
    ALL(R.string.search_scope_all),
    SUBSCRIPTIONS(R.string.search_scope_subscriptions),
    PAYMENTS(R.string.search_scope_payments),
    CATEGORIES(R.string.search_scope_categories),
}

sealed interface SearchResult {
    val id: String
    val title: String
    val subtitle: String?
    val iconType: IconType?
    val iconValue: String?

    data class SubscriptionRow(
        val subscription: Subscription,
        override val title: String,
        override val subtitle: String?,
        override val iconType: IconType?,
        override val iconValue: String?,
    ) : SearchResult {
        override val id: String get() = subscription.id
    }

    data class PaymentRow(
        val record: PaymentRecord,
        val subscription: Subscription?,
        override val title: String,
        override val subtitle: String?,
        override val iconType: IconType?,
        override val iconValue: String?,
    ) : SearchResult {
        override val id: String get() = record.id
    }

    data class CategoryRow(
        val categoryId: String,
        override val title: String,
        override val subtitle: String?,
        override val iconType: IconType?,
        override val iconValue: String?,
    ) : SearchResult {
        override val id: String get() = categoryId
    }
}

data class GlobalSearchUiState(
    val query: String = "",
    val scope: SearchScope = SearchScope.ALL,
    val isSearching: Boolean = false,
    val recentSearches: List<String> = emptyList(),
    val results: List<SearchResult> = emptyList(),
    val hasQuery: Boolean = false,
    val showTips: Boolean = true,
)

sealed interface SearchNavTarget {
    data class OpenSubscription(val subscriptionId: String) : SearchNavTarget
    data class OpenPayment(val paymentId: String) : SearchNavTarget
    data class OpenCategory(val categoryId: String) : SearchNavTarget
}

private fun Category.matchesCategory(query: String, presetName: (Category) -> String?): Boolean =
    name?.contains(query, ignoreCase = true) == true ||
        systemKey?.name?.contains(query, ignoreCase = true) == true ||
        presetName(this)?.contains(query, ignoreCase = true) == true

internal fun PaymentMethod.searchNames(resolve: (Int) -> String): List<String> =
    listOfNotNull(name, presetNameRes()?.let(resolve))

internal fun SubscriptionItem.matchesMetadata(
    query: String,
    methods: Map<String, List<String>>,
    presetName: (Category) -> String?,
): Boolean = tags.any { it.name.contains(query, ignoreCase = true) } ||
    methods[subscription.paymentMethodId]?.any { it.contains(query, ignoreCase = true) } == true ||
    category?.matchesCategory(query, presetName) == true

internal fun SubscriptionItem.matchesSearch(
    query: String,
    methods: Map<String, List<String>>,
    presetName: (Category) -> String?,
): Boolean = subscription.run {
    name.contains(query, ignoreCase = true) || note?.contains(query, ignoreCase = true) == true ||
        website?.contains(query, ignoreCase = true) == true || price.toString().contains(query) ||
        currencyCode.equals(query, ignoreCase = true) || matchesMetadata(query, methods, presetName)
}

@HiltViewModel
class GlobalSearchViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val paymentMethods: PaymentMethodRepository,
    private val subscriptions: SubscriptionRepository,
    private val categories: CategoryRepository,
    private val payments: PaymentService,
    private val settings: SettingsRepository,
) : ViewModel() {

    private val queryFlow = MutableStateFlow("")
    private val scopeFlow = MutableStateFlow(SearchScope.ALL)
    private val resultFlow = MutableStateFlow<List<SearchResult>>(emptyList())
    private val searchingFlow = MutableStateFlow(false)

    private val snackbarChannel = Channel<SnackbarMessage>(Channel.BUFFERED)
    val snackbars: Flow<SnackbarMessage> = snackbarChannel.receiveAsFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<GlobalSearchUiState> = combine(
        queryFlow,
        scopeFlow,
        settings.settings.map { it.search.recentSearches },
        resultFlow,
        searchingFlow,
    ) { query, scope, recent, results, searching ->
        GlobalSearchUiState(
            query = query,
            scope = scope,
            isSearching = searching,
            recentSearches = recent,
            results = results,
            hasQuery = query.isNotBlank(),
            showTips = query.isBlank(),
        )
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), GlobalSearchUiState())

    init {
        viewModelScope.launch {
            combine(queryFlow.debounce(250), scopeFlow, ::Pair)
                .flatMapLatest { (query, scope) ->
                    if (query.isBlank()) {
                        resultFlow.value = emptyList()
                        searchingFlow.value = queryFlow.value.isNotBlank()
                        return@flatMapLatest kotlinx.coroutines.flow.flowOf(Unit)
                    }
                    runSearch(query, scope).map { results ->
                        resultFlow.value = results
                        if (query == queryFlow.value && scope == scopeFlow.value) {
                            searchingFlow.value = false
                        }
                    }
                }
                .collect { }
        }
    }

    private fun runSearch(query: String, scope: SearchScope): Flow<List<SearchResult>> {
        val q = query.trim().lowercase()
        val items = combine(subscriptions.observeItems(), paymentMethods.observeAll()) { list, methods ->
            val names = methods.associate { it.id to it.searchNames(context::getString) }
            list to names
        }
        return when (scope) {
            SearchScope.SUBSCRIPTIONS -> items.map { (list, names) -> toSubRows(q, list, names) }
            SearchScope.PAYMENTS -> combine(items, payments.observeAll()) { (list, names), pays ->
                toPaymentRows(q, list, names, pays)
            }
            SearchScope.CATEGORIES -> categories.observeAll().map { toCategoryRows(q, it) }
            SearchScope.ALL -> combine(items, payments.observeAll(), categories.observeAll()) { (list, names), pays, cats ->
                toSubRows(q, list, names) + toPaymentRows(q, list, names, pays) + toCategoryRows(q, cats)
            }
        }
    }

    private fun presetName(category: Category): String? = category.systemKey?.let { context.getString(it.labelRes) }

    private fun toSubRows(query: String, items: List<SubscriptionItem>, methods: Map<String, List<String>>): List<SearchResult.SubscriptionRow> =
        items.filter { it.matchesSearch(query, methods, ::presetName) }
            .map { it.subscription }
            .filter { it.kind != SubscriptionKind.WISHLIST }
            .sortedWith(
                compareByDescending<Subscription> { it.name.lowercase().startsWith(query) }
                    .thenBy { it.name.lowercase() }
            )
            .map { sub ->
                SearchResult.SubscriptionRow(
                    subscription = sub,
                    title = sub.name,
                    subtitle = "${sub.currencyCode} ${sub.price}",
                    iconType = sub.iconType,
                    iconValue = sub.iconValue,
                )
            }

    private fun toPaymentRows(
        query: String,
        items: List<SubscriptionItem>,
        methods: Map<String, List<String>>,
        pays: List<PaymentRecord>,
    ): List<SearchResult.PaymentRow> {
        val subById = items.associate { it.id to it.subscription }
        val matches = items.filter { it.matchesMetadata(query, methods, ::presetName) }.mapTo(mutableSetOf()) { it.id }
        return pays
            .filter { record ->
                if (record.status != PaymentStatus.SUCCESS) return@filter false
                record.subscriptionId in matches || record.amount.toString().contains(query) ||
                    record.note?.lowercase()?.contains(query) == true ||
                    record.paymentDate.toString().contains(query) ||
                    (subById[record.subscriptionId]?.name?.lowercase()?.contains(query) == true)
            }
            .sortedBy { it.paymentDate }
            .reversed()
            .take(30)
            .map { record ->
                val sub = subById[record.subscriptionId]
                SearchResult.PaymentRow(
                    record = record,
                    subscription = sub,
                    title = sub?.name ?: "Unknown subscription",
                    subtitle = "${record.paymentDate} · ${record.currencyCode} ${record.amount}",
                    iconType = sub?.iconType,
                    iconValue = sub?.iconValue,
                )
            }
    }

    private fun toCategoryRows(query: String, cats: List<io.github.submark.core.model.Category>): List<SearchResult.CategoryRow> =
        cats.filter { it.matchesCategory(query, ::presetName) }
            .map { cat ->
                SearchResult.CategoryRow(
                    categoryId = cat.id,
                    title = cat.displayName().asString(context),
                    subtitle = cat.systemKey?.name?.lowercase() ?: "Custom",
                    iconType = IconType.SYMBOL,
                    iconValue = cat.iconValue,
                )
            }

    fun onQueryChange(q: String) {
        if (queryFlow.value == q) return
        queryFlow.value = q
        if (q.isBlank()) {
            resultFlow.value = emptyList()
            searchingFlow.value = false
        } else {
            searchingFlow.value = true
        }
    }

    fun onScopeChange(scope: SearchScope) {
        if (scopeFlow.value == scope) return
        if (queryFlow.value.isNotBlank()) searchingFlow.value = true
        scopeFlow.value = scope
    }

    fun onRecentClick(query: String) {
        onQueryChange(query)
    }

    fun onClearRecent() {
        viewModelScope.launch {
            settings.update { s -> s.copy(search = s.search.copy(recentSearches = emptyList())) }
        }
    }

    fun onResultClick(result: SearchResult, onNavigate: (SearchNavTarget) -> Unit) {
        addRecent(queryFlow.value)
        when (result) {
            is SearchResult.SubscriptionRow -> onNavigate(SearchNavTarget.OpenSubscription(result.subscription.id))
            is SearchResult.PaymentRow -> onNavigate(SearchNavTarget.OpenPayment(result.record.id))
            is SearchResult.CategoryRow -> onNavigate(SearchNavTarget.OpenCategory(result.categoryId))
        }
    }

    private fun addRecent(query: String) {
        if (query.isBlank()) return
        viewModelScope.launch {
            settings.update { s ->
                val existing = s.search.recentSearches.toMutableList()
                existing.remove(query.trim())
                existing.add(0, query.trim())
                s.copy(search = s.search.copy(recentSearches = existing.take(SearchSettings.MAX_RECENT)))
            }
        }
    }
}
