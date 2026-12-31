# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

from fastapi.testclient import TestClient

from raaka_backend import PROTOCOL_VERSION, __version__
from raaka_backend.server import create_app
from conftest import TEST_TOKEN


def test_health_endpoint_ok(dev_settings):
    app = create_app(dev_settings)
    with TestClient(app) as client:
        resp = client.get("/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["ok"] is True
    assert body["status"] == "healthy"
    assert body["service"] == "raaka-backend"
    assert body["version"] == __version__
    assert body["protocol_version"] == PROTOCOL_VERSION
    assert body["phase"] == "phase_3_noca_integration"
    assert body["connected_devices"] == 0
    assert body["llm_configured"] is False
    assert body["noca_integrated"] is True


def test_api_info_redacts_secrets_and_lists_14_actions(dev_settings):
    app = create_app(dev_settings)
    with TestClient(app) as client:
        resp = client.get("/api/v1/info", headers={"Authorization": f"Bearer {TEST_TOKEN}"})
    assert resp.status_code == 200
    data = resp.json()["data"]
    assert TEST_TOKEN not in str(data)
    assert data["config"]["auth"]["bearer_token"] == "[configured]"
    assert len(data["supported_actions"]) == 14
    assert data["llm"]["provider"] == "gemini"
    assert data["llm"]["default_provider"] == "gemini"
    assert data["llm"]["configured"] is False
    assert data["llm"]["verified"] is False
    assert data["noca_boundary"]["full_runtime_integrated"] is False


def test_sessions_endpoint_initially_empty(dev_settings):
    app = create_app(dev_settings)
    with TestClient(app) as client:
        resp = client.get("/api/v1/sessions", headers={"Authorization": f"Bearer {TEST_TOKEN}"})
    assert resp.status_code == 200
    assert resp.json() == {"ok": True, "data": {"sessions": []}}
