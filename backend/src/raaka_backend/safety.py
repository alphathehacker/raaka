# SPDX-License-Identifier: Apache-2.0
"""Phase 2 safety policy for Android action risk classification.

Aligned with Kotlin LocalSafetyGuard.kt. Note that the remote backend cannot
override on-device LocalSafetyGuard blocks or confirmation requirements.
"""

from __future__ import annotations

from dataclasses import dataclass
from enum import StrEnum
from typing import Any

from .protocol import AndroidActionType


class ActionRisk(StrEnum):
    READ_ONLY = "read_only"
    NORMAL_MUTATION = "normal_mutation"
    SENSITIVE_CONFIRM = "sensitive_confirm"
    BLOCKED = "blocked"


@dataclass(frozen=True)
class SafetyDecision:
    risk: ActionRisk
    requires_confirmation: bool
    blocked: bool
    reason: str


READ_ONLY_ACTIONS: frozenset[AndroidActionType] = frozenset(
    {
        AndroidActionType.GET_SCREEN_STATE,
        AndroidActionType.CAPTURE_SCREENSHOT,
        AndroidActionType.GET_ACCESSIBILITY_TREE,
        AndroidActionType.LIST_INSTALLED_APPS,
        AndroidActionType.WAIT,
        AndroidActionType.VERIFY_SCREEN_STATE,
        AndroidActionType.GET_CLIPBOARD,
    }
)

_SENSITIVE_KEYWORDS: tuple[str, ...] = (
    "pay",
    "payment",
    "upi",
    "bank",
    "transfer",
    "purchase",
    "place order",
    "buy now",
    "checkout",
    "delete",
    "uninstall",
    "factory reset",
    "erase",
    "send message",
    "send email",
    "send sms",
    "security settings",
    "screen lock",
    "biometric",
    "fingerprint",
    "device admin",
    "app permissions",
    "revoke permission",
    "clear data",
    # Telugu sensitive operations
    "చెల్లింపు",
    "డబ్బు పంపు",
    "బ్యాంక్",
    "కొనుగోలు",
    "ఆర్డర్",
    "తొలగించు",
    "అన్‌ఇన్‌స్టాల్",
    "సందేశం పంపు",
)

_BLOCKED_KEYWORDS: tuple[str, ...] = (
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
    # Telugu blocked credential tokens
    "పాస్‌వర్డ్",
    "పాస్వర్డ్",
    "ఓటీపీ",
    "పిన్ కోడ్",
)


def classify_action(action: AndroidActionType, arguments: dict[str, Any] | None = None) -> SafetyDecision:
    """Classify an Android controller action using fail-safe conservative rules."""
    args = arguments or {}

    if args.get("is_password") is True:
        return SafetyDecision(
            risk=ActionRisk.BLOCKED,
            requires_confirmation=False,
            blocked=True,
            reason="Interaction with password fields is strictly prohibited.",
        )

    if action in READ_ONLY_ACTIONS:
        return SafetyDecision(
            risk=ActionRisk.READ_ONLY,
            requires_confirmation=False,
            blocked=False,
            reason="Read-only observation action.",
        )

    searchable = " ".join(str(v) for v in args.values() if isinstance(v, (str, int, float))).lower()
    for kw in _BLOCKED_KEYWORDS:
        if kw in searchable:
            return SafetyDecision(
                risk=ActionRisk.BLOCKED,
                requires_confirmation=False,
                blocked=True,
                reason=f"Blocked sensitive credential keyword detected: '{kw}'.",
            )

    for kw in _SENSITIVE_KEYWORDS:
        if kw in searchable:
            return SafetyDecision(
                risk=ActionRisk.SENSITIVE_CONFIRM,
                requires_confirmation=True,
                blocked=False,
                reason=f"Explicit user confirmation required for sensitive operation ('{kw}').",
            )

    return SafetyDecision(
        risk=ActionRisk.NORMAL_MUTATION,
        requires_confirmation=False,
        blocked=False,
        reason="Standard UI mutation (still gated by device-side LocalSafetyGuard).",
    )
