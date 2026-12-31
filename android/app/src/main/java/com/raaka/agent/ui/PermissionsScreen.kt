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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.raaka.agent.capture.CaptureConsentState

@Composable
fun PermissionsScreen(
    accessibilityEnabled: Boolean,
    captureState: CaptureConsentState,
    notificationsGranted: Boolean,
    notificationAccessGranted: Boolean,
    onOpenNotificationAccessSettings: () -> Unit,
    microphoneGranted: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestScreenCapture: () -> Unit,
    onStopScreenCapture: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestMicrophone: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Permissions & Privacy", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            "Raaka requires NO root access and NEVER enables sensitive permissions automatically. " +
                "Each permission below is granted explicitly by you and can be revoked anytime.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        PermissionCard(
            title = "1. AccessibilityService",
            status = if (accessibilityEnabled) "ENABLED" else "NOT ENABLED",
            statusPositive = accessibilityEnabled,
            detail = "Allows Raaka to inspect the visible UI hierarchy and tap/scroll/type when you ask. " +
                "Password, OTP, and sensitive credential nodes are always redacted and blocked. " +
                "On Android 13+ sideloaded APKs, open App Info -> Allow restricted settings first if the toggle is greyed out.",
            primaryLabel = "Open Accessibility Settings",
            onPrimaryClick = onOpenAccessibilitySettings,
        )

        PermissionCard(
            title = "2. Screen Capture (MediaProjection)",
            status = if (captureState.sessionActive) "ACTIVE (ON-DEMAND)" else captureState.lastStatus,
            statusPositive = captureState.sessionActive,
            detail = "Captures single PNG frames ONLY when requested—never continuous background recording. " +
                "Android 14+ requires fresh system consent for each session. FLAG_SECURE banking/DRM screens return blank and are rejected honestly.",
            primaryLabel = if (captureState.sessionActive) "Stop Screen Capture" else "Grant Screen Capture",
            onPrimaryClick = if (captureState.sessionActive) onStopScreenCapture else onRequestScreenCapture,
        )

        PermissionCard(
            title = "3. Notifications (Android 13+)",
            status = if (notificationsGranted) "GRANTED" else "NOT GRANTED",
            statusPositive = notificationsGranted,
            detail = "Displays the visible foreground notification whenever on-demand screen capture is active, with a quick Stop button.",
            primaryLabel = if (notificationsGranted) null else "Allow Notifications",
            onPrimaryClick = onRequestNotifications,
        )

        PermissionCard(
            title = "4. Microphone (Push-to-Talk Only)",
            status = if (microphoneGranted) "GRANTED" else "NOT GRANTED",
            statusPositive = microphoneGranted,
            detail = "Used strictly when you tap the microphone button for English or Telugu speech recognition. " +
                "There is ZERO always-on listening, ZERO wake-word detection, and audio recordings are not retained.",
            primaryLabel = if (microphoneGranted) null else "Allow Microphone",
            onPrimaryClick = onRequestMicrophone,
        )

        PermissionCard(
            title = "5. Notification Access (awareness)",
            status = if (notificationAccessGranted) "ENABLED" else "NOT ENABLED",
            statusPositive = notificationAccessGranted,
            detail = "Lets Muse see new notifications (app, title, text) so it knows " +
                "what arrived without opening apps. OTP/password/banking codes are " +
                "redacted before sending. Turn off anytime here or via the " +
                "Notification awareness toggle in Settings.",
            primaryLabel = if (notificationAccessGranted) null else "Open Notification Access Settings",
            onPrimaryClick = onOpenNotificationAccessSettings,
        )

        OutlinedButton(onClick = onBack, modifier = Modifier.padding(top = 6.dp)) {
            Text("Back")
        }
    }
}

@Composable
private fun PermissionCard(
    title: String,
    status: String,
    statusPositive: Boolean,
    detail: String,
    primaryLabel: String?,
    onPrimaryClick: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(
                "Status: $status",
                style = MaterialTheme.typography.bodySmall,
                color = if (statusPositive) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
            )
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (primaryLabel != null) {
                Row(modifier = Modifier.padding(top = 4.dp)) {
                    Button(onClick = onPrimaryClick) { Text(primaryLabel) }
                }
            }
        }
    }
}
