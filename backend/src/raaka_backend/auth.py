# SPDX-License-Identifier: Apache-2.0
"""Authentication helpers using constant-time bearer token comparison."""

from __future__ import annotations

import hmac
from typing import Mapping

from .config import AuthSettings


def extract_bearer_token(headers: Mapping[str, str]) -> str | None:
    """Extract a Bearer token from HTTP/WebSocket headers (case-insensitive key)."""
    auth_header = None
    for key, value in headers.items():
        if key.lower() == "authorization":
            auth_header = value
            break
    if not auth_header:
        return None
    parts = auth_header.split(None, 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return None
    token = parts[1].strip()
    return token or None


def verify_bearer_token(presented: str | None, auth: AuthSettings) -> bool:
    """Verify a presented bearer token against configured AuthSettings.

    Fails closed when auth is required and no token is configured.
    """
    if not auth.require_auth:
        return True
    if auth.bearer_token is None:
        return False
    expected = auth.bearer_token.get_secret_value()
    if not expected or not presented:
        return False
    return hmac.compare_digest(presented.encode("utf-8"), expected.encode("utf-8"))


def muse_relay_configured(auth: AuthSettings) -> bool:
    """True when a distinct Muse relay token is configured (value never exposed)."""
    token = auth.muse_relay_token.get_secret_value() if auth.muse_relay_token else ""
    device = auth.bearer_token.get_secret_value() if auth.bearer_token else ""
    return len(token) >= 16 and token != device


def verify_muse_relay_token(presented: str | None, auth: AuthSettings) -> bool:
    """Verify Muse-side relay auth. Fails closed; device token never satisfies this."""
    if not muse_relay_configured(auth) or not presented:
        return False
    expected = auth.muse_relay_token.get_secret_value()  # type: ignore[union-attr]
    return hmac.compare_digest(presented.encode("utf-8"), expected.encode("utf-8"))
