# Raaka Android Skills

NOCA-compatible `SKILL.md` playbooks for `profile: android_use` (YAML frontmatter + Markdown
instructions + `## Verification` section automatically extracted by `noca_agent.skill_library`).

## Playbooks (Phase 5)
- `open-app` — Open an installed launchable application.
- `search-in-app` — Locate search, enter query, submit, and verify results.
- `navigate-settings` — Open Android Settings and navigate to a target section.
- `toggle-wifi` — Enable or disable Wi-Fi in Settings with state verification.
- `navigate-screens` — Move safely between screens and verify foreground context.
- `scroll-and-locate` — Scroll incrementally to find a visible target element.
- `enter-text` — Type ordinary (non-credential) text into an editable field.
- `go-back` — Navigate back safely and confirm screen transition.
- `recover-unexpected-screen` — Detect unexpected windows/dialogs and recover safely.

All playbooks exclusively use Raaka's 14 supported `AndroidController` actions.
