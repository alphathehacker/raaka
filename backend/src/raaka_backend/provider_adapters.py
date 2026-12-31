# SPDX-License-Identifier: Apache-2.0
"""Concrete LLM provider adapters implementing Raaka's uniform LLMProvider contract.

Uses native API formats where appropriate:
- GeminiAdapter: native Google Gemini REST (`x-goog-api-key`, `:generateContent`,
  `:streamGenerateContent`), plus OpenAI-compatible bridge URL for Pydantic AI / NOCA.
- OllamaAdapter: native Ollama REST (`/api/tags`, `/api/show`, `/api/chat`), keyless by default.
- OpenAIAdapter / NvidiaNIMAdapter / CustomOpenAIAdapter: OpenAI-compatible REST
  (`/models`, `/chat/completions`, SSE streaming, tool calling, structured output).

All error strings are scrubbed against the active API key before surfacing.
"""

from __future__ import annotations

from collections.abc import AsyncIterator
import json
import time
from typing import Any

import httpx2
from openai import AsyncOpenAI
from pydantic_ai.models.openai import OpenAIChatModel
from pydantic_ai.providers.openai import OpenAIProvider

from .config import LLMProviderKind
from .credential_vault import scrub_secret
from .providers import (
    ConnectivityResult,
    LLMResponse,
    LLMToolCall,
    ModelCapabilities,
    ProviderAuthError,
    ProviderDescriptor,
    ProviderError,
    SUPPORTED_PROVIDERS,
    infer_model_capabilities,
)


def _normalize_openai_base_url(base_url: str) -> str:
    cleaned = base_url.rstrip("/")
    return cleaned


def _gemini_openai_compat_url(base_url: str) -> str:
    cleaned = base_url.rstrip("/")
    if cleaned.endswith("/openai"):
        return cleaned
    return f"{cleaned}/openai"


def _ollama_openai_compat_url(base_url: str) -> str:
    cleaned = base_url.rstrip("/")
    if cleaned.endswith("/v1"):
        return cleaned
    return f"{cleaned}/v1"


def _ollama_native_base_url(base_url: str) -> str:
    cleaned = base_url.rstrip("/")
    if cleaned.endswith("/v1"):
        return cleaned[:-3]
    return cleaned


class _BaseAdapter:
    """Shared HTTP lifecycle, secret scrubbing, and capability accessors."""

    def __init__(
        self,
        kind: LLMProviderKind,
        model: str,
        *,
        base_url: str = "",
        api_key: str | None = None,
        timeout_seconds: float = 30.0,
        transport: httpx2.AsyncBaseTransport | None = None,
        capability_overrides: dict[str, bool] | None = None,
    ):
        if kind not in SUPPORTED_PROVIDERS:
            raise ProviderError("UNKNOWN_PROVIDER", f"Unsupported provider kind: {kind}")
        self._descriptor = SUPPORTED_PROVIDERS[kind]
        self._model = model.strip()
        self._base_url = (base_url.strip() or self._descriptor.default_base_url).rstrip("/")
        self._api_key = api_key.strip() if api_key and api_key.strip() else None
        self._timeout = timeout_seconds
        self._transport = transport
        self._caps = infer_model_capabilities(kind, self._model, overrides=capability_overrides)

    @property
    def descriptor(self) -> ProviderDescriptor:
        return self._descriptor

    @property
    def model_name(self) -> str:
        return self._model

    @property
    def endpoint_url(self) -> str:
        return self._base_url

    def capabilities(self) -> ModelCapabilities:
        return self._caps

    def is_configured(self) -> bool:
        if not self._model or not self._base_url:
            return False
        if self._descriptor.requires_api_key and not self._api_key:
            return False
        return True

    def model_config(self) -> dict[str, Any]:
        return {
            "provider": self._descriptor.kind,
            "display_name": self._descriptor.display_name,
            "model": self._model,
            "base_url": self._base_url,
            "api_format": self._descriptor.api_format,
            "requires_api_key": self._descriptor.requires_api_key,
            "api_key_present": self._api_key is not None,
            "timeout_seconds": self._timeout,
            "capabilities": self._caps.to_dict(),
        }

    def _safe_error(self, text: str) -> str:
        return scrub_secret(text, self._api_key)[:280]

    def _client(self) -> httpx2.AsyncClient:
        return httpx2.AsyncClient(timeout=self._timeout, transport=self._transport)

    def _require_key_if_needed(self) -> None:
        if self._descriptor.requires_api_key and not self._api_key:
            raise ProviderAuthError(
                f"{self._descriptor.display_name} requires an API key.",
                status_code=401,
            )


class GeminiAdapter(_BaseAdapter):
    """Native Google Gemini REST adapter (`x-goog-api-key` + `v1beta/models/...`)."""

    def __init__(self, model: str, **kwargs: Any):
        super().__init__("gemini", model, **kwargs)
        # Strip /openai suffix if caller supplied the OpenAI-compat URL
        if self._base_url.endswith("/openai"):
            self._base_url = self._base_url[: -len("/openai")]

    def build_auth_headers(self) -> dict[str, str]:
        self._require_key_if_needed()
        return {"x-goog-api-key": self._api_key or "", "Content-Type": "application/json"}

    def _to_gemini_payload(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        response_schema: dict[str, Any] | None = None,
        temperature: float = 0.0,
    ) -> dict[str, Any]:
        system_parts: list[dict[str, str]] = []
        contents: list[dict[str, Any]] = []
        for msg in messages:
            role = msg.get("role", "user")
            text = str(msg.get("content", ""))
            if role == "system":
                system_parts.append({"text": text})
            else:
                g_role = "model" if role == "assistant" else "user"
                contents.append({"role": g_role, "parts": [{"text": text}]})

        body: dict[str, Any] = {"contents": contents, "generationConfig": {"temperature": temperature}}
        if system_parts:
            body["systemInstruction"] = {"parts": system_parts}
        if tools:
            declarations = [
                {
                    "name": t.get("name") or t.get("function", {}).get("name", ""),
                    "description": t.get("description") or t.get("function", {}).get("description", ""),
                    "parameters": t.get("parameters") or t.get("function", {}).get("parameters", {"type": "object"}),
                }
                for t in tools
            ]
            body["tools"] = [{"functionDeclarations": declarations}]
        if response_schema is not None:
            body["generationConfig"]["responseMimeType"] = "application/json"
            body["generationConfig"]["responseSchema"] = response_schema
        return body

    async def send_request(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        response_schema: dict[str, Any] | None = None,
        temperature: float = 0.0,
    ) -> LLMResponse:
        headers = self.build_auth_headers()
        url = f"{self._base_url}/models/{self._model}:generateContent"
        body = self._to_gemini_payload(
            messages, tools=tools, response_schema=response_schema, temperature=temperature
        )
        async with self._client() as client:
            resp = await client.post(url, headers=headers, json=body)
        if resp.status_code in {401, 403}:
            raise ProviderAuthError(
                f"Gemini authentication failed (HTTP {resp.status_code}).", status_code=resp.status_code
            )
        if resp.status_code >= 400:
            raise ProviderError(
                "PROVIDER_REQUEST_FAILED",
                self._safe_error(f"Gemini error HTTP {resp.status_code}: {resp.text}"),
                status_code=resp.status_code,
                retryable=resp.status_code in {429, 500, 502, 503, 504},
            )
        data = resp.json()
        candidates = data.get("candidates") or []
        parts = ((candidates[0].get("content") or {}).get("parts") or []) if candidates else []
        texts: list[str] = []
        calls: list[LLMToolCall] = []
        for idx, part in enumerate(parts):
            if "text" in part:
                texts.append(str(part["text"]))
            elif "functionCall" in part:
                fc = part["functionCall"]
                calls.append(
                    LLMToolCall(
                        id=fc.get("id") or f"call_{idx}",
                        name=str(fc.get("name", "")),
                        arguments=fc.get("args") if isinstance(fc.get("args"), dict) else {},
                    )
                )
        return LLMResponse(
            provider="gemini",
            model=self._model,
            text="".join(texts),
            tool_calls=calls,
            finish_reason=candidates[0].get("finishReason") if candidates else None,
            raw_usage=data.get("usageMetadata") or {},
        )

    async def stream_response(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        temperature: float = 0.0,
    ) -> AsyncIterator[str]:
        headers = self.build_auth_headers()
        url = f"{self._base_url}/models/{self._model}:streamGenerateContent?alt=sse"
        body = self._to_gemini_payload(messages, tools=tools, temperature=temperature)
        async with self._client() as client:
            async with client.stream("POST", url, headers=headers, json=body) as resp:
                if resp.status_code in {401, 403}:
                    raise ProviderAuthError(
                        f"Gemini authentication failed (HTTP {resp.status_code}).", status_code=resp.status_code
                    )
                if resp.status_code >= 400:
                    detail = await resp.aread()
                    raise ProviderError(
                        "PROVIDER_STREAM_FAILED",
                        self._safe_error(f"Gemini stream HTTP {resp.status_code}: {detail.decode('utf-8', 'ignore')}"),
                        status_code=resp.status_code,
                    )
                async for line in resp.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    chunk = line[5:].strip()
                    if not chunk or chunk == "[DONE]":
                        continue
                    try:
                        parsed = json.loads(chunk)
                    except ValueError:
                        continue
                    for cand in parsed.get("candidates") or []:
                        for part in (cand.get("content") or {}).get("parts") or []:
                            if "text" in part and part["text"]:
                                yield str(part["text"])

    async def test_connectivity(self) -> ConnectivityResult:
        started = time.monotonic()
        if not self._api_key:
            return ConnectivityResult(
                ok=False,
                provider="gemini",
                model=self._model,
                endpoint=self._base_url,
                latency_ms=0,
                status="auth_failed",
                message="Google Gemini requires an API key.",
                auth_verified=False,
            )
        url = f"{self._base_url}/models"
        try:
            async with self._client() as client:
                resp = await client.get(url, headers={"x-goog-api-key": self._api_key})
            latency_ms = int((time.monotonic() - started) * 1000)
        except Exception as exc:
            return ConnectivityResult(
                ok=False,
                provider="gemini",
                model=self._model,
                endpoint=self._base_url,
                latency_ms=int((time.monotonic() - started) * 1000),
                status="unreachable",
                message=self._safe_error(f"Could not reach Gemini endpoint: {exc}"),
            )
        if resp.status_code in {401, 403}:
            return ConnectivityResult(
                ok=False,
                provider="gemini",
                model=self._model,
                endpoint=self._base_url,
                latency_ms=latency_ms,
                status="auth_failed",
                message=f"Gemini rejected the API key (HTTP {resp.status_code}).",
            )
        if resp.status_code >= 400:
            return ConnectivityResult(
                ok=False,
                provider="gemini",
                model=self._model,
                endpoint=self._base_url,
                latency_ms=latency_ms,
                status="error",
                message=self._safe_error(f"Gemini returned HTTP {resp.status_code}."),
            )
        models = [
            str(item.get("name", "")).removeprefix("models/")
            for item in (resp.json().get("models") or [])
            if isinstance(item, dict) and item.get("name")
        ]
        if self._model and models and self._model not in models:
            return ConnectivityResult(
                ok=False,
                provider="gemini",
                model=self._model,
                endpoint=self._base_url,
                latency_ms=latency_ms,
                status="model_not_found",
                message=f"Authenticated, but model '{self._model}' was not returned by Gemini.",
                auth_verified=True,
                available_models=models[:50],
                capabilities=self._caps,
            )
        return ConnectivityResult(
            ok=True,
            provider="gemini",
            model=self._model,
            endpoint=self._base_url,
            latency_ms=latency_ms,
            status="verified",
            message="Gemini API key verified and endpoint reachable.",
            auth_verified=True,
            available_models=models[:50],
            capabilities=self._caps,
        )

    def to_pydantic_ai_model(self) -> OpenAIChatModel:
        self._require_key_if_needed()
        client = AsyncOpenAI(
            base_url=_gemini_openai_compat_url(self._base_url),
            api_key=self._api_key,
            timeout=self._timeout,
        )
        return OpenAIChatModel(self._model, provider=OpenAIProvider(openai_client=client))


class OpenAICompatibleAdapter(_BaseAdapter):
    """Adapter for OpenAI, NVIDIA NIM, and custom OpenAI-compatible endpoints."""

    def build_auth_headers(self) -> dict[str, str]:
        self._require_key_if_needed()
        headers = {"Content-Type": "application/json"}
        if self._api_key:
            headers["Authorization"] = f"Bearer {self._api_key}"
        return headers

    async def send_request(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        response_schema: dict[str, Any] | None = None,
        temperature: float = 0.0,
    ) -> LLMResponse:
        headers = self.build_auth_headers()
        url = f"{_normalize_openai_base_url(self._base_url)}/chat/completions"
        body: dict[str, Any] = {
            "model": self._model,
            "messages": messages,
            "temperature": temperature,
            "stream": False,
        }
        if tools:
            body["tools"] = [
                t if t.get("type") == "function" else {"type": "function", "function": t}
                for t in tools
            ]
        if response_schema is not None:
            body["response_format"] = {
                "type": "json_schema",
                "json_schema": {"name": "raaka_output", "schema": response_schema},
            }
        async with self._client() as client:
            resp = await client.post(url, headers=headers, json=body)
        if resp.status_code in {401, 403}:
            raise ProviderAuthError(
                f"{self._descriptor.display_name} authentication failed (HTTP {resp.status_code}).",
                status_code=resp.status_code,
            )
        if resp.status_code >= 400:
            raise ProviderError(
                "PROVIDER_REQUEST_FAILED",
                self._safe_error(f"{self._descriptor.display_name} error HTTP {resp.status_code}: {resp.text}"),
                status_code=resp.status_code,
                retryable=resp.status_code in {429, 500, 502, 503, 504},
            )
        data = resp.json()
        choice = (data.get("choices") or [{}])[0]
        message = choice.get("message") or {}
        calls: list[LLMToolCall] = []
        for idx, tc in enumerate(message.get("tool_calls") or []):
            fn = tc.get("function") or {}
            raw_args = fn.get("arguments", "{}")
            try:
                parsed_args = json.loads(raw_args) if isinstance(raw_args, str) else raw_args
            except ValueError:
                parsed_args = {}
            calls.append(
                LLMToolCall(
                    id=tc.get("id") or f"call_{idx}",
                    name=str(fn.get("name", "")),
                    arguments=parsed_args if isinstance(parsed_args, dict) else {},
                )
            )
        return LLMResponse(
            provider=self._descriptor.kind,
            model=self._model,
            text=str(message.get("content") or ""),
            tool_calls=calls,
            finish_reason=choice.get("finish_reason"),
            raw_usage=data.get("usage") or {},
        )

    async def stream_response(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        temperature: float = 0.0,
    ) -> AsyncIterator[str]:
        headers = self.build_auth_headers()
        url = f"{_normalize_openai_base_url(self._base_url)}/chat/completions"
        body: dict[str, Any] = {
            "model": self._model,
            "messages": messages,
            "temperature": temperature,
            "stream": True,
        }
        if tools:
            body["tools"] = [
                t if t.get("type") == "function" else {"type": "function", "function": t}
                for t in tools
            ]
        async with self._client() as client:
            async with client.stream("POST", url, headers=headers, json=body) as resp:
                if resp.status_code in {401, 403}:
                    raise ProviderAuthError(
                        f"{self._descriptor.display_name} authentication failed (HTTP {resp.status_code}).",
                        status_code=resp.status_code,
                    )
                if resp.status_code >= 400:
                    detail = await resp.aread()
                    raise ProviderError(
                        "PROVIDER_STREAM_FAILED",
                        self._safe_error(
                            f"{self._descriptor.display_name} stream HTTP {resp.status_code}: {detail.decode('utf-8', 'ignore')}"
                        ),
                        status_code=resp.status_code,
                    )
                async for line in resp.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    chunk = line[5:].strip()
                    if not chunk or chunk == "[DONE]":
                        break
                    try:
                        parsed = json.loads(chunk)
                    except ValueError:
                        continue
                    choices = parsed.get("choices") or []
                    if choices:
                        delta = (choices[0].get("delta") or {}).get("content")
                        if delta:
                            yield str(delta)

    async def test_connectivity(self) -> ConnectivityResult:
        started = time.monotonic()
        if self._descriptor.requires_api_key and not self._api_key:
            return ConnectivityResult(
                ok=False,
                provider=self._descriptor.kind,
                model=self._model,
                endpoint=self._base_url,
                latency_ms=0,
                status="auth_failed",
                message=f"{self._descriptor.display_name} requires an API key.",
                auth_verified=False,
            )
        headers: dict[str, str] = {}
        if self._api_key:
            headers["Authorization"] = f"Bearer {self._api_key}"
        url = f"{_normalize_openai_base_url(self._base_url)}/models"
        try:
            async with self._client() as client:
                resp = await client.get(url, headers=headers)
            latency_ms = int((time.monotonic() - started) * 1000)
        except Exception as exc:
            return ConnectivityResult(
                ok=False,
                provider=self._descriptor.kind,
                model=self._model,
                endpoint=self._base_url,
                latency_ms=int((time.monotonic() - started) * 1000),
                status="unreachable",
                message=self._safe_error(f"Could not reach {self._descriptor.display_name}: {exc}"),
            )
        if resp.status_code in {401, 403}:
            return ConnectivityResult(
                ok=False,
                provider=self._descriptor.kind,
                model=self._model,
                endpoint=self._base_url,
                latency_ms=latency_ms,
                status="auth_failed",
                message=f"{self._descriptor.display_name} rejected credentials (HTTP {resp.status_code}).",
            )
        if resp.status_code >= 400:
            return ConnectivityResult(
                ok=False,
                provider=self._descriptor.kind,
                model=self._model,
                endpoint=self._base_url,
                latency_ms=latency_ms,
                status="error",
                message=self._safe_error(f"{self._descriptor.display_name} returned HTTP {resp.status_code}."),
            )
        data = resp.json()
        models = [
            str(item.get("id", ""))
            for item in (data.get("data") or [])
            if isinstance(item, dict) and item.get("id")
        ]
        if self._model and models and self._model not in models and self._descriptor.kind == "openai":
            return ConnectivityResult(
                ok=False,
                provider=self._descriptor.kind,
                model=self._model,
                endpoint=self._base_url,
                latency_ms=latency_ms,
                status="model_not_found",
                message=f"Authenticated, but model '{self._model}' was not listed.",
                auth_verified=True,
                available_models=models[:50],
                capabilities=self._caps,
            )
        return ConnectivityResult(
            ok=True,
            provider=self._descriptor.kind,
            model=self._model,
            endpoint=self._base_url,
            latency_ms=latency_ms,
            status="verified",
            message=f"{self._descriptor.display_name} endpoint reachable and authenticated.",
            auth_verified=True,
            available_models=models[:50],
            capabilities=self._caps,
        )

    def to_pydantic_ai_model(self) -> OpenAIChatModel:
        self._require_key_if_needed()
        client = AsyncOpenAI(
            base_url=_normalize_openai_base_url(self._base_url),
            api_key=self._api_key or "not-required",
            timeout=self._timeout,
        )
        return OpenAIChatModel(self._model, provider=OpenAIProvider(openai_client=client))


class OllamaAdapter(_BaseAdapter):
    """Native local Ollama REST adapter (`/api/tags`, `/api/show`, `/api/chat`), no key required."""

    def __init__(self, model: str, **kwargs: Any):
        super().__init__("ollama", model, **kwargs)
        self._base_url = _ollama_native_base_url(self._base_url)

    def build_auth_headers(self) -> dict[str, str]:
        headers = {"Content-Type": "application/json"}
        if self._api_key:
            headers["Authorization"] = f"Bearer {self._api_key}"
        return headers

    async def send_request(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        response_schema: dict[str, Any] | None = None,
        temperature: float = 0.0,
    ) -> LLMResponse:
        url = f"{self._base_url}/api/chat"
        body: dict[str, Any] = {
            "model": self._model,
            "messages": messages,
            "stream": False,
            "options": {"temperature": temperature},
        }
        if tools:
            body["tools"] = [
                t if t.get("type") == "function" else {"type": "function", "function": t}
                for t in tools
            ]
        if response_schema is not None:
            body["format"] = response_schema
        async with self._client() as client:
            resp = await client.post(url, headers=self.build_auth_headers(), json=body)
        if resp.status_code in {401, 403}:
            raise ProviderAuthError(
                f"Ollama authentication failed (HTTP {resp.status_code}).", status_code=resp.status_code
            )
        if resp.status_code >= 400:
            raise ProviderError(
                "PROVIDER_REQUEST_FAILED",
                self._safe_error(f"Ollama error HTTP {resp.status_code}: {resp.text}"),
                status_code=resp.status_code,
            )
        data = resp.json()
        message = data.get("message") or {}
        calls: list[LLMToolCall] = []
        for idx, tc in enumerate(message.get("tool_calls") or []):
            fn = tc.get("function") or {}
            args = fn.get("arguments")
            calls.append(
                LLMToolCall(
                    id=tc.get("id") or f"call_{idx}",
                    name=str(fn.get("name", "")),
                    arguments=args if isinstance(args, dict) else {},
                )
            )
        return LLMResponse(
            provider="ollama",
            model=self._model,
            text=str(message.get("content") or ""),
            tool_calls=calls,
            finish_reason=data.get("done_reason"),
            raw_usage={
                "prompt_eval_count": data.get("prompt_eval_count"),
                "eval_count": data.get("eval_count"),
            },
        )

    async def stream_response(
        self,
        messages: list[dict[str, Any]],
        *,
        tools: list[dict[str, Any]] | None = None,
        temperature: float = 0.0,
    ) -> AsyncIterator[str]:
        url = f"{self._base_url}/api/chat"
        body: dict[str, Any] = {
            "model": self._model,
            "messages": messages,
            "stream": True,
            "options": {"temperature": temperature},
        }
        if tools:
            body["tools"] = [
                t if t.get("type") == "function" else {"type": "function", "function": t}
                for t in tools
            ]
        async with self._client() as client:
            async with client.stream("POST", url, headers=self.build_auth_headers(), json=body) as resp:
                if resp.status_code >= 400:
                    detail = await resp.aread()
                    raise ProviderError(
                        "PROVIDER_STREAM_FAILED",
                        self._safe_error(f"Ollama stream HTTP {resp.status_code}: {detail.decode('utf-8', 'ignore')}"),
                        status_code=resp.status_code,
                    )
                async for line in resp.aiter_lines():
                    if not line.strip():
                        continue
                    try:
                        parsed = json.loads(line)
                    except ValueError:
                        continue
                    content = (parsed.get("message") or {}).get("content")
                    if content:
                        yield str(content)

    async def test_connectivity(self) -> ConnectivityResult:
        started = time.monotonic()
        url = f"{self._base_url}/api/tags"
        try:
            async with self._client() as client:
                resp = await client.get(url, headers=self.build_auth_headers())
                latency_ms = int((time.monotonic() - started) * 1000)
                if resp.status_code in {401, 403}:
                    return ConnectivityResult(
                        ok=False,
                        provider="ollama",
                        model=self._model,
                        endpoint=self._base_url,
                        latency_ms=latency_ms,
                        status="auth_failed",
                        message=f"Ollama endpoint rejected credentials (HTTP {resp.status_code}).",
                    )
                if resp.status_code >= 400:
                    return ConnectivityResult(
                        ok=False,
                        provider="ollama",
                        model=self._model,
                        endpoint=self._base_url,
                        latency_ms=latency_ms,
                        status="error",
                        message=self._safe_error(f"Ollama returned HTTP {resp.status_code}."),
                    )
                models = [
                    str(item.get("name", ""))
                    for item in (resp.json().get("models") or [])
                    if isinstance(item, dict) and item.get("name")
                ]
                if self._model and models and self._model not in models and f"{self._model}:latest" not in models:
                    return ConnectivityResult(
                        ok=False,
                        provider="ollama",
                        model=self._model,
                        endpoint=self._base_url,
                        latency_ms=latency_ms,
                        status="model_not_found",
                        message=f"Ollama reachable, but model '{self._model}' is not pulled locally.",
                        auth_verified=True,
                        available_models=models[:50],
                        capabilities=self._caps,
                    )
                # Inspect native Ollama capabilities if /api/show responds.
                try:
                    show_resp = await client.post(
                        f"{self._base_url}/api/show",
                        headers=self.build_auth_headers(),
                        json={"name": self._model},
                    )
                    if show_resp.status_code == 200:
                        cap_list = [str(c).lower() for c in (show_resp.json().get("capabilities") or [])]
                        if cap_list:
                            self._caps = ModelCapabilities(
                                image_input=("vision" in cap_list) or self._caps.image_input,
                                tool_calling="tools" in cap_list,
                                structured_output=True,
                                streaming=True,
                            )
                except Exception:
                    pass
        except Exception as exc:
            return ConnectivityResult(
                ok=False,
                provider="ollama",
                model=self._model,
                endpoint=self._base_url,
                latency_ms=int((time.monotonic() - started) * 1000),
                status="unreachable",
                message=self._safe_error(f"Could not reach local Ollama server: {exc}"),
            )
        return ConnectivityResult(
            ok=True,
            provider="ollama",
            model=self._model,
            endpoint=self._base_url,
            latency_ms=latency_ms,
            status="verified",
            message="Local Ollama server reachable and model available.",
            auth_verified=True,
            available_models=models[:50],
            capabilities=self._caps,
        )

    def to_pydantic_ai_model(self) -> OpenAIChatModel:
        client = AsyncOpenAI(
            base_url=_ollama_openai_compat_url(self._base_url),
            api_key=self._api_key or "ollama",
            timeout=self._timeout,
        )
        return OpenAIChatModel(self._model, provider=OpenAIProvider(openai_client=client))


def build_adapter(
    kind: LLMProviderKind,
    model: str,
    *,
    base_url: str = "",
    api_key: str | None = None,
    timeout_seconds: float = 30.0,
    transport: httpx2.AsyncBaseTransport | None = None,
    capability_overrides: dict[str, bool] | None = None,
) -> _BaseAdapter:
    """Factory returning the appropriate native or OpenAI-compatible provider adapter."""
    if kind == "gemini":
        return GeminiAdapter(
            model,
            base_url=base_url,
            api_key=api_key,
            timeout_seconds=timeout_seconds,
            transport=transport,
            capability_overrides=capability_overrides,
        )
    if kind == "ollama":
        return OllamaAdapter(
            model,
            base_url=base_url,
            api_key=api_key,
            timeout_seconds=timeout_seconds,
            transport=transport,
            capability_overrides=capability_overrides,
        )
    if kind in {"openai", "nvidia_nim", "custom_openai"}:
        return OpenAICompatibleAdapter(
            kind,
            model,
            base_url=base_url,
            api_key=api_key,
            timeout_seconds=timeout_seconds,
            transport=transport,
            capability_overrides=capability_overrides,
        )
    if kind == "muse_relay":
        raise ProviderError(
            "MUSE_RELAY_NOT_LLM",
            "Muse (relay) has no LLM adapter; tasks route through the Muse relay queue.",
        )
    raise ProviderError("UNKNOWN_PROVIDER", f"Unsupported provider kind: {kind}")
