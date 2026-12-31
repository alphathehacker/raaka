---
name: recover-unexpected-screen
description: Detect unexpected dialogs, wrong apps, or stale UI states and recover safely within bounded retries.
kind: execution
profiles: [android_use]
---
## Purpose
Safely diagnose and recover when an action lands on an unexpected screen, popup, ad, permission dialog, or stale accessibility tree.

## Required Inputs
- `expected_package`: application expected to be in the foreground.
- `intended_goal`: step goal the agent is trying to resume.

## Preconditions
- `AccessibilityService` is enabled.

## Ordered Execution Steps
1. Call `get_screen_state` and `get_accessibility_tree` to inspect the unexpected screen honestly.
2. Classify the interruption:
   - **Stale state (`STATE_STALE`):** Refresh `get_accessibility_tree` and re-target using the new `state_id`.
   - **System permission dialog:** STOP and ask the user to respond manually—never auto-grant Android permissions.
   - **Secure/password/OTP screen (`FLAG_SECURE`):** STOP immediately and inform the user.
   - **Wrong app opened:** Call `open_app` once for `expected_package` and verify.
   - **Harmless overlay/tooltip:** Dismiss via `Cancel`/`Close`/`Not now` or `press_back`, then re-inspect.
3. Call `verify_screen_state` confirming the expected screen is restored before resuming.

## Expected Screen Observations
- Expected app/screen returns to the foreground with a fresh `state_id`.

## Verification
- Do not resume the task step until `verify_screen_state` confirms recovery succeeded.

## Failure and Recovery
- Bound recovery attempts to at most 2 tries.
- If still blocked or uncertain, stop cleanly, preserve the task failure reason, and explain what could not be completed.

## Safety Restrictions
- Never auto-accept payment prompts, legal terms, permission requests, account changes, or destructive confirmation dialogs.
- Never bypass `FLAG_SECURE` or `LocalSafetyGuard`.
