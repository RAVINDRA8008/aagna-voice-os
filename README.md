# Aagna Voice OS v4.0 (Beast Mode) — Standalone Android APK

A 100% standalone, non-root Android Kotlin Voice OS Agent (`minSdk 26`, `targetSdk 35`) powered by **Sarvam AI** (`saaras:v4`, `bulbul:v4-flash`, `sarvam-105b`, `deepseekv4.1-flash-1214` / `glm5.3-flash` vision fallback, and Prism Safety Gate). No laptop, no USB/ADB, and no external server required at runtime.

## What's New in v4.0 ("Beast Mode")

1. **Sub-15ms Local Fast-Router + Hardware Controls (`LocalFastRouter.kt`, `DeviceControlTools.kt`)**
   - Instant zero-LLM, ₹0.00 execution for flashlight/torch, volume up/down/set/mute, vibrate/silent/normal ringer, media play/pause/next/previous, lock screen, screenshot, notification & quick-settings shades, timers, alarms, YouTube play, dialer, and app launches.
   - Multi-step commands (`and then`, `compare`, `add to cart`, `summarize`) bypass straight to `sarvam-105b`.
2. **On-Demand Vision Fallback & Visual Grounding (`VisionGroundingEngine.kt`)**
   - Automatically triggers on API 30+ (`AccessibilityService.takeScreenshot`) ONLY when an app's Accessibility tree has `< 5` useful nodes or gets stuck (WebViews, Flutter, Canvas, custom widgets).
   - Enforces Android's 333ms screenshot rate limit, safely closes `HardwareBuffer`, detects `FLAG_SECURE` black frames, grounds via `deepseekv4.1-flash-1214` (`reasoning_effort: "none"`) with `glm5.3-flash` escalation, and verifies visual change with 64-bit `dHash`.
3. **Proactive OS Triggers & Notification Intelligence (`AagnaQuickTileService.kt`, `AagnaNotificationListener.kt`, `CallStateAutoPill.kt`)**
   - **Quick Settings Tile**: 1-tap wake from anywhere (Android 14/15 `PendingIntent` compliant).
   - **Notification Digest & Direct Background Reply**: reads unread WhatsApp/SMS/Gmail/Swiggy/Zomato alerts (filtering out OTPs and bank alerts locally) and replies directly via `RemoteInput` without opening WhatsApp (behind Safety Gate confirmation).
   - **Smart Call-State Auto-Pill**: detects active calls (`TelephonyCallback` API 31+ / legacy fallback) and pops a 1-tap **"Record Call (Speaker)"** overlay pill that enables speakerphone, records 16 kHz WAV, and auto-summarizes with Sarvam AI.
4. **Personal Context Vault, Multi-Step Routines & Smart Clipboard (`PersonalOsLayer.kt`)**
   - **Personal Context Vault**: encrypted on-device store for Home/Office addresses, contact nicknames, usual food, and preferred cab injected compactly into every planner call.
   - **1-Tap Voice Routines**: `Morning Brief`, `Driving Mode`, `Focus Mode`, `Heading Home` with Android 15 `AutomaticZenRule` DND compliance.
   - **Smart Clipboard Chips**: respects Android 10–15 focus & `EXTRA_IS_SENSITIVE` rules to surface 1-tap Liquid Glass chips (`Summarize link`, `Call +91 ...`, `Navigate address`, `Explain / Translate`).

## Build the APK in 1 Command

```powershell
# Unzip aagna-voice-os-v4.zip, open PowerShell inside the folder:
.\gradlew.bat testDebugUnitTest assembleDebug
```

Output APK: `app\build\outputs\apk\debug\app-debug.apk`. Install via USB (`adb install -r app\build\outputs\apk\debug\app-debug.apk`) or copy to your phone.

You can also push this repo to GitHub — `.github/workflows/build-apk.yml` automatically runs unit tests and uploads a downloadable `app-debug.apk` artifact on every push.

## Setup on Phone

1. Open **Aagna OS**, expand **Sarvam AI Credentials**, paste your `SARVAM_API_KEY` (and optional custom model ID for Sarvam's latest TTS model), and tap **Save Locally**.
2. Enable **Accessibility & Vision**, **Floating Overlay**, **Notification Access**, **Do Not Disturb Policy**, **Microphone**, **Contacts**, **Phone & Call State**, and **Battery Saver Exempt**.
3. Pull down Quick Settings and add the **Aagna OS** tile for 1-tap wake from anywhere.
