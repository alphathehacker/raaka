# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

from pathlib import Path
import pytest
from pydantic import SecretStr

from raaka_backend.config import AuthSettings, LoggingSettings, NOCASettings, RaakaSettings, ServerSettings

REPO_ROOT = Path(__file__).resolve().parents[2]
FIXTURES_DIR = REPO_ROOT / "shared" / "protocol_fixtures"
UPSTREAM_NOCA = Path(
    "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/"
    "9a0da224-d2fe-4d96-93cf-fb452334b3f7/scratch/NOCA"
)
TEST_TOKEN = "test-bearer-token-1234567890"


@pytest.fixture
def dev_settings(tmp_path: Path) -> RaakaSettings:
    return RaakaSettings(
        environment="development",
        state_dir=str(tmp_path / "raaka-state"),
        server=ServerSettings(host="127.0.0.1", port=8443, tls_enabled=False, allow_insecure_dev=True),
        auth=AuthSettings(require_auth=True, bearer_token=SecretStr(TEST_TOKEN)),
        logging=LoggingSettings(level="WARNING", json_format=True),
        noca=NOCASettings(repo_path=str(UPSTREAM_NOCA) if UPSTREAM_NOCA.is_dir() else ""),
    )
