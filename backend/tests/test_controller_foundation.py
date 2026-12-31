# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

import asyncio

import pytest

from raaka_backend.android_controller import AndroidControllerFoundation
from raaka_backend.protocol import (
    AndroidActionType,
    ErrorCode,
    ProtocolError,
    parse_envelope,
)
from raaka_backend.safety import ActionRisk, classify_action
from raaka_backend.session import SessionManager
from conftest import FIXTURES_DIR


def test_supported_actions_matches_all_16_actions():
    actions = AndroidControllerFoundation.supported_actions()
    assert len(actions) == 16
    expected = {
        "get_screen_state",
        "capture_screenshot",
        "get_accessibility_tree",
        "list_installed_apps",
        "open_app",
        "tap_element",
        "tap_coordinates",
        "swipe",
        "scroll",
        "type_text",
        "press_back",
        "press_home",
        "wait",
        "verify_screen_state",
        "get_clipboard",
        "set_clipboard",
    }
    assert set(actions) == expected


def test_expanded_phase_2_safety_alignment():
    assert classify_action(AndroidActionType.TAP_ELEMENT, {"label": "Security settings"}).risk == ActionRisk.SENSITIVE_CONFIRM
    assert classify_action(AndroidActionType.TAP_ELEMENT, {"label": "Send email"}).risk == ActionRisk.SENSITIVE_CONFIRM
    assert classify_action(AndroidActionType.TAP_ELEMENT, {"label": "Place order"}).risk == ActionRisk.SENSITIVE_CONFIRM
    assert classify_action(AndroidActionType.TYPE_TEXT, {"text": "2fa code"}).risk == ActionRisk.BLOCKED
    assert classify_action(AndroidActionType.TYPE_TEXT, {"text": "seed phrase"}).risk == ActionRisk.BLOCKED


def test_disconnect_fails_pending_actions_cleanly():
    class _FakeWS:
        async def send_text(self, text: str) -> None:
            return None

    async def _run():
        mgr = SessionManager(action_timeout_seconds=5.0)
        _, reg_payload = parse_envelope((FIXTURES_DIR / "device_register.json").read_text(encoding="utf-8"))
        session = mgr.register(reg_payload, _FakeWS())
        ctrl = AndroidControllerFoundation(mgr)

        async def _disconnect_soon():
            await asyncio.sleep(0.03)
            mgr.unregister(session.session_id)

        task = asyncio.create_task(_disconnect_soon())
        with pytest.raises(ProtocolError) as exc_info:
            await ctrl.execute(session.session_id, AndroidActionType.GET_SCREEN_STATE)
        await task
        assert exc_info.value.code == ErrorCode.DEVICE_NOT_CONNECTED

    asyncio.run(_run())
