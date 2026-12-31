package com.raaka.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.raaka.agent.data.TaskApprovalRequestPayload

/**
 * Explicit on-device confirmation modal for sensitive/approval-gated NOCA actions.
 * Denying is always safe; approving grants a single one-time local authorization.
 */
@Composable
fun ApprovalDialog(
    approval: TaskApprovalRequestPayload,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDeny,
        title = {
            Text(
                text = "Approval Required",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = approval.prompt,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (approval.details.isNotEmpty()) {
                    Text(
                        text = "Details: ${approval.details}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "Only approve if you recognize this exact action.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        },
        confirmButton = {
            Button(onClick = onApprove) {
                Text("Approve Once")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDeny) {
                Text("Deny")
            }
        },
    )
}
