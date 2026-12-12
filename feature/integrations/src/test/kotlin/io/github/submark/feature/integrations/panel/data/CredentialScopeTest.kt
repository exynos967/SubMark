package io.github.submark.feature.integrations.panel.data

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

    @Test fun budgetBindsAccountAndService() {
        val config = ApiBudgetConfig("b", "budget", ApiServiceType.NEWAPI, url, "42", createdAt = Instant.EPOCH)
        val draft = ApiBudgetForm("b", "budget", ApiServiceType.NEWAPI, "", url, "42", "USD", null, null, 90, true)
        assertTrue(draft.matches(config))
        assertFalse(draft.copy(userId = "43").matches(config))
        assertFalse(draft.copy(baseUrl = "$url/new").matches(config))
        assertFalse(draft.copy(serviceType = ApiServiceType.VAPI).matches(config))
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
