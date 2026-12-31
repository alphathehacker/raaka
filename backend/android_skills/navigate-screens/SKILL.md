---
name: navigate-screens
description: Move safely between Android screens using semantic controls and verify each screen transition.
kind: execution
profiles: [android_use]
---
## Purpose
Traverse multi-screen flows inside one app or across multiple apps while confirming every screen change before proceeding.

## Required Inputs
- `target_control`: semantic label, description, or resource ID of the next navigation control.
- `expected_screen`: expected package name or heading text after navigation.

## Preconditions
- Current screen state is freshly observed with a valid `state_id`.

## Ordered Execution Steps
1. Call `get_accessibility_tree` to verify current screen elements and `state_id`.
2. Locate the target button, tab, or menu item using `element_id` (`@eN`), `text`, or `content_description`.
3. Call `tap_element` with the fresh `state_id`.
4. Call `wait` (`seconds=1`) if an animation or network load occurs.
5. Call `verify_screen_state` with `expect_state_change=true` and `expected_text` / `expected_package`.

## Expected Screen Observations
- New `state_id` differs from the prior state and matches the expected heading/package.

## Verification
- Confirm the destination screen actually loaded via `verify_screen_state` before taking the next step.

## Failure and Recovery
- If the tap produced no screen change, inspect `get_accessibility_tree` to check whether a dialog intercepted focus or the control is disabled.
- Use `tap_coordinates` only as a last resort when semantic interaction is unavailable.
- Never repeat a failed navigation step more than twice.

## Safety Restrictions
- Do not tap controls labeled Pay, Buy, Delete, Send, Uninstall, or Telugu equivalents without explicit on-device user confirmation.
