# Raaka Shared Communication Protocol (`v1.0`)

Status: **Implemented in both Python backend and Kotlin Android app (Phase 3 NOCA `android_use` integration active).**

Field names, data types, and error codes match verbatim across:
- [`backend/src/raaka_backend/protocol.py`](../backend/src/raaka_backend/protocol.py)
- [`android/app/src/main/java/com/raaka/agent/data/ProtocolModels.kt`](../android/app/src/main/java/com/raaka/agent/data/ProtocolModels.kt)
- `shared/protocol_fixtures/*.json` (**10** shared fixtures verified by both `pytest` and JUnit)

**Protocol `v1.0` remained strictly backward-compatible in Phase 3.** Six additive task/approval message types were added without changing existing field names.

## Transport & Authentication

- WebSocket endpoint: `wss://<host>:<port>/ws/device` (TLS required outside explicit loopback dev config).
- Handshake auth: `Authorization: Bearer <token>`. Unauthorized requests return `error` (`UNAUTHORIZED`) + close code `4401`.
- REST task endpoints (Bearer-authenticated when `require_auth = true`):
  - `GET /health`
  - `GET /api/v1/info`
  - `GET /api/v1/sessions`
  - `POST /api/v1/tasks`
  - `GET /api/v1/tasks`
  - `GET /api/v1/tasks/{task_id}`
  - `GET /api/v1/tasks/{task_id}/events`
  - `POST /api/v1/tasks/{task_id}/respond`
  - `POST /api/v1/tasks/{task_id}/stop`
- Muse relay endpoints (separate Muse relay bearer auth; see
  `docs/MULTI_LLM_PROVIDERS.md`): `POST /api/v1/muse-relay/claim`,
  `GET /api/v1/muse-relay/tasks/{task_id}/screen-state`,
  `POST /api/v1/muse-relay/tasks/{task_id}/actions`,
  `POST /api/v1/muse-relay/tasks/{task_id}/ask-user`,
  `POST /api/v1/muse-relay/tasks/{task_id}/finish`,
  `POST /api/v1/muse-relay/tasks/{task_id}/stop`, plus the non-secret
  `GET /api/v1/muse-relay/pending` flag. Device protocol `v1.0` is unchanged;
  relay actions reuse `controller.action` / `controller.result` and the
  existing task status/approval/result messages.
- Reconnection: Android `BackendWebSocketClient` uses exponential backoff (1s–30s) and `ActionDispatcher` suppresses duplicate `action_id` execution via a bounded LRU cache (`128` entries).

## Message Types

| `type` | Direction | Payload Model | Status |
| --- | --- | --- | --- |
| `device.register` | Android → Backend | `DeviceRegisterPayload` | Active (reports live capabilities) |
| `device.registered` | Backend → Android | `DeviceRegisteredPayload` | Active |
| `connection.status` | Either | `ConnectionStatusPayload` | Schema ready |
| `heartbeat.ping` / `heartbeat.pong` | Both | `HeartbeatPayload` | Active |
| `controller.action` | Backend → Android | `ActionRequestPayload` | Active (Phase 2 `AndroidController`) |
| `controller.result` | Android → Backend | `ActionResultPayload` | Active (includes fresh `screen_state` & verification data) |
| `screen.state` | Android → Backend | `ScreenStatePayload` | Active |
| `verification.result` | Either | `VerificationResultPayload` | Schema ready |
| `task.start` | Android → Backend | `TaskStartPayload` | Active (Phase 3 `AgentBridge`) |
| `task.status` | Backend → Android | `TaskStatusPayload` | Active (Phase 3 lifecycle updates) |
| `task.plan` | Backend → Android | `TaskPlanPayload` | Active (unwraps NOCA `plan.steps` list) |
| `task.approval_request` | Backend → Android | `TaskApprovalRequestPayload` | Active (`ApprovalDialog` prompt) |
| `task.approval_response` | Android → Backend | `TaskApprovalResponsePayload` | Active (records approval/denial in NOCA `Store`) |
| `task.result` | Backend → Android | `TaskResultPayload` | Active (final `status`, `verified`, `conclusion`) |
| `task.cancel` | Either | `TaskCancelPayload` | Active (cancels active NOCA task & in-flight actions) |
| `task.cancelled` | Backend → Android | `TaskCancelledPayload` | Active |
| `error` | Either | `ErrorPayload` | Active |

## The 14 Controller Actions (`controller.action` / NOCA `android_use`)

Thirteen actions are exposed directly by `NOCAAndroidClient.tools()`, and `wait` is provided by NOCA's `profiles.py` (`14` total).

| Action | Required Arguments | State-Bound (`state_id`)? | Safety Risk |
| --- | --- | --- | --- |
| `get_screen_state` | none | No | Read-only |
| `get_accessibility_tree` | none | No | Read-only |
| `capture_screenshot` | none | No | Read-only (requires MediaProjection consent) |
| `list_installed_apps` | optional `query` | No | Read-only |
| `open_app` | `package_name` or `app_name` | No | Normal mutation |
| `tap_element` | `element_id` / `text` / `content_description` / `resource_id` | **Yes** | Checked against target node labels |
| `tap_coordinates` | `x`, `y` (optional `duration_ms`) | **Yes** | Normal / checked |
| `swipe` | `start_x`, `start_y`, `end_x`, `end_y` (optional `duration_ms`) | **Yes** | Normal / checked |
| `scroll` | optional `direction` (`down`/`up`/`left`/`right`) | **Yes** | Normal / checked |
| `type_text` | `text` (optional `element_id`, `resource_id`) | **Yes** | Blocked for passwords/OTP/CVV |
| `press_back` | none | Optional | Normal mutation |
| `press_home` | none | Optional | Normal mutation |
| `wait` | optional `duration_ms` or `seconds` (0–30 s) | No | Read-only |
| `verify_screen_state` | `expected_package` / `expected_text` / `expected_any_text` / `absent_text` / `expected_checked` / `expect_state_change` | No | Read-only |

## Error Codes

`INVALID_MESSAGE`, `UNSUPPORTED_VERSION`, `UNKNOWN_MESSAGE_TYPE`, `UNAUTHORIZED`,
`DEVICE_NOT_CONNECTED`, `SESSION_NOT_FOUND`, `ACTION_TIMEOUT`, `ACTION_CANCELLED`,
`STATE_STALE`, `PERMISSION_REQUIRED`, `CONFIRMATION_REQUIRED`, `POLICY_BLOCKED`,
`SECURE_SCREEN`, `NOT_IMPLEMENTED`, `INTERNAL_ERROR`.
