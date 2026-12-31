# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

import pytest

from raaka_backend.noca_adapter import NOCAAdapterBoundary
from conftest import UPSTREAM_NOCA


def test_noca_adapter_unconfigured_honestly_reports_phase_1():
    info = NOCAAdapterBoundary(None).inspect_upstream()
    assert info["configured"] is False
    assert info["status"] == "unconfigured"
    assert info["full_runtime_integrated"] is False


def test_noca_adapter_missing_path():
    info = NOCAAdapterBoundary("/nonexistent/path/to/noca").inspect_upstream()
    assert info["status"] == "path_not_found"
    assert info["full_runtime_integrated"] is False


@pytest.mark.skipif(not UPSTREAM_NOCA.is_dir(), reason="Upstream NOCA read-only clone not present")
def test_noca_adapter_verifies_real_upstream_symbols():
    info = NOCAAdapterBoundary(UPSTREAM_NOCA).inspect_upstream()
    assert info["status"] == "verified"
    assert info["full_runtime_integrated"] is False
    assert len(info["modules"]) >= 9
    for mod in info["modules"]:
        assert mod["present"] is True
        assert mod["missing_symbols"] == []
