# Muse relay (v0.4.4)

All endpoints require the Muse relay bearer token. Base: `/api/v1/muse-relay`.

## Continuous screen awareness
- Phone sends `screen.state_update` over the device WebSocket on window
  change (immediate) and content change (300 ms debounce, 400 ms min
  interval, deduped by summary hash). Tree summary + up to 60 actionable
  nodes (label/bounds/clickable/editable). Never screenshots.
- Password/OTP/UPI/secure screens: package/activity + `redacted: true` only.
- `GET /latest-screen` → latest update + `age_seconds` + `stale` (>15 s).
- Dispatch uses the cached latest screen and skips the initial observation
  wait when it is fresh (<2 s).
- Toggle: Raaka Settings → "Always see screen" (default ON).

## Batch actions
- `POST /tasks/{id}/actions/batch` with `claim_id` + up to 10 actions.
  Sequential on device, no Muse roundtrip per step; stops on failure,
  blocked action, or safety approval; returns per-step results + final
  screen. `state_id` checked at batch start; later steps bind to fresh
  internal state.

## Notification awareness
- Needs Notification Access granted by the user (Raaka → Permissions &
  Privacy → "Open Notification Access Settings"). Toggle: Settings →
  "Notification awareness" (default ON, inactive until granted).
- `GET /latest-notifications?limit=20` → newest first, OTP/password/banking
  codes redacted on device and again on the server. Memory-only, cap 50.

## Learned shortcuts
- `GET /shortcuts`, `POST /shortcuts` `{name, actions[]}` (max 10 actions,
  secrets sanitized), `DELETE /shortcuts/{name}`,
  `POST /shortcuts/{name}/run` → dispatches a task and replays as one batch.

## Task memory (learning)
- Successful batches auto-record goal + sanitized action sequence.
- `POST /task-memory/record` `{goal, actions[], outcome, duration_ms}` —
  Muse records after a successful task. Similar goals dedupe (count++).
- `GET /task-memory/match?goal=...` → best fuzzy token match.
- Muse workflow: match first → replay the remembered sequence as a batch →
  if a step fails or the screen changed, fall back to fresh screen
  observation and re-record the corrected sequence.
- `GET /task-memory` lists entries (goal, actions, outcome, duration,
  count, last used). Cap 200; persisted as JSON under the backend state dir
  (Render free tier: ephemeral, resets on restart).

## Screenshot vision (on demand only)
- Action `capture_screenshot` via `POST /tasks/{id}/actions`. Returned to
  Muse only on that explicit action; cursor is hidden during capture;
  secure (FLAG_SECURE) screens are blocked/blank and reported honestly.
  Requires the user-granted MediaProjection session consent. No continuous
  screenshots ever.

## Clipboard
- Actions `get_clipboard` / `set_clipboard` (`{"text": "..."}`), explicit
  Muse action only, never continuous. Set works from background.
  Android 10+ blocks background clipboard reads: get is best-effort and
  returns `available: false` with a note when blocked/empty (open Raaka to
  foreground and retry).

## Auto-start / auto-connect
- `BOOT_COMPLETED` receiver launches Raaka; it auto-connects when it was
  connected before reboot and a token is saved. Toggle: Settings →
  "Auto-connect after restart" (default ON). Manual Disconnect clears the
  was-connected flag. HyperOS: also allow Autostart for Raaka in system
  settings; accessibility still must be enabled by the user.
