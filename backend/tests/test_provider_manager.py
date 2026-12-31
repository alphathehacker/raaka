# SPDX-License-Identifier: Apache-2.0
"""Automated tests for Raaka Multi-LLM Provider Manager, encrypted vault, and adapters."""

from __future__ import annotations

import asyncio
import json
import os
from pathlib import Path
import stat

from cryptography.fernet import Fernet
from fastapi.testclient import TestClient
import httpx2
import pytest

from conftest import TEST_TOKEN
from raaka_backend.agent_bridge import AgentBridge
from raaka_backend.android_controller import AndroidControllerFoundation
from raaka_backend.credential_vault import (
    CredentialVaultError,
    EncryptedCredentialVault,
    mask_secret,
    scrub_secret,
)
from raaka_backend.protocol import DeviceRegisterPayload, ErrorCode, ProtocolError
from raaka_backend.provider_adapters import build_adapter
from raaka_backend.provider_manager import ProviderManager
from raaka_backend.providers import ProviderAuthError, SUPPORTED_PROVIDERS, infer_model_capabilities
from raaka_backend.server import create_app
from raaka_backend.session import SessionManager


def _mock_transport(handler) -> httpx2.MockTransport:
    return httpx2.MockTransport(handler)


def test_credential_vault_encrypts_at_rest_and_revokes(tmp_path: Path):
    vault = EncryptedCredentialVault(tmp_path)
    secret = "AIzaSyFakeTestSecretValue1234567890"
    masked = vault.set("gemini", secret)
    assert masked == "AIza****7890"
    assert secret not in masked

    # Encrypted vault file must NOT contain plaintext secret
    raw_bytes = vault.vault_path.read_bytes()
    assert secret.encode("utf-8") not in raw_bytes

    # File permissions must be owner-only (0600)
    assert stat.S_IMODE(os.stat(vault.vault_path).st_mode) == 0o600
    assert stat.S_IMODE(os.stat(vault.key_path).st_mode) == 0o600

    # Wrong master key cannot decrypt
    wrong = EncryptedCredentialVault(tmp_path, master_key=Fernet.generate_key())
    with pytest.raises(CredentialVaultError):
        wrong.get("gemini")

    # Revocation deletes stored secret
    assert vault.delete("gemini") is True
    assert vault.get("gemini") is None
    assert vault.has("gemini") is False


def test_mask_and_scrub_helpers():
    assert mask_secret(None) is None
    assert mask_secret("short") == "****"
    assert mask_secret("sk-proj-abcdefghij9876") == "sk-p****9876"
    assert "sk-secret-999999" not in scrub_secret("Bad key sk-secret-999999!", "sk-secret-999999")


def test_capability_registry_across_providers():
    assert infer_model_capabilities("gemini", "gemini-2.5-flash").image_input is True
    assert infer_model_capabilities("openai", "gpt-4o").structured_output is True
    assert infer_model_capabilities("openai", "gpt-3.5-turbo").image_input is False
    assert infer_model_capabilities("nvidia_nim", "meta/llama-3.2-90b-vision-instruct").image_input is True
    assert infer_model_capabilities("nvidia_nim", "meta/llama-3.3-70b-instruct").image_input is False
    assert infer_model_capabilities("ollama", "llava:latest").image_input is True
    assert infer_model_capabilities("ollama", "llama3.2").image_input is False
    assert infer_model_capabilities("custom_openai", "my-local-model").structured_output is False


def test_default_provider_is_gemini_unconfigured(dev_settings):
    mgr = ProviderManager(dev_settings)
    overview = mgr.overview()
    assert overview["default_provider"] == "gemini"
    assert overview["active_provider_id"] == "gemini"
    assert overview["active_configured"] is False
    assert {c["kind"] for c in overview["catalog"]} == {
        "gemini",
        "openai",
        "nvidia_nim",
        "ollama",
        "custom_openai",
        "muse_relay",
    }
    assert SUPPORTED_PROVIDERS["ollama"].requires_api_key is False
    assert SUPPORTED_PROVIDERS["muse_relay"].requires_api_key is False
    assert SUPPORTED_PROVIDERS["muse_relay"].display_name == "Muse (relay)"


def test_native_gemini_adapter_request_stream_and_auth_error():
    async def _run():
        captured = {}

        def handler(request: httpx2.Request) -> httpx2.Response:
            captured["url"] = str(request.url)
            captured["key_hdr"] = request.headers.get("x-goog-api-key")
            if request.url.path.endswith("/models"):
                return httpx2.Response(
                    200,
                    json={"models": [{"name": "models/gemini-2.5-flash"}]},
                )
            if ":streamGenerateContent" in str(request.url):
                return httpx2.Response(
                    200,
                    text='data: {"candidates":[{"content":{"parts":[{"text":"Hello "}]}}]}\n\ndata: {"candidates":[{"content":{"parts":[{"text":"Raaka"}]}}]}\n\n',
                )
            if ":generateContent" in str(request.url):
                return httpx2.Response(
                    200,
                    json={
                        "candidates": [
                            {
                                "content": {
                                    "parts": [
                                        {"text": "Opening Settings"},
                                        {"functionCall": {"name": "open_app", "args": {"package_name": "com.android.settings"}}},
                                    ]
                                },
                                "finishReason": "STOP",
                            }
                        ]
                    },
                )
            return httpx2.Response(404)

        adapter = build_adapter(
            "gemini",
            "gemini-2.5-flash",
            api_key="AIzaFakeKey1234567890",
            transport=_mock_transport(handler),
        )
        conn = await adapter.test_connectivity()
        assert conn.ok is True
        assert conn.status == "verified"
        assert captured["key_hdr"] == "AIzaFakeKey1234567890"

        resp = await adapter.send_request(
            [{"role": "user", "content": "Open Settings"}],
            tools=[{"name": "open_app", "description": "Open app", "parameters": {"type": "object"}}],
        )
        assert resp.text == "Opening Settings"
        assert resp.tool_calls[0].name == "open_app"

        chunks = [c async for c in adapter.stream_response([{"role": "user", "content": "hi"}])]
        assert "".join(chunks) == "Hello Raaka"

        bad = build_adapter(
            "gemini",
            "gemini-2.5-flash",
            api_key="AIzaInvalidKey000000",
            transport=_mock_transport(lambda _req: httpx2.Response(401, json={"error": "bad key"})),
        )
        bad_conn = await bad.test_connectivity()
        assert bad_conn.ok is False
        assert bad_conn.status == "auth_failed"
        with pytest.raises(ProviderAuthError):
            await bad.send_request([{"role": "user", "content": "hi"}])

    asyncio.run(_run())


def test_native_ollama_keyless_adapter():
    async def _run():
        def handler(request: httpx2.Request) -> httpx2.Response:
            if request.url.path == "/api/tags":
                return httpx2.Response(200, json={"models": [{"name": "llama3.2:latest"}]})
            if request.url.path == "/api/show":
                return httpx2.Response(200, json={"capabilities": ["completion", "tools"]})
            if request.url.path == "/api/chat":
                return httpx2.Response(
                    200,
                    json={"message": {"role": "assistant", "content": "Ollama ready"}, "done_reason": "stop"},
                )
            return httpx2.Response(404)

        adapter = build_adapter("ollama", "llama3.2", transport=_mock_transport(handler))
        assert adapter.is_configured() is True
        conn = await adapter.test_connectivity()
        assert conn.ok is True
        assert conn.capabilities is not None and conn.capabilities.tool_calling is True
        resp = await adapter.send_request([{"role": "user", "content": "ping"}])
        assert resp.text == "Ollama ready"

    asyncio.run(_run())


def test_no_silent_fallback_when_active_provider_fails_auth(dev_settings):
    async def _run():
        def handler(request: httpx2.Request) -> httpx2.Response:
            if "api.openai.com" in str(request.url):
                return httpx2.Response(200, json={"data": [{"id": "gpt-4o-mini"}]})
            if "generativelanguage.googleapis.com" in str(request.url):
                return httpx2.Response(401, json={"error": "invalid"})
            return httpx2.Response(404)

        mgr = ProviderManager(dev_settings, transport=_mock_transport(handler))

        # OpenAI verifies cleanly
        await mgr.upsert_provider(
            provider_id="openai",
            kind="openai",
            model="gpt-4o-mini",
            api_key="sk-valid-openai-123456",
            validate_now=True,
        )
        assert mgr.get_provider("openai")["verified"] is True

        # Active Gemini fails auth — must NEVER silently fall back to OpenAI!
        await mgr.upsert_provider(
            provider_id="gemini",
            kind="gemini",
            model="gemini-2.5-flash",
            api_key="AIza-bad-key-999999",
            activate=True,
            validate_now=True,
        )
        assert mgr.get_provider("gemini")["verified"] is False
        assert mgr.get_provider("gemini")["status"] == "auth_failed"
        with pytest.raises(ProviderAuthError):
            mgr.resolve_active_model()

        # AgentBridge surfaces UNAUTHORIZED without switching to OpenAI
        sessions = SessionManager(action_timeout_seconds=5.0)
        ctrl = AndroidControllerFoundation(sessions)
        bridge = AgentBridge(dev_settings, sessions, ctrl, provider_manager=mgr)

        class _DummyWS:
            async def send_text(self, _text: str) -> None:
                pass

        sess = sessions.register(
            DeviceRegisterPayload(
                device_id="dev-1", device_model="Pixel", android_version="15", sdk_int=35, app_version="0.2.0"
            ),
            _DummyWS(),
        )
        with pytest.raises(ProtocolError) as exc:
            await bridge.start_task(sess.session_id, "Open Settings")
        assert exc.value.code == ErrorCode.UNAUTHORIZED

        # Explicitly switching to verified OpenAI works immediately without restart
        mgr.set_active("openai")
        _model, info = mgr.resolve_active_model()
        assert info["provider_id"] == "openai"

    asyncio.run(_run())


def test_providers_rest_api_never_exposes_raw_keys(dev_settings):
    def handler(request: httpx2.Request) -> httpx2.Response:
        if "integrate.api.nvidia.com" in str(request.url):
            return httpx2.Response(200, json={"data": [{"id": "meta/llama-3.3-70b-instruct"}]})
        if request.url.path == "/api/tags":
            return httpx2.Response(200, json={"models": [{"name": "llama3.2:latest"}]})
        return httpx2.Response(404)

    app = create_app(dev_settings, provider_transport=_mock_transport(handler))
    headers = {"Authorization": f"Bearer {TEST_TOKEN}"}
    raw_secret = "nvapi-SuperSecretKey1234567890"

    with TestClient(app) as client:
        # Unauthenticated request rejected
        assert client.get("/api/v1/providers").status_code == 401

        # Add NVIDIA NIM provider + validate
        resp = client.post(
            "/api/v1/providers",
            headers=headers,
            json={
                "provider_id": "nvidia_nim",
                "kind": "nvidia_nim",
                "model": "meta/llama-3.3-70b-instruct",
                "api_key": raw_secret,
                "validate_now": True,
                "activate": True,
            },
        )
        assert resp.status_code == 200
        assert raw_secret not in resp.text
        data = resp.json()["data"]
        assert data["verified"] is True
        assert data["configured"] is True
        assert data["api_key_masked"] == "nvap****7890"

        # Add keyless local Ollama & switch active provider
        r_ollama = client.post(
            "/api/v1/providers",
            headers=headers,
            json={"provider_id": "ollama", "kind": "ollama", "model": "llama3.2", "validate_now": True},
        )
        assert r_ollama.status_code == 200
        assert r_ollama.json()["data"]["verified"] is True

        r_act = client.post("/api/v1/providers/ollama/activate", headers=headers)
        assert r_act.status_code == 200
        assert r_act.json()["data"]["is_active"] is True

        # List providers never contains raw secret
        r_list = client.get("/api/v1/providers", headers=headers)
        assert r_list.status_code == 200
        assert raw_secret not in r_list.text
        assert r_list.json()["data"]["active_provider_id"] == "ollama"

        # Health now reflects configured active provider
        assert client.get("/health").json()["llm_configured"] is True

        # Replace credential on NVIDIA NIM
        new_secret = "nvapi-ReplacedSecret99998888"
        r_put = client.put(
            "/api/v1/providers/nvidia_nim",
            headers=headers,
            json={
                "kind": "nvidia_nim",
                "model": "meta/llama-3.3-70b-instruct",
                "api_key": new_secret,
                "validate_now": True,
            },
        )
        assert r_put.status_code == 200
        assert new_secret not in r_put.text
        assert r_put.json()["data"]["api_key_masked"] == "nvap****8888"

        # Delete / revoke provider
        r_del = client.delete("/api/v1/providers/nvidia_nim", headers=headers)
        assert r_del.status_code == 200
        assert r_del.json()["data"]["deleted_provider_id"] == "nvidia_nim"
        assert not app.state.provider_manager.vault.has("nvidia_nim")
