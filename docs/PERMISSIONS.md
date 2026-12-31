# Raaka Android Permissions & Privacy Guide (Phase 4)

Raaka requires **no root access** and uses only official, user-approved Android APIs.

## Active Permissions in Phase 4

| Permission / Service | Why Needed | Consent Flow | Privacy & Safety Guard |
| --- | --- | --- | --- |
| `INTERNET` | Connect securely to your configured Raaka backend (`wss://` enforced for external hosts). | Install-time (normal) | Cleartext traffic blocked except explicit loopback/emulator dev hosts. |
| `ACCESS_NETWORK_STATE` | Monitor network state for reconnection handling. | Install-time (normal) | Read-only connectivity metadata. |
| `BIND_ACCESSIBILITY_SERVICE` (`RaakaAccessibilityService`) | Read active UI hierarchy (`UiTreeBuilder`), perform semantic taps/scrolls/typing, Back/Home, and fallback gestures. | **Manual only** via Android Accessibility Settings | Clear disclosure before Settings link; English & Telugu password/OTP/CVV nodes redacted & blocked; never auto-enabled. |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PROJECTION` (`ScreenCaptureService`) | Host compliant on-demand `MediaProjection` capture session. | **Manual system consent dialog** per session | Visible ongoing notification with **Stop** button; single PNG frame on demand only (no continuous recording). |
| `POST_NOTIFICATIONS` | Display the visible foreground notification for active screen capture (Android 13+). | Runtime dialog triggered only by explicit button tap | Ensures capture transparency. |
| `RECORD_AUDIO` | Push-to-talk English & Telugu `SpeechRecognizer` voice commands. | Runtime dialog triggered **only** when user taps Mic or *Allow Microphone* | **ZERO always-on listening, ZERO wake-word detection, ZERO audio file retention.** Stops immediately on cancel or kill switch. |
| `<queries>` (`LAUNCHER`, `RecognitionService`, `TTS_SERVICE`) | Discover launchable apps, speech recognition services, and TTS engines on Android 11+. | Manifest declaration | Respects Android package visibility restrictions. |

## Sideloaded APK Note (Android 13+)

When installing a debug APK manually, Android may disable the AccessibilityService toggle under
**Restricted Settings**. Open **Settings → Apps → Raaka → (⋮ menu) → Allow restricted settings**,
then enable Raaka in **Settings → Accessibility**.

## On-Device Safety Guarantees

- **LocalSafetyGuard cannot be overridden by the backend.**
- Password fields (`isPassword = true`), OTP/2FA codes, CVVs, seed phrases, and Telugu credential
  tokens (`పాస్‌వర్డ్`, `పాస్వర్డ్`, `ఓటీపీ`, `పిన్ కోడ్`) are hard-blocked.
- Payments, purchases/orders, sending messages/emails, deletions, security settings, and Telugu
  equivalents (`చెల్లింపు`, `డబ్బు పంపు`, `బ్యాంక్`, `కొనుగోలు`, `తొలగించు`, `అన్‌ఇన్‌స్టాల్`, `సందేశం పంపు`)
  require explicit **on-device** user approval.
- `VoiceSpeechSanitizer` redacts accidental passwords, OTPs, PINs, CVVs, and API keys before TTS playback.
- The **STOP ALL AUTOMATION** kill switch immediately cancels voice listening, stops TTS speaking,
  cancels active actions, and blocks new ones.
- API keys & bearer tokens remain in Android Keystore (`EncryptedSharedPreferences`) and `android:allowBackup="false"` is set.
- Launching the Camera app uses standard launcher Intents and does **not** require the `CAMERA` permission.
