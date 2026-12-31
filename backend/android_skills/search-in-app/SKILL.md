---
name: search-in-app
description: Locate the search control inside the active Android app, type a query, submit it, and verify search results appear.
kind: execution
profiles: [android_use]
---
## Purpose
Perform an in-app search (for example, searching YouTube for Telugu music or searching Settings for Wi-Fi) with post-search verification.

## Required Inputs
- `query`: ordinary non-sensitive search text.
- `expected_package`: foreground app package where search runs.

## Preconditions
- Target app is already open and verified in the foreground.
- `AccessibilityService` is enabled.

## Ordered Execution Steps
1. Call `get_accessibility_tree` to read visible elements and obtain a fresh `state_id`.
2. Find a search icon, button, or input field matching `Search`, `search`, or `శోధన`.
3. If search is collapsed behind an icon, call `tap_element` on the search control with the fresh `state_id`.
4. Call `get_accessibility_tree` again to get the editable search input `element_id` and fresh `state_id`.
5. Call `type_text` with the query targeting that editable input.
6. Submit the search by tapping the search/submit button if visible, or inspect the updated results list via `get_accessibility_tree`.
7. Call `verify_screen_state` checking `expected_package` and `expect_state_change=true` (or matching query/result text).

## Expected Screen Observations
- The search input reflects the entered query or search results matching the topic appear on screen.

## Verification
- Confirm via `get_accessibility_tree` and `verify_screen_state` that results or matching items are visibly rendered before selecting a result or reporting success.

## Failure and Recovery
- On `STATE_STALE`, refresh with `get_accessibility_tree` and retry targeting once.
- If no search button exists on the current screen, check one level back (`press_back`) or scroll up (`scroll` direction `up`).
- Stop after 2 unsuccessful attempts and explain which step could not be completed.

## Safety Restrictions
- Never type passwords, OTPs, PINs, or API keys into search bars.
- Do not open or execute purchases, downloads, or destructive actions shown in results without explicit approval.
