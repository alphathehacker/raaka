# SPDX-License-Identifier: Apache-2.0
"""Validated TOML and environment-variable configuration for Raaka backend.

Secrets (bearer tokens, LLM API keys) are loaded only from environment variables
or explicit runtime SecretStr values and are redacted from serialized summaries.
"""

from __future__ import annotations

from pathlib import Path
from typing import Literal, Mapping
from urllib.parse import urlsplit
import os
import tomllib

from pydantic import BaseModel, ConfigDict, Field, SecretStr, ValidationError, field_validator, model_validator

ENV_PREFIX = "RAAKA_"
# RAAKA_* variables consumed outside RaakaSettings (config-file selection and the
# credential-vault master key). They must not be parsed as settings fields.
_NON_SETTINGS_ENV = {f"{ENV_PREFIX}CONFIG", f"{ENV_PREFIX}MASTER_KEY"}
LLMProviderKind = Literal[
    "unconfigured",
    "nvidia_nim",
    "gemini",
    "openai",
    "ollama",
    "custom_openai",
    "muse_relay",
]


class ConfigurationError(ValueError):
    """Raised when backend configuration is invalid or unsafe."""


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)


def _is_loopback_host(host: str) -> bool:
    normalized = host.strip().lower().strip("[]")
    return normalized in {"127.0.0.1", "localhost", "::1"}


def _validate_http_url(value: str) -> str:
    if not value:
        return ""
    parsed = urlsplit(value)
    if (
        parsed.scheme not in {"http", "https"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.query
        or parsed.fragment
    ):
        raise ValueError("expected an http(s) URL without credentials, query, or fragment")
    return value.rstrip("/")


class ServerSettings(_StrictModel):
    host: str = "127.0.0.1"
    port: int = Field(default=8443, ge=1, le=65535)
    tls_enabled: bool = False
    tls_cert_file: str = ""
    tls_key_file: str = ""
    # Explicit platform-proxy mode (e.g. Render): the platform proxy terminates
    # TLS and forwards plain HTTP to this process, so binding 0.0.0.0 without
    # local certificates is allowed. Only set this when a trusted proxy in
    # front of the process really terminates TLS; never combine it with
    # tls_enabled or allow_insecure_dev.
    tls_terminated_by_proxy: bool = False
    allow_insecure_dev: bool = False
    heartbeat_interval_seconds: float = Field(default=15.0, gt=0, le=300)
    heartbeat_timeout_seconds: float = Field(default=45.0, gt=0, le=600)
    action_timeout_seconds: float = Field(default=30.0, gt=0, le=300)

    @model_validator(mode="after")
    def validate_tls_and_timeouts(self) -> ServerSettings:
        if self.heartbeat_timeout_seconds <= self.heartbeat_interval_seconds:
            raise ValueError("heartbeat_timeout_seconds must exceed heartbeat_interval_seconds")
        if self.tls_terminated_by_proxy and self.tls_enabled:
            raise ValueError(
                "tls_terminated_by_proxy=true conflicts with tls_enabled=true; "
                "choose one TLS termination mode"
            )
        if self.tls_terminated_by_proxy and self.allow_insecure_dev:
            raise ValueError(
                "tls_terminated_by_proxy=true conflicts with allow_insecure_dev=true"
            )
        if self.tls_enabled:
            if not self.tls_cert_file or not self.tls_key_file:
                raise ValueError("tls_enabled=true requires both tls_cert_file and tls_key_file")
        elif self.tls_terminated_by_proxy:
            # Plain HTTP bind is safe only because the platform proxy in front
            # of this process terminates TLS (HTTPS/WSS at the edge).
            pass
        elif not self.allow_insecure_dev:
            raise ValueError("TLS is required unless allow_insecure_dev=true is set explicitly")
        elif not _is_loopback_host(self.host):
            raise ValueError("allow_insecure_dev=true is restricted to loopback hosts in Phase 1")
        return self


class AuthSettings(_StrictModel):
    bearer_token_env: str = "RAAKA_AUTH__BEARER_TOKEN"
    bearer_token: SecretStr | None = None
    # Muse relay auth is deliberately separate from the device bearer token:
    # the phone must never be able to claim tasks or post actions as Muse.
    muse_relay_token_env: str = "RAAKA_AUTH__MUSE_RELAY_TOKEN"
    muse_relay_token: SecretStr | None = None
    require_auth: bool = True

    @field_validator("bearer_token_env", "muse_relay_token_env")
    @classmethod
    def valid_env_name(cls, value: str) -> str:
        if not value or not value.replace("_", "").isalnum() or value[0].isdigit():
            raise ValueError("bearer_token_env must be a valid environment variable name")
        return value


class LoggingSettings(_StrictModel):
    level: Literal["DEBUG", "INFO", "WARNING", "ERROR"] = "INFO"
    json_format: bool = True


class LLMSettings(_StrictModel):
    """Provider-independent LLM settings; no provider or key is hardcoded."""

    provider: LLMProviderKind = "unconfigured"
    model: str = ""
    base_url: str = ""
    api_key_env: str = "RAAKA_LLM__API_KEY"
    api_key: SecretStr | None = None
    timeout_seconds: float = Field(default=60.0, gt=0, le=600)

    @field_validator("base_url")
    @classmethod
    def valid_base_url(cls, value: str) -> str:
        return _validate_http_url(value.strip())

    @model_validator(mode="after")
    def validate_provider_fields(self) -> LLMSettings:
        if self.provider == "muse_relay":
            # Muse is reached through the backend relay queue, not an LLM API.
            if not self.model.strip():
                self.model = "muse"
            if not self.base_url:
                self.base_url = "http://127.0.0.1:8443"
            return self
        if self.provider != "unconfigured" and not self.model.strip():
            raise ValueError("selected LLM provider requires a non-empty model name")
        if self.provider == "custom_openai" and not self.base_url:
            raise ValueError("custom_openai provider requires base_url")
        return self


class RelaySettings(_StrictModel):
    """Muse relay queue limits (in-memory v1; screenshots are never persisted)."""

    step_cap: int = Field(default=25, ge=1, le=25)
    task_ttl_seconds: float = Field(default=900.0, gt=0, le=86400)
    claim_lease_seconds: float = Field(default=120.0, gt=0, le=3600)


class NOCASettings(_StrictModel):
    repo_path: str = ""
    skills_dir: str = "./android_skills"


class RaakaSettings(_StrictModel):
    environment: Literal["development", "production"] = "development"
    state_dir: str = "./raaka-state"
    server: ServerSettings = Field(default_factory=ServerSettings)
    auth: AuthSettings = Field(default_factory=AuthSettings)
    logging: LoggingSettings = Field(default_factory=LoggingSettings)
    llm: LLMSettings = Field(default_factory=LLMSettings)
    relay: RelaySettings = Field(default_factory=RelaySettings)
    noca: NOCASettings = Field(default_factory=NOCASettings)

    @model_validator(mode="after")
    def validate_production_policy(self) -> RaakaSettings:
        device_token = self.auth.bearer_token.get_secret_value() if self.auth.bearer_token else ""
        relay_token = self.auth.muse_relay_token.get_secret_value() if self.auth.muse_relay_token else ""
        if device_token and relay_token and device_token == relay_token:
            raise ValueError("Muse relay token must differ from the device bearer token")
        if self.llm.provider == "muse_relay" and len(relay_token) < 16:
            raise ValueError(
                "muse_relay provider requires a Muse relay token of at least 16 characters "
                "(set RAAKA_AUTH__MUSE_RELAY_TOKEN)"
            )
        if self.server.tls_terminated_by_proxy and not self.auth.require_auth:
            # Proxy mode means the service is reachable through a public TLS
            # edge; it must never run without authentication.
            raise ValueError("tls_terminated_by_proxy=true requires auth.require_auth=true")
        if self.environment == "production":
            if relay_token and len(relay_token) < 16:
                raise ValueError("production Muse relay token must be at least 16 characters")
            if self.server.tls_terminated_by_proxy and len(relay_token) < 16:
                raise ValueError(
                    "production tls_terminated_by_proxy=true requires a Muse relay token "
                    "of at least 16 characters (set RAAKA_AUTH__MUSE_RELAY_TOKEN)"
                )
            if self.server.allow_insecure_dev or not (
                self.server.tls_enabled or self.server.tls_terminated_by_proxy
            ):
                raise ValueError(
                    "production environment requires TLS (tls_enabled with certificates, or "
                    "tls_terminated_by_proxy=true behind a TLS-terminating platform proxy) "
                    "and allow_insecure_dev=false"
                )
            if not self.auth.require_auth:
                raise ValueError("production environment requires auth.require_auth=true")
            token = self.auth.bearer_token.get_secret_value() if self.auth.bearer_token else ""
            if len(token) < 16:
                raise ValueError("production bearer token must be at least 16 characters")
        return self

    def redacted_summary(self) -> dict[str, object]:
        """Return safe diagnostics with all secrets redacted."""
        data = self.model_dump(mode="json")
        data["auth"]["bearer_token"] = "[configured]" if self.auth.bearer_token else None
        data["auth"]["muse_relay_token"] = "[configured]" if self.auth.muse_relay_token else None
        data["llm"]["api_key"] = "[configured]" if self.llm.api_key else None
        return data


def _apply_env_overrides(data: dict, environ: Mapping[str, str]) -> None:
    for key, value in environ.items():
        if not key.startswith(ENV_PREFIX) or key in _NON_SETTINGS_ENV:
            continue
        path = key[len(ENV_PREFIX):].lower().split("__")
        cursor = data
        for part in path[:-1]:
            existing = cursor.get(part)
            if existing is None:
                cursor[part] = {}
            elif not isinstance(existing, dict):
                raise ConfigurationError(f"Environment override {key} conflicts with non-table setting")
            cursor = cursor[part]
        cursor[path[-1]] = value


def load_settings(
    config_path: Path | None = None,
    *,
    environ: Mapping[str, str] | None = None,
) -> RaakaSettings:
    """Load RaakaSettings with precedence: defaults < TOML file < RAAKA_* env vars."""
    env = os.environ if environ is None else environ
    raw_data: dict = {}

    selected = config_path or (Path(env[f"{ENV_PREFIX}CONFIG"]) if env.get(f"{ENV_PREFIX}CONFIG") else None)
    if selected is not None:
        resolved = selected.expanduser().resolve()
        try:
            with resolved.open("rb") as handle:
                raw_data = tomllib.load(handle)
        except (OSError, tomllib.TOMLDecodeError) as exc:
            raise ConfigurationError(f"Failed to read configuration file: {resolved}") from exc

    _apply_env_overrides(raw_data, env)

    # Resolve referenced secret env vars without exposing raw values in errors.
    auth_section = raw_data.setdefault("auth", {})
    token_env = auth_section.get("bearer_token_env", "RAAKA_AUTH__BEARER_TOKEN")
    if "bearer_token" not in auth_section and env.get(token_env):
        auth_section["bearer_token"] = env[token_env]
    relay_token_env = auth_section.get("muse_relay_token_env", "RAAKA_AUTH__MUSE_RELAY_TOKEN")
    if "muse_relay_token" not in auth_section and env.get(relay_token_env):
        auth_section["muse_relay_token"] = env[relay_token_env]

    llm_section = raw_data.setdefault("llm", {})
    key_env = llm_section.get("api_key_env", "RAAKA_LLM__API_KEY")
    if "api_key" not in llm_section and env.get(key_env):
        llm_section["api_key"] = env[key_env]

    try:
        return RaakaSettings.model_validate(raw_data)
    except ValidationError as exc:
        issues = ", ".join(
            f"{'.'.join(str(loc) for loc in err['loc']) or 'config'}: {err['msg']}"
            for err in exc.errors(include_input=False, include_context=False)
        )
        raise ConfigurationError(f"Invalid configuration: {issues}") from None
