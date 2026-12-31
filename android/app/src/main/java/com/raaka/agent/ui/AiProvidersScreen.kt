package com.raaka.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.raaka.agent.data.ProviderCredentialStore
import com.raaka.agent.data.ProviderRecord
import com.raaka.agent.data.ProviderSecurity
import com.raaka.agent.data.ProviderUpsertRequest
import com.raaka.agent.network.ProviderApiClient
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AiProvidersScreen(
    credentialStore: ProviderCredentialStore,
    apiClient: ProviderApiClient,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var providers by remember { mutableStateOf(credentialStore.listProviders()) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    // Add / Replace editor state (raw API key field is cleared immediately after save).
    var selectedKind by remember { mutableStateOf("gemini") }
    var editingProviderId by remember { mutableStateOf<String?>(null) }
    val selectedCatalog = ProviderSecurity.catalogItem(selectedKind)
    var displayName by remember { mutableStateOf(selectedCatalog.displayName) }
    var modelName by remember { mutableStateOf(selectedCatalog.defaultModel) }
    var baseUrl by remember { mutableStateOf(selectedCatalog.defaultBaseUrl) }
    var apiKeyInput by remember { mutableStateOf("") }

    fun refreshLocal() {
        providers = credentialStore.listProviders()
    }

    fun selectCatalogKind(kind: String) {
        selectedKind = kind
        editingProviderId = null
        val item = ProviderSecurity.catalogItem(kind)
        displayName = item.displayName
        modelName = item.defaultModel
        baseUrl = item.defaultBaseUrl
        apiKeyInput = ""
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "AI Providers",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            OutlinedButton(onClick = onBack) { Text("Back") }
        }

        Text(
            "Google Gemini is the initial default provider, but Raaka stays provider-independent. " +
                "Muse (relay) needs no API key: tasks queue on your backend for Muse to claim. " +
                "Other API keys are encrypted in Android Keystore and backend vault, sent only over TLS/WSS " +
                "(or loopback dev), and never shown in full after saving.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        statusMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodyMedium)
        }
        errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    errorMessage = null
                    scope.launch {
                        apiClient.fetchOverview()
                            .onSuccess { overview ->
                                credentialStore.syncFromBackend(overview)
                                refreshLocal()
                                statusMessage = "Synced ${overview.providers.size} provider(s) from backend."
                            }
                            .onFailure { err ->
                                errorMessage = "Backend sync unavailable: ${err.message}"
                            }
                        busy = false
                    }
                },
            ) {
                Text("Sync with Backend")
            }
        }

        Text("Configured Providers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

        providers.forEach { provider ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = if (provider.isActive) {
                    CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                } else {
                    CardDefaults.cardColors()
                },
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "${provider.displayName}${if (provider.isActive) " (Active)" else ""}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            provider.status.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = when (provider.status) {
                                "verified" -> MaterialTheme.colorScheme.primary
                                "auth_failed", "unreachable", "error", "model_not_found" -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    Text("ID: ${provider.providerId} • Model: ${provider.model}", style = MaterialTheme.typography.bodySmall)
                    Text("Endpoint: ${provider.baseUrl}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "Credential: " + when {
                            !provider.apiKeyMasked.isNullOrBlank() -> provider.apiKeyMasked
                            !provider.requiresApiKey -> "Not required"
                            else -> "Not configured"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (provider.capabilities.imageInput) AssistChip(onClick = {}, label = { Text("Images") })
                        if (provider.capabilities.toolCalling) AssistChip(onClick = {}, label = { Text("Tools") })
                        if (provider.capabilities.structuredOutput) AssistChip(onClick = {}, label = { Text("JSON") })
                        if (provider.capabilities.streaming) AssistChip(onClick = {}, label = { Text("Stream") })
                    }
                    provider.lastError?.let {
                        Text("Last error: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!provider.isActive) {
                            Button(
                                enabled = !busy,
                                onClick = {
                                    busy = true
                                    errorMessage = null
                                    credentialStore.setActive(provider.providerId)
                                    refreshLocal()
                                    scope.launch {
                                        apiClient.activateProvider(provider.providerId)
                                            .onSuccess {
                                                statusMessage = "Switched active provider to ${provider.displayName}."
                                            }
                                            .onFailure { err ->
                                                statusMessage = "Selected locally; backend switch failed: ${err.message}"
                                            }
                                        busy = false
                                    }
                                },
                            ) { Text("Set Active") }
                        }

                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                busy = true
                                errorMessage = null
                                statusMessage = "Testing ${provider.displayName}..."
                                scope.launch {
                                    apiClient.testProvider(provider.providerId)
                                        .onSuccess { data ->
                                            credentialStore.saveProvider(data.provider)
                                            refreshLocal()
                                            if (data.test.ok) {
                                                statusMessage = "${provider.displayName} verified (${data.test.latencyMs} ms)."
                                            } else {
                                                errorMessage = "${provider.displayName}: ${data.test.message}"
                                                statusMessage = null
                                            }
                                        }
                                        .onFailure { err ->
                                            errorMessage = "Test failed: ${err.message}"
                                            statusMessage = null
                                        }
                                    busy = false
                                }
                            },
                        ) { Text("Test") }

                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                editingProviderId = provider.providerId
                                selectedKind = provider.kind
                                displayName = provider.displayName
                                modelName = provider.model
                                baseUrl = provider.baseUrl
                                apiKeyInput = "" // Never repopulate stored raw key.
                                statusMessage = "Editing ${provider.providerId}. Enter a new key to replace it."
                            },
                        ) { Text("Replace / Edit") }

                        OutlinedButton(
                            enabled = !busy,
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                            onClick = {
                                busy = true
                                errorMessage = null
                                credentialStore.deleteProvider(provider.providerId)
                                refreshLocal()
                                scope.launch {
                                    apiClient.deleteProvider(provider.providerId)
                                        .onSuccess {
                                            statusMessage = "Revoked and deleted ${provider.providerId}."
                                        }
                                        .onFailure { err ->
                                            statusMessage = "Deleted locally; backend revoke failed: ${err.message}"
                                        }
                                    busy = false
                                }
                            },
                        ) { Text("Delete") }
                    }
                }
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        Text(
            if (editingProviderId != null) "Edit / Replace Provider ($editingProviderId)" else "Add Provider",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ProviderSecurity.builtInCatalog.forEach { item ->
                val chosen = selectedKind == item.kind
                if (chosen) {
                    Button(onClick = { selectCatalogKind(item.kind) }) { Text(item.displayName) }
                } else {
                    OutlinedButton(onClick = { selectCatalogKind(item.kind) }) { Text(item.displayName) }
                }
            }
        }

        OutlinedTextField(
            value = displayName,
            onValueChange = { displayName = it },
            label = { Text("Display Name") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        if (selectedKind == "muse_relay") {
            Text(
                "Muse (relay) uses your Raaka backend as a queue: no API key and no model " +
                    "to configure here. The backend needs its separate Muse relay token set, " +
                    "and Muse claims each task step by step. On-device approval still applies.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (selectedKind != "muse_relay") {
        OutlinedTextField(
            value = modelName,
            onValueChange = { modelName = it },
            label = { Text("Model Name") },
            placeholder = { Text(selectedCatalog.defaultModel.ifBlank { "e.g. gpt-4o-mini" }) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = { Text("Endpoint URL") },
            placeholder = { Text(selectedCatalog.defaultBaseUrl.ifBlank { "https://your-endpoint/v1" }) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = apiKeyInput,
            onValueChange = { apiKeyInput = it },
            label = {
                Text(
                    if (selectedCatalog.requiresApiKey) {
                        "API Key (masked after save; leave blank to keep existing)"
                    } else {
                        "API Key (optional for local/custom endpoint)"
                    },
                )
            },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                enabled = !busy && modelName.isNotBlank() && baseUrl.isNotBlank(),
                onClick = {
                    busy = true
                    errorMessage = null
                    val targetId = editingProviderId ?: selectedKind
                    val submittedKey = if (selectedKind == "muse_relay") {
                        null
                    } else {
                        apiKeyInput.trim().ifEmpty { null }
                    }
                    // Immediately clear raw secret input from Compose state.
                    apiKeyInput = ""
                    val localRecord = ProviderRecord(
                        providerId = targetId,
                        kind = selectedKind,
                        displayName = displayName.trim().ifBlank { selectedCatalog.displayName },
                        model = modelName.trim(),
                        baseUrl = baseUrl.trim(),
                        apiFormat = selectedCatalog.apiFormat,
                        requiresApiKey = selectedCatalog.requiresApiKey,
                        status = if (submittedKey != null || !selectedCatalog.requiresApiKey) "unverified" else "unconfigured",
                        verified = false,
                        configured = false,
                        capabilities = selectedCatalog.defaultCapabilities,
                    )
                    credentialStore.saveProvider(localRecord, rawApiKey = submittedKey)
                    refreshLocal()
                    scope.launch {
                        val req = ProviderUpsertRequest(
                            providerId = targetId,
                            kind = selectedKind,
                            model = localRecord.model,
                            displayName = localRecord.displayName,
                            baseUrl = localRecord.baseUrl,
                            apiKey = submittedKey,
                            validateNow = true,
                        )
                        apiClient.upsertProvider(req)
                            .onSuccess { backendRecord ->
                                credentialStore.saveProvider(backendRecord)
                                refreshLocal()
                                statusMessage = if (backendRecord.verified) {
                                    "Saved & verified ${backendRecord.displayName}."
                                } else {
                                    "Saved ${backendRecord.displayName} (status: ${backendRecord.status})."
                                }
                                editingProviderId = null
                            }
                            .onFailure { err ->
                                errorMessage = "Saved locally in Keystore; backend sync/validation failed: ${err.message}"
                            }
                        busy = false
                    }
                },
            ) {
                Text("Save & Validate")
            }

            if (editingProviderId != null) {
                OutlinedButton(onClick = { selectCatalogKind("gemini") }) { Text("Cancel Edit") }
            }
        }
    }
}
