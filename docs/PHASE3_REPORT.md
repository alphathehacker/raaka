# Raaka✨ — Phase 3 Completion Report (NVIDIA NOCA `android_use` Integration)

## 1. Summary of Completed Work

Phase 3 integrated NVIDIA's open-source NOCA Python agent runtime (`NVIDIA/NOCA`, commit `3e901c0`, Apache-2.0) into Raaka through an isolated, Android-only `android_use` profile while preserving upstream desktop profiles (`computer_use`, `browser_use`, `terminal_use`) and keeping the LLM provider fully configurable and unhardcoded.

- **Vendored NOCA Runtime:** Copied `agent/src/noca_agent/` (39 Python modules) into `backend/src/noca_agent/` along with `LICENSE`, `NOTICE`, and `THIRD_PARTY_NOTICES.md` under `backend/licenses/noca/`. Upstream `NVIDIA/NOCA` clone remains untouched (`git status --short` empty at `3e901c0`).
- **Surgical `android_use` Extensions:** Added `android_use` to `config.py`, `clients.py`, `profiles.py`, `skill_library.py`, `executor.py`, `orchestrator.py`, and `planner.py` without removing or altering desktop functionality.
- **Raaka ↔ NOCA Bridge:** Implemented `NOCAAndroidClient` (`noca_android_tools.py`, 13 tools + `wait` from `profiles.py` = 14 total) and `AgentBridge` (`agent_bridge.py`, owning SQLite `Store`, `Orchestrator`, approval routing, resume, cooperative cancellation, and WebSocket event emission).
- **REST & WebSocket Endpoints:** Wired `POST /api/v1/tasks`, `GET /api/v1/tasks`, `GET /api/v1/tasks/{task_id}`, `GET /api/v1/tasks/{task_id}/events`, `POST /api/v1/tasks/{task_id}/respond`, `POST /api/v1/tasks/{task_id}/stop`, and WebSocket handlers for `task.start`, `task.approval_response`, and `task.cancel` in `server.py`.
- **Shared Protocol (`v1.0`, backward-compatible):** Added `task.start`, `task.status`, `task.plan`, `task.approval_request`, `task.approval_response`, and `task.result` to both Python (`protocol.py`) and Kotlin (`ProtocolModels.kt`) plus 2 new shared fixtures (`task_start.json`, `approval_request.json`; **10** total).
- **Android UI Wiring:** Added `ApprovalDialog.kt` and updated `BackendWebSocketClient.kt`, `MainScreen.kt`, and `MainActivity.kt` to submit commands, stop active tasks, display live plan/status/result updates, and prompt for explicit on-device approval.
- **No Phase 4+ Premature Work:** Voice (`SpeechRecognizer` / `TextToSpeech` / `RECORD_AUDIO`) was **not** implemented yet.

## 2. Real Bugs Caught & Fixed During Phase 3 Verification

1. **`TaskPlanPayload` dict-vs-list mismatch (`agent_bridge.py`):** NOCA's `Store` returns `plan` as `{"steps": [...], "requirements": [...]}` rather than a raw list. Unwrapped `raw_plan.get("steps", [])` before emitting `task.plan`.
2. **Missing `execution_context` on `respond_and_resume()` (`agent_bridge.py`):** Resuming a paused task omitted `execution_context`, tripping NOCA's checkpoint integrity check (`StoreError: configuration_changed`). Added `_task_languages` and `_build_execution_context()` so initial runs and resumes pass identical context.
3. **Spurious approval prompts for NOCA internal helpers (`agent_bridge.py`):** NOCA invokes `approval_required` on built-in read-only helpers (`inspect_image`, `step_details`, `recall_context`). Added an explicit read-only allowlist while keeping unknown tools fail-closed (`True`).
4. **Approved sensitive actions still blocked by backend pre-check (`android_controller.py` + `noca_android_tools.py`):** After NOCA paused and received explicit user `decision="approve"`, `AndroidControllerFoundation.execute()` still rejected the resumed tool call with `CONFIRMATION_REQUIRED`. Added `user_approved: bool = False`, forwarded Pydantic AI's verified `ctx.tool_call_approved` on mutating tools, kept `decision.blocked` (passwords/OTP/CVV) strictly unbypassable, and kept `requires_confirmation=True` on the wire payload so Android's `LocalSafetyGuard` stays enforced.
5. **Test schema fixes (`test_noca_integration.py`):** Updated mock `StepOutput.facts` from `dict` to `list[str]`, had the mock assessor answer every supplied `requirement_id` (`r1`, `r2`), and checked `t["task_id"]` (matching `Store.list_tasks()`).

## 3. Exact Files Created & Modified

### Created
- `backend/src/noca_agent/` (39 copied upstream files, Apache-2.0, with surgical `android_use` additions in 7 files)
- `backend/licenses/noca/LICENSE`, `NOTICE`, `THIRD_PARTY_NOTICES.md`
- `backend/src/raaka_backend/noca_android_tools.py`
- `backend/src/raaka_backend/agent_bridge.py`
- `backend/tests/test_noca_integration.py`
- `shared/protocol_fixtures/task_start.json`
- `shared/protocol_fixtures/approval_request.json`
- `android/app/src/main/java/com/raaka/agent/ui/ApprovalDialog.kt`
- `docs/PHASE3_REPORT.md`

### Modified
- `backend/pyproject.toml` (version `0.2.0`, NOCA runtime dependencies)
- `backend/src/noca_agent/{config,clients,profiles,skill_library,executor,orchestrator,planner}.py`
- `backend/src/raaka_backend/{android_controller,protocol,server}.py`
- `backend/tests/{test_protocol,test_app_startup}.py`
- `android/app/src/main/java/com/raaka/agent/data/ProtocolModels.kt`
- `android/app/src/main/java/com/raaka/agent/network/BackendWebSocketClient.kt`
- `android/app/src/main/java/com/raaka/agent/ui/MainScreen.kt`
- `android/app/src/main/java/com/raaka/agent/MainActivity.kt`
- `android/app/src/test/java/com/raaka/agent/ProtocolModelsTest.kt`
- `docs/{PROTOCOL,TESTING,KNOWN_LIMITATIONS,SETUP}.md`

## 4. Verification & Build Results

- **Backend tests (`pytest -v`):** **`52 passed in 8.73s`** (0 failed).
  - Covers end-to-end Wi-Fi observe–plan–act–verify with SQLite persistence (`tasks.sqlite3`), `STATE_STALE` → `ModelRetry`, unconfigured LLM rejection (`NOT_IMPLEMENTED`), approval policy helpers & fail-closed behavior, sensitive-action pause → `task.approval_request` → `respond_and_resume(decision="approve")` → `tap_element` (`requires_confirmation: true`) → `succeeded`, cooperative `stop_task()` cancellation, and 8 Multi-LLM Provider Manager tests (encrypted vault, masking/scrubbing, capabilities, native Gemini, keyless Ollama, no silent fallback, REST CRUD/auth/redaction).
- **Backend config check (`raaka-backend --config raaka.toml.example --check-config`):** Exit `0` (`ok: true`).
- **Android unit tests & debug APK (`gradle --no-daemon --offline ... testDebugUnitTest assembleDebug`):** **`BUILD SUCCESSFUL in 50s`**, **`23/23` JUnit tests passed** (`AndroidControllerTest`: 9, `UiTreeBuilderTest`: 5, `AppCatalogMatcherTest`: 2, `ProtocolModelsTest`: 3 across all 10 shared fixtures, `ProviderModelsTest`: 4).
- **APK output:** `/home/antigravity/raaka/android/app/build/outputs/apk/debug/app-debug.apk` (`11M`).
- **Upstream NOCA cleanliness:** `git status --short` empty, HEAD at `3e901c0`.

## 5. Multi-LLM Provider Manager Addendum

See `docs/MULTI_LLM_PROVIDERS.md` for full architecture details.
- **Supported providers:** Google Gemini *(initial default, unconfigured until validated)*, OpenAI, NVIDIA NIM, Ollama (local, keyless by default), and Custom OpenAI-compatible endpoints.
- **New backend files:** `credential_vault.py`, `provider_adapters.py`, `provider_manager.py`, `tests/test_provider_manager.py`.
- **New Android files:** `ProviderModels.kt`, `ProviderCredentialStore.kt`, `ProviderApiClient.kt`, `AiProvidersScreen.kt`, `ProviderModelsTest.kt`.
- **Security:** Fernet AES encrypted vault (`0600`) on backend, Android Keystore `EncryptedSharedPreferences` (`AES256_GCM`) on device, TLS enforced for non-loopback key transport, masked credentials only after saving, validate-before-configured, and zero silent fallback on auth failure.

## 6. Known Limitations & Pending Decisions

- **No live provider API calls executed yet:** All adapter tests used `httpx2.MockTransport` and `FunctionModel`. Do not treat any provider as live-verified until tested with real credentials or a local Ollama server.
- **No physical Android device attached** in this cloud VM (`adb devices -l` empty).
- **AGP 8.5.2 warning** when targeting `compileSdk = 35` (non-blocking).
- **Deferred to Phase 4:** Push-to-talk English & Telugu voice (`SpeechRecognizer` + `TextToSpeech`).
- **Deferred to Phase 5:** Curated Android `SKILL.md` playbooks, persistent Android history UI, live `ApprovalDialog` per-action ID UX tightening.
