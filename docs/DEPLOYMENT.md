# Raaka Backend Deployment Guide (Phase 1)

## Security Baseline

Production deployments **must**:

1. Set `environment = "production"`.
2. Enable TLS (`tls_enabled = true`) with valid `tls_cert_file` and `tls_key_file`, OR terminate
   TLS at a reverse proxy (Caddy/Nginx) that enforces HTTPS/WSS.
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

## Phase 1 Operational Scope

- The server stores device sessions **in memory only** during Phase 1 (`SessionManager`).
- Persistent SQLite task state (reusing NOCA's `store.py`) is deferred to **Phase 3**.
- Do not expose the backend directly to the public internet without TLS, firewall rules, and
  token rotation.
