package io.github.submark.feature.integrations.panel.data

import io.github.submark.core.data.network.HostRules
import io.github.submark.feature.integrations.panel.ui.edit.BudgetEditUiState
import io.github.submark.feature.integrations.panel.ui.edit.ServiceEditUiState
import org.junit.Test
import org.junit.Assert.*
import io.github.submark.core.model.*
import io.github.submark.core.data.settings.AiProvider
import io.github.submark.core.data.settings.IntegrationSettings
import io.github.submark.feature.integrations.data.ai.AiRecognitionService
import java.time.Instant

class CredentialScopeTest {
    private val url = "https://example.org/feed"
    private val service = ServiceConnection("id", "server", ServiceType.EMBY, url, "me", createdAt = Instant.EPOCH)
    private val form = ServiceConnectionForm("id", "server", ServiceType.EMBY, url, "me", null, null, true, true, 15, null, false)

    @Test fun embyDiscardOppositeSecretAndNeverReuseAcrossTargets() {
        assertEquals(setOf(SecretKeys.serviceApiKey("id")), form.obsoleteSecrets("id", true))
        assertEquals(setOf(SecretKeys.servicePassword("id")), form.copy(useApiKey = true).obsoleteSecrets("id", true))
        assertTrue(form.copy(url = "$url/").matches(service))
        assertFalse(form.copy(username = "someone").matches(service))
        assertFalse(form.copy(url = "https://another.org/feed").matches(service))
        assertFalse(form.copy(type = ServiceType.CLASH, url = "$url/").matches(service.copy(type = ServiceType.CLASH)))
        assertEquals(3, form.obsoleteSecrets("id", false).size)
    }

    @Test fun switchingEmbyModeOrAccountRequiresFreshInputEvenWhenBothWereStored() {
        val state = ServiceEditUiState(type = ServiceType.EMBY, url = url, username = "me",
            hasStoredPassword = true, hasStoredApiKey = true, password = "typed", apiKey = "typed")
        assertTrue(state.edited(state.copy(url = "$url/")).credentialsReady)
        for (next in listOf(state.copy(url = "https://other.org"), state.copy(useApiKey = true), state.copy(username = "other"))) {
            val changed = state.edited(next)
            assertFalse(changed.credentialsReady)
            assertFalse(changed.hasStoredApiKey || changed.hasStoredPassword)
            assertEquals("", changed.password)
            assertEquals("", changed.apiKey)
        }
        assertTrue(state.edited(state.copy(useApiKey = true)).copy(apiKey = "new").credentialsReady)
    }

    @Test fun switchingServiceTypeDiscardsFeedAndAllCredentialsInBothDirections() {
        for (type in ServiceType.entries) {
            val state = ServiceEditUiState(type = type, url = "$url/private?key=old", username = "me",
                apiKey = "typed", password = "typed", useApiKey = true, hasStoredPassword = true, hasStoredApiKey = true)
            val changed = state.edited(state.copy(type = ServiceType.entries.first { it != type }))
            assertEquals("", changed.url)
            assertEquals("", changed.username)
            assertEquals("", changed.apiKey)
            assertEquals("", changed.password)
            assertFalse(changed.useApiKey || changed.hasStoredPassword || changed.hasStoredApiKey)
        }
    }

    @Test fun changingFeedOriginDoesNotForwardPrivatePathOrQuery() {
        val state = ServiceEditUiState(url = "https://example.org/feed/private?key=old")
        fun edit(url: String) = state.edited(state.copy(url = url)).form().url
        assertEquals("https://other.org/", edit("https://other.org/feed/private?key=old"))
        assertEquals("https://other.org/", edit("https://other.org/new?key=%6Fld&extra=true"))
        assertEquals("https://example.org:8443/", edit("https://example.org:8443/feed/private?key=new"))
        assertEquals("http://example.org/", edit("http://example.org/feed/private"))
        assertEquals("", edit("https:///"))
        val equivalent = "https://EXAMPLE.org:443/feed/private?key=old"
        assertEquals(equivalent, edit(equivalent))
        val replacement = "https://other.org/new?key=fresh"
        assertEquals(replacement, edit(replacement))
    }

    @Test fun changingBudgetTargetDropsTypedAndStoredKeys() {
        val state = BudgetEditUiState(id = "budget", serviceType = ApiServiceType.NEWAPI, baseUrl = url,
            userId = "42", apiKey = "typed", hasStoredKey = true)
        assertTrue(state.edited(state.copy(name = "rename")).credentialsReady)
        for (next in listOf(state.copy(userId = "43"), state.copy(serviceType = ApiServiceType.VAPI), state.copy(baseUrl = "$url/new"))) {
            val changed = state.edited(next)
            assertEquals("", changed.apiKey)
            assertFalse(changed.credentialsReady)
        }
    }

    @Test fun budgetBaseAllowsOnlyTransportSafeUrlsWithoutPrivateComponents() {
        assertTrue(HostRules.allowedBudgetBase("http://192.168.1.1:8080/api"))
        assertTrue(HostRules.allowedBudgetBase(url))
        for (invalid in listOf("https://user:pass@example.org", "https://user@example.org", "$url?token=x", "$url#secret", "http://example.org")) {
            assertFalse(HostRules.allowedBudgetBase(invalid))
        }
    }

    @Test fun budgetBindsAccountAndService() {
        val config = ApiBudgetConfig("b", "budget", ApiServiceType.NEWAPI, url, "42", createdAt = Instant.EPOCH)
        val draft = ApiBudgetForm("b", "budget", ApiServiceType.NEWAPI, "", url, "42", "USD", null, null, 90, true)
        assertTrue(draft.matches(config))
        assertFalse(draft.copy(userId = "43").matches(config))
        assertFalse(draft.copy(baseUrl = "$url/new").matches(config))
        assertFalse(draft.copy(serviceType = ApiServiceType.VAPI).matches(config))
    }

    @Test fun budgetAlertScopeSurvivesRenamingButIsRotatedOnKeyAccountOrTargetChange() {
        val date = java.time.LocalDate.of(2026, 12, 12)
        val month = java.time.YearMonth.from(date)
        val raw = BudgetSnapshot("PACKY", usedAmount = "20", dailySpentAmount = "12", fetchedAt = Instant.EPOCH)
        val first = raw.withBaseline(null, month)
        val config = ApiBudgetConfig("b", "budget", ApiServiceType.PACKY, url, "42",
            snapshotJson = SnapshotCodec.encodeBudget(first), createdAt = Instant.EPOCH)
        val draft = ApiBudgetForm("b", "budget", ApiServiceType.PACKY, "same", url, "42", "USD", null, null, 90, true)
        val limit = java.math.BigDecimal.TEN
        val computation = BudgetComputation.compute(raw, limit, limit, 90)
        val sent = computation.alerts("b", date, 90, first.alertScope).map { it.marker }.toSet()
        fun pending(form: ApiBudgetForm): Int {
            val previous = form.retainedSnapshot(config, "same")?.let(SnapshotCodec::decodeBudget)
            val refreshed = raw.withBaseline(previous, month)
            return computation.alerts("b", date, 90, refreshed.alertScope).count { it.shouldPost(sent::contains) }
        }
        assertEquals(0, pending(draft.copy(name = "rename", apiKey = "")))
        assertEquals(0, pending(draft))
        assertEquals(2, pending(draft.copy(userId = "43")))
        assertEquals(2, pending(draft.copy(apiKey = "replacement")))
        assertEquals(2, pending(draft.copy(baseUrl = "$url/new")))
    }

    @Test fun aiUsesEffectiveEndpointAndProvider() {
        val provider = IntegrationSettings(aiProvider = AiProvider.OPENAI)
        val old = AiRecognitionService.identity(provider)
        assertEquals(old, AiRecognitionService.identity(provider.copy(aiEndpoint = "https://api.openai.com:443/v1/")))
        assertNotEquals(old, AiRecognitionService.identity(provider.copy(aiEndpoint = url)))
        assertNotEquals(old, AiRecognitionService.identity(provider.copy(aiProvider = AiProvider.CUSTOM, aiEndpoint = old.second)))
    }

    @Test fun legacyResponseIsIgnoredOnReadAndNeverWritten() {
        val snapshot = SnapshotCodec.decodeBudget("""{"st":"NEWAPI","raw":"secret","f":"123"}""")
        assertFalse(SnapshotCodec.encodeBudget(requireNotNull(snapshot)).contains("secret"))
    }
}
