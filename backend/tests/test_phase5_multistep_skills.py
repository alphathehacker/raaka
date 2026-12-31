# SPDX-License-Identifier: Apache-2.0
"""Phase 5 tests: Android SKILL.md validation, multi-step orchestration, dedup, redaction, and durable history."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
import re

from fastapi.testclient import TestClient
from pydantic_ai.messages import ModelMessage, ModelResponse, ToolCallPart
from pydantic_ai.models.function import AgentInfo, FunctionModel
import pytest

from conftest import TEST_TOKEN
from noca_agent.skill_library import SkillError, load_library, parse_skill
from raaka_backend.agent_bridge import (
    AgentBridge,
    format_step_progress,
    redact_sensitive_text,
)
from raaka_backend.android_controller import AndroidControllerFoundation
from raaka_backend.protocol import (
    ActionRequestPayload,
    ActionResultPayload,
    AndroidActionType,
    DeviceRegisterPayload,
    ScreenStatePayload,
    parse_envelope,
)
from raaka_backend.server import create_app
from raaka_backend.session import SessionManager

SKILLS_DIR = Path(__file__).resolve().parents[1] / "android_skills"
EXPECTED_SKILLS = {
    "open-app",
    "search-in-app",
    "navigate-settings",
    "toggle-wifi",
    "navigate-screens",
    "scroll-and-locate",
    "enter-text",
    "go-back",
    "recover-unexpected-screen",
}


class _YouTubePhoneWS:
    """Simulates a phone completing Open YouTube -> Search Telugu music -> Play first result."""

    def __init__(self, sessions: SessionManager, *, fail_search_verify: bool = False):
        self.sessions = sessions
        self.session_id: str | None = None
        self.fail_search_verify = fail_search_verify
        self.package = "com.google.android.apps.nexuslauncher"
        self.search_text = ""
        self.playing = False
        self.seq = 0
        self.actions: list[str] = []
        self.sent_messages: list[dict] = []

    def _screen(self) -> ScreenStatePayload:
        self.seq += 1
        return ScreenStatePayload(
            state_id=f"yt-state-{self.seq:04d}",
            package_name=self.package,
            activity_name="Player" if self.playing else ("Search" if self.search_text else "Home"),
            width_px=1080,
            height_px=2400,
            orientation="portrait",
            is_secure=False,
            captured_at="2026-12-31T07:35:00Z",
            tree_summary=f"pkg={self.package};query={self.search_text};playing={self.playing}",
            has_screenshot=False,
        )

    async def send_text(self, text: str) -> None:
        env, payload = parse_envelope(text)
        self.sent_messages.append({"type": env.type.value, "payload": env.payload})
        if env.type.value != "controller.action":
            return
        assert isinstance(payload, ActionRequestPayload)
        assert self.session_id is not None
        self.actions.append(payload.action.value)

        ok = True
        data: dict = {}
        if payload.action == AndroidActionType.OPEN_APP:
            self.package = payload.arguments.get("package_name", "com.google.android.youtube")
            data = {"launched_package": self.package}
        elif payload.action == AndroidActionType.TYPE_TEXT:
            self.search_text = payload.arguments.get("text", "")
            data = {"typed": self.search_text}
        elif payload.action == AndroidActionType.TAP_ELEMENT:
            if "First" in str(payload.arguments.get("text", "")) or payload.arguments.get("element_id") == "@e5":
                self.playing = True
            data = {"tapped": True}
        elif payload.action == AndroidActionType.VERIFY_SCREEN_STATE:
            expected_text = str(payload.arguments.get("expected_text") or "")
            if self.fail_search_verify and "Telugu" in expected_text:
                ok = False
                data = {"verified": False, "reason": "Search results missing"}
            else:
                data = {"verified": True, "playing": self.playing, "query": self.search_text}
        res = ActionResultPayload(
            action_id=payload.action_id,
            action=payload.action,
            ok=ok,
            executed=True,
            duration_ms=8,
            screen_state=self._screen(),
            data=data,
        )
        asyncio.get_running_loop().call_soon(self.sessions.resolve_action_result, self.session_id, res)


def _obs_ids(messages: list[ModelMessage]) -> list[str]:
    found: list[str] = []
    for msg in messages:
        for part in getattr(msg, "parts", ()):
            c = getattr(part, "content", None)
            if isinstance(c, str):
                found.extend(re.findall(r"obs-[0-9a-f]{16,}", c))
    return list(dict.fromkeys(found))


def _req_ids(messages: list[ModelMessage]) -> list[str]:
    for msg in messages:
        for part in getattr(msg, "parts", ()):
            c = getattr(part, "content", None)
            if isinstance(c, str) and '"requirements"' in c:
                try:
                    reqs = json.loads(c).get("context", {}).get("requirements", [])
                    ids = [r["requirement_id"] for r in reqs if isinstance(r, dict) and "requirement_id" in r]
                    if ids:
                        return ids
                except ValueError:
                    pass
    return ["r1"]


def test_all_9_android_skills_load_and_validate(tmp_path: Path):
    library = load_library(SKILLS_DIR)
    assert set(library.keys()) == EXPECTED_SKILLS
    for name, skill in library.items():
        assert skill.profiles == ("android_use",), f"{name} must serve android_use"
        assert skill.verification, f"{name} must define ## Verification"
        assert "## Safety Restrictions" in skill.body

    # Invalid skill missing frontmatter fails loudly
    bad_dir = tmp_path / "bad-skill"
    bad_dir.mkdir()
    bad_file = bad_dir / "SKILL.md"
    bad_file.write_text("# No frontmatter", encoding="utf-8")
    with pytest.raises(SkillError):
        parse_skill(bad_file)


def test_skills_and_clear_history_rest_endpoints(dev_settings):
    app = create_app(dev_settings)
    headers = {"Authorization": f"Bearer {TEST_TOKEN}"}
    with TestClient(app) as client:
        assert client.get("/api/v1/skills").status_code == 401
        resp = client.get("/api/v1/skills", headers=headers)
        assert resp.status_code == 200
        names = {s["name"] for s in resp.json()["data"]["skills"]}
        assert names == EXPECTED_SKILLS

        del_resp = client.delete("/api/v1/tasks", headers=headers)
        assert del_resp.status_code == 200
        assert del_resp.json()["data"]["deleted_tasks"] == 0


def test_redaction_and_bilingual_progress_messages():
    redacted_en = redact_sensitive_text("Enter OTP is 482910 and key AIzaFakeSecretValue99999")
    assert "482910" not in redacted_en
    assert "AIzaFakeSecretValue99999" not in redacted_en
    redacted_te = redact_sensitive_text("మీ ఓటీపీ 994422 పంపండి")
    assert "994422" not in redacted_te

    en_msg = format_step_progress(2, 4, "Search Telugu music", "running", "en-IN")
    te_msg = format_step_progress(2, 4, "తెలుగు సంగీతం వెతకండి", "running", "te-IN")
    assert "Step 2/4 (running)" in en_msg
    assert "దశ 2/4 (నడుస్తోంది)" in te_msg


def test_multistep_youtube_music_execution_persistence_and_dedup(dev_settings):
    async def _run():
        sessions = SessionManager(action_timeout_seconds=5.0)
        ctrl = AndroidControllerFoundation(sessions)
        ws = _YouTubePhoneWS(sessions)
        sess = sessions.register(
            DeviceRegisterPayload(
                device_id="dev-yt", device_model="Pixel 8", android_version="15", sdk_int=35, app_version="0.2.0"
            ),
            ws,
        )
        ws.session_id = sess.session_id

        def planner_fn(messages: list[ModelMessage], info: AgentInfo) -> ModelResponse:
            tools = {t.name for t in info.output_tools}
            if "propose_plan" in tools:
                return ModelResponse(
                    parts=[
                        ToolCallPart(
                            "propose_plan",
                            {
                                "steps": [
                                    {
                                        "id": "open_youtube",
                                        "description": "Open YouTube app and verify it opened.",
                                        "profile": "android_use",
                                        "dependencies": [],
                                        "skills": ["open-app"],
                                    },
                                    {
                                        "id": "search_music",
                                        "description": "Search for Telugu music and verify results.",
                                        "profile": "android_use",
                                        "dependencies": ["open_youtube"],
                                        "skills": ["search-in-app"],
                                    },
                                    {
                                        "id": "play_first",
                                        "description": "Tap first result and verify playback.",
                                        "profile": "android_use",
                                        "dependencies": ["search_music"],
                                        "skills": ["navigate-screens"],
                                    },
                                ],
                                "requirements": ["YouTube is playing the first Telugu music result."],
                            },
                        )
                    ]
                )
            oids = _obs_ids(messages)
            assert oids
            return ModelResponse(
                parts=[
                    ToolCallPart(
                        "assess",
                        {
                            "conclusion": "Opened YouTube, searched Telugu music, and started playback.",
                            "requirements": [
                                {
                                    "requirement_id": rid,
                                    "status": "satisfied",
                                    "reason": "Verified each step via verify_screen_state.",
                                    "evidence": [{"step_id": "play_first", "observation_id": oids[-1]}],
                                }
                                for rid in _req_ids(messages)
                            ],
                        },
                    )
                ]
            )

        counters = {"open": 0, "search": 0, "play": 0}

        def executor_fn(messages: list[ModelMessage], _info: AgentInfo) -> ModelResponse:
            prompt_blob = " ".join(
                str(getattr(p, "content", "")) for m in messages for p in getattr(m, "parts", ())
            )
            oids = _obs_ids(messages)
            if "Step open_youtube:" in prompt_blob:
                counters["open"] += 1
                if counters["open"] == 1:
                    return ModelResponse(parts=[ToolCallPart("open_app", {"package_name": "com.google.android.youtube"})])
                if counters["open"] == 2:
                    return ModelResponse(
                        parts=[ToolCallPart("verify_screen_state", {"expected_package": "com.google.android.youtube"})]
                    )
                return ModelResponse(
                    parts=[ToolCallPart("terminate", {"status": "completed", "conclusion": "YouTube open", "state": "open", "facts": ["pkg=youtube"], "evidence": oids[-1:]})]
                )
            if "Step search_music:" in prompt_blob:
                counters["search"] += 1
                if counters["search"] == 1:
                    return ModelResponse(
                        parts=[ToolCallPart("type_text", {"state_id": "yt-state-0002", "text": "Telugu music"})]
                    )
                if counters["search"] == 2:
                    return ModelResponse(
                        parts=[ToolCallPart("verify_screen_state", {"expected_package": "com.google.android.youtube", "expected_text": "Telugu music"})]
                    )
                return ModelResponse(
                    parts=[ToolCallPart("terminate", {"status": "completed", "conclusion": "Results loaded", "state": "results", "facts": ["query=Telugu music"], "evidence": oids[-1:]})]
                )
            counters["play"] += 1
            if counters["play"] == 1:
                return ModelResponse(
                    parts=[ToolCallPart("tap_element", {"state_id": "yt-state-0004", "text": "First Telugu Music Video"})]
                )
            if counters["play"] == 2:
                return ModelResponse(
                    parts=[ToolCallPart("verify_screen_state", {"expected_package": "com.google.android.youtube", "expect_state_change": True})]
                )
            return ModelResponse(
                parts=[ToolCallPart("terminate", {"status": "completed", "conclusion": "Playing first result", "state": "playing", "facts": ["playing=true"], "evidence": oids[-1:]})]
            )

        bridge = AgentBridge(
            dev_settings,
            sessions,
            ctrl,
            planner_model=FunctionModel(planner_fn),
            executor_model=FunctionModel(executor_fn),
        )
        started = await bridge.start_task(
            sess.session_id,
            "Open YouTube, search for Telugu music, and play the first result.",
            task_id="task-yt-multi",
        )
        assert started["status"] == "planning"
        final = await bridge.wait_for_task("task-yt-multi", timeout=20.0)
        assert final["status"] == "succeeded"
        assert ws.package == "com.google.android.youtube"
        assert ws.search_text == "Telugu music"
        assert ws.playing is True
        # Sequential ordering verified: open_app before type_text before tap_element
        assert ws.actions.index("open_app") < ws.actions.index("type_text") < ws.actions.index("tap_element")

        # Duplicate task_id after reconnect is prevented
        dup = await bridge.start_task(sess.session_id, "Open YouTube again", task_id="task-yt-multi")
        assert dup["duplicate"] is True
        assert dup["status"] == "succeeded"

        # Persistent across backend restart (new AgentBridge reading same SQLite dir)
        restarted_bridge = AgentBridge(dev_settings, sessions, ctrl)
        assert any(t["task_id"] == "task-yt-multi" for t in restarted_bridge.list_tasks())

        # Clear history deletes terminal task
        cleared = restarted_bridge.clear_history()
        assert cleared["deleted_tasks"] == 1
        assert restarted_bridge.list_tasks() == []

    asyncio.run(_run())


def test_failed_step_stops_without_false_success(dev_settings):
    async def _run():
        sessions = SessionManager(action_timeout_seconds=5.0)
        ctrl = AndroidControllerFoundation(sessions)
        ws = _YouTubePhoneWS(sessions, fail_search_verify=True)
        sess = sessions.register(
            DeviceRegisterPayload(
                device_id="dev-fail", device_model="Pixel 8", android_version="15", sdk_int=35, app_version="0.2.0"
            ),
            ws,
        )
        ws.session_id = sess.session_id

        def planner_fn(messages: list[ModelMessage], info: AgentInfo) -> ModelResponse:
            tools = {t.name for t in info.output_tools}
            if "propose_plan" in tools:
                return ModelResponse(
                    parts=[
                        ToolCallPart(
                            "propose_plan",
                            {
                                "steps": [
                                    {
                                        "id": "search_step",
                                        "description": "Search Telugu music and verify results.",
                                        "profile": "android_use",
                                        "dependencies": [],
                                    }
                                ],
                                "requirements": ["Search results are visible."],
                            },
                        )
                    ]
                )
            return ModelResponse(
                parts=[
                    ToolCallPart(
                        "assess",
                        {
                            "conclusion": "Search results could not be verified.",
                            "requirements": [
                                {
                                    "requirement_id": rid,
                                    "status": "unmet",
                                    "reason": "verify_screen_state returned ok=false.",
                                    "evidence": [],
                                }
                                for rid in _req_ids(messages)
                            ],
                        },
                    )
                ]
            )

        c = {"i": 0}

        def executor_fn(messages: list[ModelMessage], _info: AgentInfo) -> ModelResponse:
            c["i"] += 1
            if c["i"] == 1:
                return ModelResponse(
                    parts=[ToolCallPart("verify_screen_state", {"expected_text": "Telugu music"})]
                )
            return ModelResponse(
                parts=[
                    ToolCallPart(
                        "terminate",
                        {"status": "failed", "conclusion": "Search results not found.", "state": "error", "facts": [], "evidence": []},
                    )
                ]
            )

        bridge = AgentBridge(
            dev_settings,
            sessions,
            ctrl,
            planner_model=FunctionModel(planner_fn),
            executor_model=FunctionModel(executor_fn),
        )
        await bridge.start_task(sess.session_id, "Search Telugu music.", task_id="task-fail-verify")
        final = await bridge.wait_for_task("task-fail-verify", timeout=15.0)
        assert final["status"] != "succeeded"
        assert not any(m["type"] == "task.result" and m["payload"]["verified"] is True for m in ws.sent_messages)

    asyncio.run(_run())
