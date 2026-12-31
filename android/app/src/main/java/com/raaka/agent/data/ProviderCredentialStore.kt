package com.raaka.agent.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Android Keystore-backed store for Multi-LLM Provider metadata and credentials.
 *
 * Security invariants:
 * - Encrypted at rest with AES-256-GCM MasterKey + EncryptedSharedPreferences.
 * - UI layers only ever receive [ProviderRecord] containing `apiKeyMasked` (never raw keys).
 * - Google Gemini is seeded as the initial selected provider (`unconfigured` until verified).
 */
class ProviderCredentialStore(context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefs: SharedPreferences = createEncryptedPrefs(context)

    init {
        ensureDefaultGeminiSeeded()
    }

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private fun ensureDefaultGeminiSeeded() {
        val existing = loadRecordsInternal()
        if (existing.isEmpty()) {
            val gemini = ProviderSecurity.catalogItem("gemini")
            val seed = ProviderRecord(
                providerId = "gemini",
                kind = "gemini",
                displayName = gemini.displayName,
                model = gemini.defaultModel,
                baseUrl = gemini.defaultBaseUrl,
                apiFormat = gemini.apiFormat,
                requiresApiKey = gemini.requiresApiKey,
                hasApiKey = false,
                apiKeyMasked = null,
                configured = false,
                verified = false,
                status = "unconfigured",
                isActive = true,
                isDefault = true,
                capabilities = gemini.defaultCapabilities,
            )
            saveRecordsInternal(listOf(seed))
            prefs.edit().putString(KEY_ACTIVE_ID, "gemini").apply()
        }
    }

    private fun loadRecordsInternal(): List<ProviderRecord> {
        val raw = prefs.getString(KEY_RECORDS_JSON, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<ProviderRecord>>(raw) }.getOrDefault(emptyList())
    }

    private fun saveRecordsInternal(records: List<ProviderRecord>) {
        prefs.edit().putString(KEY_RECORDS_JSON, json.encodeToString(records)).apply()
    }

    /** Returns masked public provider records only — never exposes stored API keys. */
    fun listProviders(): List<ProviderRecord> {
        val activeId = activeProviderId()
        return loadRecordsInternal().map { it.copy(isActive = it.providerId == activeId) }
    }

    fun activeProviderId(): String? = prefs.getString(KEY_ACTIVE_ID, "gemini")

    fun activeProvider(): ProviderRecord? = listProviders().firstOrNull { it.isActive }

    /** Stores or replaces a provider entry and optionally encrypts a new API key. */
    fun saveProvider(
        record: ProviderRecord,
        rawApiKey: String? = null,
        clearApiKey: Boolean = false,
        setActive: Boolean = false,
    ): ProviderRecord {
        val editor = prefs.edit()
        var masked = record.apiKeyMasked
        var hasKey = record.hasApiKey
        if (clearApiKey) {
            editor.remove(secretKey(record.providerId))
            masked = null
            hasKey = false
        } else if (!rawApiKey.isNullOrBlank()) {
            val cleaned = rawApiKey.trim()
            editor.putString(secretKey(record.providerId), cleaned)
            masked = ProviderSecurity.maskSecret(cleaned)
            hasKey = true
        }
        val stored = record.copy(hasApiKey = hasKey, apiKeyMasked = masked)
        val updated = loadRecordsInternal().toMutableList()
        val idx = updated.indexOfFirst { it.providerId == stored.providerId }
        if (idx >= 0) updated[idx] = stored else updated.add(stored)
        editor.putString(KEY_RECORDS_JSON, json.encodeToString(updated))
        if (setActive || activeProviderId() == null) {
            editor.putString(KEY_ACTIVE_ID, stored.providerId)
        }
        editor.apply()
        return stored.copy(isActive = (activeProviderId() == stored.providerId))
    }

    /** Replaces local masked metadata from backend overview without overwriting encrypted local keys. */
    fun syncFromBackend(overview: ProvidersOverview) {
        val editor = prefs.edit()
        editor.putString(KEY_RECORDS_JSON, json.encodeToString(overview.providers))
        if (overview.activeProviderId != null) {
            editor.putString(KEY_ACTIVE_ID, overview.activeProviderId)
        }
        editor.apply()
    }

    fun setActive(providerId: String) {
        prefs.edit().putString(KEY_ACTIVE_ID, providerId).apply()
    }

    /** Revokes and permanently removes a provider record and its Keystore-encrypted API key. */
    fun deleteProvider(providerId: String) {
        val remaining = loadRecordsInternal().filterNot { it.providerId == providerId }
        val editor = prefs.edit()
            .remove(secretKey(providerId))
            .putString(KEY_RECORDS_JSON, json.encodeToString(remaining))
        if (activeProviderId() == providerId) {
            val nextActive = remaining.firstOrNull()?.providerId
            if (nextActive != null) editor.putString(KEY_ACTIVE_ID, nextActive)
            else editor.remove(KEY_ACTIVE_ID)
        }
        editor.apply()
    }

    /** Internal helper used only by authenticated TLS backend sync — never exposed to UI. */
    internal fun getSecretForSync(providerId: String): String? =
        prefs.getString(secretKey(providerId), null)

    private fun secretKey(providerId: String): String = "secret_$providerId"

    companion object {
        private const val PREFS_FILE = "raaka_llm_provider_vault"
        private const val KEY_RECORDS_JSON = "provider_records_json"
        private const val KEY_ACTIVE_ID = "active_provider_id"
    }
}
