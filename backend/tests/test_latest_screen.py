# SPDX-License-Identifier: Apache-2.0
"""Continuous screen awareness: latest-screen store + relay endpoint."""

from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

from fastapi.testclient import TestClient
from pydantic import SecretStr

from conftest import FIXTURES_DIR, TEST_TOKEN
from raaka_backend.protocol import (
    MessageType,
    ScreenNodeSummary,
    ScreenStateUpdatePayload,
    make_envelope,
    parse_envelope,
)
from raaka_backend.server import create_app

RELAY_TOKEN = "test-muse-relay-token-123456"
DEVICE_HEADERS = {"Authorization": f"Bearer {TEST_TOKEN}"}
RELAY_HEADERS = {"Authorization": f"Bearer {RELAY_TOKEN}"}


def _settings(dev_settings):
    cfg = dev_settings.model_copy(deep=True)
    cfg.auth.muse_relay_token = SecretStr(RELAY_TOKEN)
    return cfg


def _update(state_id="state-live-1", *, redacted=False, summary="com.whatsapp: Search, Chats"):
    return ScreenStateUpdatePayload(
        state_id=state_id,
        package_name="com.whatsapp",
        activity_name="com.whatsapp.home.ui.HomeActivity",
        width_px=1080,
        height_px=2400,
        orientation="portrait",
        is_secure=False,
        redacted=redacted,
        captured_at="2027-01-01T00:30:00Z",
        tree_summary=summary,
        node_count=42,
        summary_hash="abc123",
        nodes=[
            ScreenNodeSummary(
                element_id="@e4", text="Ask Meta AI or Search",
                resource_id="com.whatsapp:id/search_bar_inner_layout",
                left=33, top=276, right=1047, bottom=408, clickable=True,
            )
        ],
    )


def _register(client, ws):
    register_msg = json.loads((FIXTURES_DIR / "device_register.json").read_text(encoding="utf-8"))
    ws.send_json(register_msg)
    reg_env, reg_payload = parse_envelope(ws.receive_text())
    assert reg_env.type == MessageType.DEVICE_REGISTERED
    return reg_payload.session_id


def test_latest_screen_update_auth_redaction_and_age(dev_settings):
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        # Relay auth required; device token must not pass.
        assert client.get("/api/v1/muse-relay/latest-screen").status_code == 401
        assert client.get(
            "/api/v1/muse-relay/latest-screen", headers=DEVICE_HEADERS
        ).status_code == 401
        empty = client.get("/api/v1/muse-relay/latest-screen", headers=RELAY_HEADERS)
        assert empty.status_code == 200
        assert empty.json()["data"]["available"] is False

        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            session_id = _register(client, ws)
            env = make_envelope(
                MessageType.SCREEN_STATE_UPDATE, _update(), session_id=session_id
            )
            ws.send_text(env.model_dump_json())

            resp = client.get("/api/v1/muse-relay/latest-screen", headers=RELAY_HEADERS)
            assert resp.status_code == 200, resp.text
            data = resp.json()["data"]
            assert data["available"] is True
            assert data["session_id"] == session_id
            assert data["age_seconds"] < 5
            assert data["stale"] is False
            screen = data["screen"]
            assert screen["package_name"] == "com.whatsapp"
            assert screen["tree_summary"] == "com.whatsapp: Search, Chats"
            assert screen["nodes"][0]["left"] == 33
            assert screen["nodes"][0]["clickable"] is True

            # Redacted update: tree text/nodes cleared server-side even if sent.
            env = make_envelope(
                MessageType.SCREEN_STATE_UPDATE,
                _update("state-live-2", redacted=True, summary="secret otp 123456"),
                session_id=session_id,
            )
            ws.send_text(env.model_dump_json())
            data = client.get(
                "/api/v1/muse-relay/latest-screen", headers=RELAY_HEADERS
            ).json()["data"]
            assert data["screen"]["redacted"] is True
            assert data["screen"]["tree_summary"] == ""
            assert data["screen"]["nodes"] == []

            # Stale age reporting.
            sessions = app.state.sessions
            entry = sessions.latest_screen_entry(session_id=session_id)
            assert entry is not None
            entry.received_at = datetime.now(timezone.utc) - timedelta(seconds=60)
            data = client.get(
                "/api/v1/muse-relay/latest-screen", headers=RELAY_HEADERS
            ).json()["data"]
            assert data["age_seconds"] >= 59
            assert data["stale"] is True

        # Disconnect clears latest screen (privacy).
        data = client.get("/api/v1/muse-relay/latest-screen", headers=RELAY_HEADERS).json()["data"]
        assert data["available"] is False


def test_dispatch_starts_from_fresh_latest_screen(dev_settings):
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            session_id = _register(client, ws)
            env = make_envelope(
                MessageType.SCREEN_STATE_UPDATE, _update(), session_id=session_id
            )
            ws.send_text(env.model_dump_json())
            # Fresh (<2s) latest screen: dispatch claims immediately with
            # nodes, without sending an initial get_accessibility_tree action.
            resp = client.post(
                "/api/v1/muse-relay/dispatch",
                headers=RELAY_HEADERS,
                json={"goal": "open WhatsApp search"},
            )
            assert resp.status_code == 200, resp.text
            data = resp.json()["data"]
            assert data["screen_state"]["state_id"] == "state-live-1"
            assert data["observation_data"]["source"] == "continuous_screen_watch"
            assert data["observation_data"]["nodes"][0]["text"] == "Ask Meta AI or Search"
