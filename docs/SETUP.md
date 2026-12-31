# Raaka Setup Guide (Phase 3)

## Current Implementation Status

- **Completed (Phases 1–3):**
  - FastAPI + WSS backend (`v0.2.0`) with provider-independent LLM settings and shared protocol `v1.0` (10 shared JSON fixtures).
  - Native Kotlin Android controller (14 structured actions, `AccessibilityService`, `MediaProjection`, `StateTracker`, hardened `LocalSafetyGuard`).
  - Adapted NVIDIA NOCA runtime (`noca_agent`, Apache-2.0) integrated via `android_use` profile, `NOCAAndroidClient`, `AgentBridge`, SQLite persistence (`<state_dir>/tasks.sqlite3`), REST + WS task endpoints, and Android `ApprovalDialog`.
- **Not Yet Implemented:**
  - Push-to-talk English/Telugu voice engine (**Phase 4**).
  - Android `SKILL.md` playbooks, multi-step UX & persistent Android history (**Phase 5**).
  - Real-device validation & final hardening (**Phase 6**).

## 1. Backend Setup (Python 3.12+)

```bash
cd /home/antigravity/raaka/backend
uv venv .venv
source .venv/bin/activate
uv pip install -e ".[dev]"
```

Key Phase 3 runtime dependencies (matching reused NOCA `noca_agent`):
`pydantic>=2.12.5,<3.0`, `pydantic-ai-slim[openai,mcp]==2.54.0`, `httpx2>=2.12,<3`,
`Pillow>=12.0.0,<14`, `PyYAML>=6,<7`, `cryptography>=43,<51`, `jsonschema>=4.23,<5`,
`dnspython>=2.9.2`.

Configure environment variables (do **not** commit real secrets):

```bash
cp raaka.toml.example raaka.toml
export RAAKA_AUTH__BEARER_TOKEN="replace-with-strong-random-token"
# Optional: point to unmodified upstream NVIDIA/NOCA checkout for AST verification
export RAAKA_NOCA__REPO_PATH="/path/to/NVIDIA/NOCA"
```

Verify configuration and start the local development server:

```bash
raaka-backend --config raaka.toml --check-config
raaka-backend --config raaka.toml
```

Health check:

```bash
curl -s http://127.0.0.1:8443/health
```

Task persistence is stored automatically by NOCA's `Store` at `<state_dir>/tasks.sqlite3`.

## 2. Android Setup (Kotlin / Jetpack Compose)

Prerequisites: OpenJDK 17+ (verified with OpenJDK 21), Android SDK API 35, Gradle 8.8+.

```bash
cd /home/antigravity/raaka/android
export ANDROID_HOME=/opt/android-sdk
gradle --no-daemon testDebugUnitTest assembleDebug
```

Debug APK output: `android/app/build/outputs/apk/debug/app-debug.apk`.

## 3. LLM Provider Selection (Pending User Choice)

No LLM provider or API key is hardcoded. Supported configuration keys in `raaka.toml`:

- `provider = "nvidia_nim"`
- `provider = "gemini"`
- `provider = "openai"`
- `provider = "ollama"`
- `provider = "custom_openai"` (requires `base_url`)
- `provider = "muse_relay"` (Muse (relay); no API key, requires `RAAKA_AUTH__MUSE_RELAY_TOKEN`)

Set `model = "<model-id>"` and supply credentials only via `RAAKA_LLM__API_KEY`.
