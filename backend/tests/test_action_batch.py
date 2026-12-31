# SPDX-License-Identifier: Apache-2.0
"""Batch actions: sequential execution, stop on failure, caps."""

from __future__ import annotations

import json
import threading

from fastapi.testclient import TestClient
from pydantic import SecretStr

from conftest import FIXTURES_DIR, TEST_TOKEN
from raaka_backend.protocol import (
    ActionResultPayload,
    MessageType,
    ScreenStatePayload,
    make_envelope,
    parse_envelope,
)
from raaka_backend.server import create_app
from test_latest_screen import RELAY_HEADERS, _register, _settings, _update


def _screen(state_id):
    return ScreenStatePayload(
        state_id=state_id, package_name="com.whatsapp", width_px=1080, height_px=2400,
        orientation="portrait", captured_at="2027-01-01T00:30:00Z",
        tree_summary="com.whatsapp: Search",
    )


def test_batch_executes_sequentially_and_stops_on_failure(dev_settings):
    app = create_app(_settings(dev_settings))
    with TestClient(app) as client:
        with client.websocket_connect(
            "/ws/device", headers={"Authorization": f"Bearer {TEST_TOKEN}"}
        ) as ws:
            session_id = _register(client, ws)
            ws.send_text(make_envelope(
                MessageType.SCREEN_STATE_UPDATE, _update(), session_id=session_id
            ).model_dump_json())
            dispatched = client.post(
                "/api/v1/muse-relay/dispatch", headers=RELAY_HEADERS,
                json={"goal": "batch test"},
            ).json()["data"]
            task_id, claim_id = dispatched["task_id"], dispatched["claim_id"]
            # muse_dispatch status message to device
            env, _ = parse_envelope(ws.receive_text())
            assert env.type == MessageType.TASK_STATUS

            result_holder = {}

            def run_batch():
                resp = client.post(
                    f"/api/v1/muse-relay/tasks/{task_id}/actions/batch",
                    headers=RELAY_HEADERS,
                    json={
                        "claim_id": claim_id,
                        "actions": [
                            {"action": "tap_element",
                             "arguments": {"text": "Ask Meta AI or Search"}},
                            {"action": "type_text",
                             "arguments": {"text": "9989952149"}},
                            {"action": "wait", "arguments": {"duration_ms": 100}},
                        ],
                    },
                )
                result_holder["resp"] = resp

            thread = threading.Thread(target=run_batch, daemon=True)
            thread.start()
            # Fake device: answer each action; second step fails -> batch stops,
            # third action must never arrive.
            for i, ok in enumerate([True, False]):
                env, payload = parse_envelope(ws.receive_text())
                assert env.type == MessageType.CONTROLLER_ACTION
                ws.send_text(make_envelope(
                    MessageType.CONTROLLER_RESULT,
                    ActionResultPayload(
                        action_id=payload.action_id, action=payload.action,
                        ok=ok, executed=True, duration_ms=5,
                        screen_state=_screen(f"state-batch-{i}"),
                        data={"step": i},
                    ),
                    session_id=session_id, task_id=task_id,
                ).model_dump_json())
            thread.join(timeout=15)
            assert not thread.is_alive()
            resp = result_holder["resp"]
            assert resp.status_code == 200, resp.text
            data = resp.json()["data"]
            assert data["executed"] == 2
            assert data["stopped_reason"] == "step_failed"
            assert data["results"][0]["ok"] is True
            assert data["results"][1]["ok"] is False
            assert data["screen_state"]["state_id"] == "state-batch-1"

            # Cap enforced by request model (>10 rejected).
            too_many = client.post(
                f"/api/v1/muse-relay/tasks/{task_id}/actions/batch",
                headers=RELAY_HEADERS,
                json={"claim_id": claim_id,
                      "actions": [{"action": "wait", "arguments": {}}] * 11},
            )
            assert too_many.status_code == 422
