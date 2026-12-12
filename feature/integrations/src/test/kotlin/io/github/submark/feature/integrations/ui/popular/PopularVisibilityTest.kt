package io.github.submark.feature.integrations.ui.popular

import org.junit.Test
import org.junit.Assert.*
import io.github.submark.feature.integrations.data.popular.CatalogEntry

class PopularVisibilityTest {
    @Test fun hiddenBundlesDisappearFromSearchAndDetails() {
        val single = CatalogEntry("1", "Single")
        val bundle = CatalogEntry("2", "Bundle", isBundle = true)
        val state = PopularUiState(entries = listOf(single, bundle), detail = bundle)
        assertEquals(listOf(single), state.showingBundles(false).entries)
        assertNull(state.showingBundles(false).detail)
        assertEquals(2, state.showingBundles(true).entries.size)
    }
}
