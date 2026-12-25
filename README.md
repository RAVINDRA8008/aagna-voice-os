# Aagna Personal AI OS v5.0 (Beast Mode) — Standalone Android APK

Not just an automation bot — **Aagna v5.0** is a **living, deeply personal AI assistant + full Android OS powerhouse** (`minSdk 26`, `targetSdk 35`) powered by **Sarvam AI** (`saaras:v4`, `bulbul:v4-flash`, `sarvam-105b`, `deepseekv4.1-flash-1214` / `glm5.3-flash` vision fallback, and Prism Safety Gate). Runs 100% standalone on your phone with zero laptop, USB/ADB, or external server.

## What Makes v5.0 a True Personal Assistant (Beast Mode)

1. **Dual-Mode Personal Companion Brain (`PersonalBrainEngine.kt`)**
   - Automatically distinguishes natural conversation (*venting, brainstorming, interview prep, advice, memory recall, drafting*) from phone actions — so you can talk to Aagna like a real human partner without it awkwardly opening apps.
   - **3 Selectable Personalities**: **Companion** (warm best friend, natural English/Telugu/Hindi/Tamil code-mix), **Chief of Staff** (proactive, tactical, zero fluff), and **Study & Build Coach** (sharp technical mentor).
   - **Hands-Free Continuous Conversation**: automatically re-opens listening after spoken replies (with instant barge-in) for effortless back-and-forth voice talk.
2. **Encrypted Long-Term Episodic Memory & Today's Commitments (`EpisodicMemoryStore`, `CommitmentStore`)**
   - Remembers your people, habits, deadlines, and projects across days — automatically captures `[REMEMBER]` facts and `[TODO]` commitments from voice chats and recorded calls/meetings.
   - Interactive **Today's Commitments & Follow-Ups** checklist in the app with 1-tap **Do It** (hands the task directly to Aagna) and **Done** buttons.
3. **Ambient Screen Copilot & 1-Tap Smart Reply (`ScreenCopilotEngine.kt`)**
   - Tap **Reply** in the floating Liquid Glass capsule (or ask *"What should I reply?"* / *"Is this a good deal?"*) over any WhatsApp, SMS, Gmail, Instagram, or shopping screen to get instant advice + **3 tailored 1-tap reply chips** (*Warm / Direct / Short*) typed directly into the chat field.
4. **All v4.0 Beast Mode OS Superpowers Included**
   - **Sub-15ms Local Fast-Router & Hardware Controls** (torch, volume, ringer, media, lock screen, screenshot, shades, timers, alarms, dialer, YouTube, app launch — ₹0.00 cost).
   - **On-Demand Vision Fallback** (API 30+ `takeScreenshot` + `deepseekv4.1-flash-1214` / `glm5.3-flash` + 64-bit `dHash` verification).
   - **Proactive OS Triggers**: Quick Settings Tile (API 34+ `PendingIntent`), Notification Digest + Direct Background `RemoteInput` Reply (OTPs/bank alerts filtered locally), and **Smart Call-State Auto-Record Pill**.
   - **Personal Context Vault, 1-Tap Voice Routines** (`Morning Brief`, `Driving Mode`, `Focus Mode`, `Heading Home`), and **Smart Clipboard Action Chips**.

## Build the APK in 1 Command

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
```

Output APK: `app\build\outputs\apk\debug\app-debug.apk` (or push to GitHub to auto-build via `.github/workflows/build-apk.yml`).
