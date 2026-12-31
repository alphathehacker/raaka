# Raaka Backend Deployment Guide (Phase 1)

## Security Baseline

Production deployments **must**:

1. Set `environment = "production"`.
2. Enable TLS (`tls_enabled = true`) with valid `tls_cert_file` and `tls_key_file`, OR terminate
   TLS at a reverse proxy (Caddy/Nginx) that enforces HTTPS/WSS and set
   `tls_terminated_by_proxy = true` (env `RAAKA_SERVER__TLS_TERMINATED_BY_PROXY=true`). Proxy mode
   allows a plain-HTTP `0.0.0.0` bind behind that proxy, trusts `X-Forwarded-*` headers, and
   cannot be combined with `tls_enabled` or `allow_insecure_dev`.
3. Keep `allow_insecure_dev = false` (config validation rejects insecure mode outside loopback).
4. Keep `auth.require_auth = true` and supply `RAAKA_AUTH__BEARER_TOKEN` with at least 16
   cryptographically random characters.
5. Keep `logging.json_format = true` (secrets are automatically redacted).

## Example Production TOML

```toml
environment = "production"
state_dir = "/var/lib/raaka"

[server]
host = "0.0.0.0"
port = 8443
tls_enabled = true
tls_cert_file = "/etc/raaka/tls/fullchain.pem"
tls_key_file = "/etc/raaka/tls/privkey.pem"
allow_insecure_dev = false

[auth]
bearer_token_env = "RAAKA_AUTH__BEARER_TOKEN"
require_auth = true

[logging]
level = "INFO"
json_format = true

[llm]
provider = "unconfigured" # Select provider before Phase 3 deployment
model = ""
api_key_env = "RAAKA_LLM__API_KEY"
```

## Render (free web service, proxy-TLS mode)

`render.yaml` at the repo root defines a free Python web service (Singapore,
`rootDir: backend`, health check `/health`). Render terminates TLS at its proxy
and injects `$PORT`; the start command maps it to `RAAKA_SERVER__PORT` and binds
`0.0.0.0`. Non-secret env vars are set in `render.yaml` (`PYTHON_VERSION`,
`RAAKA_ENVIRONMENT=production`, `RAAKA_SERVER__HOST`,
`RAAKA_SERVER__TLS_TERMINATED_BY_PROXY=true`, `RAAKA_AUTH__REQUIRE_AUTH=true`,
`RAAKA_LLM__PROVIDER=muse_relay`, `RAAKA_STATE_DIR=/tmp/raaka-state`).

Enter these secrets in the Render dashboard only (`sync: false`, never committed):

- `RAAKA_AUTH__BEARER_TOKEN` — device token, at least 16 random characters.
- `RAAKA_AUTH__MUSE_RELAY_TOKEN` — Muse-side relay token, at least 16 random
  characters, different from the device token.
- `RAAKA_MASTER_KEY` — credential-vault master key in Fernet format (44-character
  urlsafe-base64, e.g. the output of `Fernet.generate_key()`), not an arbitrary string.

Free-tier notes: the filesystem is ephemeral and the service spins down after
inactivity (cold start on the next request). Device sessions and the Muse relay
queue are in-memory, so a spin-down/restart drops them; the phone reconnects and
tasks are re-issued. Provider credentials saved through the API do not survive a
restart on the free tier.

## Phase 1 Operational Scope

- The server stores device sessions **in memory only** during Phase 1 (`SessionManager`).
- Persistent SQLite task state (reusing NOCA's `store.py`) is deferred to **Phase 3**.
- Do not expose the backend directly to the public internet without TLS, firewall rules, and
  token rotation.
