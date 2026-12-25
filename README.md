# Aagna Personal AI OS v6.0 ("Sweet Voice + Knows Me + Beast Mode")

100% standalone, non-root Android Kotlin APK (`minSdk 26`, `targetSdk 35`) powered by Sarvam AI — engineered to feel like a warm, sweet-voiced, deeply personal companion that genuinely knows you and operates your entire phone safely.

## What's New in v6.0

1. **Sweet, Warm 24 kHz Wideband Voice (`BulbulTtsClient`, `VoiceAudioEngine`, `AagnaConfig`)**
   - Upgraded TTS from harsh 16 kHz telephony routing (`MODE_IN_COMMUNICATION`) to **24 kHz wideband `USAGE_MEDIA` + `MODE_NORMAL`** playback.
   - Added pure-Kotlin **`WarmthDspProcessor`**: `-1.4 dB` gain trim (`0.85x`), `tanh` soft-limiter knee above `±0.70`, **15 ms raised-cosine (Hann) fade-in**, odd-byte framing carry-over, and 40 ms silence tail padding.
   - Switched defaults to verified warm companion/conversation personas (`aparna_en_companion`, `roopa_hi_companion`, `kavitha_te_conversation`, `pooja_te_conversation`) with 4 selectable warmth presets (`Sweet & Warm` default: `pace=0.92`, `pitch=0.0`, `loudness=0.90`, `temperature=0.45`, `enable_preprocessing=true`).
   - Added **`WarmProsodyShaper`** to calm ALL-CAPS shouting, strip robotic punctuation, and keep native Indic scripts clean.

2. **"Knows Me Engine" — 5-Layer Encrypted On-Device Personal Memory (`KnowsMeGraph.kt`)**
   - Stores **Core Identity**, **Inner Circle People Graph** (e.g. Amma, roommate, notes, aliases), **Active Goals & Deadlines**, **Preferences & Habits** (including `STRICT_AVOID` allergy protection), and **Episodic Moments** with exponential recency decay + **90-day Forgotten Tombstones**.
   - **Token-Budgeted `< 550` Char Relevance Injector**: ranks memories per turn (`0.45*Relevance + 0.25*Importance + 0.15*Decay + 0.15*Urgency + SafetyBoost`).
   - Local zero-hallucination `"What do you know about me?"` summary + 1-tap Forget + **Private / Incognito Voice Mode**.

3. **Sub-1.2s Streaming Voice Latency & Mood-Aware Empathy (`PersonalBrainEngine.kt`, `SaarasSttClient.kt`)**
   - Uses `sarvam-105b-conversations` with **SSE streaming (`stream: true`)** feeding sentences into `bulbul:v4-flash` as soon as clause 1 completes.
   - Tightened `saaras:v4` VAD (`silence_duration_ms=480`) + dynamic People Graph `keyterms` + epoch-guarded WebSocket reconnects.
   - **MoodDetector** (`HURRY`, `STRESS`, `FATIGUE`, `EXCITEMENT`, `NEUTRAL`) calibrates reply length, warmth, and voice pace automatically, plus India `Tele-MANAS 14416` crisis safety support.

4. **Security, Privacy & Prompt-Injection Firewall (`PrivacyFirewall.kt`)**
   - **`PrivacyRedactor`**: local Verhoeff-validated Aadhaar, Luhn-validated payment cards, PAN, CVV, OTP, UPI PIN, and password redaction + Indian banking/UPI package blocklist.
   - **`PrivacyEgressInterceptor`**: OkHttp pre-egress chokepoint scrubbing secrets before any byte leaves the phone.
   - **`PromptInjectionFirewall`**: CSPRNG nonce `<untrusted_data_{NONCE} executable="false">` isolation + quarantine for malicious incoming WhatsApp/SMS/screen text.

5. **Beast Mode OS Integrations & Warm UI/UX Polish**
   - **30-Second "Get to Know Me" Onboarding (`OnboardingActivity.kt`)**: 5 zero-scroll steps with live 24 kHz Sweet Voice preview.
   - **Universal Share-to-Aagna & `"Ask Aagna"` Text-Selection Menu (`ShareToAagnaActivity.kt`)**: highlight text in Chrome, WhatsApp, Gmail, or PDFs -> tap **Ask Aagna** -> Summarize, Reply, Explain, Save, or Replace-in-Place.
   - **Post-Call Magic Action Sheet (`CallStateAutoPill.kt`)**: Android 15 BAL-safe 1-tap `WA Recap` and `Add Event` right after call summaries.
   - Warm Peach / Lavender / Gentle Cyan Liquid Glass companion palette + rotation-safe overlay re-anchor.

## Build the APK Locally (1 Command)

> Requires Android Studio / Android SDK 35 + JDK 17.

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`

Install on connected phone:
```powershell
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or push to GitHub to trigger `.github/workflows/build-apk.yml` for an automatic cloud APK artifact.
