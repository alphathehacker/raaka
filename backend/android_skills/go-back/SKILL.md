---
name: go-back
description: Return to the previous Android screen safely and confirm the navigation occurred.
kind: execution
profiles: [android_use]
---
## Purpose
Navigate backward one screen using Android's official global Back action and verify the screen actually changed.

## Required Inputs
- Optional `expected_package` or `expected_text` describing the previous screen.

## Preconditions
- `AccessibilityService` is enabled.

## Ordered Execution Steps
1. Call `get_screen_state` to record the current screen context before navigating back.
2. Call `press_back`.
3. Call `wait` (`seconds=1`) only if the app animates slowly.
4. Call `get_screen_state` and `verify_screen_state` with `expect_state_change=true` (plus `expected_package` or `expected_text` if known).

## Expected Screen Observations
- The foreground screen transitions back to the previous activity, tab, or launcher.

## Verification
- Confirm a state change occurred (different `state_id`, package, or visible text) rather than assuming `press_back` succeeded.

## Failure and Recovery
- If a confirmation modal blocks Back navigation, inspect `get_accessibility_tree` and ask the user before discarding unsaved edits.
- Never spam `press_back` repeatedly to exit an app.

## Safety Restrictions
- Do not press Back to dismiss a Raaka safety approval dialog as a way to bypass approval.
