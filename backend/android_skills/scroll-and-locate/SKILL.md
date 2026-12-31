---
name: scroll-and-locate
description: Scroll incrementally through a list or page to locate a target UI element without skipping content.
kind: execution
profiles: [android_use]
---
## Purpose
Find an off-screen UI element by scrolling in bounded steps and re-reading the accessibility tree after each scroll.

## Required Inputs
- `target_text`: label, description, or keyword of the element to locate.
- `direction`: `down`, `up`, `left`, or `right` (default `down`).
- `max_scrolls`: bounded attempt count (default `5`, max `8`).

## Preconditions
- `AccessibilityService` is enabled.
- Fresh `state_id` from `get_accessibility_tree`.

## Ordered Execution Steps
1. Call `get_accessibility_tree` and check if the target element is already visible.
2. If not visible, call `scroll` with the fresh `state_id` and requested `direction`.
3. Call `get_accessibility_tree` again to inspect newly visible items and detect whether content actually moved.
4. Repeat up to `max_scrolls` times until found or the screen stops changing.
5. Call `verify_screen_state(expected_text=...)` once located.

## Expected Screen Observations
- New list items enter the accessibility tree after each effective scroll.

## Verification
- Confirm the element is visibly present in the latest accessibility tree with a fresh `@eN` ID and `state_id`.

## Failure and Recovery
- If two consecutive scrolls produce identical visible elements, assume the end of the list is reached—stop scrolling and report honestly that the element was not found.
- If a custom view ignores semantic scrolling, `AndroidController` falls back to bounded gesture swipes.

## Safety Restrictions
- Do not scroll rapidly or trigger unintended pull-to-refresh/swipe-to-delete actions.
