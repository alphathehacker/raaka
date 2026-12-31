---
name: open-app
description: Discover and open a launchable Android application and verify it is in the foreground.
kind: execution
profiles: [android_use]
---
## Purpose
Launch an installed Android application reliably using semantic package resolution and confirm the app reached the foreground.

## Required Inputs
- `app_name` (human label, e.g., `YouTube`, `Settings`, `WhatsApp`) or exact `package_name` (e.g., `com.android.settings`).

## Preconditions
- `AccessibilityService` is enabled and connected.
- Kill switch is not engaged.

## Ordered Execution Steps
1. Call `list_installed_apps` with `query=<app_name>` when `package_name` is unknown.
2. Call `open_app` with exact `package_name` (preferred) or `app_name`.
3. Call `wait` briefly (`seconds=1`) if the app is cold-starting.
4. Call `get_screen_state` to capture the resulting foreground package and fresh `state_id`.
5. Call `verify_screen_state` with `expected_package=<package_name>`.

## Expected Screen Observations
- `screen_state.package_name` matches the target application package.
- A valid non-empty accessibility tree or `FLAG_SECURE` notice is reported.

## Verification
- `verify_screen_state(expected_package=...)` returns `ok=true` and `verified=true`.
- Never claim an app is open solely because `open_app` returned without throwing.

## Failure and Recovery
- If the app is missing from `list_installed_apps`, stop and inform the user honestly that the app is not installed or launchable.
- If another screen or launcher appears, retry `open_app` once after `wait`, then stop if still unverified.
- If `PERMISSION_REQUIRED` is returned, stop and ask the user to enable AccessibilityService.

## Safety Restrictions
- Do not bypass Android package visibility or disabled-app restrictions.
- Only launch apps requested by the user.
