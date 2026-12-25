# Aagna Personal AI OS v7.0 ("Hey Aagna + Pocket Guard + 24 kHz Sweet Voice + Knows Me")

100% standalone, non-root Android Kotlin APK (`minSdk 26`, `targetSdk 35`) powered by Sarvam AI.

## New in v7.0 (Closing Every Gap to True Personal-OS Polish)

1. **On-Device `"Hey Aagna"` / `"Aagna"` Wake-Word + Smart Pocket Mode Guard (`WakeWordAndPocketGuard.kt`)**
   - Hands-free on-device wake-word listener (prefers Android 12+ `createOnDeviceSpeechRecognizer`, zero idle cloud STT cost) with Indian-accent phonetic fuzzy matching (`Hey Aagna`, `Aagna`, `Ok Agna`, Telugu `ఆజ్ఞ`, Hindi `आज्ञा`) and single-breath handoff (`"Hey Aagna, turn on flashlight"`).
   - **Pocket Mode & Environment Guard (`PocketModeGuard`)**: monitors `Sensor.TYPE_PROXIMITY`, `Sensor.TYPE_LIGHT`, `PowerManager.isInteractive`, and `TelephonyManager.callState` so Aagna **physically stops listening & never false-triggers** while inside your pocket, face-down, screen off, or on a phone call.

2. **Dedicated 5-Tab "What Aagna Knows About Me" Memory Center (`MemoryCenterActivity.kt`)**
   - Browse, edit, add, and 1-tap **Forget** (with 90-day Forgotten Tombstones) across all 5 encrypted layers: **Identity | People | Goals | Prefs & Allergies | Moments**, plus Copy Summary & Nuclear Wipe.

3. **Async Post-Conversation Background Memory Distiller (`BackgroundMemoryDistiller.kt`)**
   - Runs off the voice path on `Dispatchers.IO` with a 4-second quiet-window debounce (zero impact on voice latency).
   - Automatically extracts subtle implicit facts (*"I'm shifting to Bangalore next month"*) while skipping Incognito Mode, OTPs/secrets, and pure device commands.

4. **Indian OEM Background Survival & Health Watchdog (`OemSurvivalHelper.kt`)**
   - Auto-detects Xiaomi (MIUI/HyperOS), OnePlus (OxygenOS), Realme/Oppo (ColorOS), Vivo/iQOO (FuntouchOS), and Samsung (OneUI) with 1-tap safe deep-links to Autostart/Battery settings + Notification Channel health check.

5. **Includes All v6.0 Upgrades:** 24 kHz wideband `USAGE_MEDIA` + `WarmthDspProcessor` Sweet Voice, SSE sentence-by-sentence streaming TTS, `MoodDetector`, `PrivacyFirewall` (Verhoeff Aadhaar + Luhn Card + Prompt-Injection Nonce Firewall), 30-second Onboarding, `"Ask Aagna"` text-selection menu, and Android 15-safe Post-Call Magic Sheet.

## Build the APK Locally (1 Command)

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
