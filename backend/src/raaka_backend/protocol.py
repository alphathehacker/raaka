# SPDX-License-Identifier: Apache-2.0
"""Shared versioned WebSocket protocol models (must stay aligned with Kotlin ProtocolModels.kt).

Protocol version: "1.0"
Documentation: docs/PROTOCOL.md
Shared test vectors: shared/protocol_fixtures/*.json
"""

from __future__ import annotations

from datetime import datetime, timezone
from enum import StrEnum
from typing import Any, Literal
from uuid import uuid4

from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator

from . import PROTOCOL_VERSION


class _WireModel(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)


class MessageType(StrEnum):
    DEVICE_REGISTER = "device.register"
    DEVICE_REGISTERED = "device.registered"
    CONNECTION_STATUS = "connection.status"
    HEARTBEAT_PING = "heartbeat.ping"
    HEARTBEAT_PONG = "heartbeat.pong"
    CONTROLLER_ACTION = "controller.action"
    CONTROLLER_RESULT = "controller.result"
    SCREEN_STATE = "screen.state"
    VERIFICATION_RESULT = "verification.result"
    TASK_START = "task.start"
    TASK_STATUS = "task.status"
    TASK_PLAN = "task.plan"
    TASK_APPROVAL_REQUEST = "task.approval_request"
    TASK_APPROVAL_RESPONSE = "task.approval_response"
    TASK_RESULT = "task.result"
    TASK_CANCEL = "task.cancel"
    TASK_CANCELLED = "task.cancelled"
    ERROR = "error"


class ErrorCode(StrEnum):
    INVALID_MESSAGE = "INVALID_MESSAGE"
    UNSUPPORTED_VERSION = "UNSUPPORTED_VERSION"
    UNKNOWN_MESSAGE_TYPE = "UNKNOWN_MESSAGE_TYPE"
    UNAUTHORIZED = "UNAUTHORIZED"
    DEVICE_NOT_CONNECTED = "DEVICE_NOT_CONNECTED"
    SESSION_NOT_FOUND = "SESSION_NOT_FOUND"
    ACTION_TIMEOUT = "ACTION_TIMEOUT"
    ACTION_CANCELLED = "ACTION_CANCELLED"
    STATE_STALE = "STATE_STALE"
    PERMISSION_REQUIRED = "PERMISSION_REQUIRED"
    CONFIRMATION_REQUIRED = "CONFIRMATION_REQUIRED"
    POLICY_BLOCKED = "POLICY_BLOCKED"
    SECURE_SCREEN = "SECURE_SCREEN"
    NOT_IMPLEMENTED = "NOT_IMPLEMENTED"
    INTERNAL_ERROR = "INTERNAL_ERROR"


class ConnectionStatus(StrEnum):
    CONNECTING = "connecting"
    CONNECTED = "connected"
    RECONNECTING = "reconnecting"
    DISCONNECTED = "disconnected"


class AndroidActionType(StrEnum):
    """The 14 structured actions specified in the Phase 0 Architecture Report."""

    GET_SCREEN_STATE = "get_screen_state"
    CAPTURE_SCREENSHOT = "capture_screenshot"
    GET_ACCESSIBILITY_TREE = "get_accessibility_tree"
    LIST_INSTALLED_APPS = "list_installed_apps"
    OPEN_APP = "open_app"
    TAP_ELEMENT = "tap_element"
    TAP_COORDINATES = "tap_coordinates"
    SWIPE = "swipe"
    SCROLL = "scroll"
    TYPE_TEXT = "type_text"
    PRESS_BACK = "press_back"
    PRESS_HOME = "press_home"
    WAIT = "wait"
    VERIFY_SCREEN_STATE = "verify_screen_state"


class DeviceCapabilities(_WireModel):
    accessibility_enabled: bool = False
    media_projection_ready: bool = False
    microphone_granted: bool = False
    notifications_granted: bool = False


class DeviceRegisterPayload(_WireModel):
    device_id: str = Field(min_length=1, max_length=128)
    device_model: str = Field(min_length=1, max_length=128)
    manufacturer: str = Field(default="", max_length=128)
    android_version: str = Field(min_length=1, max_length=32)
    sdk_int: int = Field(ge=21, le=60)
    app_version: str = Field(min_length=1, max_length=32)
    supported_languages: list[str] = Field(default_factory=list)
    capabilities: DeviceCapabilities = Field(default_factory=DeviceCapabilities)


class DeviceRegisteredPayload(_WireModel):
    session_id: str = Field(min_length=1, max_length=128)
    server_version: str = Field(min_length=1, max_length=32)
    heartbeat_interval_seconds: float = Field(gt=0)
    connection_status: ConnectionStatus = ConnectionStatus.CONNECTED


class ConnectionStatusPayload(_WireModel):
    connection_status: ConnectionStatus
    reason: str | None = None


class HeartbeatPayload(_WireModel):
    seq: int = Field(ge=0)
    connection_status: ConnectionStatus = ConnectionStatus.CONNECTED


class ErrorPayload(_WireModel):
    code: ErrorCode
    message: str = Field(min_length=1, max_length=1024)
    retryable: bool = False
    uncertain: bool = False
    details: dict[str, Any] = Field(default_factory=dict)


class ScreenStatePayload(_WireModel):
    state_id: str = Field(min_length=1, max_length=128)
    package_name: str = Field(default="", max_length=256)
    activity_name: str | None = None
    width_px: int = Field(ge=0)
    height_px: int = Field(ge=0)
    orientation: Literal["portrait", "landscape", "unknown"] = "unknown"
    is_secure: bool = False
    captured_at: str = Field(min_length=1, max_length=64)
    tree_summary: str = ""
    has_screenshot: bool = False


class ActionRequestPayload(_WireModel):
    action_id: str = Field(min_length=1, max_length=128)
    action: AndroidActionType
    state_id: str | None = None
    arguments: dict[str, Any] = Field(default_factory=dict)
    timeout_ms: int = Field(default=10_000, ge=100, le=120_000)
    requires_confirmation: bool = False


class ActionResultPayload(_WireModel):
    action_id: str = Field(min_length=1, max_length=128)
    action: AndroidActionType
    ok: bool
    executed: bool
    duration_ms: int = Field(ge=0)
    screen_state: ScreenStatePayload | None = None
    data: dict[str, Any] = Field(default_factory=dict)
    warnings: list[str] = Field(default_factory=list)
    error: ErrorPayload | None = None


class VerificationResultPayload(_WireModel):
    verification_id: str = Field(min_length=1, max_length=128)
    state_id: str = Field(min_length=1, max_length=128)
    verified: bool
    expected_summary: str = Field(min_length=1, max_length=1024)
    observed_summary: str = Field(min_length=1, max_length=1024)
    evidence_ids: list[str] = Field(default_factory=list)
    mismatch_reason: str | None = None


class TaskStartPayload(_WireModel):
    query: str = Field(min_length=1, max_length=2048)
    language: str = Field(default="en-IN", min_length=2, max_length=16)


class TaskStatusPayload(_WireModel):
    status: str = Field(min_length=1, max_length=64)
    reason: str | None = None
    summary: str = ""


class TaskPlanPayload(_WireModel):
    steps: list[dict[str, Any]] = Field(default_factory=list)


class TaskApprovalRequestPayload(_WireModel):
    request_id: str = Field(min_length=1, max_length=128)
    kind: str = Field(default="approval", min_length=1, max_length=64)
    prompt: str = Field(min_length=1, max_length=1024)
    details: dict[str, Any] = Field(default_factory=dict)


class TaskApprovalResponsePayload(_WireModel):
    request_id: str = Field(min_length=1, max_length=128)
    decision: Literal["approve", "deny"] | None = None
    answer: str | None = None


class TaskResultPayload(_WireModel):
    status: str = Field(min_length=1, max_length=64)
    verified: bool = False
    conclusion: str = ""
    error: str | None = None


class TaskCancelPayload(_WireModel):
    reason: str = Field(min_length=1, max_length=256)
    force: bool = False


class TaskCancelledPayload(_WireModel):
    cancelled: bool
    reason: str = Field(min_length=1, max_length=256)


class ProtocolEnvelope(_WireModel):
    """Canonical outer envelope shared across Python backend and Kotlin Android app."""

    protocol_version: str = Field(default=PROTOCOL_VERSION)
    message_id: str = Field(default_factory=lambda: f"msg-{uuid4().hex}")
    type: MessageType
    timestamp: str = Field(default_factory=lambda: datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"))
    device_id: str | None = None
    session_id: str | None = None
    task_id: str | None = None
    payload: dict[str, Any] = Field(default_factory=dict)

    @field_validator("protocol_version")
    @classmethod
    def check_version(cls, value: str) -> str:
        if value != PROTOCOL_VERSION:
            raise ValueError(f"Unsupported protocol_version '{value}'; expected '{PROTOCOL_VERSION}'")
        return value


PAYLOAD_MODELS: dict[MessageType, type[_WireModel]] = {
    MessageType.DEVICE_REGISTER: DeviceRegisterPayload,
    MessageType.DEVICE_REGISTERED: DeviceRegisteredPayload,
    MessageType.CONNECTION_STATUS: ConnectionStatusPayload,
    MessageType.HEARTBEAT_PING: HeartbeatPayload,
    MessageType.HEARTBEAT_PONG: HeartbeatPayload,
    MessageType.CONTROLLER_ACTION: ActionRequestPayload,
    MessageType.CONTROLLER_RESULT: ActionResultPayload,
    MessageType.SCREEN_STATE: ScreenStatePayload,
    MessageType.VERIFICATION_RESULT: VerificationResultPayload,
    MessageType.TASK_START: TaskStartPayload,
    MessageType.TASK_STATUS: TaskStatusPayload,
    MessageType.TASK_PLAN: TaskPlanPayload,
    MessageType.TASK_APPROVAL_REQUEST: TaskApprovalRequestPayload,
    MessageType.TASK_APPROVAL_RESPONSE: TaskApprovalResponsePayload,
    MessageType.TASK_RESULT: TaskResultPayload,
    MessageType.TASK_CANCEL: TaskCancelPayload,
    MessageType.TASK_CANCELLED: TaskCancelledPayload,
    MessageType.ERROR: ErrorPayload,
}


class ProtocolError(ValueError):
    """Structured error raised when parsing or validating wire messages."""

    def __init__(self, code: ErrorCode, message: str, *, retryable: bool = False, details: dict[str, Any] | None = None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.retryable = retryable
        self.details = details or {}

    def to_envelope(
        self,
        *,
        device_id: str | None = None,
        session_id: str | None = None,
        task_id: str | None = None,
    ) -> ProtocolEnvelope:
        return make_envelope(
            MessageType.ERROR,
            ErrorPayload(
                code=self.code,
                message=self.message,
                retryable=self.retryable,
                uncertain=False,
                details=self.details,
            ),
            device_id=device_id,
            session_id=session_id,
            task_id=task_id,
        )


def make_envelope(
    message_type: MessageType,
    payload: _WireModel,
    *,
    device_id: str | None = None,
    session_id: str | None = None,
    task_id: str | None = None,
    message_id: str | None = None,
    timestamp: str | None = None,
) -> ProtocolEnvelope:
    """Build a validated ProtocolEnvelope from a typed payload model."""
    return ProtocolEnvelope(
        protocol_version=PROTOCOL_VERSION,
        message_id=message_id or f"msg-{uuid4().hex}",
        type=message_type,
        timestamp=timestamp or datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        device_id=device_id,
        session_id=session_id,
        task_id=task_id,
        payload=payload.model_dump(mode="json"),
    )


def parse_envelope(raw: dict[str, Any] | str | bytes) -> tuple[ProtocolEnvelope, _WireModel]:
    """Parse and strictly validate both envelope and typed payload."""
    try:
        if isinstance(raw, (str, bytes)):
            envelope = ProtocolEnvelope.model_validate_json(raw)
        elif isinstance(raw, dict):
            if "protocol_version" in raw and raw["protocol_version"] != PROTOCOL_VERSION:
                raise ProtocolError(
                    ErrorCode.UNSUPPORTED_VERSION,
                    f"Unsupported protocol_version '{raw['protocol_version']}'; expected '{PROTOCOL_VERSION}'.",
                )
            if "type" in raw and raw["type"] not in {m.value for m in MessageType}:
                raise ProtocolError(
                    ErrorCode.UNKNOWN_MESSAGE_TYPE,
                    f"Unknown message type '{raw['type']}'.",
                )
            envelope = ProtocolEnvelope.model_validate(raw)
        else:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, "Expected JSON object, string, or bytes.")
    except ProtocolError:
        raise
    except ValidationError as exc:
        # Distinguish unsupported version vs unknown type when JSON string input fails.
        for err in exc.errors(include_input=False):
            loc = err.get("loc", ())
            if loc == ("protocol_version",):
                raise ProtocolError(ErrorCode.UNSUPPORTED_VERSION, err.get("msg", "Unsupported protocol version.")) from None
            if loc == ("type",):
                raise ProtocolError(ErrorCode.UNKNOWN_MESSAGE_TYPE, err.get("msg", "Unknown message type.")) from None
        raise ProtocolError(ErrorCode.INVALID_MESSAGE, "Invalid protocol envelope.") from None

    model_cls = PAYLOAD_MODELS[envelope.type]
    try:
        payload = model_cls.model_validate(envelope.payload)
    except ValidationError as exc:
        fields = ", ".join(".".join(str(p) for p in e["loc"]) for e in exc.errors(include_input=False))
        raise ProtocolError(
            ErrorCode.INVALID_MESSAGE,
            f"Invalid payload for '{envelope.type.value}': {fields or 'validation failed'}.",
        ) from None
    return envelope, payload
