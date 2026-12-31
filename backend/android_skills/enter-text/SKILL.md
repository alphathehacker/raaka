---
name: enter-text
description: Enter ordinary non-sensitive text into an editable Android field and verify the field value updated.
kind: execution
profiles: [android_use]
---
## Purpose
Safely type ordinary user-requested text (such as search queries or note titles) into an editable text field using semantic element targeting.

## Required Inputs
- `text`: ordinary non-credential text to enter.
- `element_id` or `resource_id`: editable target input node.

## Preconditions
- Fresh `state_id` from `get_accessibility_tree`.
- Target node is editable and NOT a password, OTP, PIN, or CVV field.

## Ordered Execution Steps
1. Call `get_accessibility_tree` and confirm the target field is editable and not marked redacted/password.
2. Call `type_text` with the fresh `state_id`, target selector, and ordinary `text`.
3. Call `get_accessibility_tree` again to observe the updated field text.
4. Call `verify_screen_state` checking `expected_text` matches the entered text.

## Expected Screen Observations
- Target editable node displays the entered text.

## Verification
- `verify_screen_state` confirms the text is present in the field before submitting or continuing.

## Failure and Recovery
- If `type_text` fails because the field is not focused, tap the field first (`tap_element`), refresh `get_accessibility_tree`, and retry once.
- If `POLICY_BLOCKED` is returned, stop immediately—do not try to type into protected credential fields via workarounds.

## Safety Restrictions
- NEVER enter passwords, passcodes, OTPs, verification codes, CVVs, or API keys.
- Never submit messages, emails, or financial forms without explicit on-device user confirmation.
