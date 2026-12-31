# SPDX-License-Identifier: Apache-2.0
"""Notifications, shortcuts, task memory (v0.4.4)."""

from __future__ import annotations

from raaka_backend.relay_memory import (
    NotificationStore,
    ShortcutStore,
    TaskMemoryStore,
    goal_similarity,
    redact_notification_text,
    sanitize_actions,
)


def test_notification_redacts_otp_codes_but_keeps_normal_text():
    assert "123456" not in redact_notification_text("Your OTP is 123456")
    assert redact_notification_text("Meeting at 1230") == "Meeting at 1230"
    store = NotificationStore()
    store.add("dev1", {"package_name": "com.bank", "title": "Bank",
                       "text": "Verification code 998877"})
    latest = store.latest()
    assert latest["available"] is True
    assert "998877" not in latest["notifications"][0]["text"]


def test_shortcut_crud_and_sanitization(tmp_path):
    store = ShortcutStore(str(tmp_path))
    created = store.create("WhatsApp search", [
        {"action": "open_app", "arguments": {"package_name": "com.whatsapp"}},
        {"action": "type_text", "arguments": {"text": "123456"}},
    ])
    assert created["actions"][1]["arguments"]["text"] == "[REDACTED]"
    assert store.get("whatsapp search") is not None
    # Persisted across instances.
    assert ShortcutStore(str(tmp_path)).get("WhatsApp search") is not None
    assert store.delete("WhatsApp search") is True
    assert store.list() == []


def test_task_memory_match_dedupe_and_sanitize(tmp_path):
    store = TaskMemoryStore(str(tmp_path))
    actions = [{"action": "open_app", "arguments": {"package_name": "com.whatsapp"}},
               {"action": "type_text", "arguments": {"text": "my password is x"}}]
    entry = store.record(goal="open WhatsApp and search contact",
                         actions=actions, duration_ms=4200)
    assert entry["count"] == 1
    assert entry["actions"][1]["arguments"]["text"] == "[REDACTED]"
    again = store.record(goal="open WhatsApp and search contact",
                         actions=actions, duration_ms=3000)
    assert again["count"] == 2
    assert len(store.list()) == 1
    matched = store.match("search contact on WhatsApp open")
    assert matched["available"] is True
    assert matched["memory"]["goal"] == "open WhatsApp and search contact"
    assert store.match("book a flight to Delhi")["available"] is False
    assert goal_similarity("open whatsapp", "open whatsapp") == 1.0
    # Persisted.
    assert TaskMemoryStore(str(tmp_path)).match("open WhatsApp search contact")["available"]


def test_sanitize_actions_caps_and_strips_state():
    actions = [{"action": "wait", "arguments": {}, "state_id": "s1"}] * 15
    clean = sanitize_actions(actions)
    assert len(clean) == 10
    assert "state_id" not in clean[0]
