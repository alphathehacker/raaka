# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

import json
import pytest

from raaka_backend.protocol import (
    ErrorCode,
    MessageType,
    ProtocolError,
    make_envelope,
    parse_envelope,
)
from conftest import FIXTURES_DIR

FIXTURE_NAMES = [
    "device_register.json",
    "heartbeat_ping.json",
    "action_request_open_app.json",
    "action_result_ok.json",
    "screen_state_response.json",
    "verify_response.json",
    "cancel_request.json",
    "error_envelope.json",
    "task_start.json",
    "approval_request.json",
]


@pytest.mark.parametrize("filename", FIXTURE_NAMES)
def test_shared_fixtures_round_trip(filename: str):
    raw_text = (FIXTURES_DIR / filename).read_text(encoding="utf-8")
    env, payload = parse_envelope(raw_text)
    rebuilt = make_envelope(
        env.type,
        payload,
        device_id=env.device_id,
        session_id=env.session_id,
        task_id=env.task_id,
        message_id=env.message_id,
        timestamp=env.timestamp,
    )
    assert json.loads(rebuilt.model_dump_json()) == json.loads(raw_text)


def test_unsupported_protocol_version_rejected():
    bad = {
        "protocol_version": "9.9",
        "type": "heartbeat.ping",
        "payload": {"seq": 1},
    }
    with pytest.raises(ProtocolError) as exc_info:
        parse_envelope(bad)
    assert exc_info.value.code == ErrorCode.UNSUPPORTED_VERSION


def test_unknown_message_type_rejected():
    bad = {
        "protocol_version": "1.0",
        "type": "not.a.real.type",
        "payload": {},
    }
    with pytest.raises(ProtocolError) as exc_info:
        parse_envelope(bad)
    assert exc_info.value.code == ErrorCode.UNKNOWN_MESSAGE_TYPE


def test_invalid_payload_and_malformed_json_rejected():
    with pytest.raises(ProtocolError) as exc_info:
        parse_envelope("{not-json")
    assert exc_info.value.code == ErrorCode.INVALID_MESSAGE

    with pytest.raises(ProtocolError) as exc_info2:
        parse_envelope(
            {
                "protocol_version": "1.0",
                "type": MessageType.CONTROLLER_ACTION.value,
                "payload": {"action_id": "a1", "action": "nonexistent_action"},
            }
        )
    assert exc_info2.value.code == ErrorCode.INVALID_MESSAGE


def test_extra_unknown_fields_forbidden():
    raw = json.loads((FIXTURES_DIR / "heartbeat_ping.json").read_text(encoding="utf-8"))
    raw["payload"]["unexpected"] = True
    with pytest.raises(ProtocolError) as exc_info:
        parse_envelope(raw)
    assert exc_info.value.code == ErrorCode.INVALID_MESSAGE
