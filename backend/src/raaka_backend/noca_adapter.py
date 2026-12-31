# SPDX-License-Identifier: Apache-2.0
"""Read-only adapter boundary between Raaka and upstream NVIDIA NOCA.

Phase 1 scope:
- Does NOT modify, delete, or overwrite upstream NOCA source files.
- Does NOT invent NOCA APIs or claim full runtime integration yet.
- Verifies actual upstream file paths and class/function symbols via Python AST
  inspection (no heavy runtime import of pydantic-ai required in Phase 1).
"""

from __future__ import annotations

import ast
from dataclasses import dataclass
from pathlib import Path
from typing import Any


@dataclass(frozen=True)
class NOCASymbolSpec:
    relative_path: str
    classes: tuple[str, ...] = ()
    functions: tuple[str, ...] = ()
    constants: tuple[str, ...] = ()
    reuse_mode: str = "verbatim"


# Verified against NVIDIA/NOCA commit 3e901c0 during Phase 0 audit.
VERIFIED_NOCA_SURFACE: tuple[NOCASymbolSpec, ...] = (
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/config.py",
        classes=("Settings", "ModelSettings", "ServiceSettings"),
        functions=("load_settings",),
        constants=("ROLES",),
        reuse_mode="extend",
    ),
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/clients.py",
        classes=("ServiceClients", "ServiceError"),
        reuse_mode="extend",
    ),
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/profiles.py",
        functions=("profile_instructions", "profile_tools"),
        constants=("PROFILE_INSTRUCTIONS",),
        reuse_mode="extend",
    ),
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/planner.py",
        classes=("Plan", "PlanStep", "Clarification", "Evidence", "Assessment"),
        functions=("create_plan", "assess_task"),
        reuse_mode="extend",
    ),
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/executor.py",
        functions=("needs_approval", "read_only_call", "execute_step"),
        constants=("Profile", "_READ_ONLY_TOOLS"),
        reuse_mode="extend",
    ),
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/orchestrator.py",
        classes=("Orchestrator",),
        functions=("resources", "eligible_evidence", "completion_errors", "run_task", "resume_task", "control_task"),
        reuse_mode="extend",
    ),
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/skill_library.py",
        classes=("Skill",),
        constants=("PROFILES",),
        reuse_mode="extend",
    ),
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/store.py",
        classes=("Store", "StoreError"),
        reuse_mode="verbatim",
    ),
    NOCASymbolSpec(
        relative_path="agent/src/noca_agent/audit.py",
        classes=("ModelRetryPolicy",),
        functions=("redact",),
        reuse_mode="verbatim",
    ),
)


def _extract_top_level_symbols(file_path: Path) -> tuple[set[str], set[str], set[str]]:
    tree = ast.parse(file_path.read_text(encoding="utf-8"), filename=str(file_path))
    classes: set[str] = set()
    functions: set[str] = set()
    constants: set[str] = set()
    for node in tree.body:
        if isinstance(node, ast.ClassDef):
            classes.add(node.name)
        elif isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            functions.add(node.name)
        elif isinstance(node, ast.Assign):
            for target in node.targets:
                if isinstance(target, ast.Name):
                    constants.add(target.id)
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            constants.add(node.target.id)
    return classes, functions, constants


class NOCAAdapterBoundary:
    """Documents and validates the Phase 1 integration boundary with NVIDIA NOCA."""

    def __init__(self, repo_path: str | Path | None):
        self.repo_path = Path(repo_path).expanduser().resolve() if repo_path else None

    def inspect_upstream(self) -> dict[str, Any]:
        """Perform non-mutating verification of expected NOCA source files and symbols."""
        if self.repo_path is None:
            return {
                "configured": False,
                "status": "unconfigured",
                "integration_phase": "phase_1_boundary_only",
                "full_runtime_integrated": False,
                "modules": [],
            }
        if not self.repo_path.is_dir():
            return {
                "configured": True,
                "repo_path": str(self.repo_path),
                "status": "path_not_found",
                "integration_phase": "phase_1_boundary_only",
                "full_runtime_integrated": False,
                "modules": [],
            }

        results: list[dict[str, Any]] = []
        all_ok = True
        for spec in VERIFIED_NOCA_SURFACE:
            target = self.repo_path / spec.relative_path
            if not target.is_file():
                all_ok = False
                results.append(
                    {
                        "path": spec.relative_path,
                        "reuse_mode": spec.reuse_mode,
                        "present": False,
                        "missing_symbols": list(spec.classes + spec.functions + spec.constants),
                    }
                )
                continue
            classes, functions, constants = _extract_top_level_symbols(target)
            missing: list[str] = []
            missing.extend(c for c in spec.classes if c not in classes)
            missing.extend(f for f in spec.functions if f not in functions)
            missing.extend(k for k in spec.constants if k not in constants)
            if missing:
                all_ok = False
            results.append(
                {
                    "path": spec.relative_path,
                    "reuse_mode": spec.reuse_mode,
                    "present": True,
                    "missing_symbols": missing,
                }
            )

        return {
            "configured": True,
            "repo_path": str(self.repo_path),
            "status": "verified" if all_ok else "symbol_mismatch",
            "integration_phase": "phase_1_boundary_only",
            "full_runtime_integrated": False,
            "modules": results,
        }
