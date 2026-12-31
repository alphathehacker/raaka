package com.raaka.agent.network

import com.raaka.agent.data.ProviderRecord
import com.raaka.agent.data.ProviderSecurity
import com.raaka.agent.data.ProviderTestEnvelopeData
import com.raaka.agent.data.ProviderUpsertRequest
import com.raaka.agent.data.ProvidersOverview
import com.raaka.agent.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

@Serializable
private data class ApiOkOverview(val ok: Boolean, val data: ProvidersOverview? = null)

@Serializable
private data class ApiOkProvider(val ok: Boolean, val data: ProviderRecord? = null)

@Serializable
private data class ApiOkTest(val ok: Boolean, val data: ProviderTestEnvelopeData? = null)

@Serializable
private data class ApiErrorBody(val ok: Boolean = false, val error: ApiErrorDetail? = null)

@Serializable
private data class ApiErrorDetail(val code: String = "ERROR", val message: String = "Request failed")

/**
 * Authenticated REST client for `/api/v1/providers*`.
 *
 * Security:
 * - Refuses to transmit provider API keys over plaintext HTTP to non-loopback hosts.
 * - Uses Bearer authentication from Android Keystore [SettingsStore].
 * - Never logs Authorization headers, API keys, or request bodies.
 */
class ProviderApiClient(private val settingsStore: SettingsStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun baseHttpUrl(): Pair<String, Boolean> {
        val cfg = settingsStore.load()
        val wsUrl = cfg.backendUrl.trim()
        val converted = when {
            wsUrl.startsWith("wss://") -> "https://" + wsUrl.removePrefix("wss://")
            wsUrl.startsWith("ws://") -> "http://" + wsUrl.removePrefix("ws://")
            wsUrl.startsWith("https://") || wsUrl.startsWith("http://") -> wsUrl
            else -> throw IllegalArgumentException("Invalid backend URL scheme.")
        }
        val parsed = converted.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid backend URL.")
        val base = "${parsed.scheme}://${parsed.host}:${parsed.port}"
        val secureOrLoopback = parsed.scheme == "https" || ProviderSecurity.isLoopbackHost(parsed.host)
        return base to secureOrLoopback
    }

    private fun buildRequest(path: String, hasSecret: Boolean): Pair<Request.Builder, Boolean> {
        val cfg = settingsStore.load()
        val (base, secureOrLoopback) = baseHttpUrl()
        if (hasSecret && !secureOrLoopback) {
            throw SecurityException(
                "Refusing to send API credentials over insecure http://. Use wss:// / https:// TLS."
            )
        }
        val builder = Request.Builder().url("$base$path")
        if (cfg.bearerToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${cfg.bearerToken}")
        }
        return builder to secureOrLoopback
    }

    private fun parseError(body: String, code: Int): String {
        val parsed = runCatching { json.decodeFromString<ApiErrorBody>(body) }.getOrNull()
        return parsed?.error?.message ?: "Backend returned HTTP $code."
    }

    suspend fun fetchOverview(): Result<ProvidersOverview> = withContext(Dispatchers.IO) {
        runCatching {
            val (builder, _) = buildRequest("/api/v1/providers", hasSecret = false)
            client.newCall(builder.get().build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(parseError(text, resp.code))
                val env = json.decodeFromString<ApiOkOverview>(text)
                env.data ?: error("Empty providers response.")
            }
        }
    }

    suspend fun upsertProvider(req: ProviderUpsertRequest): Result<ProviderRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val sendingSecret = !req.apiKey.isNullOrBlank()
            val (builder, _) = buildRequest("/api/v1/providers", hasSecret = sendingSecret)
            val body = json.encodeToString(req).toRequestBody(mediaJson)
            client.newCall(builder.post(body).build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(parseError(text, resp.code))
                val env = json.decodeFromString<ApiOkProvider>(text)
                env.data ?: error("Empty provider response.")
            }
        }
    }

    suspend fun testProvider(providerId: String): Result<ProviderTestEnvelopeData> = withContext(Dispatchers.IO) {
        runCatching {
            val (builder, _) = buildRequest("/api/v1/providers/$providerId/test", hasSecret = false)
            client.newCall(builder.post("{}".toRequestBody(mediaJson)).build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(parseError(text, resp.code))
                val env = json.decodeFromString<ApiOkTest>(text)
                env.data ?: error("Empty connectivity test response.")
            }
        }
    }

    suspend fun activateProvider(providerId: String): Result<ProviderRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val (builder, _) = buildRequest("/api/v1/providers/$providerId/activate", hasSecret = false)
            client.newCall(builder.post("{}".toRequestBody(mediaJson)).build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(parseError(text, resp.code))
                val env = json.decodeFromString<ApiOkProvider>(text)
                env.data ?: error("Empty activate response.")
            }
        }
    }

    suspend fun deleteProvider(providerId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val (builder, _) = buildRequest("/api/v1/providers/$providerId", hasSecret = false)
            client.newCall(builder.delete().build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(parseError(text, resp.code))
            }
        }
    }
}
