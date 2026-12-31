# SPDX-License-Identifier: Apache-2.0
"""Device connection, session state, heartbeat, and action correlation foundation."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any
from uuid import uuid4

from .protocol import (
    ActionRequestPayload,
    ActionResultPayload,
    ConnectionStatus,
    DeviceRegisterPayload,
    ErrorCode,
    MessageType,
    ProtocolError,
    ScreenStatePayload,
    ScreenStateUpdatePayload,
    make_envelope,
)


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


@dataclass
class DeviceSession:
    session_id: str
    device_id: str
    device_info: DeviceRegisterPayload
    websocket: Any
    connected_at: datetime = field(default_factory=_utc_now)
    last_heartbeat_at: datetime = field(default_factory=_utc_now)
    last_heartbeat_seq: int = 0
    connection_status: ConnectionStatus = ConnectionStatus.CONNECTED
    active_task_id: str | None = None
    last_screen_state: ScreenStatePayload | None = None
    pending_actions: dict[str, asyncio.Future[ActionResultPayload]] = field(default_factory=dict)

    def to_summary(self) -> dict[str, Any]:
        return {
            "session_id": self.session_id,
            "device_id": self.device_id,
            "device_model": self.device_info.device_model,
            "android_version": self.device_info.android_version,
            "sdk_int": self.device_info.sdk_int,
            "app_version": self.device_info.app_version,
            "connection_status": self.connection_status.value,
            "connected_at": self.connected_at.isoformat(),
            "last_heartbeat_at": self.last_heartbeat_at.isoformat(),
            "last_heartbeat_seq": self.last_heartbeat_seq,
            "active_task_id": self.active_task_id,
            "last_state_id": self.last_screen_state.state_id if self.last_screen_state else None,
        }


@dataclass
class LatestScreen:
    """Latest continuous screen-awareness update for one device (memory only)."""

    device_id: str
    session_id: str
    payload: ScreenStateUpdatePayload
    received_at: datetime = field(default_factory=_utc_now)

    def to_dict(self, *, now: datetime | None = None, stale_after_seconds: float = 15.0) -> dict[str, Any]:
        age = max(0.0, ((now or _utc_now()) - self.received_at).total_seconds())
        screen = self.payload.model_dump(mode="json")
        if screen.get("redacted") or screen.get("is_secure"):
            screen["tree_summary"] = ""
            screen["nodes"] = []
        return {
            "available": True,
            "device_id": self.device_id,
            "session_id": self.session_id,
            "received_at": self.received_at.isoformat(),
            "age_seconds": round(age, 3),
            "stale": age > stale_after_seconds,
            "screen": screen,
        }


class SessionManager:
    """In-memory registry for active Android WebSocket sessions (Phase 1 foundation)."""

    def __init__(self, *, action_timeout_seconds: float = 30.0):
        self.action_timeout_seconds = action_timeout_seconds
        self._sessions: dict[str, DeviceSession] = {}
        self._device_to_session: dict[str, str] = {}
        self._latest_screen_by_device: dict[str, LatestScreen] = {}

    def register(self, info: DeviceRegisterPayload, websocket: Any) -> DeviceSession:
        # Replace stale session for the same device_id cleanly.
        previous_id = self._device_to_session.get(info.device_id)
        if previous_id is not None:
            self.unregister(previous_id)
        session_id = f"sess-{uuid4().hex[:16]}"
        session = DeviceSession(
            session_id=session_id,
            device_id=info.device_id,
            device_info=info,
            websocket=websocket,
        )
        self._sessions[session_id] = session
        self._device_to_session[info.device_id] = session_id
        return session

    def unregister(self, session_id: str) -> DeviceSession | None:
        session = self._sessions.pop(session_id, None)
        if session is None:
            return None
        if self._device_to_session.get(session.device_id) == session_id:
            self._device_to_session.pop(session.device_id, None)
        latest = self._latest_screen_by_device.get(session.device_id)
        if latest is not None and latest.session_id == session_id:
            self._latest_screen_by_device.pop(session.device_id, None)
        session.connection_status = ConnectionStatus.DISCONNECTED
        for action_id, future in list(session.pending_actions.items()):
            if not future.done():
                future.set_exception(
                    ProtocolError(
                        ErrorCode.DEVICE_NOT_CONNECTED,
                        f"Device disconnected while action '{action_id}' was pending.",
                        retryable=True,
                    )
                )
        session.pending_actions.clear()
        return session

    def get(self, session_id: str) -> DeviceSession | None:
        return self._sessions.get(session_id)

    def get_by_device(self, device_id: str) -> DeviceSession | None:
        sid = self._device_to_session.get(device_id)
        return self._sessions.get(sid) if sid else None

    def list_sessions(self) -> list[dict[str, Any]]:
        return [session.to_summary() for session in self._sessions.values()]

    def record_heartbeat(self, session_id: str, seq: int) -> DeviceSession:
        session = self._sessions.get(session_id)
        if session is None:
            raise ProtocolError(ErrorCode.SESSION_NOT_FOUND, f"Unknown session '{session_id}'.")
        session.last_heartbeat_at = _utc_now()
        session.last_heartbeat_seq = seq
        session.connection_status = ConnectionStatus.CONNECTED
        return session

    def update_screen_state(self, session_id: str, screen_state: ScreenStatePayload) -> DeviceSession:
        session = self._sessions.get(session_id)
        if session is None:
            raise ProtocolError(ErrorCode.SESSION_NOT_FOUND, f"Unknown session '{session_id}'.")
        session.last_screen_state = screen_state
        return session

    def update_screen_update(
        self, session_id: str, payload: ScreenStateUpdatePayload
    ) -> LatestScreen:
        session = self._sessions.get(session_id)
        if session is None:
            raise ProtocolError(ErrorCode.SESSION_NOT_FOUND, f"Unknown session '{session_id}'.")
        # Defence in depth: never retain tree text for redacted/secure screens,
        # even if a client mistakenly sends it.
        if payload.redacted or payload.is_secure:
            payload = payload.model_copy(update={"tree_summary": "", "nodes": [], "redacted": True})
        latest = LatestScreen(device_id=session.device_id, session_id=session_id, payload=payload)
        self._latest_screen_by_device[session.device_id] = latest
        # Fresh initial state for the next dispatched task (no observation wait).
        session.last_screen_state = ScreenStatePayload(
            state_id=payload.state_id,
            package_name=payload.package_name,
            activity_name=payload.activity_name,
            width_px=payload.width_px,
            height_px=payload.height_px,
            orientation=payload.orientation,
            is_secure=payload.is_secure or payload.redacted,
            captured_at=payload.captured_at,
            tree_summary=payload.tree_summary,
            has_screenshot=False,
        )
        return latest

    def latest_screen(
        self,
        *,
        device_id: str | None = None,
        session_id: str | None = None,
        now: datetime | None = None,
    ) -> dict[str, Any]:
        latest: LatestScreen | None = None
        if session_id:
            session = self._sessions.get(session_id)
            if session is not None:
                candidate = self._latest_screen_by_device.get(session.device_id)
                if candidate is not None and candidate.session_id == session_id:
                    latest = candidate
        elif device_id:
            latest = self._latest_screen_by_device.get(device_id)
        elif len(self._latest_screen_by_device) == 1:
            latest = next(iter(self._latest_screen_by_device.values()))
        elif len(self._latest_screen_by_device) > 1:
            # Ambiguous: caller must name a device/session.
            return {
                "available": False,
                "reason": "multiple_devices",
                "device_ids": sorted(self._latest_screen_by_device),
            }
        if latest is None:
            return {"available": False, "reason": "no_screen_update_yet"}
        return latest.to_dict(now=now)

    def latest_screen_entry(
        self, *, device_id: str | None = None, session_id: str | None = None
    ) -> LatestScreen | None:
        if session_id:
            session = self._sessions.get(session_id)
            if session is None:
                return None
            candidate = self._latest_screen_by_device.get(session.device_id)
            return candidate if candidate is not None and candidate.session_id == session_id else None
        if device_id:
            return self._latest_screen_by_device.get(device_id)
        if len(self._latest_screen_by_device) == 1:
            return next(iter(self._latest_screen_by_device.values()))
        return None

    def resolve_action_result(self, session_id: str, result: ActionResultPayload) -> bool:
        session = self._sessions.get(session_id)
        if session is None:
            return False
        if result.screen_state is not None:
            session.last_screen_state = result.screen_state
        future = session.pending_actions.pop(result.action_id, None)
        if future is not None and not future.done():
            future.set_result(result)
            return True
        return False

    def cancel_session_actions(self, session_id: str, reason: str) -> int:
        session = self._sessions.get(session_id)
        if session is None:
            return 0
        cancelled = 0
        for action_id, future in list(session.pending_actions.items()):
            if not future.done():
                future.set_exception(
                    ProtocolError(
                        ErrorCode.ACTION_CANCELLED,
                        f"Action '{action_id}' cancelled: {reason}",
                        retryable=False,
                    )
                )
                cancelled += 1
        session.pending_actions.clear()
        session.active_task_id = None
        return cancelled

    async def send_action(
        self,
        session_id: str,
        request: ActionRequestPayload,
        *,
        task_id: str | None = None,
    ) -> ActionResultPayload:
        session = self._sessions.get(session_id)
        if session is None:
            raise ProtocolError(ErrorCode.DEVICE_NOT_CONNECTED, f"Session '{session_id}' is not connected.")
        loop = asyncio.get_running_loop()
        future: asyncio.Future[ActionResultPayload] = loop.create_future()
        session.pending_actions[request.action_id] = future
        envelope = make_envelope(
            MessageType.CONTROLLER_ACTION,
            request,
            device_id=session.device_id,
            session_id=session.session_id,
            task_id=task_id,
        )
        await session.websocket.send_text(envelope.model_dump_json())
        timeout_s = min(request.timeout_ms / 1000.0, self.action_timeout_seconds)
        try:
            return await asyncio.wait_for(future, timeout=timeout_s)
        except asyncio.TimeoutError:
            session.pending_actions.pop(request.action_id, None)
            raise ProtocolError(
                ErrorCode.ACTION_TIMEOUT,
                f"Action '{request.action_id}' timed out after {timeout_s:.1f}s.",
                retryable=False,
            ) from None
