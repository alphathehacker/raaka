# SPDX-License-Identifier: Apache-2.0
"""Provider-independent LLM catalog, capability registry, and adapter contract.

Supports:
1. Google Gemini (initial default selected provider)
2. OpenAI
3. NVIDIA NIM
4. Ollama (local endpoint, normally without API key)
5. Custom OpenAI-compatible endpoints
6. Muse relay (queue to the user's Muse agent; no LLM API key)
"""

from __future__ import annotations

from collections.abc import AsyncIterator
from dataclasses import asdict, dataclass, field
from typing import Any, Literal, Protocol, runtime_checkable

from .config import LLMProviderKind, LLMSettings

DEFAULT_PROVIDER_KIND: LLMProviderKind = "gemini"
APIFormat = Literal["gemini_native", "openai_compat", "ollama_native", "muse_relay"]


class ProviderError(RuntimeError):
    """Base error for provider operations (safe to surface without secrets)."""

    def __init__(self, code: str, message: str, *, status_code: int | None = None, retryable: bool = False):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status_code = status_code
        self.retryable = retryable


class ProviderAuthError(ProviderError):
    """Raised on missing, invalid, or rejected credentials (never silently falls back)."""

    def __init__(self, message: str, *, status_code: int | None = 401):
        super().__init__("PROVIDER_AUTH_FAILED", message, status_code=status_code, retryable=False)


class ProviderCapabilityError(ProviderError):
    """Raised when a requested capability is unsupported by the selected model."""

    def __init__(self, message: str):
        super().__init__("CAPABILITY_UNSUPPORTED", message, retryable=False)


@dataclass(frozen=True)
class ModelCapabilities:
    image_input: bool
    tool_calling: bool
    structured_output: bool
    streaming: bool

    def to_dict(self) -> dict[str, bool]:
        return asdict(self)


@dataclass(frozen=True)
class ProviderDescriptor:
    kind: LLMProviderKind
    display_name: str
    default_base_url: str
    default_model: str
    api_format: APIFormat
    supports_openai_compat: bool
    supports_custom_endpoint: bool
    requires_api_key: bool
    suggested_models: tuple[str, ...]
    default_capabilities: ModelCapabilities

    def to_catalog_dict(self) -> dict[str, Any]:
        return {
            "kind": self.kind,
            "display_name": self.display_name,
            "default_base_url": self.default_base_url,
            "default_model": self.default_model,
            "api_format": self.api_format,
            "supports_custom_endpoint": self.supports_custom_endpoint,
            "requires_api_key": self.requires_api_key,
            "is_default": self.kind == DEFAULT_PROVIDER_KIND,
            "suggested_models": list(self.suggested_models),
            "default_capabilities": self.default_capabilities.to_dict(),
        }


SUPPORTED_PROVIDERS: dict[LLMProviderKind, ProviderDescriptor] = {
    "gemini": ProviderDescriptor(
        kind="gemini",
        display_name="Google Gemini",
        default_base_url="https://generativelanguage.googleapis.com/v1beta",
        default_model="gemini-2.5-flash",
        api_format="gemini_native",
        supports_openai_compat=True,
        supports_custom_endpoint=True,
        requires_api_key=True,
        suggested_models=("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash"),
        default_capabilities=ModelCapabilities(
            image_input=True,
            tool_calling=True,
            structured_output=True,
            streaming=True,
        ),
    ),
    "openai": ProviderDescriptor(
        kind="openai",
        display_name="OpenAI",
        default_base_url="https://api.openai.com/v1",
        default_model="gpt-4o-mini",
        api_format="openai_compat",
        supports_openai_compat=True,
        supports_custom_endpoint=True,
        requires_api_key=True,
        suggested_models=("gpt-4o-mini", "gpt-4o", "gpt-4.1-mini"),
        default_capabilities=ModelCapabilities(
            image_input=True,
            tool_calling=True,
            structured_output=True,
            streaming=True,
        ),
    ),
    "nvidia_nim": ProviderDescriptor(
        kind="nvidia_nim",
        display_name="NVIDIA NIM",
        default_base_url="https://integrate.api.nvidia.com/v1",
        default_model="meta/llama-3.3-70b-instruct",
        api_format="openai_compat",
        supports_openai_compat=True,
        supports_custom_endpoint=True,
        requires_api_key=True,
        suggested_models=(
            "meta/llama-3.3-70b-instruct",
            "nvidia/llama-3.1-nemotron-ultra-253b-v1",
            "meta/llama-3.2-90b-vision-instruct",
        ),
        default_capabilities=ModelCapabilities(
            image_input=False,
            tool_calling=True,
            structured_output=True,
            streaming=True,
        ),
    ),
    "ollama": ProviderDescriptor(
        kind="ollama",
        display_name="Ollama (Local)",
        default_base_url="http://127.0.0.1:11434",
        default_model="llama3.2",
        api_format="ollama_native",
        supports_openai_compat=True,
        supports_custom_endpoint=True,
        requires_api_key=False,
        suggested_models=("llama3.2", "qwen2.5:7b", "llava:latest"),
        default_capabilities=ModelCapabilities(
            image_input=False,
            tool_calling=True,
            structured_output=True,
            streaming=True,
        ),
    ),
    "muse_relay": ProviderDescriptor(
        kind="muse_relay",
        display_name="Muse (relay)",
        default_base_url="http://127.0.0.1:8443",
        default_model="muse",
        api_format="muse_relay",
        supports_openai_compat=False,
        supports_custom_endpoint=True,
        requires_api_key=False,
        suggested_models=("muse",),
        default_capabilities=ModelCapabilities(
            image_input=True,
            tool_calling=True,
            structured_output=True,
            streaming=False,
        ),
    ),
    "custom_openai": ProviderDescriptor(
        kind="custom_openai",
        display_name="Custom OpenAI-Compatible",
        default_base_url="",
        default_model="",
        api_format="openai_compat",
        supports_openai_compat=True,
        supports_custom_endpoint=True,
        requires_api_key=False,
        suggested_models=(),
        default_capabilities=ModelCapabilities(
            image_input=False,
            tool_calling=True,
            structured_output=False,
            streaming=True,
        ),
    ),
}


def infer_model_capabilities(
    kind: LLMProviderKind,
    model: str,
    *,
    overrides: dict[str, bool] | None = None,
) -> ModelCapabilities:
    """Resolve known model capabilities conservatively from provider + model ID."""
    if kind not in SUPPORTED_PROVIDERS:
        return ModelCapabilities(
            image_input=False, tool_calling=False, structured_output=False, streaming=False
        )
    base = SUPPORTED_PROVIDERS[kind].default_capabilities
    name = model.strip().lower()
    image_input = base.image_input
    tool_calling = base.tool_calling
    structured_output = base.structured_output
    streaming = base.streaming

    if kind == "nvidia_nim":
        if any(token in name for token in ("vision", "-vl", "vlm", "neva", "vila", "cosmos")):
            image_input = True
        if "embed" in name or "rerank" in name:
            tool_calling = False
            structured_output = False
            streaming = False
    elif kind == "ollama":
        if any(token in name for token in ("llava", "vision", "gemma3", "minicpm-v", "qwen2.5vl", "qwen2-vl")):
            image_input = True
        if any(token in name for token in ("phi2", "tinyllama", "orca-mini")):
            tool_calling = False
    elif kind == "openai":
        if any(token in name for token in ("o1-mini", "gpt-3.5-turbo")):
            image_input = False
        if name.startswith("gpt-4o") or name.startswith("gpt-4.1") or name.startswith("gpt-5"):
            image_input = True
            tool_calling = True
            structured_output = True
    elif kind == "custom_openai":
        if any(token in name for token in ("vision", "-vl", "gpt-4o", "gemini", "claude")):
            image_input = True

    if overrides:
        image_input = bool(overrides.get("image_input", image_input))
        tool_calling = bool(overrides.get("tool_calling", tool_calling))
        structured_output = bool(overrides.get("structured_output", structured_output))
        streaming = bool(overrides.get("streaming", streaming))

    return ModelCapabilities(
        image_input=image_input,
        tool_calling=tool_calling,
        structured_output=structured_output,
        streaming=streaming,
    )


@dataclass
class LLMToolCall:
    id: str
    name: str
    arguments: dict[str, Any]


@dataclass
class LLMResponse:
    provider: LLMProviderKind
    model: str
    text: str
    tool_calls: list[LLMToolCall] = field(default_factory=list)
    finish_reason: str | None = None
    raw_usage: dict[str, Any] = field(default_factory=dict)


@dataclass
class ConnectivityResult:
    ok: bool
    provider: LLMProviderKind
    model: str
    endpoint: str
    latency_ms: int
    status: Literal["verified", "auth_failed", "unreachable", "model_not_found", "error"]
    message: str
    auth_verified: bool = False
    available_models: list[str] = field(default_factory=list)
    capabilities: ModelCapabilities | None = None

    def to_dict(self) -> dict[str, Any]:
        data: dict[str, Any] = {
            "ok": self.ok,
            "provider": self.provider,
            "model": self.model,
            "endpoint": self.endpoint,
            "latency_ms": self.latency_ms,
            "status": self.status,
            "message": self.message,
            "auth_verified": self.auth_verified,
            "available_models": self.available_models[:50],
        }
        if self.capabilities is not None:
            data["capabilities"] = self.capabilities.to_dict()
        return data


@runtime_checkable
class LLMProvider(Protocol):
    """Consistent contract implemented by all Raaka LLM provider adapters."""

    @property
    def descriptor(self) -> ProviderDescriptor: ...

    @property
    def model_name(self) -> str: ...

    @property
    def endpoint_url(self) -> str: ...

    def capabilities(self) -> ModelCapabilities: ...

    def is_configured(self) -> bool: ...

    def build_auth_headers(self) -> dict[str, str]: ...

    def model_config(self) -> dict[str, Any]: ...

    async def send_request(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        response_schema: dict[str, Any] | None = None,
        temperature: float = 0.0,
    ) -> LLMResponse: ...

    def stream_response(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        temperature: float = 0.0,
    ) -> AsyncIterator[str]: ...

    async def test_connectivity(self) -> ConnectivityResult: ...

    def to_pydantic_ai_model(self) -> Any: ...


def describe_llm_configuration(settings: LLMSettings) -> dict[str, object]:
    """Return safe, non-secret status of the current LLM provider configuration."""
    if settings.provider == "unconfigured":
        return {
            "configured": False,
            "provider": "unconfigured",
            "default_provider": DEFAULT_PROVIDER_KIND,
            "model": None,
            "base_url": None,
            "api_key_present": False,
            "available_providers": sorted(SUPPORTED_PROVIDERS.keys()),
        }
    descriptor = SUPPORTED_PROVIDERS[settings.provider]
    base_url = settings.base_url or descriptor.default_base_url
    api_key_present = settings.api_key is not None
    configured = bool(
        settings.model.strip() and base_url and (api_key_present or not descriptor.requires_api_key)
    )
    caps = infer_model_capabilities(settings.provider, settings.model)
    return {
        "configured": configured,
        "provider": settings.provider,
        "display_name": descriptor.display_name,
        "model": settings.model,
        "base_url": base_url,
        "api_key_present": api_key_present,
        "requires_api_key": descriptor.requires_api_key,
        "api_format": descriptor.api_format,
        "capabilities": caps.to_dict(),
    }
