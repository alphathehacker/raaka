package com.raaka.agent.safety

import com.raaka.agent.automation.UiNodeSnapshot
import com.raaka.agent.data.ActionRequestPayload
import com.raaka.agent.data.AndroidActionType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

data class LocalSafetyDecision(
    val allowed: Boolean,
    val requiresUserConfirmation: Boolean,
    val reason: String,
)

/**
 * Authoritative on-device safety guard (Phase 2 hardened).
 *
 * Security invariant: The remote backend CANNOT override local safety restrictions.
 * Even when `request.requiresConfirmation == false`, this guard independently blocks
 * credential/password/OTP fields and requires explicit local user approval for
 * payments, purchases, sending messages/emails, deletions, security settings, and
 * other irreversible actions.
 */
class LocalSafetyGuard {
    private val _killSwitchEngaged = MutableStateFlow(false)
    val killSwitchEngaged: StateFlow<Boolean> = _killSwitchEngaged.asStateFlow()

    // One-time action IDs explicitly approved by the user on the phone UI itself.
    private val locallyApprovedActionIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun engageKillSwitch() {
        _killSwitchEngaged.value = true
        locallyApprovedActionIds.clear()
    }

    fun resetKillSwitch() {
        _killSwitchEngaged.value = false
    }

    /** Called ONLY from the local Android confirmation UI after explicit user tap. */
    fun grantLocalApproval(actionId: String) {
        if (!_killSwitchEngaged.value && actionId.isNotBlank()) {
            locallyApprovedActionIds.add(actionId)
        }
    }

    fun evaluate(
        request: ActionRequestPayload,
        targetNode: UiNodeSnapshot? = null,
    ): LocalSafetyDecision {
        if (_killSwitchEngaged.value) {
            return LocalSafetyDecision(
                allowed = false,
                requiresUserConfirmation = false,
                reason = "Kill switch is engaged; all automation actions are stopped.",
            )
        }

        // Read-only actions never mutate device state (password fields are redacted by UiTreeBuilder).
        if (request.action in READ_ONLY_ACTIONS) {
            return LocalSafetyDecision(
                allowed = true,
                requiresUserConfirmation = false,
                reason = "Read-only observation action permitted.",
            )
        }

        // Check target node password/redaction flag directly.
        if (targetNode != null && (targetNode.isPassword || targetNode.isRedacted)) {
            return LocalSafetyDecision(
                allowed = false,
                requiresUserConfirmation = false,
                reason = "Interaction with protected password or credential UI elements is blocked.",
            )
        }

        val combinedText = buildString {
            append(request.arguments.toString())
            if (targetNode != null) {
                append(' ')
                append(targetNode.text)
                append(' ')
                append(targetNode.contentDescription)
                append(' ')
                append(targetNode.resourceId)
            }
        }.lowercase()

        if (combinedText.contains("\"is_password\":true") ||
            combinedText.contains("\"is_password\": true")
        ) {
            return LocalSafetyDecision(
                allowed = false,
                requiresUserConfirmation = false,
                reason = "Interaction with password fields is strictly prohibited.",
            )
        }

        BLOCKED_KEYWORDS.firstOrNull { combinedText.contains(it) }?.let { kw ->
            return LocalSafetyDecision(
                allowed = false,
                requiresUserConfirmation = false,
                reason = "Blocked protected credential keyword on device: '$kw'.",
            )
        }

        val matchedSensitive = SENSITIVE_KEYWORDS.firstOrNull { combinedText.contains(it) }
        val needsConfirmation = request.requiresConfirmation || matchedSensitive != null

        if (needsConfirmation) {
            // Consume a one-time local user approval if present; backend alone cannot grant this.
            if (locallyApprovedActionIds.remove(request.actionId)) {
                return LocalSafetyDecision(
                    allowed = true,
                    requiresUserConfirmation = false,
                    reason = "Executed with explicit one-time local user confirmation.",
                )
            }
            val detail = matchedSensitive?.let { " ('$it')" } ?: ""
            return LocalSafetyDecision(
                allowed = false,
                requiresUserConfirmation = true,
                reason = "Explicit on-device user confirmation required for sensitive operation$detail.",
            )
        }

        return LocalSafetyDecision(
            allowed = true,
            requiresUserConfirmation = false,
            reason = "Permitted by LocalSafetyGuard.",
        )
    }

    companion object {
        val READ_ONLY_ACTIONS: Set<AndroidActionType> = setOf(
            AndroidActionType.GET_SCREEN_STATE,
            AndroidActionType.CAPTURE_SCREENSHOT,
            AndroidActionType.GET_ACCESSIBILITY_TREE,
            AndroidActionType.LIST_INSTALLED_APPS,
            AndroidActionType.WAIT,
            AndroidActionType.VERIFY_SCREEN_STATE,
            AndroidActionType.GET_CLIPBOARD,
        )

        private val BLOCKED_KEYWORDS = listOf(
            "password",
            "passcode",
            "pin code",
            "one-time password",
            "otp",
            "verification code",
            "auth code",
            "2fa",
            "cvv",
            "seed phrase",
            "recovery phrase",
            // Telugu blocked credential tokens
            "పాస్‌వర్డ్",
            "పాస్వర్డ్",
            "ఓటీపీ",
            "పిన్ కోడ్",
        )

        private val SENSITIVE_KEYWORDS = listOf(
            "pay",
            "payment",
            "upi",
            "bank",
            "transfer money",
            "purchase",
            "place order",
            "buy now",
            "checkout",
            "send message",
            "send email",
            "send sms",
            "delete",
            "erase",
            "uninstall",
            "factory reset",
            "security settings",
            "screen lock",
            "biometric",
            "fingerprint",
            "device admin",
            "app permissions",
            "revoke permission",
            "clear data",
            // Telugu sensitive operations
            "చెల్లింపు",
            "డబ్బు పంపు",
            "బ్యాంక్",
            "కొనుగోలు",
            "ఆర్డర్",
            "తొలగించు",
            "అన్‌ఇన్‌స్టాల్",
            "సందేశం పంపు",
        )
    }
}
