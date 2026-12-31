# SPDX-License-Identifier: Apache-2.0
"""Structured logging with automatic credential/secret redaction."""

from __future__ import annotations

from datetime import datetime, timezone
import json
import logging
import sys
from typing import Any

from .config import LoggingSettings

_SENSITIVE_KEY_TOKENS = (
    "api_key",
    "apikey",
    "auth_token",
    "bearer",
    "authorization",
    "password",
    "passwd",
    "secret",
    "token",
    "cookie",
    "private_key",
)


def redact_value(value: Any) -> Any:
    """Recursively redact values under sensitive keys (aligned with NOCA audit.redact)."""
    if isinstance(value, dict):
        sanitized: dict[str, Any] = {}
        for key, item in value.items():
            key_lower = str(key).lower()
            if any(tok in key_lower for tok in _SENSITIVE_KEY_TOKENS):
                sanitized[str(key)] = "[REDACTED]"
            else:
                sanitized[str(key)] = redact_value(item)
        return sanitized
    if isinstance(value, list):
        return [redact_value(item) for item in value]
    if isinstance(value, tuple):
        return [redact_value(item) for item in value]
    return value


class JsonLogFormatter(logging.Formatter):
    """Formats log records as single-line redacted JSON objects."""

    def format(self, record: logging.LogRecord) -> str:
        payload: dict[str, Any] = {
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "level": record.levelname,
            "logger": record.name,
            "message": record.getMessage(),
        }
        extra_fields = getattr(record, "fields", None)
        if isinstance(extra_fields, dict):
            payload["fields"] = redact_value(extra_fields)
        if record.exc_info:
            payload["exception"] = self.formatException(record.exc_info)
        return json.dumps(payload, ensure_ascii=False)


def configure_logging(settings: LoggingSettings) -> None:
    """Configure root logger for Raaka backend."""
    root = logging.getLogger("raaka")
    root.setLevel(settings.level)
    root.handlers.clear()
    handler = logging.StreamHandler(sys.stdout)
    if settings.json_format:
        handler.setFormatter(JsonLogFormatter())
    else:
        handler.setFormatter(
            logging.Formatter("%(asctime)s %(levelname)s [%(name)s] %(message)s")
        )
    root.addHandler(handler)
    root.propagate = False


def log_event(logger: logging.Logger, level: int, message: str, **fields: Any) -> None:
    """Emit a structured log record with automatic field redaction."""
    logger.log(level, message, extra={"fields": fields})
