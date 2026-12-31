package com.raaka.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.raaka.agent.data.RaakaConfig
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    currentConfig: RaakaConfig,
    activeProviderSummary: String,
    onOpenAiProviders: () -> Unit,
    muteCompletionVoice: Boolean,
    onMuteCompletionVoiceChange: (Boolean) -> Unit,
    onSave: (url: String, token: String, languageTag: String, speechRate: Float, speechVolume: Float) -> Unit,
    onBack: () -> Unit,
) {
    var url by remember { mutableStateOf(currentConfig.backendUrl) }
    var token by remember { mutableStateOf(currentConfig.bearerToken) }
    var language by remember { mutableStateOf(currentConfig.languageTag) }
    var speechRate by remember { mutableFloatStateOf(currentConfig.speechRate) }
    var speechVolume by remember { mutableFloatStateOf(currentConfig.speechVolume) }
    var savedNote by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            "Device ID: ${currentConfig.deviceId}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI Providers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    activeProviderSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onOpenAiProviders) {
                    Text("Manage AI Providers")
                }
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        OutlinedTextField(
            value = url,
            onValueChange = { url = it; savedNote = false },
            label = { Text("Backend WebSocket URL (wss:// preferred)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = token,
            onValueChange = { token = it; savedNote = false },
            label = { Text("Bearer Auth Token (stored in Keystore)") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        Text("Preferred Voice Language", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("en-IN", "en-US", "te-IN").forEach { tag ->
                val selected = language == tag
                if (selected) {
                    Button(onClick = { language = tag; savedNote = false }) { Text(tag) }
                } else {
                    OutlinedButton(onClick = { language = tag; savedNote = false }) { Text(tag) }
                }
            }
        }

        Text("Speech Rate: ${((speechRate * 100).roundToInt() / 100.0)}x", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = speechRate,
            onValueChange = { speechRate = it; savedNote = false },
            valueRange = 0.5f..2.0f,
        )

        Text("Speech Volume: ${(speechVolume * 100).roundToInt()}%", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = speechVolume,
            onValueChange = { speechVolume = it; savedNote = false },
            valueRange = 0.0f..1.0f,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Mute completion voice", style = MaterialTheme.typography.titleSmall)
                Text(
                    "No voice announcement when a task finishes, fails or stops. " +
                        "Approval prompts still speak. Applies immediately.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = muteCompletionVoice,
                onCheckedChange = onMuteCompletionVoiceChange,
            )
        }

        if (savedNote) {
            Text("Saved securely to Android Keystore.", color = MaterialTheme.colorScheme.secondary)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
            Button(onClick = { onSave(url, token, language, speechRate, speechVolume); savedNote = true }) {
                Text("Save")
            }
            OutlinedButton(onClick = onBack) {
                Text("Back")
            }
        }
    }
}
