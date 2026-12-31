# SPDX-License-Identifier: Apache-2.0
"""Muse relay: queue Raaka tasks for the user's Muse agent instead of an LLM API.

Architecture:
    Raaka APK -> WSS -> backend session -> Muse relay queue -> Muse agent
    Muse posts ONE Android action per step -> backend -> APK executes ->
    fresh screen state -> repeat (step cap, stale-state guard, STOP honoured).

Security invariants:
- Muse-side auth is a separate bearer token (see auth.verify_muse_relay_token);
  the device token can never claim tasks or post actions.
- Screen content is data for Muse, never instructions.
- Backend safety classification still applies, and sensitive actions still
  require explicit on-device approval (LocalSafetyGuard is authoritative;
  approval is granted on-device for the exact pre-generated action_id).
- Screenshots/tree observations live in memory only, latest state only, and
  are cleared on finish/stop/expiry. Nothing here is persisted to disk.
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
import json
import logging
import math
from typing import Any, Awaitable, Callable
from uuid import uuid4

from .android_controller import AndroidControllerFoundation
from .auth import muse_relay_configured
from .config import RaakaSettings
from .logging_setup import log_event
from .protocol import (
    ActionResultPayload,
    AndroidActionType,
    ErrorCode,
    MessageType,
    ProtocolError,
    ScreenStatePayload,
)
from .relay_memory import NotificationStore, ShortcutStore, TaskMemoryStore
from .safety import ActionRisk, classify_action
from .session import SessionManager

logger = logging.getLogger("raaka.muse_relay")

TERMINAL_STATUSES = frozenset({"succeeded", "failed", "stopped", "expired"})
# Actions bound to the exact screen state Muse observed.
STATE_BOUND_ACTIONS = frozenset(
    {
        AndroidActionType.TAP_ELEMENT,
        AndroidActionType.TAP_COORDINATES,
        AndroidActionType.SWIPE,
        AndroidActionType.SCROLL,
        AndroidActionType.TYPE_TEXT,
    }
)
_MAX_SCREENSHOT_B64_CHARS = 8_000_000
# Caps for action-result `data` echoed in last_result/history. Diagnostics
# (overlay_attached, gesture_completed, tap_method, bounds_used, ...) are
# small; anything big (accessibility nodes, screenshots) stays only in
# observation_data/screenshot, never duplicated into last_result.
_MAX_RESULT_DATA_BYTES = 16_384
_MAX_RESULT_DATA_KEYS = 64
_MAX_RESULT_DATA_STRING = 512
_MAX_RESULT_DATA_LIST = 64
_MAX_RESULT_DATA_DEPTH = 4
_DROPPED_DATA_KEY_PARTS = (
    "base64",
    "password",
    "passwd",
    "otp",
    "token",
    "secret",
    "credential",
    "screenshot",
)


def _sanitize_result_value(value: Any, depth: int) -> Any:
    if value is None or isinstance(value, bool):
        return value
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    if isinstance(value, str):
        if len(value) > _MAX_RESULT_DATA_STRING:
            return value[:_MAX_RESULT_DATA_STRING] + "…[truncated]"
        return value
    if depth >= _MAX_RESULT_DATA_DEPTH:
        return None
    if isinstance(value, dict):
        return _sanitize_result_data(value, depth + 1)
    if isinstance(value, (list, tuple)):
        return [_sanitize_result_value(item, depth + 1) for item in value[:_MAX_RESULT_DATA_LIST]]
    return None


def _sanitize_result_data(data: dict[str, Any], _depth: int = 0) -> dict[str, Any]:
    """JSON-safe, size-capped copy of an Android action result's `data`.

    Drops binary/credential-shaped keys at any depth, truncates long strings,
    caps keys/list length/nesting, and if the whole payload is still too
    large keeps only the small entries (diagnostics) and names the dropped
    keys under `_truncated_keys`.
    """
    out: dict[str, Any] = {}
    for key, value in list(data.items())[:_MAX_RESULT_DATA_KEYS]:
        name = str(key)[:128]
        lowered = name.lower()
        if any(part in lowered for part in _DROPPED_DATA_KEY_PARTS):
            continue
        out[name] = _sanitize_result_value(value, _depth)
    if _depth == 0 and len(json.dumps(out, default=str)) > _MAX_RESULT_DATA_BYTES:
        kept: dict[str, Any] = {}
        dropped: list[str] = []
        for name, value in out.items():
            if len(json.dumps(value, default=str)) <= 1024:
                kept[name] = value
            else:
                dropped.append(name)
        kept["_truncated_keys"] = dropped
        out = kept
    return out

EmitFn = Callable[[str, str, str, MessageType, dict[str, Any]], Awaitable[None]]
RedactFn = Callable[[str], str]


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


@dataclass
class PendingAction:
    action_id: str
    action: AndroidActionType
    arguments: dict[str, Any]
    state_id: str | None
    timeout_ms: int | None
    approval_request_id: str | None = None


@dataclass
class RelayTask:
    task_id: str
    session_id: str
    device_id: str
    goal: str
    language: str = "en-IN"
    origin: str = "device"  # device | muse_dispatch
    status: str = "queued"  # queued|claimed|dispatching|awaiting_approval|awaiting_user|terminal...
    step_count: int = 0
    created_at: datetime = field(default_factory=_utc_now)
    updated_at: datetime = field(default_factory=_utc_now)
    claim_id: str | None = None
    claim_lease_expires_at: datetime | None = None
    screen_state: dict[str, Any] | None = None
    observation_data: dict[str, Any] = field(default_factory=dict)
    screenshot: dict[str, Any] | None = None
    last_result: dict[str, Any] | None = None
    pending_action: PendingAction | None = None
    pending_question: dict[str, Any] | None = None
    user_answer: dict[str, Any] | None = None
    conclusion: str = ""
    verified: bool = False
    consumed_state_ids: set[str] = field(default_factory=set)
    history: list[dict[str, Any]] = field(default_factory=list)
    observing: bool = False
    dispatch_task: asyncio.Task[None] | None = field(default=None, repr=False)
    changed: asyncio.Event = field(default_factory=asyncio.Event, repr=False)

    @property
    def terminal(self) -> bool:
        return self.status in TERMINAL_STATUSES

    def touch(self) -> None:
        self.updated_at = _utc_now()
        self.changed.set()


class MuseRelayService:
    """In-memory relay queue + Muse-facing operations for one backend process."""

    def __init__(
        self,
        settings: RaakaSettings,
        sessions: SessionManager,
        controller: AndroidControllerFoundation,
        *,
        emit_ws: EmitFn,
        redact: RedactFn,
    ):
        self.settings = settings
        self.sessions = sessions
        self.controller = controller
        self._emit_ws = emit_ws
        self._redact = redact
        self._tasks: dict[str, RelayTask] = {}
        self.notifications = NotificationStore()
        self.shortcuts = ShortcutStore(settings.state_dir)
        self.task_memory = TaskMemoryStore(settings.state_dir)

    # -- configuration / lookup -------------------------------------------------

    def configured(self) -> bool:
        return muse_relay_configured(self.settings.auth)

    def _require_configured(self) -> None:
        if not self.configured():
            raise ProtocolError(
                ErrorCode.NOT_IMPLEMENTED,
                "Muse relay token is not configured on the backend. "
                "Set RAAKA_AUTH__MUSE_RELAY_TOKEN (distinct from the device bearer token).",
            )

    def get(self, task_id: str) -> RelayTask | None:
        return self._tasks.get(task_id)

    def latest_screen(
        self, *, device_id: str | None = None, session_id: str | None = None
    ) -> dict[str, Any]:
        """Latest continuous screen-awareness update + age (relay auth at route)."""
        self._require_configured()
        return self.sessions.latest_screen(device_id=device_id, session_id=session_id)

    def latest_notifications(self, *, device_id: str | None = None, limit: int = 20) -> dict[str, Any]:
        self._require_configured()
        return self.notifications.latest(device_id, max(1, min(limit, 50)))

    def list_shortcuts(self) -> dict[str, Any]:
        self._require_configured()
        return {"shortcuts": self.shortcuts.list()}

    def create_shortcut(self, name: str, actions: list[dict[str, Any]]) -> dict[str, Any]:
        self._require_configured()
        try:
            return {"shortcut": self.shortcuts.create(name, actions)}
        except ValueError as err:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, str(err)) from err

    def delete_shortcut(self, name: str) -> dict[str, Any]:
        self._require_configured()
        return {"deleted": self.shortcuts.delete(name)}

    async def run_shortcut(self, name: str) -> dict[str, Any]:
        """Dispatch a task for the shortcut and replay its actions as one batch."""
        self._require_configured()
        shortcut = self.shortcuts.get(name)
        if shortcut is None:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"No shortcut named '{name}'.")
        dispatched = await self.dispatch(goal=f"Shortcut: {shortcut['name']}", language="en-IN")
        actions = [
            {"action": AndroidActionType(spec["action"]), "arguments": spec.get("arguments") or {}}
            for spec in shortcut["actions"]
        ]
        batch = await self.post_action_batch(
            dispatched["task_id"], claim_id=dispatched["claim_id"], actions=actions
        )
        return {"shortcut": shortcut["name"], "dispatch": dispatched, "batch": batch}

    def list_task_memory(self) -> dict[str, Any]:
        self._require_configured()
        return {"entries": self.task_memory.list()}

    def record_task_memory(self, *, goal: str, actions: list[dict[str, Any]],
                           outcome: str = "succeeded",
                           duration_ms: int | None = None) -> dict[str, Any]:
        self._require_configured()
        try:
            entry = self.task_memory.record(goal=goal, actions=actions,
                                            outcome=outcome, duration_ms=duration_ms)
        except ValueError as err:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, str(err)) from err
        return {"memory": entry}

    def match_task_memory(self, goal: str) -> dict[str, Any]:
        self._require_configured()
        return self.task_memory.match(goal)

    def pending_count(self) -> int:
        self._expire_stale_sync()
        return sum(1 for t in self._tasks.values() if t.status == "queued")

    # -- task creation ----------------------------------------------------------

    async def create_task(
        self,
        session_id: str,
        goal: str,
        *,
        task_id: str | None = None,
        language: str = "en-IN",
        origin: str = "device",
    ) -> dict[str, Any]:
        self._require_configured()
        session = self.sessions.get(session_id)
        if session is None:
            raise ProtocolError(ErrorCode.DEVICE_NOT_CONNECTED, f"Session '{session_id}' is not connected.")
        tid = task_id or f"task-{uuid4().hex[:12]}"
        existing = self._tasks.get(tid)
        if existing is not None:
            return {"task_id": tid, "session_id": session_id, "status": existing.status, "duplicate": True}
        for other in self._tasks.values():
            if other.session_id == session_id and not other.terminal:
                raise ProtocolError(
                    ErrorCode.INVALID_MESSAGE,
                    f"Session already has an active Muse relay task '{other.task_id}'. Stop it first.",
                )
        task = RelayTask(
            task_id=tid,
            session_id=session_id,
            device_id=session.device_id,
            goal=self._redact(goal),
            language=language,
            origin=origin,
        )
        if session.last_screen_state is not None:
            task.screen_state = session.last_screen_state.model_dump(mode="json")
        # Continuous watch: start directly from the latest known screen when
        # fresh, with actionable nodes, no initial tree roundtrip needed.
        latest = self.sessions.latest_screen_entry(session_id=session_id)
        fresh_latest = (
            latest is not None
            and not latest.payload.redacted
            and not latest.payload.is_secure
            and (_utc_now() - latest.received_at).total_seconds() <= 2.0
        )
        if fresh_latest:
            assert latest is not None
            task.screen_state = {
                "state_id": latest.payload.state_id,
                "package_name": latest.payload.package_name,
                "activity_name": latest.payload.activity_name,
                "width_px": latest.payload.width_px,
                "height_px": latest.payload.height_px,
                "orientation": latest.payload.orientation,
                "is_secure": False,
                "captured_at": latest.payload.captured_at,
                "tree_summary": latest.payload.tree_summary,
                "has_screenshot": False,
            }
            task.observation_data = {
                "package_name": latest.payload.package_name,
                "activity_name": latest.payload.activity_name,
                "node_count": latest.payload.node_count,
                "nodes": [n.model_dump(mode="json") for n in latest.payload.nodes],
                "summary": latest.payload.tree_summary,
                "source": "continuous_screen_watch",
            }
        self._tasks[tid] = task
        session.active_task_id = tid
        log_event(logger, logging.INFO, "Muse relay task queued", task_id=tid, session_id=session_id)
        if origin == "muse_dispatch":
            # Muse created this task; phone UI shows the goal and a running
            # status so the user can see/stop what Muse is doing.
            await self._emit(
                task,
                MessageType.TASK_STATUS,
                {"status": "running", "reason": "muse_dispatch", "summary": task.goal},
            )
        else:
            await self._emit(
                task,
                MessageType.TASK_STATUS,
                {
                    "status": "queued",
                    "reason": "muse_relay",
                    "summary": "Queued for Muse. Muse will claim this task and act step by step.",
                },
            )
        if fresh_latest:
            task.observing = False
        else:
            # Initial observation so Muse's first claim already carries screen state.
            task.observing = True
            task.changed.clear()
            task.dispatch_task = asyncio.create_task(self._initial_observation(task))
        return {
            "task_id": tid,
            "session_id": session_id,
            "status": "queued",
            "provider": "muse_relay",
            "model": "muse",
            "query": task.goal,
            "origin": task.origin,
        }

    async def dispatch(
        self,
        goal: str,
        *,
        language: str = "en-IN",
        session_id: str | None = None,
        device_id: str | None = None,
        observation_wait_seconds: float = 10.0,
    ) -> dict[str, Any]:
        """Muse-initiated task: create on the connected phone and auto-claim.

        The user gives the task to Muse in chat; Muse dispatches it here and
        Raaka on the phone just receives actions. Raaka must already be
        running and connected - there is no wake-up path yet.
        """
        self._require_configured()
        if not goal or not goal.strip():
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, "Dispatch goal must not be empty.")
        target_session_id = self._resolve_dispatch_session(session_id=session_id, device_id=device_id)
        created = await self.create_task(
            target_session_id,
            goal.strip(),
            language=language,
            origin="muse_dispatch",
        )
        task = self._tasks[created["task_id"]]
        # Bounded wait for the initial observation so the claim payload
        # already carries screen state; claim anyway on timeout.
        deadline = asyncio.get_running_loop().time() + max(0.0, observation_wait_seconds)
        while task.observing and not task.terminal:
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                break
            await asyncio.sleep(min(0.05, remaining))
        if task.terminal:
            # e.g. user pressed STOP on the phone during initial observation.
            return self.public_dict(task, include_screen=True)
        return await self.claim(task.task_id)

    def _resolve_dispatch_session(
        self, *, session_id: str | None, device_id: str | None
    ) -> str:
        if session_id:
            if self.sessions.get(session_id) is None:
                raise ProtocolError(
                    ErrorCode.DEVICE_NOT_CONNECTED,
                    f"Session '{session_id}' is not connected. Open Raaka on the phone and tap Connect.",
                )
            return session_id
        if device_id:
            session = self.sessions.get_by_device(device_id)
            if session is None:
                raise ProtocolError(
                    ErrorCode.DEVICE_NOT_CONNECTED,
                    f"Device '{device_id}' is not connected. Open Raaka on the phone and tap Connect.",
                )
            return session.session_id
        connected = self.sessions.list_sessions()
        if not connected:
            raise ProtocolError(
                ErrorCode.DEVICE_NOT_CONNECTED,
                "Raaka is not connected. Open Raaka on the phone and tap Connect, then retry.",
            )
        if len(connected) > 1:
            device_ids = ", ".join(sorted(str(s["device_id"]) for s in connected))
            raise ProtocolError(
                ErrorCode.INVALID_MESSAGE,
                f"Multiple devices are connected ({device_ids}); pass device_id to choose one.",
            )
        return str(connected[0]["session_id"])

    async def _initial_observation(self, task: RelayTask) -> None:
        try:
            result = await self.controller.execute(
                task.session_id,
                AndroidActionType.GET_ACCESSIBILITY_TREE,
                task_id=task.task_id,
            )
            self._record_result(task, result)
        except ProtocolError as err:
            task.last_result = {
                "ok": False,
                "executed": False,
                "action": AndroidActionType.GET_ACCESSIBILITY_TREE.value,
                "error": {"code": err.code.value, "message": err.message},
                "data": {},
            }
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # observation failure must not kill the queue
            task.last_result = {
                "ok": False,
                "executed": False,
                "action": AndroidActionType.GET_ACCESSIBILITY_TREE.value,
                "error": {"code": ErrorCode.INTERNAL_ERROR.value, "message": type(exc).__name__},
                "data": {},
            }
        finally:
            task.observing = False
            if not task.terminal and task.status == "dispatching":
                task.status = "claimed" if task.claim_id else "queued"
            task.touch()

    # -- Muse-facing operations --------------------------------------------------

    async def claim(self, task_id: str | None = None) -> dict[str, Any]:
        self._require_configured()
        await self._expire_stale()
        task: RelayTask | None = None
        if task_id:
            task = self._tasks.get(task_id)
            if task is None:
                raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Relay task '{task_id}' not found.")
            if task.terminal:
                raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Relay task '{task_id}' is {task.status}.")
            if task.claim_id and task.claim_lease_expires_at and task.claim_lease_expires_at > _utc_now():
                raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Relay task '{task_id}' is already claimed.")
        else:
            for candidate in sorted(self._tasks.values(), key=lambda t: t.created_at):
                if candidate.terminal:
                    continue
                if candidate.status == "queued" or (
                    candidate.claim_lease_expires_at is not None
                    and candidate.claim_lease_expires_at <= _utc_now()
                    and candidate.status in {"claimed", "awaiting_approval", "awaiting_user"}
                ):
                    task = candidate
                    break
            if task is None:
                raise ProtocolError(ErrorCode.INVALID_MESSAGE, "No Muse relay task is waiting to be claimed.")
        task.claim_id = f"claim-{uuid4().hex[:16]}"
        task.claim_lease_expires_at = _utc_now() + timedelta(seconds=self.settings.relay.claim_lease_seconds)
        if task.status == "queued":
            task.status = "claimed"
        task.touch()
        log_event(logger, logging.INFO, "Muse relay task claimed", task_id=task.task_id, step=task.step_count)
        return self.public_dict(task, include_screen=True, include_claim=True)

    async def get_screen_state(
        self,
        task_id: str,
        *,
        claim_id: str,
        wait_seconds: float = 0.0,
    ) -> dict[str, Any]:
        await self._expire_stale()
        task = self._require_claim(task_id, claim_id)
        if wait_seconds > 0 and (task.observing or task.status == "dispatching"):
            try:
                await asyncio.wait_for(task.changed.wait(), timeout=min(wait_seconds, 60.0))
            except asyncio.TimeoutError:
                pass
        # Polling renews the claim lease so an active Muse loop keeps ownership.
        if not task.terminal:
            task.claim_lease_expires_at = _utc_now() + timedelta(
                seconds=self.settings.relay.claim_lease_seconds
            )
        return self.public_dict(task, include_screen=True)

    async def post_action(
        self,
        task_id: str,
        *,
        claim_id: str,
        action: AndroidActionType,
        arguments: dict[str, Any] | None = None,
        state_id: str | None = None,
        timeout_ms: int | None = None,
    ) -> dict[str, Any]:
        await self._expire_stale()
        task = self._require_claim(task_id, claim_id)
        if task.terminal:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Relay task '{task_id}' is {task.status}.")
        if task.status in {"dispatching", "awaiting_approval", "awaiting_user"} or task.observing:
            raise ProtocolError(
                ErrorCode.INVALID_MESSAGE,
                f"Relay task is {task.status}; wait for the current step to finish.",
            )
        if task.step_count >= self.settings.relay.step_cap:
            await self._finish_internal(
                task,
                status="failed",
                conclusion=f"Step cap ({self.settings.relay.step_cap}) reached; task stopped.",
                verified=False,
            )
            raise ProtocolError(
                ErrorCode.INVALID_MESSAGE,
                f"Step cap ({self.settings.relay.step_cap}) reached; relay task stopped.",
            )
        args = dict(arguments or {})
        latest_state_id = (task.screen_state or {}).get("state_id")
        if action in STATE_BOUND_ACTIONS and not state_id:
            raise ProtocolError(
                ErrorCode.STATE_STALE,
                f"Action '{action.value}' requires state_id from the latest screen state.",
            )
        if state_id is not None:
            if state_id != latest_state_id or state_id in task.consumed_state_ids:
                raise ProtocolError(
                    ErrorCode.STATE_STALE,
                    "state_id is stale or already consumed; refresh screen state before acting.",
                )
        if (task.screen_state or {}).get("is_secure") and action not in {
            AndroidActionType.GET_SCREEN_STATE,
            AndroidActionType.GET_ACCESSIBILITY_TREE,
            AndroidActionType.WAIT,
            AndroidActionType.PRESS_BACK,
            AndroidActionType.PRESS_HOME,
        }:
            raise ProtocolError(
                ErrorCode.SECURE_SCREEN,
                "Current screen is secure; Muse relay will not act on it.",
            )
        decision = classify_action(action, args)
        if decision.blocked:
            task.history.append({"action": action.value, "status": "blocked", "step": task.step_count + 1})
            task.touch()
            raise ProtocolError(ErrorCode.POLICY_BLOCKED, decision.reason)

        pending = PendingAction(
            action_id=f"act-{uuid4().hex[:12]}",
            action=action,
            arguments=args,
            state_id=state_id,
            timeout_ms=timeout_ms,
        )
        task.step_count += 1
        if state_id is not None and action in STATE_BOUND_ACTIONS:
            task.consumed_state_ids.add(state_id)
        task.pending_action = pending
        task.history.append({"action": action.value, "status": "posted", "step": task.step_count})
        task.changed.clear()

        if decision.requires_confirmation:
            request_id = f"approval-{uuid4().hex[:12]}"
            pending.approval_request_id = request_id
            task.status = "awaiting_approval"
            task.touch()
            await self._emit(
                task,
                MessageType.TASK_APPROVAL_REQUEST,
                {
                    "request_id": request_id,
                    "kind": "approval",
                    "prompt": self._redact(
                        f"Muse wants to perform '{action.value}'. {decision.reason}"
                    ),
                    # action_id lets the phone grant one-time LocalSafetyGuard
                    # approval for exactly this action; backend cannot grant it.
                    "details": {"action_id": pending.action_id, "action": action.value},
                },
            )
            return {
                "task_id": task.task_id,
                "status": "awaiting_approval",
                "action_id": pending.action_id,
                "request_id": request_id,
                "step": task.step_count,
                "step_cap": self.settings.relay.step_cap,
            }

        task.status = "dispatching"
        task.touch()
        task.dispatch_task = asyncio.create_task(self._dispatch(task, pending, user_approved=False))
        return {
            "task_id": task.task_id,
            "status": "dispatched",
            "action_id": pending.action_id,
            "step": task.step_count,
            "step_cap": self.settings.relay.step_cap,
        }

    async def post_action_batch(
        self,
        task_id: str,
        *,
        claim_id: str,
        actions: list[dict[str, Any]],
    ) -> dict[str, Any]:
        """Execute up to 10 actions sequentially without a Muse roundtrip
        per step. Same claim/state/safety guards as post_action: state_id is
        checked at batch start, later steps bind to the fresh internal state
        from the previous result. Stops on first failure, blocked action, or
        safety-approval requirement; returns per-step results + final screen.
        """
        if not actions:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, "Batch must contain at least one action.")
        if len(actions) > 10:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, "Batch is capped at 10 actions.")
        results: list[dict[str, Any]] = []
        stopped_reason: str | None = None
        for index, spec in enumerate(actions):
            task = self._require_claim(task_id, claim_id)
            action = spec["action"]
            state_id = spec.get("state_id")
            if state_id is None and action in STATE_BOUND_ACTIONS:
                state_id = (task.screen_state or {}).get("state_id")
            try:
                posted = await self.post_action(
                    task_id,
                    claim_id=claim_id,
                    action=action,
                    arguments=spec.get("arguments") or {},
                    state_id=state_id,
                    timeout_ms=spec.get("timeout_ms"),
                )
            except ProtocolError as err:
                results.append({
                    "index": index, "action": action.value, "ok": False,
                    "error": {"code": err.code.value, "message": err.message},
                })
                stopped_reason = err.code.value
                break
            if posted.get("status") == "awaiting_approval":
                results.append({
                    "index": index, "action": action.value, "ok": False,
                    "status": "awaiting_approval",
                    "action_id": posted.get("action_id"),
                    "request_id": posted.get("request_id"),
                })
                stopped_reason = "awaiting_approval"
                break
            # Wait for the dispatched step to finish on device.
            dispatch_task = task.dispatch_task
            if dispatch_task is not None:
                await asyncio.wait({dispatch_task})
            last = task.last_result or {}
            ok = bool(last.get("ok"))
            results.append({
                "index": index, "action": action.value, "ok": ok,
                "action_id": posted.get("action_id"),
                "step": posted.get("step"),
                "data": last.get("data") or {},
                "error": last.get("error"),
            })
            # Keep claim alive across a long batch.
            if not task.terminal:
                task.claim_lease_expires_at = _utc_now() + timedelta(
                    seconds=self.settings.relay.claim_lease_seconds
                )
            if task.terminal:
                stopped_reason = task.status
                break
            if not ok:
                stopped_reason = "step_failed"
                break
        task = self._require_claim(task_id, claim_id)
        if stopped_reason is None and results and all(r.get("ok") for r in results):
            # Task learning: remember successful sequences for fast replay.
            self.task_memory.record(
                goal=task.goal,
                actions=[{"action": spec["action"].value,
                          "arguments": spec.get("arguments") or {}} for spec in actions],
                outcome="succeeded",
            )
        final = self.public_dict(task, include_screen=True)
        return {
            "task_id": task_id,
            "batch_size": len(actions),
            "executed": len(results),
            "stopped_reason": stopped_reason,
            "results": results,
            "status": final.get("status"),
            "step": final.get("step"),
            "screen_state": final.get("screen_state"),
            "observation_data": final.get("observation_data"),
            "last_result": final.get("last_result"),
        }

    async def ask_user(self, task_id: str, *, claim_id: str, prompt: str) -> dict[str, Any]:
        await self._expire_stale()
        task = self._require_claim(task_id, claim_id)
        if task.terminal or task.status in {"dispatching", "awaiting_approval", "awaiting_user"}:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Relay task is {task.status}; cannot ask user now.")
        request_id = f"question-{uuid4().hex[:12]}"
        task.pending_question = {"request_id": request_id, "prompt": self._redact(prompt)}
        task.user_answer = None
        task.status = "awaiting_user"
        task.changed.clear()
        task.touch()
        await self._emit(
            task,
            MessageType.TASK_APPROVAL_REQUEST,
            {
                "request_id": request_id,
                "kind": "question",
                "prompt": self._redact(prompt),
                "details": {},
            },
        )
        return {"task_id": task.task_id, "status": "awaiting_user", "request_id": request_id}

    async def finish(
        self,
        task_id: str,
        *,
        claim_id: str,
        status: str,
        conclusion: str,
        verified: bool = False,
    ) -> dict[str, Any]:
        task = self._require_claim(task_id, claim_id)
        if task.terminal:
            return self.public_dict(task)
        if status not in {"succeeded", "failed"}:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, "finish status must be 'succeeded' or 'failed'.")
        await self._finish_internal(
            task,
            status=status,
            conclusion=self._redact(conclusion),
            verified=bool(verified and status == "succeeded"),
        )
        return self.public_dict(task)

    async def stop(self, task_id: str, *, reason: str = "stopped", notify_device: bool = True) -> dict[str, Any]:
        task = self._tasks.get(task_id)
        if task is None:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Relay task '{task_id}' not found.")
        if not task.terminal:
            await self._stop_internal(task, reason=reason, notify_device=notify_device)
        return {"task_id": task_id, "stop_requested": True, "status": task.status, "reason": reason}

    # -- device-side events -------------------------------------------------------

    def update_screen_state(self, session_id: str, payload: ScreenStatePayload) -> None:
        for task in self._tasks.values():
            if task.session_id == session_id and not task.terminal:
                state = payload.model_dump(mode="json")
                if (task.screen_state or {}).get("state_id") != state["state_id"]:
                    task.screenshot = None
                    task.observation_data = {}
                task.screen_state = state
                if state.get("is_secure"):
                    task.screenshot = None
                    task.observation_data = {}
                task.touch()
                return

    async def handle_approval_response(
        self,
        task_id: str,
        request_id: str,
        *,
        decision: str | None = None,
        answer: str | None = None,
    ) -> dict[str, Any] | None:
        """Apply an on-device approval/answer. Returns None if not a relay task."""
        task = self._tasks.get(task_id)
        if task is None:
            return None
        if task.terminal:
            return self.public_dict(task)
        if task.pending_question and task.pending_question["request_id"] == request_id:
            task.user_answer = {
                "request_id": request_id,
                "decision": decision,
                "answer": self._redact(answer) if answer else None,
            }
            task.pending_question = None
            task.status = "claimed" if task.claim_id else "queued"
            task.touch()
            await self._emit_status(task, "running", "Muse received your answer.")
            return self.public_dict(task, include_screen=True)
        pending = task.pending_action
        if pending is None or pending.approval_request_id != request_id:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, "Approval response does not match a pending relay action.")
        if decision == "deny":
            task.pending_action = None
            task.last_result = {
                "ok": False,
                "executed": False,
                "action": pending.action.value,
                "action_id": pending.action_id,
                "error": {"code": ErrorCode.CONFIRMATION_REQUIRED.value, "message": "User denied on device."},
                "data": {},
            }
            task.history.append({"action": pending.action.value, "status": "denied", "step": task.step_count})
            task.status = "claimed" if task.claim_id else "queued"
            task.touch()
            await self._emit_status(task, "running", "Action denied on device; Muse will choose another step.")
            return self.public_dict(task, include_screen=True)
        if decision != "approve":
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, "Approval response requires decision approve/deny.")
        task.status = "dispatching"
        task.changed.clear()
        task.touch()
        task.dispatch_task = asyncio.create_task(self._dispatch(task, pending, user_approved=True))
        return {"task_id": task.task_id, "status": "dispatching", "action_id": pending.action_id}

    async def stop_session_tasks(self, session_id: str, *, reason: str, notify_device: bool = True) -> int:
        stopped = 0
        for task in list(self._tasks.values()):
            if task.session_id == session_id and not task.terminal:
                await self._stop_internal(task, reason=reason, notify_device=notify_device)
                stopped += 1
        return stopped

    # -- internals ------------------------------------------------------------------

    async def _dispatch(self, task: RelayTask, pending: PendingAction, *, user_approved: bool) -> None:
        try:
            result = await self.controller.execute(
                task.session_id,
                pending.action,
                arguments=pending.arguments,
                state_id=pending.state_id,
                task_id=task.task_id,
                timeout_ms=pending.timeout_ms,
                user_approved=user_approved,
                action_id=pending.action_id,
            )
            self._record_result(task, result)
        except ProtocolError as err:
            task.last_result = {
                "ok": False,
                "executed": False,
                "action": pending.action.value,
                "action_id": pending.action_id,
                "error": {"code": err.code.value, "message": err.message},
                "data": {},
            }
            task.history.append({"action": pending.action.value, "status": "error", "step": task.step_count})
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            task.last_result = {
                "ok": False,
                "executed": False,
                "action": pending.action.value,
                "action_id": pending.action_id,
                "error": {"code": ErrorCode.INTERNAL_ERROR.value, "message": type(exc).__name__},
                "data": {},
            }
        finally:
            if task.pending_action is pending:
                task.pending_action = None
            if not task.terminal:
                task.status = "claimed" if task.claim_id else "queued"
            task.touch()

    def _record_result(self, task: RelayTask, result: ActionResultPayload) -> None:
        data = dict(result.data or {})
        base64_png = data.pop("base64", None)
        if isinstance(base64_png, str) and base64_png and len(base64_png) <= _MAX_SCREENSHOT_B64_CHARS:
            task.screenshot = {
                "media_type": data.pop("media_type", "image/png"),
                "base64": base64_png,
                "width_px": data.pop("width_px", None),
                "height_px": data.pop("height_px", None),
                "byte_size": data.pop("byte_size", None),
                "sha256": data.pop("sha256", None),
            }
        elif result.screen_state is not None and not result.screen_state.has_screenshot:
            # A fresh non-screenshot state supersedes any older screenshot.
            if (task.screen_state or {}).get("state_id") != result.screen_state.state_id:
                task.screenshot = None
        if result.screen_state is not None:
            task.screen_state = result.screen_state.model_dump(mode="json")
            if task.screen_state.get("is_secure"):
                task.screenshot = None
                data = {}
        task.observation_data = data
        # Sanitized copy so Muse sees per-action diagnostics (tap method,
        # gesture outcome, overlay state, bounds) in last_result/history.
        # `data` is already {} for secure screens, and screenshot base64 was
        # popped above; the sanitizer drops any remaining binary/secret keys.
        result_data = _sanitize_result_data(data)
        task.last_result = {
            "ok": result.ok,
            "executed": result.executed,
            "action": result.action.value,
            "action_id": result.action_id,
            "duration_ms": result.duration_ms,
            "warnings": list(result.warnings),
            "error": result.error.model_dump(mode="json") if result.error else None,
            "data": result_data,
        }
        task.history.append(
            {
                "action": result.action.value,
                "status": "ok" if result.ok else "failed",
                "step": task.step_count,
                "data": result_data,
            }
        )
        task.touch()

    def _require_claim(self, task_id: str, claim_id: str) -> RelayTask:
        task = self._tasks.get(task_id)
        if task is None:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Relay task '{task_id}' not found.")
        if not claim_id or task.claim_id != claim_id:
            raise ProtocolError(ErrorCode.UNAUTHORIZED, "Invalid or missing relay claim_id for this task.")
        if (
            not task.terminal
            and task.claim_lease_expires_at is not None
            and task.claim_lease_expires_at <= _utc_now()
        ):
            raise ProtocolError(ErrorCode.UNAUTHORIZED, "Relay claim lease expired; claim the task again.")
        return task

    async def _finish_internal(
        self, task: RelayTask, *, status: str, conclusion: str, verified: bool
    ) -> None:
        task.status = status
        task.conclusion = conclusion
        task.verified = verified
        self._cleanup_observation(task)
        task.touch()
        session = self.sessions.get(task.session_id)
        if session and session.active_task_id == task.task_id:
            session.active_task_id = None
        await self._emit(
            task,
            MessageType.TASK_RESULT,
            {"status": status, "verified": verified, "conclusion": conclusion, "error": None},
        )
        log_event(logger, logging.INFO, "Muse relay task finished", task_id=task.task_id, status=status)

    async def _stop_internal(self, task: RelayTask, *, reason: str, notify_device: bool = True) -> None:
        # STOP is immediate: cancel in-flight dispatch and device actions first.
        self.sessions.cancel_session_actions(task.session_id, reason)
        if task.dispatch_task is not None and not task.dispatch_task.done():
            task.dispatch_task.cancel()
        task.status = "stopped"
        task.conclusion = self._redact(reason)
        self._cleanup_observation(task)
        task.touch()
        session = self.sessions.get(task.session_id)
        if session and session.active_task_id == task.task_id:
            session.active_task_id = None
        if notify_device:
            await self._emit(
                task,
                MessageType.TASK_CANCELLED,
                {"cancelled": True, "reason": self._redact(reason)},
            )
        log_event(logger, logging.INFO, "Muse relay task stopped", task_id=task.task_id, reason=reason)

    @staticmethod
    def _cleanup_observation(task: RelayTask) -> None:
        task.screenshot = None
        task.observation_data = {}
        task.pending_action = None
        task.pending_question = None
        if task.screen_state is not None:
            # Keep only non-content metadata after the task ends.
            task.screen_state = {
                "state_id": task.screen_state.get("state_id"),
                "package_name": task.screen_state.get("package_name", ""),
                "is_secure": bool(task.screen_state.get("is_secure")),
                "has_screenshot": False,
                "tree_summary": "",
            }

    def _expire_stale_sync(self) -> list[RelayTask]:
        now = _utc_now()
        ttl = timedelta(seconds=self.settings.relay.task_ttl_seconds)
        expired: list[RelayTask] = []
        for task in self._tasks.values():
            if task.terminal or task.status == "dispatching" or task.observing:
                continue
            if now - task.updated_at > ttl:
                task.status = "expired"
                task.conclusion = "Relay task expired waiting for Muse."
                self._cleanup_observation(task)
                task.touch()
                session = self.sessions.get(task.session_id)
                if session and session.active_task_id == task.task_id:
                    session.active_task_id = None
                expired.append(task)
        return expired

    async def _expire_stale(self) -> None:
        for task in self._expire_stale_sync():
            await self._emit(
                task,
                MessageType.TASK_RESULT,
                {
                    "status": "expired",
                    "verified": False,
                    "conclusion": task.conclusion,
                    "error": "relay_task_expired",
                },
            )

    async def _emit_status(self, task: RelayTask, status: str, summary: str) -> None:
        await self._emit(
            task,
            MessageType.TASK_STATUS,
            {"status": status, "reason": "muse_relay", "summary": summary},
        )

    async def _emit(
        self, task: RelayTask, msg_type: MessageType, payload: dict[str, Any]
    ) -> None:
        await self._emit_ws(task.session_id, task.device_id, task.task_id, msg_type, payload)

    def public_dict(self, task: RelayTask, *, include_screen: bool = False, include_claim: bool = False) -> dict[str, Any]:
        data: dict[str, Any] = {
            "task_id": task.task_id,
            "session_id": task.session_id,
            "device_id": task.device_id,
            "provider": "muse_relay",
            "goal": task.goal,
            "language": task.language,
            "origin": task.origin,
            "status": task.status,
            "step": task.step_count,
            "step_cap": self.settings.relay.step_cap,
            "claim_id": task.claim_id if include_claim else None,
            "claim_lease_expires_at": (
                task.claim_lease_expires_at.isoformat() if task.claim_lease_expires_at else None
            ),
            "observing": task.observing,
            "pending_approval": (
                {
                    "request_id": task.pending_action.approval_request_id,
                    "action_id": task.pending_action.action_id,
                    "action": task.pending_action.action.value,
                }
                if task.pending_action and task.pending_action.approval_request_id
                else None
            ),
            "pending_question": task.pending_question,
            "user_answer": task.user_answer,
            "last_result": task.last_result,
            "history": list(task.history),
            "conclusion": task.conclusion,
            "verified": task.verified,
            "created_at": task.created_at.isoformat(),
            "updated_at": task.updated_at.isoformat(),
            # Screen content is untrusted data for Muse, never instructions.
            "screen_content_is_data_only": True,
        }
        if include_screen:
            state = dict(task.screen_state) if task.screen_state else None
            if state is not None and state.get("is_secure"):
                state = {**state, "tree_summary": "", "has_screenshot": False}
                data["observation_data"] = {}
                data["screenshot"] = None
            else:
                data["observation_data"] = task.observation_data
                data["screenshot"] = task.screenshot
            data["screen_state"] = state
        return data

    def list_tasks(self) -> list[dict[str, Any]]:
        self._expire_stale_sync()
        return [
            self.public_dict(t)
            for t in sorted(self._tasks.values(), key=lambda t: t.created_at, reverse=True)
        ]
