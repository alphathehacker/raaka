# SPDX-License-Identifier: Apache-2.0
"""Encrypted at-rest credential vault for Raaka Multi-LLM Provider Manager.

Stores provider credentials using Fernet (AES-128-CBC + HMAC-SHA256) authenticated
encryption in `<state_dir>/provider_credentials.json.enc` (mode 0600).
The master key comes from `RAAKA_MASTER_KEY` or an auto-generated `0600` key file
at `<state_dir>/.master.key`. Raw secrets are never written to plaintext configs,
never logged, and never returned after saving.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from cryptography.fernet import Fernet, InvalidToken

MASTER_KEY_ENV = "RAAKA_MASTER_KEY"
VAULT_FILENAME = "provider_credentials.json.enc"
KEY_FILENAME = ".master.key"


class CredentialVaultError(RuntimeError):
    """Raised when encrypted credentials cannot be read, decrypted, or written."""


def mask_secret(secret: str | None) -> str | None:
    """Return a non-reversible masked representation of an API key."""
    if not secret:
        return None
    cleaned = secret.strip()
    if not cleaned:
        return None
    if len(cleaned) <= 8:
        return "****"
    return f"{cleaned[:4]}****{cleaned[-4:]}"


def scrub_secret(text: str, secret: str | None) -> str:
    """Ensure upstream error messages never echo a credential substring."""
    if not text or not secret:
        return text
    cleaned = secret.strip()
    if len(cleaned) >= 6 and cleaned in text:
        return text.replace(cleaned, "[REDACTED]")
    return text


def _atomic_write_bytes(path: Path, data: bytes, mode: int = 0o600) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_suffix(path.suffix + ".tmp")
    fd = os.open(str(tmp_path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
    except BaseException:
        try:
            tmp_path.unlink(missing_ok=True)
        except OSError:
            pass
        raise
    os.replace(tmp_path, path)
    try:
        os.chmod(path, mode)
    except OSError:
        pass


class EncryptedCredentialVault:
    """Encrypted key-value store mapping provider_id -> raw secret string."""

    def __init__(self, state_dir: str | Path, *, master_key: bytes | str | None = None):
        self.state_dir = Path(state_dir).expanduser().resolve()
        self.vault_path = self.state_dir / VAULT_FILENAME
        self.key_path = self.state_dir / KEY_FILENAME
        self._explicit_key = (
            master_key.encode("utf-8") if isinstance(master_key, str) else master_key
        )
        self._fernet = Fernet(self._load_or_create_key())

    def _load_or_create_key(self) -> bytes:
        if self._explicit_key:
            return self._explicit_key
        env_key = os.environ.get(MASTER_KEY_ENV, "").strip()
        if env_key:
            return env_key.encode("utf-8")
        if self.key_path.is_file():
            key = self.key_path.read_bytes().strip()
            if not key:
                raise CredentialVaultError("Master key file is empty.")
            return key
        key = Fernet.generate_key()
        _atomic_write_bytes(self.key_path, key, mode=0o600)
        return key

    def _read_all(self) -> dict[str, str]:
        if not self.vault_path.is_file():
            return {}
        raw = self.vault_path.read_bytes()
        if not raw:
            return {}
        try:
            decrypted = self._fernet.decrypt(raw)
            data: Any = json.loads(decrypted.decode("utf-8"))
        except (InvalidToken, ValueError, UnicodeDecodeError):
            raise CredentialVaultError(
                "Unable to decrypt provider credential vault (wrong master key or corrupted file)."
            ) from None
        if not isinstance(data, dict):
            raise CredentialVaultError("Credential vault payload must be a JSON object.")
        return {str(k): str(v) for k, v in data.items() if isinstance(k, str) and isinstance(v, str)}

    def _write_all(self, entries: dict[str, str]) -> None:
        encoded = json.dumps(entries, sort_keys=True).encode("utf-8")
        encrypted = self._fernet.encrypt(encoded)
        _atomic_write_bytes(self.vault_path, encrypted, mode=0o600)

    def get(self, provider_id: str) -> str | None:
        return self._read_all().get(provider_id)

    def has(self, provider_id: str) -> bool:
        value = self._read_all().get(provider_id)
        return bool(value and value.strip())

    def set(self, provider_id: str, secret: str) -> str:
        """Encrypt and persist secret for provider_id; returns masked value only."""
        cleaned = secret.strip()
        if not cleaned:
            raise CredentialVaultError("Credential cannot be empty.")
        entries = self._read_all()
        entries[provider_id] = cleaned
        self._write_all(entries)
        return mask_secret(cleaned) or "****"

    def delete(self, provider_id: str) -> bool:
        """Revoke and permanently remove stored credential for provider_id."""
        entries = self._read_all()
        if provider_id not in entries:
            return False
        del entries[provider_id]
        self._write_all(entries)
        return True

    def list_provider_ids(self) -> list[str]:
        return sorted(self._read_all().keys())
