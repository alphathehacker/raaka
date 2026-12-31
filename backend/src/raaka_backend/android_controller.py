# SPDX-License-Identifier: Apache-2.0
"""Phase 1 Android Controller foundation boundary.

Defines the structured action dispatch interface connecting future NOCA android_use
tools to the WebSocket SessionManager. Full Android-side execution of AccessibilityService
and MediaProjection actions belongs to Phase 2.
"""

from __future__ import annotations

from typing import Any
from uuid import uuid4

from .protocol import (
    ActionRequestPayload,
    ActionResultPayload,
    AndroidActionType,
    ErrorCode,
    ProtocolError,
)
from .safety import classify_action
from .session import SessionManager


class AndroidControllerFoundation:
    """Dispatches validated structured actions to a connected Android session."""

    def __init__(self, sessions: SessionManager, *, default_timeout_ms: int = 10_000):
        self.sessions = sessions
        self.default_timeout_ms = default_timeout_ms

    @staticmethod
    def supported_actions() -> list[str]:
        return [action.value for action in AndroidActionType]

    async def execute(
        self,
        session_id: str,
        action: AndroidActionType,
        *,
        arguments: dict[str, Any] | None = None,
        state_id: str | None = None,
        task_id: str | None = None,
        timeout_ms: int | None = None,
        user_approved: bool = False,
        action_id: str | None = None,
    ) -> ActionResultPayload:
        args = arguments or {}
        decision = classify_action(action, args)
        if decision.blocked:
            raise ProtocolError(ErrorCode.POLICY_BLOCKED, decision.reason)
        if decision.requires_confirmation and not user_approved:
            raise ProtocolError(
                ErrorCode.CONFIRMATION_REQUIRED,
                decision.reason,
                details={"action": action.value},
            )
        request = ActionRequestPayload(
            # Callers may pre-generate the id so on-device approval can grant
            # exactly this action (LocalSafetyGuard keys approval by action_id).
            action_id=action_id or f"act-{uuid4().hex[:12]}",
            action=action,
            state_id=state_id,
            arguments=args,
            timeout_ms=timeout_ms or self.default_timeout_ms,
            requires_confirmation=decision.requires_confirmation,
        )
        return await self.sessions.send_action(session_id, request, task_id=task_id)
