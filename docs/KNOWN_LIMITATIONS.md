# Raaka Known Limitations (Phase 5)

## Current Scope Boundaries

1. **No live LLM API verification yet:** **Google Gemini** is the initial default selected
   provider (alongside OpenAI, NVIDIA NIM, Ollama, and Custom OpenAI-compatible endpoints via
   the Multi-LLM Provider Manager). No real API keys or local Ollama daemon are available in
   this VM, so live provider connectivity and inference have **not** been tested against real
   endpoints yet; automated tests used `httpx2.MockTransport` and Pydantic AI `FunctionModel`.
2. **No hardware validation of English/Telugu STT & TTS yet:** Phase 4 push-to-talk
   `VoiceManager` and `TextToSpeechManager` are implemented and unit-tested with fake drivers,
   but real Android `SpeechRecognizer` and Telugu (`te-IN`) TTS voice-pack availability must be
   verified on a physical handset. When Telugu TTS data is missing, Raaka falls back gracefully
   to English TTS (with explicit warning) or text-only output. Wake-word / always-on listening
   is intentionally **not** implemented.
3. **No physical-device execution in VM:** `adb devices -l` showed no attached handset. Live
   AccessibilityService gesture timing, MediaProjection dialogs, `ApprovalDialog` UX, `SqliteHistoryStore`
   on Android, and OEM quirks must be validated on a physical Android phone in **Phase 6**.
4. **Per-session `StateTracker`:** Backend NOCA tasks (`tasks.sqlite3`) and Android task history
   (`raaka_history.db`) persist across restarts, whereas `StateTracker` (`state_id`) is scoped to
   the live UI session and intentionally resets when screens change or the app restarts.
5. **Live `ApprovalDialog` `action_id` binding:** NOCA's deferred approval request contains
   tool-call arguments rather than a pre-allocated controller `action_id`. When executing
   sensitive actions end-to-end on a live handset, the phone's `LocalSafetyGuard` will still
   independently prompt/enforce unless the exact action ID is locally authorized; final
   per-action UX tightening belongs to Phase 6 real-device testing.

## Android Platform Limitations

- **`FLAG_SECURE` screens:** Banking, UPI, DRM, incognito, and password manager windows block
  `MediaProjection` (blank frames detected and reported as `SECURE_SCREEN`) and may conceal
  accessibility nodes.
- **Android 14–16 single-use `MediaProjection`:** Consent tokens are consumed once; stopping
  a session requires fresh user consent via the official OS dialog.
- **Android 13+ Restricted Settings:** Sideloaded APKs require manually enabling *Allow
  restricted settings* in App Info before AccessibilityService can be toggled on.
- **Semantic scrolling limits:** Some custom views/WebViews lack `ACTION_SCROLL_*` support;
  `AndroidController` falls back to bounded gesture swipes using screen dimensions.
- **Node `recycle()` deprecation:** Guarded by `SDK_INT < UPSIDE_DOWN_CAKE` (API 34) to remain
  clean across API 26–35.
- **AGP warning:** AGP `8.5.2` warns that it was tested up to `compileSdk = 34` while compiling
  against `compileSdk = 35`.
- **Activity name tracking:** Best-effort from `TYPE_WINDOW_STATE_CHANGED`.
- **Upstream Go CLI bypassed:** Upstream `NVIDIA/NOCA` `go.mod` targets Go `1.26.12` while the
  VM ships Go `1.24.3`; Raaka integrates the Python `noca_agent` runtime directly.
