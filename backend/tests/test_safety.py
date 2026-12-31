# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

from raaka_backend.protocol import AndroidActionType
from raaka_backend.safety import ActionRisk, classify_action


def test_read_only_actions():
    decision = classify_action(AndroidActionType.GET_SCREEN_STATE, {})
    assert decision.risk == ActionRisk.READ_ONLY
    assert decision.blocked is False
    assert decision.requires_confirmation is False


def test_password_flag_and_otp_blocked():
    d1 = classify_action(AndroidActionType.TYPE_TEXT, {"text": "abc", "is_password": True})
    assert d1.risk == ActionRisk.BLOCKED
    assert d1.blocked is True

    d2 = classify_action(AndroidActionType.TYPE_TEXT, {"text": "enter otp code"})
    assert d2.risk == ActionRisk.BLOCKED
    assert d2.blocked is True


def test_sensitive_actions_require_confirmation():
    d1 = classify_action(AndroidActionType.TAP_ELEMENT, {"label": "Delete chat"})
    assert d1.risk == ActionRisk.SENSITIVE_CONFIRM
    assert d1.requires_confirmation is True

    d2 = classify_action(AndroidActionType.TAP_ELEMENT, {"label": "Confirm UPI payment"})
    assert d2.risk == ActionRisk.SENSITIVE_CONFIRM
    assert d2.requires_confirmation is True


def test_normal_mutation_allowed_with_local_guard():
    d = classify_action(AndroidActionType.OPEN_APP, {"package_name": "com.android.settings"})
    assert d.risk == ActionRisk.NORMAL_MUTATION
    assert d.blocked is False
    assert d.requires_confirmation is False


def test_telugu_safety_and_execution_context():
    from raaka_backend.agent_bridge import AgentBridge

    d_pay = classify_action(AndroidActionType.TAP_ELEMENT, {"text": "చెల్లింపు"})
    assert d_pay.risk == ActionRisk.SENSITIVE_CONFIRM
    assert d_pay.requires_confirmation is True

    d_otp = classify_action(AndroidActionType.TYPE_TEXT, {"text": "ఓటీపీ 123456"})
    assert d_otp.risk == ActionRisk.BLOCKED
    assert d_otp.blocked is True

    ctx_te = AgentBridge._build_execution_context("sess-1", "dev-1", "te-IN")
    assert "Telugu" in ctx_te
    assert "passwords" in ctx_te

