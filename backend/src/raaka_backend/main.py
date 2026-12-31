# SPDX-License-Identifier: Apache-2.0
"""CLI entry point for Raaka backend."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

import uvicorn

from .config import ConfigurationError, load_settings
from .noca_adapter import NOCAAdapterBoundary
from .server import create_app


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="raaka-backend", description="Raaka Android AI Phone Agent backend (Phase 1)")
    parser.add_argument("--config", type=Path, default=None, help="Path to raaka.toml configuration file")
    parser.add_argument("--check-config", action="store_true", help="Validate config, print redacted summary, and exit")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        settings = load_settings(args.config)
    except ConfigurationError as exc:
        print(json.dumps({"ok": False, "error": str(exc)}), file=sys.stderr)
        return 2

    if args.check_config:
        boundary = NOCAAdapterBoundary(settings.noca.repo_path or None)
        print(
            json.dumps(
                {
                    "ok": True,
                    "config": settings.redacted_summary(),
                    "noca_boundary": boundary.inspect_upstream(),
                },
                indent=2,
            )
        )
        return 0

    app = create_app(settings)
    uvicorn_kwargs: dict = {
        "host": settings.server.host,
        "port": settings.server.port,
        "log_level": settings.logging.level.lower(),
    }
    if settings.server.tls_enabled:
        uvicorn_kwargs["ssl_certfile"] = settings.server.tls_cert_file
        uvicorn_kwargs["ssl_keyfile"] = settings.server.tls_key_file
    if settings.server.tls_terminated_by_proxy:
        # Only in explicit proxy mode: trust X-Forwarded-* from the platform
        # proxy that terminates TLS (e.g. Render). Never enable this when the
        # process is directly reachable, or clients could spoof those headers.
        uvicorn_kwargs["proxy_headers"] = True
        uvicorn_kwargs["forwarded_allow_ips"] = "*"
    uvicorn.run(app, **uvicorn_kwargs)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
