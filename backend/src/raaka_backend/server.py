# SPDX-License-Identifier: Apache-2.0
"""FastAPI application factory, REST task APIs, and authenticated WebSocket gateway (Phase 3)."""

from __future__ import annotations

from contextlib import asynccontextmanager
import logging
from typing import Any, Literal

from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from . import PROTOCOL_VERSION, __version__
from .agent_bridge import AgentBridge
from .android_controller import AndroidControllerFoundation
from .auth import extract_bearer_token, muse_relay_configured, verify_bearer_token, verify_muse_relay_token
from .config import RaakaSettings, load_settings
from .logging_setup import configure_logging, log_event
from .noca_adapter import NOCAAdapterBoundary
from .protocol import (
    ActionResultPayload,
    AndroidActionType,
    ConnectionStatus,
    DeviceRegisteredPayload,
    DeviceRegisterPayload,
    ErrorCode,
    ErrorPayload,
    HeartbeatPayload,
    MessageType,
    ProtocolError,
    ScreenStatePayload,
    NotificationUpdatePayload,
    ScreenStateUpdatePayload,
    TaskApprovalResponsePayload,
    TaskCancelledPayload,
    TaskCancelPayload,
    TaskStartPayload,
    make_envelope,
    parse_envelope,
)
from .provider_manager import ProviderManager
from .providers import ProviderAuthError, ProviderError
from .session import SessionManager

logger = logging.getLogger("raaka.server")


class HealthResponse(BaseModel):
    ok: bool = True
    status: str = "healthy"
    service: str = "raaka-backend"
    version: str = __version__
    protocol_version: str = PROTOCOL_VERSION
    environment: str
    phase: str = "phase_3_noca_integration"
    connected_devices: int
    llm_configured: bool
    noca_integrated: bool = True


class StartTaskRequest(BaseModel):
    session_id: str = Field(min_length=1, max_length=128)
    query: str = Field(min_length=1, max_length=2048)
    language: str = Field(default="en-IN", min_length=2, max_length=16)
    task_id: str | None = None


class RespondTaskRequest(BaseModel):
    request_id: str = Field(min_length=1, max_length=128)
    decision: Literal["approve", "deny"] | None = None
    answer: str | None = None


class ProviderUpsertRequest(BaseModel):
    provider_id: str | None = Field(default=None, max_length=64)
    kind: Literal["gemini", "openai", "nvidia_nim", "ollama", "custom_openai", "muse_relay"]
    model: str = Field(default="muse", max_length=160)
    display_name: str | None = Field(default=None, max_length=80)
    base_url: str | None = Field(default=None, max_length=512)
    api_key: str | None = Field(default=None, max_length=512)
    clear_api_key: bool = False
    activate: bool = False
    validate_now: bool = False


class RelayClaimRequest(BaseModel):
    task_id: str | None = Field(default=None, max_length=128)


class RelayDispatchRequest(BaseModel):
    goal: str = Field(min_length=1, max_length=2048)
    language: str = Field(default="en-IN", min_length=2, max_length=16)
    session_id: str | None = Field(default=None, max_length=128)
    device_id: str | None = Field(default=None, max_length=128)


class RelayActionRequest(BaseModel):
    claim_id: str = Field(min_length=1, max_length=128)
    action: AndroidActionType
    arguments: dict[str, Any] = Field(default_factory=dict)
    state_id: str | None = Field(default=None, max_length=128)
    timeout_ms: int | None = Field(default=None, ge=100, le=120_000)


class RelayBatchAction(BaseModel):
    action: AndroidActionType
    arguments: dict[str, Any] = Field(default_factory=dict)
    state_id: str | None = Field(default=None, max_length=128)
    timeout_ms: int | None = Field(default=None, ge=100, le=120_000)


class RelayActionBatchRequest(BaseModel):
    claim_id: str = Field(min_length=1, max_length=128)
    actions: list[RelayBatchAction] = Field(min_length=1, max_length=10)



class RelayShortcutRequest(BaseModel):
    name: str = Field(min_length=1, max_length=128)
    actions: list[RelayBatchAction] = Field(min_length=1, max_length=10)


class RelayTaskMemoryRecordRequest(BaseModel):
    goal: str = Field(min_length=1, max_length=500)
    actions: list[RelayBatchAction] = Field(min_length=1, max_length=10)
    outcome: Literal["succeeded", "failed"] = "succeeded"
    duration_ms: int | None = Field(default=None, ge=0, le=3_600_000)

class RelayAskUserRequest(BaseModel):
    claim_id: str = Field(min_length=1, max_length=128)
    prompt: str = Field(min_length=1, max_length=1024)


class RelayFinishRequest(BaseModel):
    claim_id: str = Field(min_length=1, max_length=128)
    status: Literal["succeeded", "failed"]
    conclusion: str = Field(min_length=1, max_length=2048)
    verified: bool = False


def _http_error_envelope(code: ErrorCode, message: str, *, details: dict[str, Any] | None = None) -> dict[str, Any]:
    return {
        "ok": False,
        "error": ErrorPayload(code=code, message=message, details=details or {}).model_dump(mode="json"),
    }


def create_app(
    settings: RaakaSettings | None = None,
    *,
    planner_model: Any = None,
    executor_model: Any = None,
    provider_transport: Any = None,
) -> FastAPI:
    cfg = settings or load_settings()
    configure_logging(cfg.logging)

    sessions = SessionManager(action_timeout_seconds=cfg.server.action_timeout_seconds)
    controller = AndroidControllerFoundation(
        sessions,
        default_timeout_ms=int(cfg.server.action_timeout_seconds * 1000),
    )
    noca_boundary = NOCAAdapterBoundary(cfg.noca.repo_path or None)
    provider_manager = ProviderManager(cfg, transport=provider_transport)
    agent_bridge = AgentBridge(
        cfg,
        sessions,
        controller,
        provider_manager=provider_manager,
        planner_model=planner_model,
        executor_model=executor_model,
    )

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        log_event(
            logger,
            logging.INFO,
            "Raaka backend starting",
            version=__version__,
            protocol_version=PROTOCOL_VERSION,
            environment=cfg.environment,
            tls_enabled=cfg.server.tls_enabled,
            noca_integrated=True,
        )
        yield
        for item in sessions.list_sessions():
            sessions.unregister(item["session_id"])
        log_event(logger, logging.INFO, "Raaka backend stopped")

    app = FastAPI(
        title="Raaka Backend API",
        version=__version__,
        description="Raaka Android AI Phone Agent backend powered by adapted NVIDIA NOCA (android_use).",
        lifespan=lifespan,
    )
    app.state.settings = cfg
    app.state.sessions = sessions
    app.state.controller = controller
    app.state.noca_boundary = noca_boundary
    app.state.provider_manager = provider_manager
    app.state.agent_bridge = agent_bridge
    app.state.muse_relay = agent_bridge.muse_relay

    @app.exception_handler(HTTPException)
    async def http_exception_handler(_request: Request, exc: HTTPException) -> JSONResponse:
        code = {
            401: ErrorCode.UNAUTHORIZED,
            403: ErrorCode.POLICY_BLOCKED,
            409: ErrorCode.STATE_STALE,
            503: ErrorCode.NOT_IMPLEMENTED,
        }.get(exc.status_code, ErrorCode.INTERNAL_ERROR)
        return JSONResponse(
            status_code=exc.status_code,
            content=_http_error_envelope(code, str(exc.detail)),
        )

    @app.exception_handler(ProviderAuthError)
    async def provider_auth_exception_handler(_request: Request, exc: ProviderAuthError) -> JSONResponse:
        return JSONResponse(
            status_code=exc.status_code or 401,
            content=_http_error_envelope(ErrorCode.UNAUTHORIZED, exc.message),
        )

    @app.exception_handler(ProviderError)
    async def provider_exception_handler(_request: Request, exc: ProviderError) -> JSONResponse:
        status = 404 if exc.code == "PROVIDER_NOT_FOUND" else 400
        return JSONResponse(
            status_code=status,
            content=_http_error_envelope(ErrorCode.INVALID_MESSAGE, exc.message, details={"provider_error": exc.code}),
        )

    @app.exception_handler(ProtocolError)
    async def protocol_exception_handler(_request: Request, exc: ProtocolError) -> JSONResponse:
        status = {
            ErrorCode.UNAUTHORIZED: 401,
            ErrorCode.POLICY_BLOCKED: 403,
            ErrorCode.SECURE_SCREEN: 403,
            ErrorCode.DEVICE_NOT_CONNECTED: 409,
            ErrorCode.STATE_STALE: 409,
            ErrorCode.CONFIRMATION_REQUIRED: 409,
            ErrorCode.NOT_IMPLEMENTED: 503,
        }.get(exc.code, 400)
        return JSONResponse(
            status_code=status,
            content=_http_error_envelope(exc.code, exc.message, details=exc.details),
        )

    @app.exception_handler(Exception)
    async def unhandled_exception_handler(_request: Request, _exc: Exception) -> JSONResponse:
        log_event(logger, logging.ERROR, "Unhandled HTTP error")
        return JSONResponse(
            status_code=500,
            content=_http_error_envelope(ErrorCode.INTERNAL_ERROR, "Internal server error."),
        )

    def _require_http_auth(request: Request) -> None:
        token = extract_bearer_token(request.headers)
        if not verify_bearer_token(token, cfg.auth):
            raise HTTPException(status_code=401, detail="Invalid or missing bearer token.")

    def _require_muse_relay_auth(request: Request) -> None:
        # Separate Muse-side auth: the device bearer token must never pass here.
        if not muse_relay_configured(cfg.auth):
            raise HTTPException(
                status_code=503,
                detail="Muse relay token is not configured on the backend.",
            )
        token = extract_bearer_token(request.headers)
        if not verify_muse_relay_token(token, cfg.auth):
            raise HTTPException(status_code=401, detail="Invalid or missing Muse relay token.")

    @app.get("/health", response_model=HealthResponse)
    async def health() -> HealthResponse:
        llm_info = provider_manager.describe_active()
        return HealthResponse(
            environment=cfg.environment,
            connected_devices=len(sessions.list_sessions()),
            llm_configured=bool(llm_info["configured"]),
        )

    @app.get("/api/v1/info")
    async def api_info(request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        return {
            "ok": True,
            "data": {
                "service": "raaka-backend",
                "version": __version__,
                "protocol_version": PROTOCOL_VERSION,
                "phase": "phase_3_noca_integration",
                "config": cfg.redacted_summary(),
                "llm": provider_manager.describe_active(),
                "supported_actions": controller.supported_actions(),
                "noca_boundary": noca_boundary.inspect_upstream(),
            },
        }

    @app.get("/api/v1/providers")
    async def list_providers(request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        return {"ok": True, "data": provider_manager.overview()}

    @app.post("/api/v1/providers")
    async def upsert_provider(body: ProviderUpsertRequest, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        data = await provider_manager.upsert_provider(
            provider_id=body.provider_id,
            kind=body.kind,
            model=body.model,
            display_name=body.display_name,
            base_url=body.base_url,
            api_key=body.api_key,
            clear_api_key=body.clear_api_key,
            activate=body.activate,
            validate_now=body.validate_now,
        )
        log_event(
            logger,
            logging.INFO,
            "LLM provider updated",
            provider_id=data["provider_id"],
            kind=data["kind"],
            verified=data["verified"],
            has_api_key=data["has_api_key"],
        )
        return {"ok": True, "data": data}

    @app.put("/api/v1/providers/{provider_id}")
    async def update_provider(provider_id: str, body: ProviderUpsertRequest, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        data = await provider_manager.upsert_provider(
            provider_id=provider_id,
            kind=body.kind,
            model=body.model,
            display_name=body.display_name,
            base_url=body.base_url,
            api_key=body.api_key,
            clear_api_key=body.clear_api_key,
            activate=body.activate,
            validate_now=body.validate_now,
        )
        log_event(
            logger,
            logging.INFO,
            "LLM provider replaced",
            provider_id=data["provider_id"],
            kind=data["kind"],
            verified=data["verified"],
            has_api_key=data["has_api_key"],
        )
        return {"ok": True, "data": data}

    @app.delete("/api/v1/providers/{provider_id}")
    async def delete_provider(provider_id: str, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        data = provider_manager.delete_provider(provider_id)
        log_event(logger, logging.INFO, "LLM provider revoked", provider_id=provider_id)
        return {"ok": True, "data": data}

    @app.post("/api/v1/providers/{provider_id}/test")
    async def test_provider(provider_id: str, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        result = await provider_manager.test_provider(provider_id)
        provider_info = provider_manager.get_provider(provider_id)
        log_event(
            logger,
            logging.INFO,
            "LLM provider connectivity tested",
            provider_id=provider_id,
            status=result.status,
            ok=result.ok,
        )
        return {"ok": True, "data": {"test": result.to_dict(), "provider": provider_info}}

    @app.post("/api/v1/providers/{provider_id}/activate")
    async def activate_provider(provider_id: str, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        data = provider_manager.set_active(provider_id)
        log_event(
            logger,
            logging.INFO,
            "LLM active provider switched",
            provider_id=provider_id,
            kind=data["kind"],
        )
        return {"ok": True, "data": data}

    @app.get("/api/v1/sessions")
    async def list_sessions(request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        return {"ok": True, "data": {"sessions": sessions.list_sessions()}}

    @app.post("/api/v1/tasks")
    async def start_task(body: StartTaskRequest, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        data = await agent_bridge.start_task(
            body.session_id,
            body.query,
            task_id=body.task_id,
            language=body.language,
        )
        return {"ok": True, "data": data}

    @app.get("/api/v1/skills")
    async def list_skills(request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        return {"ok": True, "data": {"skills": agent_bridge.loaded_skills()}}

    @app.get("/api/v1/tasks")
    async def list_tasks(request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        return {"ok": True, "data": {"tasks": agent_bridge.list_tasks()}}

    @app.delete("/api/v1/tasks")
    async def clear_tasks(request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        return {"ok": True, "data": agent_bridge.clear_history()}

    @app.get("/api/v1/tasks/{task_id}")
    async def get_task(task_id: str, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        return {"ok": True, "data": agent_bridge.get_task(task_id)}

    @app.get("/api/v1/tasks/{task_id}/events")
    async def get_task_events(task_id: str, request: Request, after: int = 0, limit: int = 100) -> dict[str, Any]:
        _require_http_auth(request)
        return {"ok": True, "data": {"events": agent_bridge.get_events(task_id, after=after, limit=limit)}}

    @app.post("/api/v1/tasks/{task_id}/respond")
    async def respond_task(task_id: str, body: RespondTaskRequest, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        if (body.decision is None) == (body.answer is None):
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, "Supply exactly one of 'decision' or 'answer'.")
        data = await agent_bridge.respond_and_resume(
            task_id,
            body.request_id,
            decision=body.decision,
            answer=body.answer,
        )
        return {"ok": True, "data": data}

    @app.post("/api/v1/tasks/{task_id}/stop")
    async def stop_task(task_id: str, request: Request) -> dict[str, Any]:
        _require_http_auth(request)
        data = await agent_bridge.stop_task(task_id, reason="api_stop_requested")
        return {"ok": True, "data": data}

    @app.get("/api/v1/muse-relay/pending")
    async def muse_relay_pending() -> dict[str, Any]:
        # Non-secret pending flag only (no task ids/goals), for hook wake-up polls.
        count = agent_bridge.muse_relay.pending_count()
        return {"ok": True, "data": {"pending": count > 0, "pending_count": count}}

    @app.post("/api/v1/muse-relay/dispatch")
    async def muse_relay_dispatch(body: RelayDispatchRequest, request: Request) -> dict[str, Any]:
        # Muse-initiated task: user asks Muse in chat, Muse creates the task
        # on the connected phone and gets it back already claimed.
        _require_muse_relay_auth(request)
        data = await agent_bridge.muse_relay.dispatch(
            body.goal,
            language=body.language,
            session_id=body.session_id,
            device_id=body.device_id,
        )
        return {"ok": True, "data": data}

    @app.post("/api/v1/muse-relay/claim")
    async def muse_relay_claim(body: RelayClaimRequest, request: Request) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        return {"ok": True, "data": await agent_bridge.muse_relay.claim(body.task_id)}

    @app.get("/api/v1/muse-relay/latest-screen")
    async def muse_relay_latest_screen(
        request: Request, device_id: str | None = None, session_id: str | None = None
    ) -> dict[str, Any]:
        # Continuous screen awareness: latest tree-summary update + age.
        _require_muse_relay_auth(request)
        data = agent_bridge.muse_relay.latest_screen(device_id=device_id, session_id=session_id)
        return {"ok": True, "data": data}


    @app.get("/api/v1/muse-relay/latest-notifications")
    async def muse_relay_latest_notifications(
        request: Request, device_id: str | None = None, limit: int = 20
    ) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        data = agent_bridge.muse_relay.latest_notifications(device_id=device_id, limit=limit)
        return {"ok": True, "data": data}

    @app.get("/api/v1/muse-relay/shortcuts")
    async def muse_relay_shortcuts(request: Request) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        return {"ok": True, "data": agent_bridge.muse_relay.list_shortcuts()}

    @app.post("/api/v1/muse-relay/shortcuts")
    async def muse_relay_create_shortcut(request: Request, body: RelayShortcutRequest) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        actions = [{"action": a.action.value, "arguments": a.arguments} for a in body.actions]
        return {"ok": True, "data": agent_bridge.muse_relay.create_shortcut(body.name, actions)}

    @app.delete("/api/v1/muse-relay/shortcuts/{name}")
    async def muse_relay_delete_shortcut(request: Request, name: str) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        return {"ok": True, "data": agent_bridge.muse_relay.delete_shortcut(name)}

    @app.post("/api/v1/muse-relay/shortcuts/{name}/run")
    async def muse_relay_run_shortcut(request: Request, name: str) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        return {"ok": True, "data": await agent_bridge.muse_relay.run_shortcut(name)}

    @app.get("/api/v1/muse-relay/task-memory")
    async def muse_relay_task_memory(request: Request) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        return {"ok": True, "data": agent_bridge.muse_relay.list_task_memory()}

    @app.post("/api/v1/muse-relay/task-memory/record")
    async def muse_relay_task_memory_record(
        request: Request, body: RelayTaskMemoryRecordRequest
    ) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        actions = [{"action": a.action.value, "arguments": a.arguments} for a in body.actions]
        data = agent_bridge.muse_relay.record_task_memory(
            goal=body.goal, actions=actions, outcome=body.outcome,
            duration_ms=body.duration_ms,
        )
        return {"ok": True, "data": data}

    @app.get("/api/v1/muse-relay/task-memory/match")
    async def muse_relay_task_memory_match(request: Request, goal: str) -> dict[str, Any]:
        # Muse workflow: match first -> replay batch -> fall back to screen
        # observation if replay fails or the screen has changed.
        _require_muse_relay_auth(request)
        return {"ok": True, "data": agent_bridge.muse_relay.match_task_memory(goal)}

    @app.get("/api/v1/muse-relay/tasks")
    async def muse_relay_tasks(request: Request) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        return {"ok": True, "data": {"tasks": agent_bridge.muse_relay.list_tasks()}}

    @app.get("/api/v1/muse-relay/tasks/{task_id}/screen-state")
    async def muse_relay_screen_state(
        task_id: str, request: Request, claim_id: str, wait_seconds: float = 0.0
    ) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        data = await agent_bridge.muse_relay.get_screen_state(
            task_id, claim_id=claim_id, wait_seconds=wait_seconds
        )
        return {"ok": True, "data": data}

    @app.post("/api/v1/muse-relay/tasks/{task_id}/actions")
    async def muse_relay_post_action(
        task_id: str, body: RelayActionRequest, request: Request
    ) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        data = await agent_bridge.muse_relay.post_action(
            task_id,
            claim_id=body.claim_id,
            action=body.action,
            arguments=body.arguments,
            state_id=body.state_id,
            timeout_ms=body.timeout_ms,
        )
        return {"ok": True, "data": data}

    @app.post("/api/v1/muse-relay/tasks/{task_id}/actions/batch")
    async def muse_relay_post_action_batch(
        task_id: str, body: RelayActionBatchRequest, request: Request
    ) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        data = await agent_bridge.muse_relay.post_action_batch(
            task_id,
            claim_id=body.claim_id,
            actions=[a.model_dump() for a in body.actions],
        )
        return {"ok": True, "data": data}

    @app.post("/api/v1/muse-relay/tasks/{task_id}/ask-user")
    async def muse_relay_ask_user(
        task_id: str, body: RelayAskUserRequest, request: Request
    ) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        data = await agent_bridge.muse_relay.ask_user(
            task_id, claim_id=body.claim_id, prompt=body.prompt
        )
        return {"ok": True, "data": data}

    @app.post("/api/v1/muse-relay/tasks/{task_id}/finish")
    async def muse_relay_finish(
        task_id: str, body: RelayFinishRequest, request: Request
    ) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        data = await agent_bridge.muse_relay.finish(
            task_id,
            claim_id=body.claim_id,
            status=body.status,
            conclusion=body.conclusion,
            verified=body.verified,
        )
        return {"ok": True, "data": data}

    @app.post("/api/v1/muse-relay/tasks/{task_id}/stop")
    async def muse_relay_stop(task_id: str, request: Request) -> dict[str, Any]:
        _require_muse_relay_auth(request)
        return {"ok": True, "data": await agent_bridge.muse_relay.stop(task_id, reason="muse_stop_requested")}

    @app.websocket("/ws/device")
    async def device_websocket(websocket: WebSocket) -> None:
        token = extract_bearer_token(websocket.headers)
        if not verify_bearer_token(token, cfg.auth):
            await websocket.accept()
            err = ProtocolError(ErrorCode.UNAUTHORIZED, "Invalid or missing bearer token.")
            await websocket.send_text(err.to_envelope().model_dump_json())
            await websocket.close(code=4401, reason="Unauthorized")
            log_event(logger, logging.WARNING, "Rejected unauthorized WebSocket connection")
            return

        await websocket.accept()
        session = None
        try:
            while True:
                raw_text = await websocket.receive_text()
                try:
                    envelope, payload = parse_envelope(raw_text)
                except ProtocolError as proto_err:
                    await websocket.send_text(
                        proto_err.to_envelope(
                            device_id=session.device_id if session else None,
                            session_id=session.session_id if session else None,
                        ).model_dump_json()
                    )
                    continue

                if envelope.type == MessageType.DEVICE_REGISTER:
                    assert isinstance(payload, DeviceRegisterPayload)
                    session = sessions.register(payload, websocket)
                    reply = make_envelope(
                        MessageType.DEVICE_REGISTERED,
                        DeviceRegisteredPayload(
                            session_id=session.session_id,
                            server_version=__version__,
                            heartbeat_interval_seconds=cfg.server.heartbeat_interval_seconds,
                            connection_status=ConnectionStatus.CONNECTED,
                        ),
                        device_id=session.device_id,
                        session_id=session.session_id,
                    )
                    await websocket.send_text(reply.model_dump_json())
                    log_event(
                        logger,
                        logging.INFO,
                        "Device registered",
                        device_id=session.device_id,
                        session_id=session.session_id,
                        sdk_int=payload.sdk_int,
                    )
                    continue

                if session is None:
                    err = ProtocolError(
                        ErrorCode.SESSION_NOT_FOUND,
                        "Send 'device.register' before other protocol messages.",
                    )
                    await websocket.send_text(err.to_envelope().model_dump_json())
                    continue

                if envelope.type == MessageType.HEARTBEAT_PING:
                    assert isinstance(payload, HeartbeatPayload)
                    sessions.record_heartbeat(session.session_id, payload.seq)
                    pong = make_envelope(
                        MessageType.HEARTBEAT_PONG,
                        HeartbeatPayload(seq=payload.seq, connection_status=ConnectionStatus.CONNECTED),
                        device_id=session.device_id,
                        session_id=session.session_id,
                    )
                    await websocket.send_text(pong.model_dump_json())
                elif envelope.type == MessageType.SCREEN_STATE:
                    assert isinstance(payload, ScreenStatePayload)
                    sessions.update_screen_state(session.session_id, payload)
                    agent_bridge.muse_relay.update_screen_state(session.session_id, payload)
                elif envelope.type == MessageType.SCREEN_STATE_UPDATE:
                    assert isinstance(payload, ScreenStateUpdatePayload)
                    # Latest-screen store only; never mutate an active task's
                    # bound screen state (stale-state guard stays intact).
                    sessions.update_screen_update(session.session_id, payload)
                elif envelope.type == MessageType.NOTIFICATION_UPDATE:
                    assert isinstance(payload, NotificationUpdatePayload)
                    agent_bridge.muse_relay.notifications.add(
                        session.device_id, payload.model_dump(mode="json")
                    )
                elif envelope.type == MessageType.CONTROLLER_RESULT:
                    assert isinstance(payload, ActionResultPayload)
                    sessions.resolve_action_result(session.session_id, payload)
                elif envelope.type == MessageType.TASK_START:
                    assert isinstance(payload, TaskStartPayload)
                    try:
                        await agent_bridge.start_task(
                            session.session_id,
                            payload.query,
                            task_id=envelope.task_id,
                            language=payload.language,
                        )
                    except ProtocolError as proto_err:
                        await websocket.send_text(
                            proto_err.to_envelope(
                                device_id=session.device_id,
                                session_id=session.session_id,
                                task_id=envelope.task_id,
                            ).model_dump_json()
                        )
                elif envelope.type == MessageType.TASK_APPROVAL_RESPONSE:
                    assert isinstance(payload, TaskApprovalResponsePayload)
                    if not envelope.task_id:
                        err = ProtocolError(ErrorCode.INVALID_MESSAGE, "task.approval_response requires task_id.")
                        await websocket.send_text(
                            err.to_envelope(device_id=session.device_id, session_id=session.session_id).model_dump_json()
                        )
                    else:
                        try:
                            await agent_bridge.respond_and_resume(
                                envelope.task_id,
                                payload.request_id,
                                decision=payload.decision,
                                answer=payload.answer,
                            )
                        except ProtocolError as proto_err:
                            await websocket.send_text(
                                proto_err.to_envelope(
                                    device_id=session.device_id,
                                    session_id=session.session_id,
                                    task_id=envelope.task_id,
                                ).model_dump_json()
                            )
                elif envelope.type == MessageType.TASK_CANCEL:
                    assert isinstance(payload, TaskCancelPayload)
                    if envelope.task_id:
                        await agent_bridge.stop_task(envelope.task_id, reason=payload.reason, notify_device=False)
                    # STOP ALL AUTOMATION / task.cancel stops every relay task
                    # for this session immediately, claimed or not.
                    await agent_bridge.muse_relay.stop_session_tasks(
                        session.session_id, reason=payload.reason, notify_device=False
                    )
                    cancelled_count = sessions.cancel_session_actions(session.session_id, payload.reason)
                    ack = make_envelope(
                        MessageType.TASK_CANCELLED,
                        TaskCancelledPayload(
                            cancelled=True,
                            reason=f"{payload.reason} (cancelled_actions={cancelled_count})",
                        ),
                        device_id=session.device_id,
                        session_id=session.session_id,
                        task_id=envelope.task_id,
                    )
                    await websocket.send_text(ack.model_dump_json())
                else:
                    err = ProtocolError(
                        ErrorCode.INVALID_MESSAGE,
                        f"Message type '{envelope.type.value}' is not accepted from device client.",
                    )
                    await websocket.send_text(
                        err.to_envelope(
                            device_id=session.device_id,
                            session_id=session.session_id,
                            task_id=envelope.task_id,
                        ).model_dump_json()
                    )
        except WebSocketDisconnect:
            if session is not None:
                log_event(
                    logger,
                    logging.INFO,
                    "Device disconnected",
                    device_id=session.device_id,
                    session_id=session.session_id,
                )
        finally:
            if session is not None:
                sessions.unregister(session.session_id)

    return app
