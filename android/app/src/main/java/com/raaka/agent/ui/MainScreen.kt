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
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.raaka.agent.data.ConnectionStatus
import com.raaka.agent.data.TaskHistoryEntry
import com.raaka.agent.network.BackendConnectionState
import com.raaka.agent.voice.VoiceLanguage
import com.raaka.agent.voice.VoiceSnapshot

@Composable
fun MainScreen(
    connectionState: BackendConnectionState,
    voiceState: VoiceSnapshot,
    recentHistory: List<TaskHistoryEntry>,
    killSwitchEngaged: Boolean,
    accessibilityEnabled: Boolean,
    screenCaptureActive: Boolean,
    onSelectLanguage: (VoiceLanguage) -> Unit,
    onMicPressed: () -> Unit,
    onCancelVoice: () -> Unit,
    onStopSpeaking: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onStartTask: (String) -> Unit,
    onStopTask: () -> Unit,
    onToggleKillSwitch: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    var commandText by remember { mutableStateOf("") }
    val activeTask = connectionState.task
    val taskRunning = activeTask.status in setOf("planning", "running", "awaiting_input")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Raaka ✨",
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = "Phase 5 • Multi-Step Bilingual Android Agent (NOCA)",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        VoicePanel(
            voiceState = voiceState,
            killSwitchEngaged = killSwitchEngaged,
            onSelectLanguage = onSelectLanguage,
            onMicPressed = onMicPressed,
            onCancelVoice = onCancelVoice,
            onStopSpeaking = onStopSpeaking,
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Run Agent Command (Text)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = commandText,
                    onValueChange = { commandText = it },
                    label = { Text("Type English or Telugu instruction") },
                    placeholder = { Text("e.g., Open YouTube, search Telugu music, play first result") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { onStartTask(commandText) },
                        enabled = connectionState.status == ConnectionStatus.CONNECTED &&
                            commandText.isNotBlank() && !killSwitchEngaged && !taskRunning,
                    ) {
                        Text("Run Task")
                    }
                    if (taskRunning) {
                        OutlinedButton(onClick = onStopTask) { Text("Cancel Task") }
                    }
                }
                if (activeTask.status != "idle") {
                    val verifiedPart = if (activeTask.verified) " • VERIFIED" else ""
                    val stepsPart = if (activeTask.planStepCount > 0) {
                        " (${activeTask.completedStepCount}/${activeTask.planStepCount} steps)"
                    } else {
                        ""
                    }
                    Text(
                        "Task: ${activeTask.status.uppercase()}$verifiedPart$stepsPart",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = when {
                            activeTask.verified -> MaterialTheme.colorScheme.secondary
                            activeTask.status == "failed" -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.tertiary
                        },
                    )
                    if (activeTask.query.isNotBlank()) {
                        Text("Request: \"${activeTask.query}\"", style = MaterialTheme.typography.bodySmall)
                    }
                    if (activeTask.planStepCount > 0) {
                        val fraction = (activeTask.completedStepCount.toFloat() / activeTask.planStepCount.toFloat())
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    }
                    if (activeTask.currentStepLabel.isNotBlank()) {
                        Text(
                            "Current step: ${activeTask.currentStepLabel}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (activeTask.status == "awaiting_input") {
                        Text(
                            "Waiting for your on-device approval before continuing.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    activeTask.steps.take(5).forEach { step ->
                        Text(
                            "• [${step.status.uppercase()}] ${step.description}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (activeTask.summary.isNotBlank()) {
                        Text(activeTask.summary, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // Recent persistent task history summary
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Recent Task History", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (recentHistory.isEmpty()) {
                    Text(
                        "No saved tasks yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    recentHistory.take(3).forEach { item ->
                        Text(
                            "• [${item.status.uppercase()}${if (item.verified) " ✓" else ""}] ${item.commandSummary}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                OutlinedButton(onClick = onOpenHistory, modifier = Modifier.padding(top = 4.dp)) {
                    Text(if (recentHistory.isEmpty()) "Open Task History" else "View All History (${recentHistory.size})")
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Backend Connection", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("Status: ${connectionState.status.name}")
                connectionState.sessionId?.let { Text("Session: $it") }
                connectionState.lastActionSummary?.let { Text("Last action: $it") }
                connectionState.lastError?.let {
                    Text("Last error: $it", color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                    if (connectionState.status == ConnectionStatus.DISCONNECTED) {
                        Button(onClick = onConnect) { Text("Connect") }
                    } else {
                        OutlinedButton(onClick = onDisconnect) { Text("Disconnect") }
                    }
                    OutlinedButton(onClick = onOpenSettings) { Text("Settings") }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Controller Status", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "AccessibilityService: ${if (accessibilityEnabled) "ENABLED" else "NOT ENABLED"}",
                    color = if (accessibilityEnabled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                )
                Text(
                    "Screen Capture: ${if (screenCaptureActive) "ACTIVE (ON-DEMAND)" else "NOT ACTIVE"}",
                    color = if (screenCaptureActive) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                )
                OutlinedButton(onClick = onOpenPermissions, modifier = Modifier.padding(top = 6.dp)) {
                    Text("Manage Permissions & Privacy")
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Safety Kill Switch", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    if (killSwitchEngaged) "ENGAGED — all automation stopped immediately."
                    else "Ready — blocks passwords/OTPs and requires local approval for sensitive actions.",
                )
                OutlinedButton(onClick = onToggleKillSwitch, modifier = Modifier.padding(top = 6.dp)) {
                    Text(if (killSwitchEngaged) "Reset Kill Switch" else "STOP ALL AUTOMATION")
                }
            }
        }
    }
}
