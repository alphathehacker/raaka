# SPDX-License-Identifier: Apache-2.0
"""Muse relay tests: fake-device end-to-end, auth separation, safety gates."""

from __future__ import annotations

import json
import time

from fastapi.testclient import TestClient
from pydantic import SecretStr
import pytest

from conftest import FIXTURES_DIR, TEST_TOKEN
from raaka_backend.config import ConfigurationError, load_settings
from raaka_backend.protocol import (
    ActionResultPayload,
    AndroidActionType,
    MessageType,
    ScreenStatePayload,
    TaskApprovalResponsePayload,
    TaskCancelPayload,
    TaskStartPayload,
    make_envelope,
    parse_envelope,
)
from raaka_backend.server import create_app

RELAY_TOKEN = "test-muse-relay-token-1234567890"
DEVICE_HEADERS = {"Authorization": f"Bearer {TEST_TOKEN}"}
RELAY_HEADERS = {"Authorization": f"Bearer {RELAY_TOKEN}"}


def _settings(dev_settings, *, relay_token: str | None = RELAY_TOKEN, step_cap: int = 25, ttl: float = 900.0):
    cfg = dev_settings.model_copy(deep=True)
    cfg.auth.muse_relay_token = SecretStr(relay_token) if relay_token else None
    cfg.relay.step_cap = step_cap
    cfg.relay.task_ttl_seconds = ttl
    return cfg


def _activate_muse(client: TestClient) -> dict:
    resp = client.post(
        "/api/v1/providers",
        headers=DEVICE_HEADERS,
        json={
            "provider_id": "muse_relay",
            "kind": "muse_relay",
            "model": "muse",
            "validate_now": True,
            "activate": True,
        },
    )
    assert resp.status_code == 200, resp.text
    return resp.json()["data"]


def _screen(state_id: str, *, package: str = "com.example.home", secure: bool = False, shot: bool = False):
    return ScreenStatePayload(
        state_id=state_id,
        package_name=package,
        width_px=1080,
        height_px=2400,
        orientation="portrait",
        is_secure=secure,
        captured_at="2026-12-31T19:00:00Z",
        tree_summary="@e1 Settings button" if not secure else "secret tree",
        has_screenshot=shot,
    )


def _send_result(ws, action_id: str, action: AndroidActionType, state, *, data=None, session_id=None, task_id=None):
    env = make_envelope(
        MessageType.CONTROLLER_RESULT,
        ActionResultPayload(
            action_id=action_id,
            action=action,
            ok=True,
            executed=True,
            duration_ms=5,
            screen_state=state,
            data=data or {},
        ),
        session_id=session_id,
        task_id=task_id,
    )
    ws.send_text(env.model_dump_json())


def _register_and_start(client: TestClient, ws, *, task_id: str, query: str = "Open Settings"):
    register_msg = json.loads((FIXTURES_DIR / "device_register.json").read_text(encoding="utf-8"))
    ws.send_json(register_msg)
    reg_env, reg_payload = parse_envelope(ws.receive_text())
    assert reg_env.type == MessageType.DEVICE_REGISTERED
    session_id = reg_payload.session_id

    start_env = make_envelope(
        MessageType.TASK_START,
        TaskStartPayload(query=query, language="en-IN"),
        session_id=session_id,
        task_id=task_id,
    )
    ws.send_text(start_env.model_dump_json())
    status_env, status_payload = parse_envelope(ws.receive_text())
    assert status_env.type == MessageType.TASK_STATUS
    assert status_payload.status == "queued"

    # Initial observation action from backend.
    action_env, action_payload = parse_envelope(ws.receive_text())
    assert action_env.type == MessageType.CONTROLLER_ACTION
    assert action_payload.action == AndroidActionType.GET_ACCESSIBILITY_TREE
    _send_result(
        ws,
        action_payload.action_id,
        action_payload.action,
        _screen("state-1"),
        data={"nodes": [{"id": "@e1", "text": "Settings"}], "node_count": 1},
        session_id=session_id,
        task_id=task_id,
    )
    return session_id


def _claim(client: TestClient, task_id: str | None = None) -> dict:
    resp = client.post(
        "/api/v1/muse-relay/claim",
        headers=RELAY_HEADERS,
        json={"task_id": task_id} if task_id else {},
    )
    assert resp.status_code == 200, resp.text
    return resp.json()["data"]


def _get_state(client: TestClient, task_id: str, claim_id: str) -> dict:
    resp = client.get(
        f"/api/v1/muse-relay/tasks/{task_id}/screen-state",
        headers=RELAY_HEADERS,
        params={"claim_id": claim_id, "wait_seconds": 5},
    )
    assert resp.status_code == 200, resp.text
    return resp.json()["data"]


def test_muse_relay_fake_device_end_to_end(dev_settings):
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        provider = _activate_muse(client)
        assert provider["kind"] == "muse_relay"
        assert provider["display_name"] == "Muse (relay)"
        assert provider["requires_api_key"] is False
        assert provider["has_api_key"] is False
        assert provider["verified"] is True
        assert provider["configured"] is True

        # Auth separation: device token cannot claim, relay token cannot use device APIs.
        assert client.post("/api/v1/muse-relay/claim", headers=DEVICE_HEADERS, json={}).status_code == 401
        assert client.get("/api/v1/sessions", headers=RELAY_HEADERS).status_code == 401
        assert client.get("/api/v1/muse-relay/pending").json()["data"]["pending"] is False

        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            session_id = _register_and_start(client, ws, task_id="relay-1")
            assert client.get("/api/v1/muse-relay/pending").json()["data"]["pending"] is True

            claimed = _claim(client, "relay-1")
            claim_id = claimed["claim_id"]
            assert claimed["goal"] == "Open Settings"
            assert claimed["screen_state"]["state_id"] == "state-1"
            assert claimed["screen_content_is_data_only"] is True
            assert client.get("/api/v1/muse-relay/pending").json()["data"]["pending"] is False

            # Stale state is rejected before anything reaches the device.
            stale = client.post(
                "/api/v1/muse-relay/tasks/relay-1/actions",
                headers=RELAY_HEADERS,
                json={
                    "claim_id": claim_id,
                    "action": "tap_coordinates",
                    "arguments": {"x": 10, "y": 10},
                    "state_id": "state-old",
                },
            )
            assert stale.status_code == 409
            assert stale.json()["error"]["code"] == "STATE_STALE"

            # Blocked credential action never reaches the device.
            blocked = client.post(
                "/api/v1/muse-relay/tasks/relay-1/actions",
                headers=RELAY_HEADERS,
                json={
                    "claim_id": claim_id,
                    "action": "type_text",
                    "arguments": {"text": "my password is hunter2"},
                    "state_id": "state-1",
                },
            )
            assert blocked.status_code == 403
            assert blocked.json()["error"]["code"] == "POLICY_BLOCKED"

            posted = client.post(
                "/api/v1/muse-relay/tasks/relay-1/actions",
                headers=RELAY_HEADERS,
                json={
                    "claim_id": claim_id,
                    "action": "open_app",
                    "arguments": {"package_name": "com.android.settings"},
                    "state_id": "state-1",
                },
            )
            assert posted.status_code == 200, posted.text
            assert posted.json()["data"]["status"] == "dispatched"

            action_env, action_payload = parse_envelope(ws.receive_text())
            assert action_env.type == MessageType.CONTROLLER_ACTION
            assert action_payload.action == AndroidActionType.OPEN_APP
            assert action_payload.action_id == posted.json()["data"]["action_id"]
            _send_result(
                ws,
                action_payload.action_id,
                action_payload.action,
                _screen("state-2", package="com.android.settings"),
                session_id=session_id,
                task_id="relay-1",
            )
            state = _get_state(client, "relay-1", claim_id)
            assert state["screen_state"]["state_id"] == "state-2"
            assert state["last_result"]["ok"] is True

            # Screenshot is available to Muse during the task...
            shot_post = client.post(
                "/api/v1/muse-relay/tasks/relay-1/actions",
                headers=RELAY_HEADERS,
                json={"claim_id": claim_id, "action": "capture_screenshot", "arguments": {}},
            )
            assert shot_post.status_code == 200, shot_post.text
            shot_env, shot_payload = parse_envelope(ws.receive_text())
            assert shot_payload.action == AndroidActionType.CAPTURE_SCREENSHOT
            _send_result(
                ws,
                shot_payload.action_id,
                shot_payload.action,
                _screen("state-3", package="com.android.settings", shot=True),
                data={
                    "media_type": "image/png",
                    "width_px": 1080,
                    "height_px": 2400,
                    "byte_size": 4,
                    "sha256": "abc",
                    "base64": "ZmFrZQ==",
                },
                session_id=session_id,
                task_id="relay-1",
            )
            state = _get_state(client, "relay-1", claim_id)
            assert state["screenshot"]["base64"] == "ZmFrZQ=="

            finished = client.post(
                "/api/v1/muse-relay/tasks/relay-1/finish",
                headers=RELAY_HEADERS,
                json={
                    "claim_id": claim_id,
                    "status": "succeeded",
                    "conclusion": "Settings is open.",
                    "verified": True,
                },
            )
            assert finished.status_code == 200, finished.text
            result_env, result_payload = parse_envelope(ws.receive_text())
            assert result_env.type == MessageType.TASK_RESULT
            assert result_payload.status == "succeeded"
            assert result_payload.verified is True

            # ...and cleaned up after completion.
            after = _get_state(client, "relay-1", claim_id)
            assert after["status"] == "succeeded"
            assert after["screenshot"] is None
            assert after["screen_state"]["tree_summary"] == ""
            assert app.state.muse_relay.get("relay-1").screenshot is None


def test_muse_relay_sensitive_action_requires_on_device_approval(dev_settings):
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        _activate_muse(client)
        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            session_id = _register_and_start(client, ws, task_id="relay-approval", query="Pay the bill")
            claim_id = _claim(client, "relay-approval")["claim_id"]

            posted = client.post(
                "/api/v1/muse-relay/tasks/relay-approval/actions",
                headers=RELAY_HEADERS,
                json={
                    "claim_id": claim_id,
                    "action": "tap_element",
                    "arguments": {"text": "Pay now"},
                    "state_id": "state-1",
                },
            )
            assert posted.status_code == 200, posted.text
            data = posted.json()["data"]
            assert data["status"] == "awaiting_approval"

            approval_env, approval_payload = parse_envelope(ws.receive_text())
            assert approval_env.type == MessageType.TASK_APPROVAL_REQUEST
            assert approval_payload.request_id == data["request_id"]
            # Phone grants LocalSafetyGuard approval for exactly this action_id.
            assert approval_payload.details["action_id"] == data["action_id"]

            deny_env = make_envelope(
                MessageType.TASK_APPROVAL_RESPONSE,
                TaskApprovalResponsePayload(request_id=data["request_id"], decision="deny"),
                session_id=session_id,
                task_id="relay-approval",
            )
            ws.send_text(deny_env.model_dump_json())
            status_env, _ = parse_envelope(ws.receive_text())
            assert status_env.type == MessageType.TASK_STATUS
            state = _get_state(client, "relay-approval", claim_id)
            assert state["last_result"]["executed"] is False
            assert "denied" in state["last_result"]["error"]["message"].lower()

            # ask_user goes to the device and the answer returns to Muse.
            asked = client.post(
                "/api/v1/muse-relay/tasks/relay-approval/ask-user",
                headers=RELAY_HEADERS,
                json={"claim_id": claim_id, "prompt": "Continue with the payment?"},
            )
            assert asked.status_code == 200, asked.text
            q_env, q_payload = parse_envelope(ws.receive_text())
            assert q_env.type == MessageType.TASK_APPROVAL_REQUEST
            assert q_payload.kind == "question"
            answer_env = make_envelope(
                MessageType.TASK_APPROVAL_RESPONSE,
                TaskApprovalResponsePayload(request_id=q_payload.request_id, decision="approve"),
                session_id=session_id,
                task_id="relay-approval",
            )
            ws.send_text(answer_env.model_dump_json())
            parse_envelope(ws.receive_text())  # status update
            state = _get_state(client, "relay-approval", claim_id)
            assert state["user_answer"]["decision"] == "approve"


def test_muse_relay_step_cap_and_stop(dev_settings):
    app = create_app(_settings(dev_settings, step_cap=2))
    with TestClient(app) as client:
        _activate_muse(client)
        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            session_id = _register_and_start(client, ws, task_id="relay-cap", query="Wait twice")
            claim_id = _claim(client, "relay-cap")["claim_id"]
            for expected_state in ("state-2", "state-3"):
                posted = client.post(
                    "/api/v1/muse-relay/tasks/relay-cap/actions",
                    headers=RELAY_HEADERS,
                    json={"claim_id": claim_id, "action": "wait", "arguments": {"duration_ms": 1}},
                )
                assert posted.status_code == 200, posted.text
                _, payload = parse_envelope(ws.receive_text())
                _send_result(
                    ws, payload.action_id, payload.action, _screen(expected_state),
                    session_id=session_id, task_id="relay-cap",
                )
                _get_state(client, "relay-cap", claim_id)

            over_cap = client.post(
                "/api/v1/muse-relay/tasks/relay-cap/actions",
                headers=RELAY_HEADERS,
                json={"claim_id": claim_id, "action": "wait", "arguments": {"duration_ms": 1}},
            )
            assert over_cap.status_code == 400
            result_env, result_payload = parse_envelope(ws.receive_text())
            assert result_env.type == MessageType.TASK_RESULT
            assert result_payload.status == "failed"
            assert _get_state(client, "relay-cap", claim_id)["status"] == "failed"

        # STOP from device cancels a claimed relay task immediately.
        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            session_id = _register_and_start(client, ws, task_id="relay-stop", query="Open Settings")
            _claim(client, "relay-stop")
            cancel_env = make_envelope(
                MessageType.TASK_CANCEL,
                TaskCancelPayload(reason="STOP ALL AUTOMATION", force=True),
                session_id=session_id,
                task_id="relay-stop",
            )
            ws.send_text(cancel_env.model_dump_json())
            ack_env, ack_payload = parse_envelope(ws.receive_text())
            assert ack_env.type == MessageType.TASK_CANCELLED
            assert ack_payload.cancelled is True
            task = app.state.muse_relay.get("relay-stop")
            assert task.status == "stopped"
            assert task.screenshot is None


def test_muse_relay_unconfigured_and_expiry(dev_settings):
    app = create_app(_settings(dev_settings, relay_token=None))
    with TestClient(app) as client:
        provider = _activate_muse(client)
        assert provider["verified"] is False
        assert provider["status"] == "auth_failed"
        assert client.post("/api/v1/muse-relay/claim", headers=RELAY_HEADERS, json={}).status_code == 503

    app = create_app(_settings(dev_settings, ttl=0.05))
    with TestClient(app) as client:
        _activate_muse(client)
        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            _register_and_start(client, ws, task_id="relay-expire", query="Open Settings")
            time.sleep(0.08)
            assert client.get("/api/v1/muse-relay/pending").json()["data"]["pending"] is False
            task = app.state.muse_relay.get("relay-expire")
            assert task.status == "expired"
            assert task.screenshot is None
            assert task.screen_state["tree_summary"] == ""


def test_relay_token_must_differ_from_device_token():
    with pytest.raises(ConfigurationError):
        load_settings(
            environ={
                "RAAKA_SERVER__ALLOW_INSECURE_DEV": "true",
                "RAAKA_AUTH__BEARER_TOKEN": "same-token-1234567890",
                "RAAKA_AUTH__MUSE_RELAY_TOKEN": "same-token-1234567890",
            }
        )
    with pytest.raises(ConfigurationError):
        load_settings(
            environ={
                "RAAKA_SERVER__ALLOW_INSECURE_DEV": "true",
                "RAAKA_AUTH__BEARER_TOKEN": "device-token-1234567890",
                "RAAKA_LLM__PROVIDER": "muse_relay",
            }
        )
    cfg = load_settings(
        environ={
            "RAAKA_SERVER__ALLOW_INSECURE_DEV": "true",
            "RAAKA_AUTH__BEARER_TOKEN": "device-token-1234567890",
            "RAAKA_AUTH__MUSE_RELAY_TOKEN": "relay-token-1234567890",
            "RAAKA_LLM__PROVIDER": "muse_relay",
        }
    )
    assert cfg.llm.model == "muse"
    assert cfg.redacted_summary()["auth"]["muse_relay_token"] == "[configured]"
    assert "relay-token" not in json.dumps(cfg.redacted_summary())


def _register_only(ws, *, device_id: str = "android-device-001") -> str:
    register_msg = json.loads((FIXTURES_DIR / "device_register.json").read_text(encoding="utf-8"))
    register_msg["device_id"] = device_id
    register_msg["payload"]["device_id"] = device_id
    ws.send_json(register_msg)
    reg_env, reg_payload = parse_envelope(ws.receive_text())
    assert reg_env.type == MessageType.DEVICE_REGISTERED
    return reg_payload.session_id


def _dispatch_in_thread(client: TestClient, body: dict) -> dict:
    """POST dispatch while the fake device answers on the main test thread."""
    import threading

    result: dict = {}

    def _post() -> None:
        resp = client.post("/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS, json=body)
        result["status_code"] = resp.status_code
        result["json"] = resp.json()

    thread = threading.Thread(target=_post, daemon=True)
    thread.start()
    return {"thread": thread, "result": result}


def test_muse_dispatch_auth_and_no_device(dev_settings):
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        _activate_muse(client)
        body = {"goal": "Open Settings"}
        # Device token and missing token are rejected; only relay auth passes.
        assert client.post("/api/v1/muse-relay/dispatch", headers=DEVICE_HEADERS, json=body).status_code == 401
        assert client.post("/api/v1/muse-relay/dispatch", json=body).status_code == 401
        # Relay auth but no phone connected -> clear 409, no task created.
        resp = client.post("/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS, json=body)
        assert resp.status_code == 409, resp.text
        assert resp.json()["error"]["code"] == "DEVICE_NOT_CONNECTED"
        assert "not connected" in resp.json()["error"]["message"]
        # Explicit unknown session/device also 409.
        resp = client.post(
            "/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS,
            json={"goal": "Open Settings", "session_id": "sess-missing"},
        )
        assert resp.status_code == 409
        resp = client.post(
            "/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS,
            json={"goal": "Open Settings", "device_id": "no-such-device"},
        )
        assert resp.status_code == 409
        # Empty / whitespace goals rejected before any device work.
        assert client.post(
            "/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS, json={"goal": ""}
        ).status_code == 422
        assert client.post(
            "/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS, json={"goal": "   "}
        ).status_code == 400
        assert client.get("/api/v1/muse-relay/pending").json()["data"]["pending"] is False


def test_muse_dispatch_fake_device_end_to_end(dev_settings):
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        _activate_muse(client)
        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            session_id = _register_only(ws)
            pending = _dispatch_in_thread(client, {"goal": "Open Settings and check Wi-Fi"})

            # Phone is told what Muse is doing: goal as summary, running status.
            status_env, status_payload = parse_envelope(ws.receive_text())
            assert status_env.type == MessageType.TASK_STATUS
            assert status_payload.status == "running"
            assert status_payload.reason == "muse_dispatch"
            assert status_payload.summary == "Open Settings and check Wi-Fi"
            task_id = status_env.task_id
            assert task_id

            # Initial observation, then dispatch returns already claimed.
            action_env, action_payload = parse_envelope(ws.receive_text())
            assert action_env.type == MessageType.CONTROLLER_ACTION
            assert action_payload.action == AndroidActionType.GET_ACCESSIBILITY_TREE
            _send_result(
                ws, action_payload.action_id, action_payload.action, _screen("state-1"),
                data={"nodes": [{"id": "@e1", "text": "Settings"}], "node_count": 1},
                session_id=session_id, task_id=task_id,
            )
            pending["thread"].join(timeout=15)
            assert not pending["thread"].is_alive()
            assert pending["result"]["status_code"] == 200, pending["result"]
            data = pending["result"]["json"]["data"]
            assert data["task_id"] == task_id
            assert data["origin"] == "muse_dispatch"
            assert data["goal"] == "Open Settings and check Wi-Fi"
            assert data["status"] == "claimed"
            assert data["claim_id"]
            assert data["screen_state"]["state_id"] == "state-1"
            assert client.get("/api/v1/muse-relay/pending").json()["data"]["pending"] is False

            # One active task per session guard still applies to dispatch.
            resp = client.post(
                "/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS, json={"goal": "Another task"}
            )
            assert resp.status_code == 400
            assert "active Muse relay task" in resp.json()["error"]["message"]

            finished = client.post(
                f"/api/v1/muse-relay/tasks/{task_id}/finish",
                headers=RELAY_HEADERS,
                json={
                    "claim_id": data["claim_id"],
                    "status": "succeeded",
                    "conclusion": "Done.",
                    "verified": True,
                },
            )
            assert finished.status_code == 200, finished.text
            result_env, _ = parse_envelope(ws.receive_text())
            assert result_env.type == MessageType.TASK_RESULT


def test_muse_dispatch_multiple_devices_requires_device_id(dev_settings):
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        _activate_muse(client)
        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws1:
            _register_only(ws1, device_id="android-device-001")
            with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws2:
                session2 = _register_only(ws2, device_id="android-device-002")

                resp = client.post(
                    "/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS, json={"goal": "Open Clock"}
                )
                assert resp.status_code == 400, resp.text
                message = resp.json()["error"]["message"]
                assert "android-device-001" in message
                assert "android-device-002" in message

                pending = _dispatch_in_thread(
                    client, {"goal": "Open Clock", "device_id": "android-device-002"}
                )
                status_env, status_payload = parse_envelope(ws2.receive_text())
                assert status_env.type == MessageType.TASK_STATUS
                assert status_payload.reason == "muse_dispatch"
                assert status_payload.summary == "Open Clock"
                action_env, action_payload = parse_envelope(ws2.receive_text())
                assert action_payload.action == AndroidActionType.GET_ACCESSIBILITY_TREE
                _send_result(
                    ws2, action_payload.action_id, action_payload.action, _screen("state-1"),
                    session_id=session2, task_id=status_env.task_id,
                )
                pending["thread"].join(timeout=15)
                assert not pending["thread"].is_alive()
                assert pending["result"]["status_code"] == 200, pending["result"]
                data = pending["result"]["json"]["data"]
                assert data["device_id"] == "android-device-002"
                assert data["origin"] == "muse_dispatch"
                assert data["claim_id"]


def test_relay_action_result_data_passthrough_with_diagnostics(dev_settings):
    """Android diagnostics in result `data` must reach Muse via last_result/history."""
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        _activate_muse(client)
        with client.websocket_connect("/ws/device", headers=DEVICE_HEADERS) as ws:
            session_id = _register_and_start(client, ws, task_id="relay-data")
            claim_id = _claim(client, "relay-data")["claim_id"]

            posted = client.post(
                "/api/v1/muse-relay/tasks/relay-data/actions",
                headers=RELAY_HEADERS,
                json={
                    "claim_id": claim_id,
                    "action": "tap_element",
                    "arguments": {"text": "Settings"},
                    "state_id": "state-1",
                },
            )
            assert posted.status_code == 200, posted.text
            action_env, action_payload = parse_envelope(ws.receive_text())
            assert action_payload.action == AndroidActionType.TAP_ELEMENT
            _send_result(
                ws,
                action_payload.action_id,
                action_payload.action,
                _screen("state-2"),
                data={
                    "overlay_attached": True,
                    "gesture_completed": False,
                    "tap_method": "gesture_fallback",
                    "bounds_used": {"left": 10, "top": 20, "right": 300, "bottom": 120},
                    "ancestor_used": True,
                    # Must never be echoed back:
                    "base64": "ZmFrZQ==",
                    "password": "hunter2",
                    "nested": {"otp_code": "123456", "node_clickable": False},
                    "long_note": "x" * 5000,
                },
                session_id=session_id,
                task_id="relay-data",
            )
            state = _get_state(client, "relay-data", claim_id)
            data = state["last_result"]["data"]
            assert data["overlay_attached"] is True
            assert data["gesture_completed"] is False
            assert data["tap_method"] == "gesture_fallback"
            assert data["bounds_used"] == {"left": 10, "top": 20, "right": 300, "bottom": 120}
            assert data["ancestor_used"] is True
            assert "base64" not in data
            assert "password" not in data
            assert data["nested"] == {"node_clickable": False}
            assert len(data["long_note"]) < 600
            assert data["long_note"].endswith("[truncated]")
            # History carries the same sanitized diagnostics.
            tap_history = [h for h in state["history"] if h["action"] == "tap_element"]
            assert tap_history and tap_history[-1]["data"]["tap_method"] == "gesture_fallback"


def test_sanitize_result_data_caps_oversized_payload():
    from raaka_backend.muse_relay import _sanitize_result_data

    big = {
        "overlay_attached": True,
        "gesture_completed": True,
        "nodes": [{"id": f"@e{i}", "text": "y" * 400} for i in range(200)],
        "screenshot_base64": "ZmFrZQ==",
        "api_token": "should-not-echo",
        "weird": object(),
        "nan_value": float("nan"),
    }
    out = _sanitize_result_data(big)
    assert out["overlay_attached"] is True
    assert out["gesture_completed"] is True
    assert "screenshot_base64" not in out
    assert "api_token" not in out
    assert out["weird"] is None
    assert out["nan_value"] is None
    # Oversized nodes list dropped by name, small diagnostics kept.
    assert "nodes" not in out
    assert out["_truncated_keys"] == ["nodes"]
    assert len(json.dumps(out)) <= 16_384
