package com.raaka.agent

import com.raaka.agent.data.ProviderCapabilities
import com.raaka.agent.data.ProviderRecord
import com.raaka.agent.data.ProviderSecurity
import com.raaka.agent.data.ProvidersOverview
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelsTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun builtInCatalogContainsAllProvidersWithGeminiDefault() {
        val kinds = ProviderSecurity.builtInCatalog.map { it.kind }.toSet()
        assertEquals(setOf("gemini", "openai", "nvidia_nim", "ollama", "custom_openai", "muse_relay"), kinds)
        val gemini = ProviderSecurity.catalogItem("gemini")
        assertTrue(gemini.isDefault)
        assertTrue(gemini.requiresApiKey)
        assertFalse(ProviderSecurity.catalogItem("ollama").requiresApiKey)
        val muse = ProviderSecurity.catalogItem("muse_relay")
        assertEquals("Muse (relay)", muse.displayName)
        assertFalse(muse.requiresApiKey)
        assertEquals("muse", muse.defaultModel)
    }

    @Test
    fun maskSecretNeverReturnsFullKey() {
        assertNull(ProviderSecurity.maskSecret(null))
        assertNull(ProviderSecurity.maskSecret("   "))
        assertEquals("****", ProviderSecurity.maskSecret("short"))
        val raw = "AIzaSyFakeSecretValue987654"
        val masked = ProviderSecurity.maskSecret(raw)
        assertEquals("AIza****7654", masked)
        assertFalse(masked!!.contains(raw))
    }

    @Test
    fun loopbackCheckAllowsLocalDevOnly() {
        assertTrue(ProviderSecurity.isLoopbackHost("127.0.0.1"))
        assertTrue(ProviderSecurity.isLoopbackHost("localhost"))
        assertTrue(ProviderSecurity.isLoopbackHost("10.0.2.2"))
        assertTrue(ProviderSecurity.isLoopbackHost("::1"))
        assertFalse(ProviderSecurity.isLoopbackHost("api.openai.com"))
        assertFalse(ProviderSecurity.isLoopbackHost("192.168.1.25"))
    }

    @Test
    fun providerOverviewSerializationRoundTripsMaskedRecords() {
        val rec = ProviderRecord(
            providerId = "gemini",
            kind = "gemini",
            displayName = "Google Gemini",
            model = "gemini-2.5-flash",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            apiKeyMasked = "AIza****7654",
            hasApiKey = true,
            configured = true,
            verified = true,
            status = "verified",
            isActive = true,
            isDefault = true,
            capabilities = ProviderCapabilities(
                imageInput = true,
                toolCalling = true,
                structuredOutput = true,
                streaming = true,
            ),
        )
        val overview = ProvidersOverview(
            defaultProvider = "gemini",
            activeProviderId = "gemini",
            activeConfigured = true,
            activeProvider = rec,
            providers = listOf(rec),
            catalog = ProviderSecurity.builtInCatalog,
        )
        val decoded = json.decodeFromString<ProvidersOverview>(json.encodeToString(overview))
        assertEquals("gemini", decoded.defaultProvider)
        assertEquals("AIza****7654", decoded.activeProvider?.apiKeyMasked)
        assertTrue(decoded.activeProvider?.capabilities?.imageInput == true)
    }
}
