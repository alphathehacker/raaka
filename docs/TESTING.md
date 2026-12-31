# Raaka Testing Guide (Phase 3)

## Automated Tests

### Python Backend (`pytest`)
```bash
cd /home/antigravity/raaka/backend
.venv/bin/pytest -v
```
Latest verified run: **`62 passed, 1 skipped`** (test `state_dir` isolated per test via `tmp_path`).

Suites:
- `test_app_startup.py` (3): Health check (`phase_3_noca_integration`, `noca_integrated: true`), `/api/v1/info` (default provider `gemini`, unconfigured until validated), secret redaction.
- `test_auth.py` (3): Bearer authentication validation & rejection.
- `test_config.py` (5): Config loading, TLS enforcement, env overrides.
- `test_controller_foundation.py` (3): 14-action catalog and foundation dispatch checks.
- `test_noca_adapter.py` (3): Read-only upstream AST boundary checks.
- `test_noca_integration.py` (7): End-to-end Wi-Fi observe–plan–act–verify, `STATE_STALE` → `ModelRetry`, approval pause/resume (`requires_confirmation: true`), approval helpers, `stop_task()` cancellation.
- `test_phase5_multistep_skills.py` (5):
  - All 9 Android `SKILL.md` playbooks load & validate (`android_use`, `## Verification`, `## Safety Restrictions`, invalid skill fails loudly)
  - `GET /api/v1/skills` & `DELETE /api/v1/tasks` REST endpoints (Bearer auth enforced)
  - English/Telugu secret redaction & bilingual step progress formatting (`Step 2/4` / `దశ 2/4`)
  - Multi-step YouTube music flow (`open_app` → `type_text` → `tap_element`) with post-step verification, duplicate `task_id` prevention on reconnect, persistence across backend restart, and history clearing
  - Failed-step verification honesty (never reports `verified: true` when `verify_screen_state` fails)
- `test_muse_relay.py` (5): Fake-device Muse relay end-to-end (claim → action → result → finish), device/relay auth separation, stale `state_id` rejection, sensitive-action on-device approval, `ask_user`, step cap, STOP handling, expiry, screenshot cleanup, relay-token config validation.
- `test_provider_manager.py` (8): Fernet encrypted vault, masking/scrubbing, capability registry, Gemini default, native Gemini/Ollama adapters, zero silent fallback, REST CRUD/redaction.
- `test_protocol.py` (14): All **10** shared JSON fixtures + invalid message rejection.
- `test_safety.py` (5): Read-only, normal, sensitive confirmation, hard-blocked, plus **Telugu** sensitive/blocked keywords & Telugu `AgentBridge._build_execution_context` check.
- `test_websocket.py` (2): WebSocket auth, heartbeat, disconnect cleanup.

### Android JVM Unit Tests (JUnit)
```bash
cd /home/antigravity/raaka/android
export ANDROID_HOME=/opt/android-sdk
gradle --no-daemon testDebugUnitTest assembleDebug
```
*(In cloud VMs rate-limited by `repo.maven.apache.org`, pass `--init-script .../maven_mirror.init.gradle.kts` and `--offline` once cached.)*

Latest verified run: **`BUILD SUCCESSFUL in 45s`**, **`33/33` tests passed**:
- `ProtocolModelsTest.kt` (3): All **10** shared JSON fixtures + invalid version/type rejection.
- `ProviderModelsTest.kt` (4): 6-provider catalog (incl. Muse (relay), no API key) with Gemini default, credential masking, loopback check, masked serialization round-trip.
- `HistoryStoreTest.kt` (2): English/Telugu secret redaction in `HistorySanitizer`, `task_id` deduplication, retention cap pruning, and `clear()`.
- `UiTreeBuilderTest.kt` (5): Structured tree/parent-child JSON, null/empty window, depth & node caps, cycle detection, password/OTP redaction, child `release()`.
- `AppCatalogMatcherTest.kt` (2): Deduplication, sorting, filtering, exact/prefix/substring match, missing app.
- `AndroidControllerTest.kt` (9): All 14 actions, missing Accessibility, screenshot denial & `FLAG_SECURE`, stale `state_id`, verification, kill switch, backend cannot override `LocalSafetyGuard`, deduplication, cancellation.
- `VoiceEngineTest.kt` (8): English & Telugu push-to-talk, duplicate prevention, mic denial, TTS fallback/interruption/sanitization, Telugu safety.

## Mocked vs. Real-Device / Live-API Testing

- **All Phase 4 automated tests run offline using fake `SpeechRecognizerDriver` / `TextToSpeechDriver` mocks, `httpx2.MockTransport`, and Pydantic AI `FunctionModel`.**
- **No physical Android device is attached in this cloud VM** (`adb devices -l` empty). Telugu speech recognition and Telugu TTS voice packs are **NOT** verified on hardware yet.

## Manual Physical-Device Validation Checklist (Phase 4)

Install `android/app/build/outputs/apk/debug/app-debug.apk` on a real Android phone (API 26–35) and verify:

1. **English speech recognition:** Select `EN-IN` / `EN-US`, tap Mic, grant Microphone permission, say *"Open Settings"*, verify partial/final text renders cleanly.
2. **Telugu speech recognition:** Select `తెలుగు`, tap Mic, say *"సెట్టింగ్స్ తెరువు"* or *"కిందికి స్క్రోల్ చేయి"*, verify Telugu script recognition.
3. **English spoken response:** Confirm Raaka speaks the verified completion response aloud.
4. **Telugu spoken response:** Check TTS badge (`TE OK` vs `Missing (EN fallback)`). Verify Telugu speech if installed, or explicit English fallback warning if not.
5. **Microphone permission denial:** Deny `RECORD_AUDIO` and confirm clear error message with zero crash or background retry.
6. **Recognition cancellation:** Tap Mic then **Cancel Command**; confirm listening stops immediately and no task runs.
7. **Stop-speaking control:** While TTS is speaking, tap **Stop Speaking**; confirm audio stops instantly.
8. **Voice command reaches backend:** With backend connected + verified LLM provider, confirm recognized speech starts a NOCA task and returns verified status.
9. **Harmless command executes:** Say *"Open Settings"* and verify Settings opens through `AndroidController` + speaks confirmation.
10. **Sensitive command requires confirmation:** Say/trigger a payment or delete command (English or Telugu `చెల్లింపు`) and verify `ApprovalDialog` appears and speaks a confirmation notice without auto-executing.
