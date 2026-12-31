---
name: navigate-settings
description: Open Android Settings and navigate safely to a requested settings category.
kind: execution
profiles: [android_use]
---
## Purpose
Open the system Settings app and navigate to a requested subsection (Network & internet, Wi-Fi, Display, Sound, etc.) using semantic UI inspection.

## Required Inputs
- `target_setting`: name or description of the setting category (e.g., `Network & internet`, `Wi-Fi`, `Display`).

## Preconditions
- `AccessibilityService` is enabled.

## Ordered Execution Steps
1. Call `open_app` with `package_name="com.android.settings"`.
2. Call `verify_screen_state` with `expected_package="com.android.settings"`.
3. Call `get_accessibility_tree` to read visible Settings categories and obtain a fresh `state_id`.
4. If the target setting is visible, call `tap_element` on its `@eN` identifier.
5. If not visible, call `scroll` (`direction="down"`) and inspect again (at most 4 scrolls).
6. Call `get_accessibility_tree` and `verify_screen_state` confirming the target section title or toggle appears.

## Expected Screen Observations
- `package_name` remains `com.android.settings` (or OEM Settings equivalent).
- Visible nodes include the requested setting title or related controls.

## Verification
- Confirm the requested Settings page text is visible via `verify_screen_state(expected_text=...)` before attempting any toggle.

## Failure and Recovery
- On OEM-specific Settings layouts, also look for Settings' built-in search bar and use `search-in-app`.
- If an unexpected dialog appears, refer to `recover-unexpected-screen`.

## Safety Restrictions
- Modifying security settings (screen lock, biometrics, device admin, app permissions, factory reset) requires explicit on-device user confirmation.
- Never bypass Android permission restrictions or Developer Options warnings.
