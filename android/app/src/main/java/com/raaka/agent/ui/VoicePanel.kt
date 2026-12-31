package com.raaka.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.raaka.agent.voice.TtsAvailabilityStatus
import com.raaka.agent.voice.VoiceLanguage
import com.raaka.agent.voice.VoiceSessionState
import com.raaka.agent.voice.VoiceSnapshot

/**
 * Dedicated push-to-talk bilingual voice interface (English & Telugu).
 * Zero always-on listening: microphone activates ONLY when tapped by the user.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoicePanel(
    voiceState: VoiceSnapshot,
    killSwitchEngaged: Boolean,
    onSelectLanguage: (VoiceLanguage) -> Unit,
    onMicPressed: () -> Unit,
    onCancelVoice: () -> Unit,
    onStopSpeaking: () -> Unit,
) {
    val isListening = voiceState.isListening
    val isProcessing = voiceState.state in setOf(
        VoiceSessionState.PROCESSING_SPEECH,
        VoiceSessionState.DISPATCHING_TO_AGENT,
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "Voice Control (Push-to-Talk)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    voiceState.state.name.replace('_', ' '),
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        isListening -> MaterialTheme.colorScheme.primary
                        voiceState.state == VoiceSessionState.ERROR -> MaterialTheme.colorScheme.error
                        voiceState.state == VoiceSessionState.AWAITING_APPROVAL -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            // Language selector (English / Telugu)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VoiceLanguage.entries.forEach { lang ->
                    val selected = voiceState.language == lang
                    if (selected) {
                        Button(onClick = { onSelectLanguage(lang) }) { Text(lang.shortLabel) }
                    } else {
                        OutlinedButton(onClick = { onSelectLanguage(lang) }) { Text(lang.shortLabel) }
                    }
                }
            }

            // Honest TTS voice availability readout
            val ttsBadge = when (voiceState.ttsStatus) {
                TtsAvailabilityStatus.INITIALIZING -> "TTS: Initializing..."
                TtsAvailabilityStatus.READY ->
                    "TTS: EN ${if (voiceState.englishTtsAvailable) "OK" else "N/A"} • TE ${if (voiceState.teluguTtsAvailable) "OK" else "Missing (EN fallback)"}"
                TtsAvailabilityStatus.FALLBACK_ENGLISH -> "TTS: Telugu missing — using English fallback"
                TtsAvailabilityStatus.UNAVAILABLE -> "TTS: Unavailable (text-only)"
                TtsAvailabilityStatus.ERROR -> "TTS: Initialization failed (text-only)"
            }
            Text(ttsBadge, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            // Large accessible Microphone push-to-talk button
            Button(
                onClick = onMicPressed,
                enabled = !killSwitchEngaged,
                colors = if (isListening) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .semantics {
                        contentDescription = if (isListening) "Stop listening" else "Tap to speak command"
                    },
            ) {
                Text(
                    text = when {
                        killSwitchEngaged -> "Voice Disabled (Kill Switch ON)"
                        isListening -> "Listening… Tap to Finish"
                        voiceState.language.isTelugu -> "మైక్ నొక్కి మాట్లాడండి (Speak)"
                        else -> "Tap to Speak Command"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }

            // Listening level or processing indicator
            if (isListening) {
                LinearProgressIndicator(
                    progress = { (voiceState.rmsLevel / 12f).coerceIn(0.08f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (isProcessing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    if (voiceState.language.isTelugu) "కమాండ్ ప్రాసెస్ అవుతోంది..." else "Processing voice command…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // Recognized partial / final text
            if (voiceState.partialText.isNotBlank()) {
                Text(
                    "Hearing: \"${voiceState.partialText}\"",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (voiceState.finalText.isNotBlank()) {
                Text(
                    "Recognized: \"${voiceState.finalText}\"",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
            }

            // Spoken response status
            if (voiceState.isSpeaking || voiceState.spokenText.isNotBlank()) {
                Text(
                    if (voiceState.isSpeaking) "Speaking: \"${voiceState.spokenText}\""
                    else "Last spoken: \"${voiceState.spokenText}\"",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }

            // Stop-speaking & Cancel controls
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (voiceState.isSpeaking) {
                    OutlinedButton(onClick = onStopSpeaking) { Text("Stop Speaking") }
                }
                if (isListening || isProcessing || voiceState.state == VoiceSessionState.AWAITING_APPROVAL) {
                    OutlinedButton(onClick = onCancelVoice) { Text("Cancel Command") }
                }
            }

            // Honest warnings & errors
            voiceState.warningMessage?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
            voiceState.errorMessage?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            // Bilingual example hint
            Text(
                if (voiceState.language.isTelugu) {
                    "ఉదా: \"సెట్టింగ్స్ తెరువు\" • \"వైఫై ఆన్ చేయి\" • \"కిందికి స్క్రోల్ చేయి\""
                } else {
                    "Try: \"Open Settings\" • \"Turn on Wi-Fi\" • \"Scroll down\""
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
