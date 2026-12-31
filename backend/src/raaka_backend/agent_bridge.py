# SPDX-License-Identifier: Apache-2.0
"""Connects FastAPI/WebSocket gateway to the adapted NVIDIA NOCA Orchestrator & SQLite Store."""

from __future__ import annotations

import asyncio
import logging
import os
from pathlib import Path
import re
from typing import Any
from uuid import uuid4

from pydantic import SecretStr

from noca_agent.clients import ServiceClients
from noca_agent.config import Limits, ModelSettings, ServiceSettings, Settings as NOCAAgentSettings
from noca_agent.orchestrator import Orchestrator
from noca_agent.skill_library import SKILLS_DIR_ENV, load_library
from noca_agent.store import Store, StoreError

from .android_controller import AndroidControllerFoundation
from .config import RaakaSettings
from .logging_setup import log_event
from .muse_relay import MuseRelayService
from .noca_android_tools import NOCAAndroidClient
from .protocol import (
    AndroidActionType,
    ErrorCode,
    MessageType,
    ProtocolError,
    make_envelope,
)
from .provider_manager import ProviderManager
from .providers import ProviderAuthError, ProviderError, SUPPORTED_PROVIDERS
from .safety import ActionRisk, classify_action
from .session import SessionManager

logger = logging.getLogger("raaka.agent_bridge")

MAX_HISTORY_TASKS = 200

_SECRET_KV_RE = re.compile(
    r"(?i)\b(password|passcode|otp|one[- ]?time password|pin|cvv|auth(?:entication)? code|verification code|bearer|api[_ ]?key)\b(\s*(?:is|:|=)\s*)[^\s,;]+"
)
_KEY_PREFIX_RE = re.compile(r"\b(AIza[0-9A-Za-z_\-]{10,}|sk-[0-9A-Za-z_\-]{10,}|nvapi-[0-9A-Za-z_\-]{10,})\b")
_TELUGU_SECRET_RE = re.compile(r"(పాస్‌వర్డ్|పాస్వర్డ్|ఓటీపీ|పిన్)(\s*(?:is|:|=)?\s*)[0-9A-Za-z@#\$_-]+")


def redact_sensitive_text(text: str) -> str:
    """Redact passwords, OTPs, PINs, CVVs, bearer tokens, and API keys before persistence or speech."""
    cleaned = (text or "").strip()
    if not cleaned:
        return ""
    cleaned = _KEY_PREFIX_RE.sub("[redacted credential]", cleaned)
    cleaned = _SECRET_KV_RE.sub(lambda m: f"{m.group(1)}{m.group(2)}[redacted]", cleaned)
    cleaned = _TELUGU_SECRET_RE.sub(lambda m: f"{m.group(1)} [సురక్షితంగా దాచబడింది]", cleaned)
    return cleaned


def format_step_progress(index: int, total: int, description: str, status: str, language: str = "en-IN") -> str:
    """Build concise bilingual progress summary for UI & TTS feedback."""
    short_desc = redact_sensitive_text(description)[:120]
    if language.lower().startswith("te"):
        status_te = {
            "pending": "వేచి ఉంది",
            "running": "నడుస్తోంది",
            "completed": "పూర్తయింది",
            "succeeded": "పూర్తయింది",
            "failed": "విఫలమైంది",
            "awaiting_input": "అనుమతి అవసరం",
            "stopped": "రద్దు చేయబడింది",
            "cancelled": "రద్దు చేయబడింది",
        }.get(status, status)
        return f"దశ {index}/{total} ({status_te}): {short_desc}"
    return f"Step {index}/{total} ({status}): {short_desc}"


def resolve_android_skills_dir(cfg: RaakaSettings) -> Path | None:
    raw = (cfg.noca.skills_dir or "").strip()
    if not raw:
        return None
    candidate = Path(raw).expanduser()
    if not candidate.is_absolute():
        # Resolve relative to backend root when run from tests or elsewhere.
        backend_root = Path(__file__).resolve().parents[2]
        alt = (backend_root / candidate).resolve()
        candidate = alt if alt.is_dir() else candidate.resolve()
    return candidate if candidate.is_dir() else None


def build_noca_settings(cfg: RaakaSettings) -> NOCAAgentSettings:
    """Build provider-independent NOCA Settings configured for Android-only mode."""
    state_dir = Path(cfg.state_dir).expanduser().resolve()
    scheme = "https" if cfg.server.tls_enabled else "http"
    android_url = f"{scheme}://{cfg.server.host}:{cfg.server.port}"

    models: dict[str, ModelSettings] = {}
    if cfg.llm.provider != "unconfigured" and cfg.llm.model.strip():
        descriptor = SUPPORTED_PROVIDERS[cfg.llm.provider]
        base_url = cfg.llm.base_url or descriptor.default_base_url
        models["default"] = ModelSettings(
            model=cfg.llm.model,
            base_url=base_url,
            api_key=cfg.llm.api_key or (SecretStr("ollama") if cfg.llm.provider == "ollama" else None),
        )
    else:
        # Placeholder only for offline/injected-model tests or ProviderManager-resolved runtime models.
        models["default"] = ModelSettings(
            model="unconfigured",
            base_url="http://127.0.0.1:1/v1",
        )

    return NOCAAgentSettings(
        models=models,  # type: ignore[arg-type]
        services=ServiceSettings(android_url=android_url),
        limits=Limits(
            max_steps=20,
            max_substeps=25,
            concurrency=1,
            request_timeout_seconds=cfg.llm.timeout_seconds,
            tool_retries=2,
            model_retries=2,
            model_retry_seconds=30.0,
        ),
        state_dir=state_dir,
    )


_NOCA_READ_ONLY_HELPERS = frozenset({"inspect_image", "step_details", "recall_context"})


def android_approval_policy(tool: str, args: dict[str, Any]) -> bool:
    """Ask NOCA to pause for explicit user approval on sensitive or blocked Android actions."""
    if tool in _NOCA_READ_ONLY_HELPERS:
        return False
    try:
        action = AndroidActionType(tool)
    except ValueError:
        return True  # Unknown tools fail closed to approval.
    decision = classify_action(action, args)
    return decision.risk in {ActionRisk.SENSITIVE_CONFIRM, ActionRisk.BLOCKED}


class AgentBridge:
    """Owns NOCA SQLite task persistence and orchestrates tasks against connected Android sessions."""

    def __init__(
        self,
        settings: RaakaSettings,
        sessions: SessionManager,
        controller: AndroidControllerFoundation,
        *,
        provider_manager: ProviderManager | None = None,
        planner_model: Any = None,
        executor_model: Any = None,
    ):
        self.settings = settings
        self.sessions = sessions
        self.controller = controller
        self.provider_manager = provider_manager
        self.planner_model = planner_model
        self.executor_model = executor_model
        self.noca_settings = build_noca_settings(settings)
        self.store = Store(self.noca_settings.state_dir, create=True)
        self.skills_dir = resolve_android_skills_dir(settings)
        if self.skills_dir is not None and not os.environ.get(SKILLS_DIR_ENV):
            os.environ[SKILLS_DIR_ENV] = str(self.skills_dir)
        self._running_tasks: dict[str, asyncio.Task[dict[str, Any]]] = {}
        self._task_sessions: dict[str, str] = {}
        self._task_languages: dict[str, str] = {}
        self.muse_relay = MuseRelayService(
            settings,
            sessions,
            controller,
            emit_ws=self._emit_ws,
            redact=redact_sensitive_text,
        )

    def loaded_skills(self) -> list[dict[str, Any]]:
        """Return validated Android SKILL.md metadata loaded from android_skills/."""
        if self.skills_dir is None:
            return []
        lib = load_library(self.skills_dir)
        return [
            {
                "name": s.name,
                "description": s.description,
                "kind": s.kind,
                "profiles": list(s.profiles),
                "has_verification": bool(s.verification),
            }
            for s in lib.values()
        ]

    @staticmethod
    def _build_execution_context(session_id: str, device_id: str, language: str) -> str:
        lang_note = (
            "Respond in natural, concise Telugu (తెలుగు) matching the user's spoken language whenever possible. "
            "Do not assume literal translation guarantees the right UI element—inspect actual screen labels."
            if language.lower().startswith("te")
            else f"Respond in clear, concise English ({language}) suitable for text-to-speech playback."
        )
        return (
            f"Android phone session '{session_id}' (device_id='{device_id}'). "
            f"User language preference: {language}. {lang_note} "
            "Use ONLY profile='android_use'. Never claim success without verified screen evidence. "
            "Never include passwords, OTPs, PINs, or API keys in conclusions."
        )

    def _resolve_models(self) -> tuple[Any, Any, dict[str, Any] | None]:
        """Return (planner_model, executor_model, provider_info) with zero silent fallback."""
        if self.planner_model is not None and self.executor_model is not None:
            return self.planner_model, self.executor_model, None
        if self.provider_manager is not None:
            try:
                model, info = self.provider_manager.resolve_active_model()
                return model, model, info
            except ProviderAuthError as err:
                raise ProtocolError(ErrorCode.UNAUTHORIZED, err.message) from None
            except ProviderError as err:
                raise ProtocolError(ErrorCode.NOT_IMPLEMENTED, err.message) from None
        if self.settings.llm.provider == "unconfigured" or not self.settings.llm.model.strip():
            raise ProtocolError(
                ErrorCode.NOT_IMPLEMENTED,
                "LLM provider is not configured yet. Configure and verify a provider in Settings → AI Providers.",
            )
        return None, None, None

    def _require_llm_ready(self) -> tuple[Any, Any, dict[str, Any] | None]:
        return self._resolve_models()

    async def start_task(
        self,
        session_id: str,
        query: str,
        *,
        task_id: str | None = None,
        language: str = "en-IN",
    ) -> dict[str, Any]:
        """Create and launch a NOCA `android_use` task in the background (duplicate-safe)."""
        tid = task_id or f"task-{uuid4().hex[:12]}"

        # Reconnect duplicate prevention: never re-execute an already running or persisted task_id.
        if tid in self._running_tasks and not self._running_tasks[tid].done():
            return {"task_id": tid, "session_id": session_id, "status": "running", "duplicate": True}
        try:
            existing = self.store.read_task(tid)
            return {
                "task_id": tid,
                "session_id": session_id,
                "status": existing.get("status", "unknown"),
                "duplicate": True,
            }
        except StoreError:
            pass

        # Muse relay: no LLM API call. Queue for Muse to claim instead of NOCA.
        if (
            self.planner_model is None
            and self.executor_model is None
            and self.provider_manager is not None
            and self.provider_manager.is_muse_relay_active()
        ):
            relay_existing = self.muse_relay.get(tid)
            if relay_existing is not None:
                return {
                    "task_id": tid,
                    "session_id": session_id,
                    "status": relay_existing.status,
                    "duplicate": True,
                }
            data = await self.muse_relay.create_task(
                session_id, query, task_id=tid, language=language
            )
            self._task_sessions[tid] = session_id
            self._task_languages[tid] = language
            return data

        planner_model, executor_model, provider_info = self._require_llm_ready()
        session = self.sessions.get(session_id)
        if session is None:
            raise ProtocolError(ErrorCode.DEVICE_NOT_CONNECTED, f"Session '{session_id}' is not connected.")

        tid = task_id or f"task-{uuid4().hex[:12]}"
        if tid in self._running_tasks and not self._running_tasks[tid].done():
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Task '{tid}' is already running.")

        session.active_task_id = tid
        self._task_sessions[tid] = session_id
        self._task_languages[tid] = language

        bg_task = asyncio.create_task(
            self._run_orchestrator(
                tid,
                session_id,
                session.device_id,
                query,
                language,
                planner_model=planner_model,
                executor_model=executor_model,
            )
        )
        self._running_tasks[tid] = bg_task
        payload: dict[str, Any] = {
            "task_id": tid,
            "session_id": session_id,
            "status": "planning",
            "query": redact_sensitive_text(query),
        }
        if provider_info is not None:
            payload["provider_id"] = provider_info["provider_id"]
            payload["provider"] = provider_info["kind"]
            payload["model"] = provider_info["model"]
        return payload

    async def _watch_task_progress(
        self,
        session_id: str,
        device_id: str,
        task_id: str,
        language: str,
    ) -> None:
        """Emit live bilingual step progress & enriched plan states from NOCA Store."""
        last_signature: str | None = None
        while True:
            await asyncio.sleep(0.15)
            try:
                state = self.store.read_task(task_id)
            except StoreError:
                continue
            enriched = self._enrich_plan_steps(state)
            if not enriched:
                continue
            total = len(enriched)
            sig = "|".join(f"{s.get('id')}:{s.get('status')}" for s in enriched)
            if sig == last_signature:
                continue
            last_signature = sig
            await self._emit_ws(
                session_id,
                device_id,
                task_id,
                MessageType.TASK_PLAN,
                {"steps": enriched},
            )
            active_idx, active_step = next(
                ((i + 1, s) for i, s in enumerate(enriched) if s.get("status") in {"running", "awaiting_input"}),
                (total, enriched[-1]),
            )
            summary = format_step_progress(
                active_idx,
                total,
                str(active_step.get("description") or active_step.get("id") or ""),
                str(active_step.get("status") or "pending"),
                language,
            )
            await self._emit_ws(
                session_id,
                device_id,
                task_id,
                MessageType.TASK_STATUS,
                {"status": str(state.get("status") or "running"), "reason": "step_progress", "summary": summary},
            )

    @staticmethod
    def _enrich_plan_steps(result: dict[str, Any]) -> list[dict[str, Any]]:
        raw_plan = result.get("plan")
        plan_steps = (
            raw_plan.get("steps", [])
            if isinstance(raw_plan, dict)
            else (raw_plan if isinstance(raw_plan, list) else [])
        )
        if not plan_steps:
            return []
        step_status_by_id: dict[str, str] = {}
        for row in result.get("steps") or []:
            if isinstance(row, dict) and row.get("step_id"):
                step_status_by_id[str(row["step_id"])] = str(row.get("status") or "completed")
        checkpoint = result.get("checkpoint") or {}
        in_flight = set(checkpoint.get("in_flight") or [])
        enriched: list[dict[str, Any]] = []
        for raw_step in plan_steps:
            if not isinstance(raw_step, dict):
                continue
            step_copy = dict(raw_step)
            sid = str(step_copy.get("id") or "")
            if sid in in_flight:
                step_copy["status"] = "running"
            elif sid in step_status_by_id:
                step_copy["status"] = step_status_by_id[sid]
            else:
                step_copy.setdefault("status", "pending")
            if "description" in step_copy and isinstance(step_copy["description"], str):
                step_copy["description"] = redact_sensitive_text(step_copy["description"])
            enriched.append(step_copy)
        return enriched

    async def _run_orchestrator(
        self,
        task_id: str,
        session_id: str,
        device_id: str,
        query: str,
        language: str,
        *,
        planner_model: Any = None,
        executor_model: Any = None,
    ) -> dict[str, Any]:
        planning_msg = "పనుల ప్రణాళికను రూపొందిస్తున్నాను..." if language.lower().startswith("te") else "Planning task steps..."
        await self._emit_ws(
            session_id,
            device_id,
            task_id,
            MessageType.TASK_STATUS,
            {"status": "planning", "reason": "initial_plan", "summary": planning_msg},
        )
        android_client = NOCAAndroidClient(
            self.controller,
            session_id,
            task_id=task_id,
            device_id=device_id,
        )
        execution_context = self._build_execution_context(session_id, device_id, language)
        watcher = asyncio.create_task(self._watch_task_progress(session_id, device_id, task_id, language))
        try:
            async with ServiceClients(self.noca_settings, android=android_client) as clients:
                runner = Orchestrator(
                    self.noca_settings,
                    self.store,
                    clients,
                    approval_required=android_approval_policy,
                    planner_model=planner_model,
                    executor_model=executor_model,
                    execution_context=execution_context,
                )
                result = await runner.run(task_id, query, "sequential")
            self._prune_history()
            await self._publish_task_state(session_id, device_id, task_id, result)
            return result
        except asyncio.CancelledError:
            await self._emit_ws(
                session_id,
                device_id,
                task_id,
                MessageType.TASK_CANCELLED,
                {"cancelled": True, "reason": "stopped_by_user"},
            )
            raise
        except Exception as exc:
            log_event(logger, logging.ERROR, "Task execution failed", task_id=task_id, error=type(exc).__name__)
            await self._emit_ws(
                session_id,
                device_id,
                task_id,
                MessageType.TASK_RESULT,
                {
                    "status": "failed",
                    "verified": False,
                    "conclusion": f"Task failed due to backend error: {type(exc).__name__}",
                    "error": redact_sensitive_text(str(exc))[:300],
                },
            )
            return {"task_id": task_id, "status": "failed", "error": type(exc).__name__}
        finally:
            watcher.cancel()
            try:
                await watcher
            except asyncio.CancelledError:
                pass
            session = self.sessions.get(session_id)
            if session and session.active_task_id == task_id:
                session.active_task_id = None

    async def respond_and_resume(
        self,
        task_id: str,
        request_id: str,
        *,
        decision: str | None = None,
        answer: str | None = None,
    ) -> dict[str, Any]:
        """Record user approval/denial or answer and resume the paused task."""
        if self.muse_relay.get(task_id) is not None:
            handled = await self.muse_relay.handle_approval_response(
                task_id, request_id, decision=decision, answer=answer
            )
            assert handled is not None
            return handled
        planner_model, executor_model, _provider_info = self._require_llm_ready()
        response = {"answer": answer} if answer is not None else {"decision": decision}
        try:
            self.store.respond(task_id, request_id, response)
        except StoreError as err:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Could not apply response: {err.code}") from None

        session_id = self._task_sessions.get(task_id)
        if not session_id:
            return self.get_task(task_id)

        session = self.sessions.get(session_id)
        if session is None:
            raise ProtocolError(ErrorCode.DEVICE_NOT_CONNECTED, f"Session '{session_id}' is not connected.")

        language = self._task_languages.get(task_id, "en-IN")
        execution_context = self._build_execution_context(session_id, session.device_id, language)

        async def _resume() -> dict[str, Any]:
            android_client = NOCAAndroidClient(
                self.controller,
                session_id,
                task_id=task_id,
                device_id=session.device_id,
            )
            watcher = asyncio.create_task(self._watch_task_progress(session_id, session.device_id, task_id, language))
            try:
                async with ServiceClients(self.noca_settings, android=android_client) as clients:
                    runner = Orchestrator(
                        self.noca_settings,
                        self.store,
                        clients,
                        approval_required=android_approval_policy,
                        planner_model=planner_model,
                        executor_model=executor_model,
                        execution_context=execution_context,
                    )
                    result = await runner.resume(task_id)
                self._prune_history()
                await self._publish_task_state(session_id, session.device_id, task_id, result)
                return result
            finally:
                watcher.cancel()
                try:
                    await watcher
                except asyncio.CancelledError:
                    pass
                active = self.sessions.get(session_id)
                if active and active.active_task_id == task_id:
                    active.active_task_id = None

        bg_task = asyncio.create_task(_resume())
        self._running_tasks[task_id] = bg_task
        return {"task_id": task_id, "status": "resuming", "request_id": request_id, "response": response}

    async def stop_task(self, task_id: str, reason: str = "user_requested", *, notify_device: bool = True) -> dict[str, Any]:
        """Cooperatively stop an active task and cancel pending device actions."""
        if self.muse_relay.get(task_id) is not None:
            return await self.muse_relay.stop(task_id, reason=reason, notify_device=notify_device)
        try:
            self.store.queue_control(task_id, f"stop-{uuid4().hex[:12]}", "stop")
        except StoreError:
            pass
        session_id = self._task_sessions.get(task_id)
        if session_id:
            self.sessions.cancel_session_actions(session_id, reason)
        bg_task = self._running_tasks.get(task_id)
        if bg_task and not bg_task.done():
            bg_task.cancel()
        return {"task_id": task_id, "stop_requested": True, "reason": reason}

    async def wait_for_task(self, task_id: str, timeout: float = 15.0) -> dict[str, Any]:
        """Await a background task (primarily for deterministic integration tests)."""
        relay_task = self.muse_relay.get(task_id)
        if relay_task is not None:
            if relay_task.dispatch_task is not None and not relay_task.dispatch_task.done():
                await asyncio.wait_for(
                    asyncio.shield(relay_task.dispatch_task), timeout=timeout
                )
            return self.get_task(task_id)
        bg = self._running_tasks.get(task_id)
        if bg is not None:
            await asyncio.wait_for(bg, timeout=timeout)
        return self.get_task(task_id)

    def _prune_history(self, max_tasks: int = MAX_HISTORY_TASKS) -> int:
        """Retain at most `max_tasks` tasks in NOCA SQLite history (oldest terminal rows removed)."""
        tasks = self.store.list_tasks()
        if len(tasks) <= max_tasks:
            return 0
        overflow = [
            t["task_id"]
            for t in tasks[max_tasks:]
            if t.get("status") in {"succeeded", "failed", "stopped"}
        ]
        if not overflow:
            return 0
        return self._delete_task_ids(overflow)

    def _delete_task_ids(self, task_ids: list[str]) -> int:
        if not task_ids:
            return 0
        import sqlite3

        db_path = self.store.path
        if not db_path.is_file():
            return 0
        removed = 0
        with sqlite3.connect(str(db_path)) as conn:
            for tid in task_ids:
                for table in ("events", "requests", "controls", "steps"):
                    try:
                        conn.execute(f"DELETE FROM {table} WHERE task_id = ?", (tid,))
                    except sqlite3.OperationalError:
                        pass
                cur = conn.execute("DELETE FROM tasks WHERE id = ?", (tid,))
                removed += cur.rowcount
            conn.commit()
        return removed

    def clear_history(self) -> dict[str, Any]:
        """Delete completed/failed/stopped task history while preserving active running tasks."""
        active_ids = {
            tid for tid, t in self._running_tasks.items() if not t.done()
        }
        deletable = [
            row["task_id"]
            for row in self.store.list_tasks()
            if row["task_id"] not in active_ids and row.get("status") in {"succeeded", "failed", "stopped"}
        ]
        removed = self._delete_task_ids(deletable)
        return {"deleted_tasks": removed, "retained_active": len(active_ids)}

    def list_tasks(self) -> list[dict[str, Any]]:
        relay_rows = [
            {**row, "query": row["goal"]} for row in self.muse_relay.list_tasks()
        ]
        rows = self.store.list_tasks()
        sanitized: list[dict[str, Any]] = []
        for row in rows:
            copy = dict(row)
            if isinstance(copy.get("query"), str):
                copy["query"] = redact_sensitive_text(copy["query"])
            sanitized.append(copy)
        return relay_rows + sanitized

    def get_task(self, task_id: str) -> dict[str, Any]:
        relay_task = self.muse_relay.get(task_id)
        if relay_task is not None:
            data = self.muse_relay.public_dict(relay_task)
            data["query"] = data["goal"]
            return data
        try:
            data = self.store.read_task(task_id)
        except StoreError as err:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Task lookup failed: {err.code}") from None
        if isinstance(data.get("query"), str):
            data["query"] = redact_sensitive_text(data["query"])
        if isinstance(data.get("final"), dict) and isinstance(data["final"].get("conclusion"), str):
            data["final"] = dict(data["final"], conclusion=redact_sensitive_text(data["final"]["conclusion"]))
        for step in data.get("steps", []):
            step.pop("history", None)
        return data

    def get_events(self, task_id: str, *, after: int = 0, limit: int = 100) -> list[dict[str, Any]]:
        relay_task = self.muse_relay.get(task_id)
        if relay_task is not None:
            events = [
                {"seq": i + 1, "type": "muse_relay.step", **step}
                for i, step in enumerate(relay_task.history)
            ]
            return events[after : after + limit]
        try:
            return self.store.events(task_id, after=after, limit=limit)
        except StoreError as err:
            raise ProtocolError(ErrorCode.INVALID_MESSAGE, f"Event lookup failed: {err.code}") from None

    async def _publish_task_state(
        self,
        session_id: str,
        device_id: str,
        task_id: str,
        result: dict[str, Any],
    ) -> None:
        status = result.get("status", "unknown")
        enriched_steps = self._enrich_plan_steps(result)
        if enriched_steps:
            await self._emit_ws(
                session_id,
                device_id,
                task_id,
                MessageType.TASK_PLAN,
                {"steps": enriched_steps},
            )

        pending_requests = [r for r in result.get("requests", []) if r.get("status") == "pending"]
        if status == "awaiting_input" and pending_requests:
            req = pending_requests[0]
            payload = req.get("payload") or {}
            await self._emit_ws(
                session_id,
                device_id,
                task_id,
                MessageType.TASK_APPROVAL_REQUEST,
                {
                    "request_id": req["id"],
                    "kind": req.get("kind", "approval"),
                    "prompt": redact_sensitive_text(
                        payload.get("question") or payload.get("reason") or "User approval required."
                    ),
                    "details": payload,
                },
            )
            return

        final = result.get("final") or {}
        if status in {"succeeded", "failed", "stopped"}:
            await self._emit_ws(
                session_id,
                device_id,
                task_id,
                MessageType.TASK_RESULT,
                {
                    "status": status,
                    "verified": status == "succeeded",
                    "conclusion": redact_sensitive_text(str(final.get("conclusion") or result.get("status", ""))),
                    "error": redact_sensitive_text(str(final["error"])) if final.get("error") else None,
                },
            )
        else:
            await self._emit_ws(
                session_id,
                device_id,
                task_id,
                MessageType.TASK_STATUS,
                {"status": status, "reason": final.get("reason"), "summary": f"Task status: {status}"},
            )

    async def _emit_ws(
        self,
        session_id: str,
        device_id: str,
        task_id: str,
        msg_type: MessageType,
        payload: dict[str, Any],
    ) -> None:
        session = self.sessions.get(session_id)
        if session is None:
            return
        from .protocol import PAYLOAD_MODELS

        model_cls = PAYLOAD_MODELS[msg_type]
        validated = model_cls.model_validate(payload)
        envelope = make_envelope(
            msg_type,
            validated,
            device_id=device_id,
            session_id=session_id,
            task_id=task_id,
        )
        try:
            await session.websocket.send_text(envelope.model_dump_json())
        except Exception:
            pass
