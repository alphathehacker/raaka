# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

from fastapi.testclient import TestClient
from pydantic import SecretStr

from raaka_backend.auth import extract_bearer_token, verify_bearer_token
from raaka_backend.config import AuthSettings
from raaka_backend.protocol import ErrorCode
from raaka_backend.server import create_app
from conftest import TEST_TOKEN


def test_bearer_extraction_and_constant_time_verify():
    assert extract_bearer_token({"Authorization": "Bearer abc123"}) == "abc123"
    assert extract_bearer_token({"authorization": "bearer xyz"}) == "xyz"
    assert extract_bearer_token({"Authorization": "Basic abc"}) is None
    assert extract_bearer_token({}) is None

    auth_ok = AuthSettings(require_auth=True, bearer_token=SecretStr("secret-token"))
    assert verify_bearer_token("secret-token", auth_ok) is True
    assert verify_bearer_token("wrong-token", auth_ok) is False
    assert verify_bearer_token(None, auth_ok) is False

    auth_missing = AuthSettings(require_auth=True, bearer_token=None)
    assert verify_bearer_token("anything", auth_missing) is False


def test_http_endpoints_reject_missing_or_wrong_token(dev_settings):
    app = create_app(dev_settings)
    with TestClient(app) as client:
        r1 = client.get("/api/v1/info")
        r2 = client.get("/api/v1/sessions", headers={"Authorization": "Bearer wrong"})
    assert r1.status_code == 401
    assert r1.json()["ok"] is False
    assert r1.json()["error"]["code"] == ErrorCode.UNAUTHORIZED.value
    assert r2.status_code == 401


def test_websocket_rejects_unauthorized(dev_settings):
    app = create_app(dev_settings)
    with TestClient(app) as client:
        with client.websocket_connect("/ws/device", headers={"Authorization": "Bearer bad"}) as ws:
            msg = ws.receive_json()
            assert msg["type"] == "error"
            assert msg["payload"]["code"] == ErrorCode.UNAUTHORIZED.value
