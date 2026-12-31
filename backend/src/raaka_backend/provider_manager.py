# SPDX-License-Identifier: Apache-2.0
"""Multi-LLM Provider Manager with encrypted credentials, validation, and active switching.

Design guarantees:
- Google Gemini is seeded as the initial selected provider (`gemini`), marked
  `unconfigured` / `verified=False` until valid credentials are supplied & verified.
- API keys are encrypted at rest via `EncryptedCredentialVault` and never returned raw.
- Connectivity/auth validation runs before marking a provider as `configured`/`verified`.
- Authentication failures NEVER fall back silently to another provider.
- Switching providers updates runtime resolution immediately with zero restart/reinstall.
"""

from __future__ import annotations

from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
import json
import os
from pathlib import Path
from typing import Any
import re

import httpx2

from .auth import muse_relay_configured
from .config import LLMProviderKind, RaakaSettings, _validate_http_url
from .credential_vault import EncryptedCredentialVault, mask_secret
from .provider_adapters import build_adapter
from .providers import (
    ConnectivityResult,
    DEFAULT_PROVIDER_KIND,
    ModelCapabilities,
    ProviderAuthError,
    ProviderError,
    SUPPORTED_PROVIDERS,
    infer_model_capabilities,
)

REGISTRY_FILENAME = "providers_registry.json"
_PROVIDER_ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,63}$")


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


@dataclass
class ProviderEntry:
    """Non-secret metadata persisted in `providers_registry.json`."""

    provider_id: str
    kind: LLMProviderKind
    display_name: str
    model: str
    base_url: str
    api_key_masked: str | None = None
    has_api_key: bool = False
    verified: bool = False
    status: str = "unconfigured"  # unconfigured | unverified | verified | auth_failed | unreachable | model_not_found | error
    last_error: str | None = None
    last_tested_at: str | None = None
    updated_at: str = field(default_factory=_utc_now)
    capabilities: dict[str, bool] = field(default_factory=dict)

    def to_public_dict(self, *, is_active: bool) -> dict[str, Any]:
        descriptor = SUPPORTED_PROVIDERS[self.kind]
        configured = bool(
            self.model.strip()
            and self.base_url.strip()
            and (self.has_api_key or not descriptor.requires_api_key)
            and self.verified
        )
        return {
            "provider_id": self.provider_id,
            "kind": self.kind,
            "display_name": self.display_name,
            "model": self.model,
            "base_url": self.base_url,
            "api_format": descriptor.api_format,
            "requires_api_key": descriptor.requires_api_key,
            "supports_custom_endpoint": descriptor.supports_custom_endpoint,
            "has_api_key": self.has_api_key,
            "api_key_masked": self.api_key_masked,
            "configured": configured,
            "verified": self.verified,
            "status": self.status,
            "is_active": is_active,
            "is_default": self.kind == DEFAULT_PROVIDER_KIND and self.provider_id == DEFAULT_PROVIDER_KIND,
            "last_error": self.last_error,
            "last_tested_at": self.last_tested_at,
            "updated_at": self.updated_at,
            "capabilities": self.capabilities or infer_model_capabilities(self.kind, self.model).to_dict(),
        }


class ProviderManager:
    """Manages multiple LLM provider configs, encrypted secrets, and active selection."""

    def __init__(
        self,
        settings: RaakaSettings,
        *,
        transport: httpx2.AsyncBaseTransport | None = None,
        master_key: bytes | str | None = None,
    ):
        self.settings = settings
        self.state_dir = Path(settings.state_dir).expanduser().resolve()
        self.registry_path = self.state_dir / REGISTRY_FILENAME
        self._transport = transport
        self.vault = EncryptedCredentialVault(self.state_dir, master_key=master_key)
        self._entries: dict[str, ProviderEntry] = {}
        self._active_provider_id: str | None = None
        self._load()
        self._seed_defaults_if_needed()

    def _load(self) -> None:
        if not self.registry_path.is_file():
            return
        try:
            raw = json.loads(self.registry_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return
        if not isinstance(raw, dict):
            return
        active = raw.get("active_provider_id")
        if isinstance(active, str) and active in raw.get("providers", {}):
            self._active_provider_id = active
        for pid, data in (raw.get("providers") or {}).items():
            if not isinstance(data, dict):
                continue
            kind = data.get("kind")
            if kind not in SUPPORTED_PROVIDERS:
                continue
            self._entries[pid] = ProviderEntry(
                provider_id=pid,
                kind=kind,
                display_name=str(data.get("display_name") or SUPPORTED_PROVIDERS[kind].display_name),
                model=str(data.get("model") or ""),
                base_url=str(data.get("base_url") or SUPPORTED_PROVIDERS[kind].default_base_url),
                api_key_masked=data.get("api_key_masked"),
                has_api_key=bool(data.get("has_api_key") and self.vault.has(pid)),
                verified=bool(data.get("verified", False)),
                status=str(data.get("status") or "unconfigured"),
                last_error=data.get("last_error"),
                last_tested_at=data.get("last_tested_at"),
                updated_at=str(data.get("updated_at") or _utc_now()),
                capabilities=dict(data.get("capabilities") or {}),
            )

    def _save(self) -> None:
        self.state_dir.mkdir(parents=True, exist_ok=True)
        payload = {
            "active_provider_id": self._active_provider_id,
            "providers": {pid: asdict(entry) for pid, entry in self._entries.items()},
        }
        tmp = self.registry_path.with_suffix(".json.tmp")
        fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(payload, handle, indent=2, sort_keys=True)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp, self.registry_path)

    def _seed_defaults_if_needed(self) -> None:
        # If explicit legacy env/TOML LLM settings were provided, mirror them as an unverified entry.
        llm = self.settings.llm
        if llm.provider != "unconfigured" and llm.provider not in self._entries:
            desc = SUPPORTED_PROVIDERS[llm.provider]
            masked = None
            has_key = False
            if llm.api_key is not None:
                raw_key = llm.api_key.get_secret_value()
                masked = self.vault.set(llm.provider, raw_key)
                has_key = True
            self._entries[llm.provider] = ProviderEntry(
                provider_id=llm.provider,
                kind=llm.provider,
                display_name=desc.display_name,
                model=llm.model or desc.default_model,
                base_url=llm.base_url or desc.default_base_url,
                api_key_masked=masked,
                has_api_key=has_key,
                verified=False,
                status="unverified" if (has_key or not desc.requires_api_key) else "unconfigured",
                capabilities=infer_model_capabilities(llm.provider, llm.model or desc.default_model).to_dict(),
            )
            self._active_provider_id = llm.provider
            self._save()
            return

        if self._entries:
            if self._active_provider_id not in self._entries:
                self._active_provider_id = next(iter(self._entries))
                self._save()
            return

        # Seed Google Gemini as initial default selected provider (unconfigured until validated).
        gemini = SUPPORTED_PROVIDERS[DEFAULT_PROVIDER_KIND]
        self._entries[DEFAULT_PROVIDER_KIND] = ProviderEntry(
            provider_id=DEFAULT_PROVIDER_KIND,
            kind=DEFAULT_PROVIDER_KIND,
            display_name=gemini.display_name,
            model=gemini.default_model,
            base_url=gemini.default_base_url,
            api_key_masked=None,
            has_api_key=False,
            verified=False,
            status="unconfigured",
            capabilities=gemini.default_capabilities.to_dict(),
        )
        self._active_provider_id = DEFAULT_PROVIDER_KIND
        self._save()

    @staticmethod
    def _validate_provider_id(provider_id: str) -> str:
        pid = provider_id.strip().lower()
        if not _PROVIDER_ID_RE.match(pid):
            raise ProviderError(
                "INVALID_PROVIDER_ID",
                "provider_id must match ^[a-z0-9][a-z0-9_-]{0,63}$.",
            )
        return pid

    def catalog(self) -> list[dict[str, Any]]:
        return [desc.to_catalog_dict() for desc in SUPPORTED_PROVIDERS.values()]

    def active_provider_id(self) -> str | None:
        return self._active_provider_id

    def active_kind(self) -> LLMProviderKind | None:
        entry = self._entries.get(self._active_provider_id) if self._active_provider_id else None
        return entry.kind if entry else None

    def is_muse_relay_active(self) -> bool:
        return self.active_kind() == "muse_relay"

    def list_providers(self) -> list[dict[str, Any]]:
        return [
            entry.to_public_dict(is_active=(pid == self._active_provider_id))
            for pid, entry in self._entries.items()
        ]

    def get_provider(self, provider_id: str) -> dict[str, Any]:
        entry = self._entries.get(provider_id)
        if entry is None:
            raise ProviderError("PROVIDER_NOT_FOUND", f"Provider '{provider_id}' not found.")
        return entry.to_public_dict(is_active=(provider_id == self._active_provider_id))

    def overview(self) -> dict[str, Any]:
        active = self._entries.get(self._active_provider_id) if self._active_provider_id else None
        active_dict = active.to_public_dict(is_active=True) if active else None
        return {
            "default_provider": DEFAULT_PROVIDER_KIND,
            "active_provider_id": self._active_provider_id,
            "active_configured": bool(active_dict and active_dict["configured"]),
            "active_provider": active_dict,
            "providers": self.list_providers(),
            "catalog": self.catalog(),
        }

    def describe_active(self) -> dict[str, Any]:
        """Safe status summary used by /health and /api/v1/info."""
        active = self._entries.get(self._active_provider_id) if self._active_provider_id else None
        if active is None:
            return {
                "configured": False,
                "provider": "unconfigured",
                "provider_id": None,
                "default_provider": DEFAULT_PROVIDER_KIND,
                "model": None,
                "base_url": None,
                "api_key_present": False,
                "verified": False,
                "available_providers": sorted(SUPPORTED_PROVIDERS.keys()),
            }
        pub = active.to_public_dict(is_active=True)
        return {
            "configured": pub["configured"],
            "provider": pub["kind"],
            "provider_id": pub["provider_id"],
            "display_name": pub["display_name"],
            "default_provider": DEFAULT_PROVIDER_KIND,
            "model": pub["model"],
            "base_url": pub["base_url"],
            "api_key_present": pub["has_api_key"],
            "api_key_masked": pub["api_key_masked"],
            "requires_api_key": pub["requires_api_key"],
            "verified": pub["verified"],
            "status": pub["status"],
            "api_format": pub["api_format"],
            "capabilities": pub["capabilities"],
            "available_providers": sorted(SUPPORTED_PROVIDERS.keys()),
        }

    async def upsert_provider(
        self,
        *,
        provider_id: str | None = None,
        kind: LLMProviderKind,
        model: str,
        display_name: str | None = None,
        base_url: str | None = None,
        api_key: str | None = None,
        clear_api_key: bool = False,
        activate: bool = False,
        validate_now: bool = False,
    ) -> dict[str, Any]:
        if kind not in SUPPORTED_PROVIDERS:
            raise ProviderError("UNKNOWN_PROVIDER", f"Unsupported provider kind: {kind}")
        desc = SUPPORTED_PROVIDERS[kind]
        pid = self._validate_provider_id(provider_id or kind)
        cleaned_model = model.strip() or (desc.default_model if kind == "muse_relay" else "")
        if not cleaned_model:
            raise ProviderError("INVALID_MODEL", "Model name cannot be empty.")

        resolved_url = (base_url or "").strip() or desc.default_base_url
        if not resolved_url:
            raise ProviderError("INVALID_ENDPOINT", f"{desc.display_name} requires a base_url.")
        try:
            resolved_url = _validate_http_url(resolved_url)
        except ValueError as exc:
            raise ProviderError("INVALID_ENDPOINT", str(exc)) from None

        existing = self._entries.get(pid)
        masked = existing.api_key_masked if existing else None
        has_key = existing.has_api_key if existing else False
        creds_changed = False

        if kind == "muse_relay":
            # Muse relay has no LLM API key; never store one for it.
            self.vault.delete(pid)
            masked = None
            has_key = False
            creds_changed = existing is not None and existing.has_api_key
        elif clear_api_key:
            self.vault.delete(pid)
            masked = None
            has_key = False
            creds_changed = True
        elif api_key is not None and api_key.strip():
            masked = self.vault.set(pid, api_key.strip())
            has_key = True
            creds_changed = True

        changed = (
            existing is None
            or creds_changed
            or existing.kind != kind
            or existing.model != cleaned_model
            or existing.base_url != resolved_url
        )

        # Never leave a changed provider marked verified without re-validating authentication.
        verified = False if changed else (existing.verified if existing else False)
        status = (
            "unverified"
            if (has_key or not desc.requires_api_key)
            else "unconfigured"
        ) if changed else (existing.status if existing else "unconfigured")

        entry = ProviderEntry(
            provider_id=pid,
            kind=kind,
            display_name=(display_name or desc.display_name).strip()[:80],
            model=cleaned_model,
            base_url=resolved_url,
            api_key_masked=masked,
            has_api_key=has_key,
            verified=verified,
            status=status,
            last_error=None if changed else (existing.last_error if existing else None),
            last_tested_at=None if changed else (existing.last_tested_at if existing else None),
            updated_at=_utc_now(),
            capabilities=infer_model_capabilities(kind, cleaned_model).to_dict(),
        )
        self._entries[pid] = entry
        if activate or self._active_provider_id is None:
            self._active_provider_id = pid
        self._save()

        result_dict: dict[str, Any] = entry.to_public_dict(is_active=(pid == self._active_provider_id))
        if validate_now:
            test_res = await self.test_provider(pid)
            result_dict = self.get_provider(pid)
            result_dict["connectivity_test"] = test_res.to_dict()
        return result_dict

    def delete_provider(self, provider_id: str) -> dict[str, Any]:
        """Revoke encrypted credential and remove provider entry."""
        if provider_id not in self._entries:
            raise ProviderError("PROVIDER_NOT_FOUND", f"Provider '{provider_id}' not found.")
        self.vault.delete(provider_id)
        del self._entries[provider_id]
        if self._active_provider_id == provider_id:
            self._active_provider_id = next(iter(self._entries), None)
        self._save()
        return {
            "deleted_provider_id": provider_id,
            "active_provider_id": self._active_provider_id,
        }

    def set_active(self, provider_id: str) -> dict[str, Any]:
        if provider_id not in self._entries:
            raise ProviderError("PROVIDER_NOT_FOUND", f"Provider '{provider_id}' not found.")
        self._active_provider_id = provider_id
        self._save()
        return self.get_provider(provider_id)

    def get_adapter(self, provider_id: str | None = None):
        pid = provider_id or self._active_provider_id
        if not pid or pid not in self._entries:
            raise ProviderError("PROVIDER_NOT_FOUND", "No active LLM provider selected.")
        entry = self._entries[pid]
        api_key = self.vault.get(pid)
        return build_adapter(
            entry.kind,
            entry.model,
            base_url=entry.base_url,
            api_key=api_key,
            timeout_seconds=self.settings.llm.timeout_seconds,
            transport=self._transport,
        )

    async def test_provider(self, provider_id: str) -> ConnectivityResult:
        if provider_id not in self._entries:
            raise ProviderError("PROVIDER_NOT_FOUND", f"Provider '{provider_id}' not found.")
        entry = self._entries[provider_id]
        if entry.kind == "muse_relay":
            # No external endpoint to probe: verified means the backend has a
            # distinct Muse relay token configured. Muse still has to claim
            # each task; this does not claim Muse is online.
            configured = muse_relay_configured(self.settings.auth)
            result = ConnectivityResult(
                ok=configured,
                provider=entry.kind,
                model=entry.model,
                endpoint=entry.base_url,
                latency_ms=0,
                status="verified" if configured else "auth_failed",
                message=(
                    "Muse relay auth configured on backend. Muse must claim tasks via the relay endpoints."
                    if configured
                    else "Muse relay token not configured. Set RAAKA_AUTH__MUSE_RELAY_TOKEN "
                    "(distinct from the device bearer token, at least 16 characters)."
                ),
                auth_verified=configured,
                available_models=["muse"] if configured else [],
                capabilities=infer_model_capabilities(entry.kind, entry.model),
            )
            entry.last_tested_at = _utc_now()
            entry.updated_at = entry.last_tested_at
            entry.verified = result.ok
            entry.status = result.status
            entry.last_error = None if result.ok else result.message
            if result.capabilities is not None:
                entry.capabilities = result.capabilities.to_dict()
            self._save()
            return result
        adapter = self.get_adapter(provider_id)
        result = await adapter.test_connectivity()
        entry.last_tested_at = _utc_now()
        entry.updated_at = entry.last_tested_at
        if result.ok:
            entry.verified = True
            entry.status = "verified"
            entry.last_error = None
            if result.capabilities is not None:
                entry.capabilities = result.capabilities.to_dict()
        else:
            entry.verified = False
            entry.status = result.status
            entry.last_error = result.message
        self._save()
        return result

    def resolve_active_model(self) -> tuple[Any, dict[str, Any]]:
        """Return (PydanticAI Model, public provider metadata) for NOCA execution.

        Raises ProviderAuthError/ProviderError if unconfigured, unverified, or missing key.
        Never falls back silently to a different provider.
        """
        pid = self._active_provider_id
        if not pid or pid not in self._entries:
            raise ProviderError("PROVIDER_UNCONFIGURED", "No active LLM provider configured.")
        entry = self._entries[pid]
        if entry.kind == "muse_relay":
            raise ProviderError(
                "MUSE_RELAY_NOT_LLM",
                "Muse (relay) is not an LLM API model; tasks route through the Muse relay queue.",
            )
        desc = SUPPORTED_PROVIDERS[entry.kind]
        api_key = self.vault.get(pid)
        if desc.requires_api_key and not api_key:
            raise ProviderAuthError(
                f"Active provider '{entry.display_name}' has no API key configured.",
                status_code=401,
            )
        if not entry.verified:
            raise ProviderAuthError(
                f"Active provider '{entry.display_name}' is not verified yet (status: {entry.status}). Run connectivity test first.",
                status_code=401,
            )
        adapter = build_adapter(
            entry.kind,
            entry.model,
            base_url=entry.base_url,
            api_key=api_key,
            timeout_seconds=self.settings.llm.timeout_seconds,
            transport=self._transport,
        )
        return adapter.to_pydantic_ai_model(), entry.to_public_dict(is_active=True)
