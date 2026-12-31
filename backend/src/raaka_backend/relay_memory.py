# SPDX-License-Identifier: Apache-2.0
"""Notification store, learned shortcuts, and task memory for Muse relay.

Task memory/shortcuts persist as JSON under the backend state dir when
writable (Render free tier: ephemeral, resets on restart). Notifications are
memory-only, capped, and redacted for OTP/password/banking codes.
"""

from __future__ import annotations

import json
import re
import time
from pathlib import Path
from typing import Any

_SENSITIVE_MARKERS = (
    "password", "passcode", "otp", "one-time", "verification code", "cvv",
    "upi pin", "enter pin", "bank", "seed phrase",
)
_CODE_RE = re.compile(r"\b\d{4,8}\b")
_TOKEN_RE = re.compile(r"[a-z0-9]+")


def redact_notification_text(text: str) -> str:
    """Cap + redact codes in notification title/text."""
    capped = (text or "")[:300]
    lowered = capped.lower()
    if any(marker in lowered for marker in _SENSITIVE_MARKERS):
        return _CODE_RE.sub("[REDACTED]", capped)
    return capped


def sanitize_actions(actions: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Strip secrets from a recorded action sequence (no typed passwords/OTPs)."""
    out: list[dict[str, Any]] = []
    for spec in actions[:10]:
        args = dict(spec.get("arguments") or {})
        text = args.get("text")
        if isinstance(text, str):
            lowered = text.lower()
            if any(m in lowered for m in _SENSITIVE_MARKERS) or _CODE_RE.fullmatch(text.strip()):
                args["text"] = "[REDACTED]"
            else:
                args["text"] = text[:500]
        # Never persist state ids / claim ids.
        out.append({"action": str(spec.get("action")), "arguments": args})
    return out


def _tokens(goal: str) -> set[str]:
    return set(_TOKEN_RE.findall(goal.lower()))


def goal_similarity(a: str, b: str) -> float:
    ta, tb = _tokens(a), _tokens(b)
    if not ta or not tb:
        return 0.0
    return len(ta & tb) / len(ta | tb)


class NotificationStore:
    MAX_PER_DEVICE = 50

    def __init__(self) -> None:
        self._by_device: dict[str, list[dict[str, Any]]] = {}

    def add(self, device_id: str, payload: dict[str, Any]) -> dict[str, Any]:
        entry = {
            "package_name": str(payload.get("package_name", ""))[:256],
            "app_name": str(payload.get("app_name", ""))[:128],
            "title": redact_notification_text(str(payload.get("title", ""))),
            "text": redact_notification_text(str(payload.get("text", ""))),
            "posted_at": str(payload.get("posted_at", ""))[:64],
            "received_at_epoch": time.time(),
        }
        items = self._by_device.setdefault(device_id, [])
        items.append(entry)
        del items[: -self.MAX_PER_DEVICE]
        return entry

    def latest(self, device_id: str | None = None, limit: int = 20) -> dict[str, Any]:
        if device_id:
            items = self._by_device.get(device_id, [])
            return {"available": bool(items), "device_id": device_id,
                    "notifications": list(reversed(items[-limit:]))}
        if len(self._by_device) == 1:
            only = next(iter(self._by_device))
            return self.latest(only, limit)
        return {"available": False, "reason": "no_notifications_yet"
                if not self._by_device else "multiple_devices",
                "device_ids": sorted(self._by_device)}


class _JsonStore:
    def __init__(self, state_dir: str | None, filename: str) -> None:
        self._path: Path | None = None
        if state_dir:
            try:
                directory = Path(state_dir)
                directory.mkdir(parents=True, exist_ok=True)
                self._path = directory / filename
            except OSError:
                self._path = None

    def load(self) -> Any:
        if self._path is None or not self._path.exists():
            return None
        try:
            return json.loads(self._path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None

    def save(self, data: Any) -> None:
        if self._path is None:
            return
        try:
            tmp = self._path.with_suffix(".tmp")
            tmp.write_text(json.dumps(data), encoding="utf-8")
            tmp.replace(self._path)
        except OSError:
            pass


class ShortcutStore:
    MAX_SHORTCUTS = 100

    def __init__(self, state_dir: str | None = None) -> None:
        self._store = _JsonStore(state_dir, "shortcuts.json")
        loaded = self._store.load()
        self._shortcuts: dict[str, dict[str, Any]] = loaded if isinstance(loaded, dict) else {}

    def list(self) -> list[dict[str, Any]]:
        return [self._shortcuts[k] for k in sorted(self._shortcuts)]

    def create(self, name: str, actions: list[dict[str, Any]]) -> dict[str, Any]:
        key = name.strip().lower()
        if not key:
            raise ValueError("Shortcut name must not be empty.")
        if key not in self._shortcuts and len(self._shortcuts) >= self.MAX_SHORTCUTS:
            raise ValueError("Shortcut store is full (100).")
        entry = {"name": name.strip(), "actions": sanitize_actions(actions),
                 "updated_at_epoch": time.time()}
        self._shortcuts[key] = entry
        self._store.save(self._shortcuts)
        return entry

    def get(self, name: str) -> dict[str, Any] | None:
        return self._shortcuts.get(name.strip().lower())

    def delete(self, name: str) -> bool:
        removed = self._shortcuts.pop(name.strip().lower(), None) is not None
        if removed:
            self._store.save(self._shortcuts)
        return removed


class TaskMemoryStore:
    """Remember completed tasks; match similar goals for fast replay."""

    MAX_ENTRIES = 200
    MATCH_THRESHOLD = 0.45

    def __init__(self, state_dir: str | None = None) -> None:
        self._store = _JsonStore(state_dir, "task-memory.json")
        loaded = self._store.load()
        self._entries: list[dict[str, Any]] = loaded if isinstance(loaded, list) else []

    def list(self) -> list[dict[str, Any]]:
        return list(reversed(self._entries))

    def record(
        self, *, goal: str, actions: list[dict[str, Any]],
        outcome: str = "succeeded", duration_ms: int | None = None,
    ) -> dict[str, Any]:
        clean_goal = goal.strip()[:500]
        if not clean_goal:
            raise ValueError("Goal must not be empty.")
        now = time.time()
        for entry in self._entries:
            if goal_similarity(entry["goal"], clean_goal) >= 0.85:
                entry["actions"] = sanitize_actions(actions)
                entry["outcome"] = outcome
                entry["duration_ms"] = duration_ms
                entry["count"] = int(entry.get("count", 1)) + 1
                entry["last_used_epoch"] = now
                self._store.save(self._entries)
                return entry
        entry = {
            "goal": clean_goal,
            "actions": sanitize_actions(actions),
            "outcome": outcome,
            "duration_ms": duration_ms,
            "count": 1,
            "created_at_epoch": now,
            "last_used_epoch": now,
        }
        self._entries.append(entry)
        del self._entries[: -self.MAX_ENTRIES]
        self._store.save(self._entries)
        return entry

    def match(self, goal: str) -> dict[str, Any]:
        best: dict[str, Any] | None = None
        best_score = 0.0
        for entry in self._entries:
            if entry.get("outcome") != "succeeded":
                continue
            score = goal_similarity(entry["goal"], goal)
            # Slight boost for frequently used memories.
            score += min(0.05, 0.01 * int(entry.get("count", 1)))
            if score > best_score:
                best, best_score = entry, score
        if best is None or best_score < self.MATCH_THRESHOLD:
            return {"available": False, "reason": "no_similar_task"}
        return {"available": True, "score": round(best_score, 3), "memory": best}
