# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

import asyncio
import json

from fastapi.testclient import TestClient

from raaka_backend.protocol import (
    ActionRequestPayload,
    AndroidActionType,
    ErrorCode,
    MessageType,
    parse_envelope,
)
from raaka_backend.server import create_app
from raaka_backend.session import SessionManager
from conftest import FIXTURES_DIR, TEST_TOKEN


def test_websocket_register_heartbeat_screen_and_cancel(dev_settings):
    app = create_app(dev_settings)
    headers = {"Authorization": f"Bearer {TEST_TOKEN}"}
    register_msg = (FIXTURES_DIR / "device_register.json").read_text(encoding="utf-8")
    hb_msg = json.loads((FIXTURES_DIR / "heartbeat_ping.json").read_text(encoding="utf-8"))
    screen_msg = json.loads((FIXTURES_DIR / "screen_state_response.json").read_text(encoding="utf-8"))
    cancel_msg = json.loads((FIXTURES_DIR / "cancel_request.json").read_text(encoding="utf-8"))

    with TestClient(app) as client:
        with client.websocket_connect("/ws/device", headers=headers) as ws:
            # Sending heartbeat before register must return SESSION_NOT_FOUND
            ws.send_json(hb_msg)
            err_env, _ = parse_envelope(ws.receive_text())
            assert err_env.type == MessageType.ERROR
            assert err_env.payload["code"] == ErrorCode.SESSION_NOT_FOUND.value

            # Register device
            ws.send_text(register_msg)
            reg_env, reg_payload = parse_envelope(ws.receive_text())
            assert reg_env.type == MessageType.DEVICE_REGISTERED
            session_id = reg_payload.session_id

            # Heartbeat ping -> pong
            hb_msg["session_id"] = session_id
            ws.send_json(hb_msg)
            pong_env, pong_payload = parse_envelope(ws.receive_text())
            assert pong_env.type == MessageType.HEARTBEAT_PONG
            assert pong_payload.seq == 1

            # Update screen state
            screen_msg["session_id"] = session_id
            ws.send_json(screen_msg)

            # Invalid JSON yields structured error without dropping connection
            ws.send_text("{broken-json")
            bad_env, _ = parse_envelope(ws.receive_text())
            assert bad_env.type == MessageType.ERROR
            assert bad_env.payload["code"] == ErrorCode.INVALID_MESSAGE.value

            # Cancel task
            cancel_msg["session_id"] = session_id
            ws.send_json(cancel_msg)
            cancel_env, cancel_payload = parse_envelope(ws.receive_text())
            assert cancel_env.type == MessageType.TASK_CANCELLED
            assert cancel_payload.cancelled is True

            # Verify live session summary through REST endpoint
            sessions_resp = client.get("/api/v1/sessions", headers=headers)
            assert sessions_resp.status_code == 200
            items = sessions_resp.json()["data"]["sessions"]
            assert len(items) == 1
            assert items[0]["session_id"] == session_id
            assert items[0]["last_state_id"] == "state-0002"

        # Disconnecting unregisters the session cleanly
        after = client.get("/api/v1/sessions", headers=headers)
        assert after.json()["data"]["sessions"] == []


def test_session_manager_action_correlation_and_timeout():
    class _FakeWS:
        def __init__(self):
            self.sent: list[str] = []

        async def send_text(self, text: str) -> None:
            self.sent.append(text)

    async def _run():
        mgr = SessionManager(action_timeout_seconds=0.5)
        reg_env, reg_payload = parse_envelope((FIXTURES_DIR / "device_register.json").read_text(encoding="utf-8"))
        assert reg_env.type == MessageType.DEVICE_REGISTER
        fake_ws = _FakeWS()
        session = mgr.register(reg_payload, fake_ws)

        _, ok_result = parse_envelope((FIXTURES_DIR / "action_result_ok.json").read_text(encoding="utf-8"))

        async def _respond_soon():
            await asyncio.sleep(0.02)
            assert mgr.resolve_action_result(session.session_id, ok_result) is True

        req = ActionRequestPayload(
            action_id="act-001",
            action=AndroidActionType.OPEN_APP,
            state_id="state-0001",
            arguments={"package_name": "com.android.settings"},
            timeout_ms=400,
        )
        task = asyncio.create_task(_respond_soon())
        result = await mgr.send_action(session.session_id, req, task_id="task-wifi-001")
        await task
        assert result.ok is True
        assert result.screen_state is not None
        assert result.screen_state.package_name == "com.android.settings"
        assert len(fake_ws.sent) == 1

    asyncio.run(_run())
