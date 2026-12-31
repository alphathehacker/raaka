package com.raaka.agent.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Shared data models for Raaka's Multi-LLM Provider Manager.
 * Matches backend `/api/v1/providers` JSON payloads.
 * Raw API keys are NEVER returned by the backend or exposed to Compose UI after saving.
 */
@Serializable
data class ProviderCapabilities(
    @SerialName("image_input") val imageInput: Boolean = false,
    @SerialName("tool_calling") val toolCalling: Boolean = false,
    @SerialName("structured_output") val structuredOutput: Boolean = false,
    val streaming: Boolean = false,
)

@Serializable
data class ProviderCatalogItem(
    val kind: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("default_base_url") val defaultBaseUrl: String,
    @SerialName("default_model") val defaultModel: String,
    @SerialName("api_format") val apiFormat: String,
    @SerialName("supports_custom_endpoint") val supportsCustomEndpoint: Boolean = true,
    @SerialName("requires_api_key") val requiresApiKey: Boolean = true,
    @SerialName("is_default") val isDefault: Boolean = false,
    @SerialName("suggested_models") val suggestedModels: List<String> = emptyList(),
    @SerialName("default_capabilities") val defaultCapabilities: ProviderCapabilities = ProviderCapabilities(),
)

@Serializable
data class ProviderRecord(
    @SerialName("provider_id") val providerId: String,
    val kind: String,
    @SerialName("display_name") val displayName: String,
    val model: String,
    @SerialName("base_url") val baseUrl: String,
    @SerialName("api_format") val apiFormat: String = "openai_compat",
    @SerialName("requires_api_key") val requiresApiKey: Boolean = true,
    @SerialName("supports_custom_endpoint") val supportsCustomEndpoint: Boolean = true,
    @SerialName("has_api_key") val hasApiKey: Boolean = false,
    @SerialName("api_key_masked") val apiKeyMasked: String? = null,
    val configured: Boolean = false,
    val verified: Boolean = false,
    val status: String = "unconfigured",
    @SerialName("is_active") val isActive: Boolean = false,
    @SerialName("is_default") val isDefault: Boolean = false,
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("last_tested_at") val lastTestedAt: String? = null,
    @SerialName("updated_at") val updatedAt: String = "",
    val capabilities: ProviderCapabilities = ProviderCapabilities(),
)

@Serializable
data class ProvidersOverview(
    @SerialName("default_provider") val defaultProvider: String = "gemini",
    @SerialName("active_provider_id") val activeProviderId: String? = null,
    @SerialName("active_configured") val activeConfigured: Boolean = false,
    @SerialName("active_provider") val activeProvider: ProviderRecord? = null,
    val providers: List<ProviderRecord> = emptyList(),
    val catalog: List<ProviderCatalogItem> = emptyList(),
)

@Serializable
data class ProviderUpsertRequest(
    @SerialName("provider_id") val providerId: String? = null,
    val kind: String,
    val model: String,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("base_url") val baseUrl: String? = null,
    @SerialName("api_key") val apiKey: String? = null,
    @SerialName("clear_api_key") val clearApiKey: Boolean = false,
    val activate: Boolean = false,
    @SerialName("validate_now") val validateNow: Boolean = false,
)

@Serializable
data class ProviderTestResult(
    val ok: Boolean,
    val provider: String,
    val model: String,
    val endpoint: String,
    @SerialName("latency_ms") val latencyMs: Int = 0,
    val status: String,
    val message: String,
    @SerialName("auth_verified") val authVerified: Boolean = false,
    @SerialName("available_models") val availableModels: List<String> = emptyList(),
    val capabilities: ProviderCapabilities? = null,
)

@Serializable
data class ProviderTestEnvelopeData(
    val test: ProviderTestResult,
    val provider: ProviderRecord,
)

object ProviderSecurity {
    /** Non-reversible masked preview of a secret for UI display only. */
    fun maskSecret(secret: String?): String? {
        val cleaned = secret?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        return if (cleaned.length <= 8) "****" else "${cleaned.take(4)}****${cleaned.takeLast(4)}"
    }

    /** Checks whether a URL is loopback-only for local development transport rules. */
    fun isLoopbackHost(host: String): Boolean {
        val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        return h == "127.0.0.1" || h == "localhost" || h == "10.0.2.2" || h == "::1"
    }

    /**
     * Built-in catalog mirroring backend defaults so Settings -> AI Providers works
     * cleanly even before connecting to the backend.
     */
    val builtInCatalog: List<ProviderCatalogItem> = listOf(
        ProviderCatalogItem(
            kind = "gemini",
            displayName = "Google Gemini",
            defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
            defaultModel = "gemini-2.5-flash",
            apiFormat = "gemini_native",
            requiresApiKey = true,
            isDefault = true,
            suggestedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash"),
            defaultCapabilities = ProviderCapabilities(
                imageInput = true,
                toolCalling = true,
                structuredOutput = true,
                streaming = true,
            ),
        ),
        ProviderCatalogItem(
            kind = "openai",
            displayName = "OpenAI",
            defaultBaseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-4o-mini",
            apiFormat = "openai_compat",
            requiresApiKey = true,
            suggestedModels = listOf("gpt-4o-mini", "gpt-4o", "gpt-4.1-mini"),
            defaultCapabilities = ProviderCapabilities(
                imageInput = true,
                toolCalling = true,
                structuredOutput = true,
                streaming = true,
            ),
        ),
        ProviderCatalogItem(
            kind = "nvidia_nim",
            displayName = "NVIDIA NIM",
            defaultBaseUrl = "https://integrate.api.nvidia.com/v1",
            defaultModel = "meta/llama-3.3-70b-instruct",
            apiFormat = "openai_compat",
            requiresApiKey = true,
            suggestedModels = listOf(
                "meta/llama-3.3-70b-instruct",
                "nvidia/llama-3.1-nemotron-ultra-253b-v1",
                "meta/llama-3.2-90b-vision-instruct",
            ),
            defaultCapabilities = ProviderCapabilities(
                imageInput = false,
                toolCalling = true,
                structuredOutput = true,
                streaming = true,
            ),
        ),
        ProviderCatalogItem(
            kind = "ollama",
            displayName = "Ollama (Local)",
            defaultBaseUrl = "http://127.0.0.1:11434",
            defaultModel = "llama3.2",
            apiFormat = "ollama_native",
            requiresApiKey = false,
            suggestedModels = listOf("llama3.2", "qwen2.5:7b", "llava:latest"),
            defaultCapabilities = ProviderCapabilities(
                imageInput = false,
                toolCalling = true,
                structuredOutput = true,
                streaming = true,
            ),
        ),
        ProviderCatalogItem(
            kind = "muse_relay",
            displayName = "Muse (relay)",
            defaultBaseUrl = "http://127.0.0.1:8443",
            defaultModel = "muse",
            apiFormat = "muse_relay",
            supportsCustomEndpoint = true,
            requiresApiKey = false,
            suggestedModels = listOf("muse"),
            defaultCapabilities = ProviderCapabilities(
                imageInput = true,
                toolCalling = true,
                structuredOutput = true,
                streaming = false,
            ),
        ),
        ProviderCatalogItem(
            kind = "custom_openai",
            displayName = "Custom OpenAI-Compatible",
            defaultBaseUrl = "",
            defaultModel = "",
            apiFormat = "openai_compat",
            requiresApiKey = false,
            suggestedModels = emptyList(),
            defaultCapabilities = ProviderCapabilities(
                imageInput = false,
                toolCalling = true,
                structuredOutput = false,
                streaming = true,
            ),
        ),
    )

    fun catalogItem(kind: String): ProviderCatalogItem =
        builtInCatalog.firstOrNull { it.kind == kind } ?: builtInCatalog.first()
}
