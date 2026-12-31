# SPDX-License-Identifier: Apache-2.0
"""Deterministic end-to-end tests integrating the real adapted NVIDIA NOCA runtime."""

from __future__ import annotations

import asyncio
import json
import re
from pathlib import Path

import pytest
from pydantic import SecretStr
from pydantic_ai import ModelRetry
from pydantic_ai.messages import ModelMessage, ModelResponse, ToolCallPart
from pydantic_ai.models.function import AgentInfo, FunctionModel

from noca_agent.config import ROLES
from noca_agent.profiles import PROFILE_INSTRUCTIONS
from noca_agent.skill_library import PROFILES as SKILL_PROFILES

from raaka_backend.agent_bridge import AgentBridge, build_noca_settings
from raaka_backend.android_controller import AndroidControllerFoundation
from raaka_backend.config import AuthSettings, RaakaSettings, ServerSettings
from raaka_backend.noca_android_tools import NOCAAndroidClient
from raaka_backend.protocol import (
    ActionRequestPayload,
    ActionResultPayload,
    AndroidActionType,
    DeviceRegisterPayload,
    ErrorCode,
    ErrorPayload,
    ProtocolError,
    ScreenStatePayload,
    parse_envelope,
)
from raaka_backend.session import SessionManager


class _MockPhoneWS:
    """Simulates a connected Android handset responding to controller.action messages."""

    def __init__(self, sessions: SessionManager, *, fail_first_tap_stale: bool = False):
        self.sessions = sessions
        self.session_id: str | None = None
        self.sent_messages: list[dict] = []
        self.package = "com.google.android.apps.nexuslauncher"
        self.wifi_on = False
        self.state_seq = 0
        self.fail_first_tap_stale = fail_first_tap_stale
        self.stale_triggered = False

    def _next_screen(self) -> ScreenStatePayload:
        self.state_seq += 1
        return ScreenStatePayload(
            state_id=f"state-{self.state_seq:04d}",
            package_name=self.package,
            activity_name="Settings" if self.package == "com.android.settings" else "Home",
            width_px=1080,
            height_px=2400,
            orientation="portrait",
            is_secure=False,
            captured_at="2026-12-31T07:00:00Z",
            tree_summary=f"wifi={'ON' if self.wifi_on else 'OFF'}",
            has_screenshot=False,
        )

    async def send_text(self, text: str) -> None:
        env, payload = parse_envelope(text)
        self.sent_messages.append({"type": env.type.value, "payload": env.payload})
        if env.type.value != "controller.action":
            return
        assert isinstance(payload, ActionRequestPayload)
        assert self.session_id is not None

        if payload.action == AndroidActionType.OPEN_APP:
            self.package = payload.arguments.get("package_name", self.package)
            res = ActionResultPayload(
                action_id=payload.action_id,
                action=payload.action,
                ok=True,
                executed=True,
                duration_ms=10,
                screen_state=self._next_screen(),
                data={"launched_package": self.package},
            )
        elif payload.action == AndroidActionType.TAP_ELEMENT and self.fail_first_tap_stale and not self.stale_triggered:
            self.stale_triggered = True
            res = ActionResultPayload(
                action_id=payload.action_id,
                action=payload.action,
                ok=False,
                executed=False,
                duration_ms=5,
                screen_state=self._next_screen(),
                error=ErrorPayload(code=ErrorCode.STATE_STALE, message="Stale state_id", retryable=True),
            )
        elif payload.action == AndroidActionType.TAP_ELEMENT:
            if payload.arguments.get("element_id") == "@e2":
                self.wifi_on = True
            res = ActionResultPayload(
                action_id=payload.action_id,
                action=payload.action,
                ok=True,
                executed=True,
                duration_ms=12,
                screen_state=self._next_screen(),
                data={"tapped_element_id": payload.arguments.get("element_id")},
            )
        elif payload.action == AndroidActionType.VERIFY_SCREEN_STATE:
            want_checked = payload.arguments.get("expected_checked")
            verified = (want_checked is None) or (self.wifi_on == want_checked)
            res = ActionResultPayload(
                action_id=payload.action_id,
                action=payload.action,
                ok=verified,
                executed=True,
                duration_ms=6,
                screen_state=self._next_screen(),
                data={"verified": verified, "wifi_on": self.wifi_on},
            )
        else:
            res = ActionResultPayload(
                action_id=payload.action_id,
                action=payload.action,
                ok=True,
                executed=True,
                duration_ms=5,
                screen_state=self._next_screen(),
                data={"nodes": [{"element_id": "@e2", "text": "Wi-Fi", "checked": self.wifi_on}]},
            )
        asyncio.get_running_loop().call_soon(self.sessions.resolve_action_result, self.session_id, res)


def _extract_observation_ids(messages: list[ModelMessage]) -> list[str]:
    found: list[str] = []
    for msg in messages:
        for part in getattr(msg, "parts", ()):
            content = getattr(part, "content", None)
            if isinstance(content, str):
                found.extend(re.findall(r"obs-[0-9a-f]{16,}", content))
    return list(dict.fromkeys(found))


def _make_settings(tmp_path: Path) -> RaakaSettings:
    return RaakaSettings(
        environment="development",
        state_dir=str(tmp_path / "state"),
        server=ServerSettings(host="127.0.0.1", port=8443, tls_enabled=False, allow_insecure_dev=True),
        auth=AuthSettings(require_auth=True, bearer_token=SecretStr("test-token-1234567890")),
    )


def test_android_use_profile_and_desktop_profiles_preserved(tmp_path: Path):
    for profile in ("computer_use", "browser_use", "terminal_use", "android_use"):
        assert profile in PROFILE_INSTRUCTIONS
        assert profile in SKILL_PROFILES
    assert "android_use" in ROLES
    noca_cfg = build_noca_settings(_make_settings(tmp_path))
    noca_cfg.validate_execution()  # Passes in Android-only mode without desktop URLs!


def test_unconfigured_llm_rejects_live_task_honestly(tmp_path: Path):
    async def _run():
        cfg = _make_settings(tmp_path)
        sessions = SessionManager(action_timeout_seconds=5.0)
        ctrl = AndroidControllerFoundation(sessions)
        bridge = AgentBridge(cfg, sessions, ctrl)
        ws = _MockPhoneWS(sessions)
        sess = sessions.register(
            DeviceRegisterPayload(
                device_id="dev-1", device_model="Pixel", android_version="15", sdk_int=35, app_version="0.2.0"
            ),
            ws,
        )
        ws.session_id = sess.session_id
        with pytest.raises(ProtocolError) as exc:
            await bridge.start_task(sess.session_id, "Open Settings")
        assert exc.value.code == ErrorCode.NOT_IMPLEMENTED

    asyncio.run(_run())


def test_end_to_end_observe_plan_act_verify_wifi_with_noca(tmp_path: Path):
    async def _run():
        cfg = _make_settings(tmp_path)
        sessions = SessionManager(action_timeout_seconds=5.0)
        ctrl = AndroidControllerFoundation(sessions)

        def planner_fn(messages: list[ModelMessage], info: AgentInfo) -> ModelResponse:
            tool_names = {t.name for t in info.output_tools}
            if "propose_plan" in tool_names:
                return ModelResponse(
                    parts=[
                        ToolCallPart(
                            "propose_plan",
                            {
                                "steps": [
                                    {
                                        "id": "wifi_step",
                                        "description": "Open Settings, enable Wi-Fi, and verify Wi-Fi is ON.",
                                        "profile": "android_use",
                                        "dependencies": [],
                                    }
                                ],
                                "requirements": ["Settings is open and Wi-Fi is enabled."],
                            },
                        )
                    ]
                )
            # Assessor turn: cite real observation IDs recorded by NOCA Store for every requirement_id!
            obs_ids = _extract_observation_ids(messages)
            assert obs_ids, "Expected real observation IDs in assessor context"
            req_ids = ["r1"]
            for msg in messages:
                for part in getattr(msg, "parts", ()):
                    content = getattr(part, "content", None)
                    if isinstance(content, str) and '"requirements"' in content:
                        try:
                            ctx_reqs = json.loads(content).get("context", {}).get("requirements", [])
                            parsed = [r["requirement_id"] for r in ctx_reqs if isinstance(r, dict) and "requirement_id" in r]
                            if parsed:
                                req_ids = parsed
                        except ValueError:
                            pass
            return ModelResponse(
                parts=[
                    ToolCallPart(
                        "assess",
                        {
                            "conclusion": "Settings is open and Wi-Fi is verified ON.",
                            "requirements": [
                                {
                                    "requirement_id": rid,
                                    "status": "satisfied",
                                    "reason": "Verified Wi-Fi checked=true via verify_screen_state.",
                                    "evidence": [{"step_id": "wifi_step", "observation_id": obs_ids[-1]}],
                                }
                                for rid in req_ids
                            ],
                        },
                    )
                ]
            )

        exec_stage = {"i": 0}

        def executor_fn(messages: list[ModelMessage], _info: AgentInfo) -> ModelResponse:
            exec_stage["i"] += 1
            step = exec_stage["i"]
            if step == 1:
                return ModelResponse(parts=[ToolCallPart("open_app", {"package_name": "com.android.settings"})])
            if step == 2:
                return ModelResponse(parts=[ToolCallPart("get_accessibility_tree", {})])
            if step == 3:
                return ModelResponse(
                    parts=[ToolCallPart("tap_element", {"state_id": "state-0002", "element_id": "@e2"})]
                )
            if step == 4:
                return ModelResponse(
                    parts=[
                        ToolCallPart(
                            "verify_screen_state",
                            {"expected_package": "com.android.settings", "expected_checked": True},
                        )
                    ]
                )
            obs_ids = _extract_observation_ids(messages)
            return ModelResponse(
                parts=[
                    ToolCallPart(
                        "terminate",
                        {
                            "status": "completed",
                            "conclusion": "Opened Settings, toggled Wi-Fi, verified ON.",
                            "state": "Settings open; Wi-Fi ON",
                            "facts": ["wifi=on"],
                            "evidence": obs_ids[-1:] if obs_ids else [],
                        },
                    )
                ]
            )

        bridge = AgentBridge(
            cfg,
            sessions,
            ctrl,
            planner_model=FunctionModel(planner_fn),
            executor_model=FunctionModel(executor_fn),
        )
        ws = _MockPhoneWS(sessions)
        sess = sessions.register(
            DeviceRegisterPayload(
                device_id="dev-wifi", device_model="Pixel 8", android_version="15", sdk_int=35, app_version="0.2.0"
            ),
            ws,
        )
        ws.session_id = sess.session_id

        started = await bridge.start_task(sess.session_id, "Open Settings and turn on Wi-Fi.", task_id="task-wifi-e2e")
        final = await bridge.wait_for_task(started["task_id"], timeout=15.0)
        assert final["status"] == "succeeded"
        assert ws.package == "com.android.settings"
        assert ws.wifi_on is True
        assert any(m["type"] == "task.result" and m["payload"]["verified"] is True for m in ws.sent_messages)

        # Persisted in NOCA SQLite Store
        assert (Path(cfg.state_dir) / "tasks.sqlite3").is_file()
        assert any(t["task_id"] == "task-wifi-e2e" for t in bridge.list_tasks())

    asyncio.run(_run())


def test_stale_state_converts_to_model_retry():
    async def _run():
        sessions = SessionManager(action_timeout_seconds=5.0)
        ctrl = AndroidControllerFoundation(sessions)
        ws = _MockPhoneWS(sessions, fail_first_tap_stale=True)
        sess = sessions.register(
            DeviceRegisterPayload(
                device_id="dev-stale", device_model="Pixel", android_version="15", sdk_int=35, app_version="0.2.0"
            ),
            ws,
        )
        ws.session_id = sess.session_id
        client = NOCAAndroidClient(ctrl, sess.session_id, device_id="dev-stale")
        with pytest.raises(ModelRetry, match="stale"):
            await client._call(
                AndroidActionType.TAP_ELEMENT,
                arguments={"element_id": "@e2"},
                state_id="state-0001",
            )

    asyncio.run(_run())


def test_android_approval_policy_helpers_and_fail_closed():
    from raaka_backend.agent_bridge import android_approval_policy

    # Read-only NOCA internal helpers do not trigger spurious approval prompts
    assert android_approval_policy("inspect_image", {}) is False
    assert android_approval_policy("step_details", {}) is False
    assert android_approval_policy("recall_context", {}) is False
    # Normal Android actions do not pause; sensitive/blocked actions do
    assert android_approval_policy("open_app", {"package_name": "com.android.settings"}) is False
    assert android_approval_policy("tap_element", {"text": "Delete account"}) is True
    assert android_approval_policy("type_text", {"text": "1234", "is_password": True}) is True
    # Unknown tools fail closed
    assert android_approval_policy("mystery_tool", {}) is True


def test_sensitive_action_pauses_for_approval_and_resumes(tmp_path: Path):
    async def _run():
        cfg = _make_settings(tmp_path)
        sessions = SessionManager(action_timeout_seconds=5.0)
        ctrl = AndroidControllerFoundation(sessions)

        def planner_fn(messages: list[ModelMessage], info: AgentInfo) -> ModelResponse:
            tool_names = {t.name for t in info.output_tools}
            if "propose_plan" in tool_names:
                return ModelResponse(
                    parts=[
                        ToolCallPart(
                            "propose_plan",
                            {
                                "steps": [
                                    {
                                        "id": "pay_step",
                                        "description": "Tap Pay Now only after explicit user confirmation.",
                                        "profile": "android_use",
                                        "dependencies": [],
                                    }
                                ],
                                "requirements": ["Payment confirmation button tapped."],
                            },
                        )
                    ]
                )
            obs_ids = _extract_observation_ids(messages)
            req_ids = ["r1"]
            for msg in messages:
                for part in getattr(msg, "parts", ()):
                    content = getattr(part, "content", None)
                    if isinstance(content, str) and '"requirements"' in content:
                        try:
                            ctx_reqs = json.loads(content).get("context", {}).get("requirements", [])
                            parsed = [r["requirement_id"] for r in ctx_reqs if isinstance(r, dict) and "requirement_id" in r]
                            if parsed:
                                req_ids = parsed
                        except ValueError:
                            pass
            return ModelResponse(
                parts=[
                    ToolCallPart(
                        "assess",
                        {
                            "conclusion": "User approved sensitive action and tap completed.",
                            "requirements": [
                                {
                                    "requirement_id": rid,
                                    "status": "satisfied",
                                    "reason": "Action executed after approval.",
                                    "evidence": [{"step_id": "pay_step", "observation_id": obs_ids[-1]}],
                                }
                                for rid in req_ids
                            ],
                        },
                    )
                ]
            )

        tapped = {"count": 0}

        def executor_fn(messages: list[ModelMessage], _info: AgentInfo) -> ModelResponse:
            if tapped["count"] == 0:
                tapped["count"] += 1
                return ModelResponse(
                    parts=[
                        ToolCallPart(
                            "tap_element",
                            {"state_id": "state-0001", "text": "Pay Now"},
                        )
                    ]
                )
            obs_ids = _extract_observation_ids(messages)
            return ModelResponse(
                parts=[
                    ToolCallPart(
                        "terminate",
                        {
                            "status": "completed",
                            "conclusion": "Tapped Pay Now after approval.",
                            "state": "Payment confirmation tapped",
                            "facts": ["approved=true"],
                            "evidence": obs_ids[-1:] if obs_ids else [],
                        },
                    )
                ]
            )

        bridge = AgentBridge(
            cfg,
            sessions,
            ctrl,
            planner_model=FunctionModel(planner_fn),
            executor_model=FunctionModel(executor_fn),
        )
        ws = _MockPhoneWS(sessions)
        sess = sessions.register(
            DeviceRegisterPayload(
                device_id="dev-pay", device_model="Pixel 8", android_version="15", sdk_int=35, app_version="0.2.0"
            ),
            ws,
        )
        ws.session_id = sess.session_id

        started = await bridge.start_task(sess.session_id, "Tap Pay Now.", task_id="task-pay-approval")
        paused = await bridge.wait_for_task(started["task_id"], timeout=15.0)
        assert paused["status"] == "awaiting_input"
        approval_msgs = [m for m in ws.sent_messages if m["type"] == "task.approval_request"]
        assert approval_msgs, "Expected task.approval_request WS message"
        req_id = approval_msgs[0]["payload"]["request_id"]
        # Ensure tap_element was NOT executed before approval
        assert not any(
            m["type"] == "controller.action" and m["payload"]["action"] == "tap_element" for m in ws.sent_messages
        )

        # Resume with explicit user approval
        await bridge.respond_and_resume("task-pay-approval", req_id, decision="approve")
        final = await bridge.wait_for_task("task-pay-approval", timeout=15.0)
        assert final["status"] == "succeeded"
        assert any(
            m["type"] == "controller.action"
            and m["payload"]["action"] == "tap_element"
            and m["payload"]["requires_confirmation"] is True
            for m in ws.sent_messages
        )

    asyncio.run(_run())


def test_stop_task_cancels_active_task(tmp_path: Path):
    async def _run():
        cfg = _make_settings(tmp_path)
        sessions = SessionManager(action_timeout_seconds=5.0)
        ctrl = AndroidControllerFoundation(sessions)

        def slow_planner(_messages: list[ModelMessage], _info: AgentInfo) -> ModelResponse:
            return ModelResponse(
                parts=[
                    ToolCallPart(
                        "propose_plan",
                        {
                            "steps": [
                                {
                                    "id": "wait_step",
                                    "description": "Wait briefly.",
                                    "profile": "android_use",
                                    "dependencies": [],
                                }
                            ],
                            "requirements": ["Waited."],
                        },
                    )
                ]
            )

        async def slow_executor(_messages: list[ModelMessage], _info: AgentInfo) -> ModelResponse:
            await asyncio.sleep(5.0)
            return ModelResponse(parts=[ToolCallPart("get_screen_state", {})])

        bridge = AgentBridge(
            cfg,
            sessions,
            ctrl,
            planner_model=FunctionModel(slow_planner),
            executor_model=FunctionModel(slow_executor),
        )
        ws = _MockPhoneWS(sessions)
        sess = sessions.register(
            DeviceRegisterPayload(
                device_id="dev-stop", device_model="Pixel 8", android_version="15", sdk_int=35, app_version="0.2.0"
            ),
            ws,
        )
        ws.session_id = sess.session_id

        started = await bridge.start_task(sess.session_id, "Wait and stop.", task_id="task-stop-me")
        await asyncio.sleep(0.15)
        stop_res = await bridge.stop_task(started["task_id"], reason="user_tapped_stop")
        assert stop_res["stop_requested"] is True
        with pytest.raises(asyncio.CancelledError):
            await bridge.wait_for_task(started["task_id"], timeout=5.0)
        assert any(m["type"] == "task.cancelled" for m in ws.sent_messages)

    asyncio.run(_run())

