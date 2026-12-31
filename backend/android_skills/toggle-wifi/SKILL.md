---
name: toggle-wifi
description: Enable or disable Android Wi-Fi through Settings and verify the resulting toggle state.
kind: execution
profiles: [android_use]
---
## Purpose
Turn Wi-Fi ON or OFF through the official Android Settings UI and verify the actual checked/status state afterward.

## Required Inputs
- `desired_state`: `on` (`expected_checked=true`) or `off` (`expected_checked=false`).

## Preconditions
- `AccessibilityService` is enabled.

## Ordered Execution Steps
1. Call `open_app` with `package_name="com.android.settings"` and verify Settings opened.
2. Call `get_accessibility_tree` to locate `Network & internet`, `Connections`, or `Wi-Fi` (`వై-ఫై` / `Wi-Fi`).
3. Tap the matching category using `tap_element` with a fresh `state_id`, then inspect the new screen via `get_accessibility_tree`.
4. Locate the `Wi-Fi` / `Use Wi-Fi` switch node and read its current `checked` state.
5. If it already matches `desired_state`, do NOT toggle it unnecessarily—proceed directly to verification.
6. Otherwise call `tap_element` on the switch node with the fresh `state_id`.
7. Call `wait` (`seconds=1`) and then `verify_screen_state` with `expected_package="com.android.settings"` and `expected_checked` matching `desired_state`.

## Expected Screen Observations
- Switch node reports `checked=true` for ON or `checked=false` for OFF.

## Verification
- `verify_screen_state` confirms the actual post-action `checked` state matches `desired_state`.
- Never report Wi-Fi enabled or disabled without observing the updated toggle state.

## Failure and Recovery
- On Android 12+ Devices where Internet settings combine Wi-Fi and Mobile Data, scroll or expand the `Internet` panel first.
- If the toggle did not change state after tapping, inspect `get_accessibility_tree` once, refresh `state_id`, and retry at most once before reporting failure.

## Safety Restrictions
- Do not change airplane mode, VPN, security, or mobile carrier settings unless explicitly requested.
