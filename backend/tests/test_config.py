# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

from pathlib import Path
import pytest

from raaka_backend.config import ConfigurationError, load_settings
from raaka_backend.logging_setup import redact_value
from raaka_backend.providers import describe_llm_configuration


def test_defaults_require_explicit_tls_or_dev_flag():
    with pytest.raises(ConfigurationError, match="TLS is required"):
        load_settings(environ={})


def test_insecure_dev_rejected_on_non_loopback():
    with pytest.raises(ConfigurationError, match="loopback"):
        load_settings(environ={"RAAKA_SERVER__ALLOW_INSECURE_DEV": "true", "RAAKA_SERVER__HOST": "0.0.0.0"})


def test_production_requires_tls_and_strong_token(tmp_path: Path):
    cfg = tmp_path / "raaka.toml"
    cfg.write_text(
        """
environment = "production"
[server]
host = "0.0.0.0"
port = 8443
tls_enabled = true
tls_cert_file = "/tmp/cert.pem"
tls_key_file = "/tmp/key.pem"
allow_insecure_dev = false
""",
        encoding="utf-8",
    )
    with pytest.raises(ConfigurationError, match="16 characters"):
        load_settings(cfg, environ={"RAAKA_AUTH__BEARER_TOKEN": "short"})

    settings = load_settings(cfg, environ={"RAAKA_AUTH__BEARER_TOKEN": "super-secret-prod-token-987654"})
    assert settings.environment == "production"
    assert settings.redacted_summary()["auth"]["bearer_token"] == "[configured]"


def test_env_overrides_toml_and_provider_validation(tmp_path: Path):
    cfg = tmp_path / "raaka.toml"
    cfg.write_text(
        """
[server]
allow_insecure_dev = true
[llm]
provider = "ollama"
model = "llama3.2"
""",
        encoding="utf-8",
    )
    settings = load_settings(cfg, environ={"RAAKA_SERVER__PORT": "9001"})
    assert settings.server.port == 9001
    llm_info = describe_llm_configuration(settings.llm)
    assert llm_info["configured"] is True
    assert llm_info["provider"] == "ollama"

    with pytest.raises(ConfigurationError, match="non-empty model"):
        load_settings(environ={"RAAKA_SERVER__ALLOW_INSECURE_DEV": "true", "RAAKA_LLM__PROVIDER": "nvidia_nim"})

    with pytest.raises(ConfigurationError, match="base_url"):
        load_settings(
            environ={
                "RAAKA_SERVER__ALLOW_INSECURE_DEV": "true",
                "RAAKA_LLM__PROVIDER": "custom_openai",
                "RAAKA_LLM__MODEL": "my-model",
            }
        )


def test_log_redaction_strips_secrets():
    raw = {
        "device_id": "phone-1",
        "authorization": "Bearer abc",
        "nested": {"api_key": "nvapi-secret", "bearer_token": "tok", "safe": "ok"},
    }
    redacted = redact_value(raw)
    assert redacted["device_id"] == "phone-1"
    assert redacted["authorization"] == "[REDACTED]"
    assert redacted["nested"]["api_key"] == "[REDACTED]"
    assert redacted["nested"]["bearer_token"] == "[REDACTED]"
    assert redacted["nested"]["safe"] == "ok"


def _production_proxy_env(**overrides: str) -> dict[str, str]:
    env = {
        "RAAKA_ENVIRONMENT": "production",
        "RAAKA_SERVER__HOST": "0.0.0.0",
        "RAAKA_SERVER__PORT": "10000",
        "RAAKA_SERVER__TLS_TERMINATED_BY_PROXY": "true",
        "RAAKA_AUTH__BEARER_TOKEN": "device-token-0123456789abcdef",
        "RAAKA_AUTH__MUSE_RELAY_TOKEN": "relay-token-fedcba9876543210",
        "RAAKA_LLM__PROVIDER": "muse_relay",
    }
    env.update(overrides)
    return env


def test_production_proxy_tls_mode_is_valid():
    settings = load_settings(environ=_production_proxy_env())
    assert settings.environment == "production"
    assert settings.server.host == "0.0.0.0"
    assert settings.server.port == 10000
    assert settings.server.tls_terminated_by_proxy is True
    assert settings.server.tls_enabled is False
    assert settings.server.allow_insecure_dev is False
    assert settings.auth.require_auth is True
    summary = settings.redacted_summary()
    assert summary["auth"]["bearer_token"] == "[configured]"
    assert summary["auth"]["muse_relay_token"] == "[configured]"


def test_proxy_tls_mode_rejects_insecure_dev_and_local_tls():
    with pytest.raises(ConfigurationError, match="allow_insecure_dev"):
        load_settings(environ=_production_proxy_env(RAAKA_SERVER__ALLOW_INSECURE_DEV="true"))
    with pytest.raises(ConfigurationError, match="tls_enabled"):
        load_settings(
            environ=_production_proxy_env(
                RAAKA_SERVER__TLS_ENABLED="true",
                RAAKA_SERVER__TLS_CERT_FILE="/tmp/cert.pem",
                RAAKA_SERVER__TLS_KEY_FILE="/tmp/key.pem",
            )
        )


def test_proxy_tls_mode_requires_auth():
    with pytest.raises(ConfigurationError, match="require_auth"):
        load_settings(environ=_production_proxy_env(RAAKA_AUTH__REQUIRE_AUTH="false"))


def test_production_proxy_tls_mode_rejects_short_or_equal_tokens():
    with pytest.raises(ConfigurationError, match="16 characters"):
        load_settings(environ=_production_proxy_env(RAAKA_AUTH__BEARER_TOKEN="short"))
    with pytest.raises(ConfigurationError, match="16 characters"):
        load_settings(environ=_production_proxy_env(RAAKA_AUTH__MUSE_RELAY_TOKEN="short"))
    with pytest.raises(ConfigurationError, match="16 characters"):
        env = _production_proxy_env()
        del env["RAAKA_AUTH__MUSE_RELAY_TOKEN"]
        load_settings(environ=env)
    with pytest.raises(ConfigurationError, match="must differ"):
        load_settings(
            environ=_production_proxy_env(
                RAAKA_AUTH__MUSE_RELAY_TOKEN="device-token-0123456789abcdef"
            )
        )


def test_non_loopback_insecure_still_rejected_without_proxy_flag():
    # Plain HTTP on 0.0.0.0 stays forbidden unless proxy-TLS mode is explicit.
    with pytest.raises(ConfigurationError, match="loopback"):
        load_settings(
            environ={
                "RAAKA_SERVER__HOST": "0.0.0.0",
                "RAAKA_SERVER__ALLOW_INSECURE_DEV": "true",
            }
        )
    with pytest.raises(ConfigurationError, match="TLS is required"):
        load_settings(environ={"RAAKA_SERVER__HOST": "0.0.0.0"})


def test_master_key_env_is_not_parsed_as_a_setting():
    # RAAKA_MASTER_KEY is consumed by the credential vault, not RaakaSettings;
    # setting it (as on Render) must not fail config loading.
    settings = load_settings(
        environ=_production_proxy_env(RAAKA_MASTER_KEY="not-a-real-key-for-tests-only-00000000000=")
    )
    assert settings.environment == "production"
