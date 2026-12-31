# Raaka Multi-LLM Provider Manager Architecture

Raaka is **provider-independent**. **Google Gemini** is the initial default selected provider
(marked `unconfigured` / `verified: false` until credentials are validated), and users can add,
test, switch, replace, or revoke providers directly from **Android Settings → AI Providers**
without reinstalling the app or restarting the backend.

## Supported Providers

| `kind` | Display Name | API Format | Default Endpoint | Default Model | API Key Required? |
| --- | --- | --- | --- | --- | --- |
| `gemini` *(default)* | Google Gemini | Native Gemini REST (`x-goog-api-key`, `:generateContent`, `:streamGenerateContent`) + `/v1beta/openai` bridge for NOCA/Pydantic AI | `https://generativelanguage.googleapis.com/v1beta` | `gemini-2.5-flash` | Yes |
| `openai` | OpenAI | OpenAI-compatible (`/models`, `/chat/completions`) | `https://api.openai.com/v1` | `gpt-4o-mini` | Yes |
| `nvidia_nim` | NVIDIA NIM | OpenAI-compatible (`/models`, `/chat/completions`) | `https://integrate.api.nvidia.com/v1` | `meta/llama-3.3-70b-instruct` | Yes |
| `ollama` | Ollama (Local) | Native Ollama REST (`/api/tags`, `/api/show`, `/api/chat`) + `/v1` bridge for NOCA/Pydantic AI | `http://127.0.0.1:11434` | `llama3.2` | No |
| `custom_openai` | Custom OpenAI-Compatible | OpenAI-compatible (`/models`, `/chat/completions`) | *(user supplied)* | *(user supplied)* | Optional |

## Architecture Separation

- **Android app** (`ProviderCredentialStore`, `ProviderApiClient`, `AiProvidersScreen`): manages
  provider entries, model names, custom endpoints, testing, switching, and credential replacement/revocation.
- **Backend** (`EncryptedCredentialVault`, `providers.py`, `provider_adapters.py`, `provider_manager.py`):
  stores encrypted credentials, runs native/compatible connectivity checks, tracks model capabilities,
  and executes models on behalf of the NOCA `Orchestrator`.
- **NOCA runtime** (`AgentBridge`): calls `ProviderManager.resolve_active_model()` dynamically per task.
  Android automation (`AndroidController`, 14 actions) has zero dependency on the selected LLM provider.

## Uniform Provider Adapter Contract

Every adapter implements `LLMProvider` (`backend/src/raaka_backend/providers.py`):

- `build_auth_headers()` — provider-specific auth (`x-goog-api-key`, Bearer token, or keyless Ollama)
- `model_config()` — safe non-secret configuration snapshot
- `capabilities()` — `image_input`, `tool_calling`, `structured_output`, `streaming`
- `send_request()` — non-streaming completion + tool calling + structured JSON schema output
- `stream_response()` — SSE / NDJSON token streaming
- `test_connectivity()` — real endpoint & auth check returning `ConnectivityResult`
- `to_pydantic_ai_model()` — returns the Pydantic AI `Model` consumed by NOCA

## Capability Registry

`infer_model_capabilities(kind, model)` tracks per-model capabilities (`image_input`,
`tool_calling`, `structured_output`, `streaming`). For local Ollama models, `test_connectivity()`
also queries `/api/show` and updates `capabilities` dynamically when reported by the daemon.

## Credential Security Guarantees

1. **Android at rest:** `ProviderCredentialStore` uses Android Keystore `MasterKey` (`AES256_GCM`)
   with `EncryptedSharedPreferences` (`AES256_SIV` keys / `AES256_GCM` values).
2. **In transit:** `ProviderApiClient` refuses to send API keys over plaintext `http://` to
   non-loopback hosts. Production backend requires TLS (`wss://` / `https://`) + Bearer auth.
3. **Backend at rest:** `EncryptedCredentialVault` encrypts credentials with `cryptography.fernet.Fernet`
   in `<state_dir>/provider_credentials.json.enc` (`0600`), keyed by `RAAKA_MASTER_KEY` or an
   auto-generated `0600` `<state_dir>/.master.key`. API keys are not stored in `providers_registry.json`
   or TOML config files.
4. **Never echoed or leaked:** Raw API keys are cleared from Compose input state immediately on save,
   never returned by REST endpoints (only `api_key_masked`, e.g., `AIza****7890`), never included in
   WebSocket action messages, never logged, and scrubbed from upstream error strings (`scrub_secret()`).
5. **Validate before configured:** Changing credentials, model, or endpoint resets `verified = false`
   until `test_connectivity()` succeeds.
6. **Zero silent fallback:** If the active provider fails auth (HTTP 401/403 or missing key),
   `ProviderManager.resolve_active_model()` raises `ProviderAuthError` and `AgentBridge` returns
   `UNAUTHORIZED` — it never switches silently to another provider.

## REST API Endpoints (Bearer Auth Required)

- `GET /api/v1/providers` — catalog, active provider, and masked saved entries
- `POST /api/v1/providers` — add/update provider (optional `validate_now: true`)
- `PUT /api/v1/providers/{provider_id}` — replace config or API key
- `DELETE /api/v1/providers/{provider_id}` — revoke and permanently wipe encrypted credential
- `POST /api/v1/providers/{provider_id}/test` — validate auth/connectivity & persist status
- `POST /api/v1/providers/{provider_id}/activate` — switch active provider without restart

## Live Verification Status

All automated tests currently use offline mocks (`httpx2.MockTransport` and Pydantic AI `FunctionModel`).
**No real API calls have been executed against Gemini, OpenAI, NVIDIA NIM, Ollama, or custom endpoints yet.**
Real provider integration should only be marked verified after running `POST /api/v1/providers/{id}/test`
and a live task against your real API key or local Ollama server.
