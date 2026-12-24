# Aagna Voice OS

> **A 100% standalone, single-APK, multilingual voice-controlled Android agent powered by Sarvam AI.**
> Built for the **Sarvam AI Year-End Hackathon (Open Initiative)**.

No laptop. No Python backend. No USB tether. Everything runs **natively inside one Android APK** (`aagna-voice-os-debug.apk`).

---

## Key Capabilities

- **Multilingual Duplex Voice (`te-IN`, `hi-IN`, `ta-IN`, `en-IN`, Hinglish):** Code-mixed speech recognition via `saaras:v4` Realtime WebSocket (`100 ms` `linear16` `16 kHz` PCM chunks with hardware Acoustic Echo Cancellation) and `<250 ms` TTFA streaming speech via `bulbul:v4-flash`.
- **Sub-100 ms Barge-In:** Monotonic `turn_id` protocol pauses and flushes `AudioTrack` (`<20 ms`), cancels the companion coroutine, closes the active TTS WebSocket to stop billing, and enforces a global `>= 300 ms` WebSocket open stagger Mutex.
- **In-Process Android Accessibility Control:** Direct `AccessibilityService` execution (`<20 ms` UI reads, deterministic app launches, Unicode `ACTION_SET_TEXT` typing for Telugu/Hindi/Tamil/English, smooth gesture scrolling, back/home, and tree stability polling).
- **Fast `<5 ms` UI-Tree Pruner & PII Redactor:** Single-pass DFS pruning to max `45` scored nodes (`<= 4,200` chars) with automatic redaction for passwords, PIN/OTP, Aadhaar, PAN, cards, and UPI IDs plus canonical `screen_hash` (bottom-sheet-scoped for ride-hailing apps).
- **Dual-Track Brain & `sarvam-prism` Safety Gate:**
  - `sarvam-105b` strict 9-tool JSON planner (`reasoning_effort="low"`, `max_tokens=1024`).
  - `sarvam-105b-conversations` parallel cute companion voice track with a `350 ms` speak-gate.
  - `sarvam-prism` `/v2/systemone` fail-closed safety gate (`0.70` Indic / `0.85` English raw `noul` thresholds, regex pre-gate, immediate human handoff on `auth_credential >= 0.55`, and `screen_hash` re-verification before resuming confirmed actions).
- **Apple HIG + Liquid Glass Edge-Sidebar Mascot:** Floating right-edge frosted tab (`52dp x 76dp`) that expands into a `288dp` companion drawer with a 60fps custom-drawn vector mascot (`MascotCanvasView`) — zero OS emojis, `>= 44dp` touch targets, tabular numerals for live `ms` and `₹` PAYG telemetry, and auto-tuck during taps.

---

## Architecture

```text
app/src/main/java/com/aagna/os/
├── config/
│   ├── AagnaConfig.kt              # EncryptedSharedPreferences for key, language, speaker, optional custom TTS
│   └── CostTracker.kt              # Live exact PAYG INR ledger & latency telemetry
├── accessibility/
│   ├── AagnaAccessibilityService.kt # In-process rootInActiveWindow reader, actions, stability poller
│   ├── UiTreePruner.kt             # Single-pass DFS pruner (max 45 nodes) + PII/OTP redaction + screen_hash
│   └── WorkflowGuards.kt           # Guardrails for WhatsApp, Swiggy/Blinkit, Uber/Ola
├── voice/
│   ├── VoiceAudioEngine.kt         # AudioRecord (16 kHz PCM16 + AEC) + AudioTrack (<20 ms flush)
│   ├── SaarasSttClient.kt          # saaras:v4 Realtime WS (codemix, keyterms, session.end billing)
│   ├── BulbulTtsClient.kt          # bulbul:v4-flash WS (query-param model lock + 2.5 s watchdog)
│   ├── ExpressiveTtsClient.kt      # Optional env/Settings adapter for Sarvam's latest TTS model
│   └── DuplexVoiceManager.kt       # State machine + turn_id barge-in + >=300 ms WS stagger + 4G backoff
├── agent/
│   ├── SarvamPlannerClient.kt      # sarvam-105b strict 9-tool JSON planner
│   ├── SarvamBuddyClient.kt        # sarvam-105b-conversations parallel companion track
│   ├── PrismSafetyGate.kt          # sarvam-prism /v2/systemone fail-closed gate + HITL voice confirm
│   └── AgentLoopEngine.kt          # Max-12-step execution loop + 6-level stuck-loop recovery
└── ui/
    ├── MainActivity.kt             # One-screen HIG setup (API key, Accessibility, Overlay, Mic, Battery)
    ├── OverlayMascotService.kt     # Liquid Glass floating edge tab & expandable companion drawer
    └── MascotCanvasView.kt         # 60fps vector mascot expressions (zero OS emojis)
```

---

## Setup on Your Android Phone

1. Install `aagna-voice-os-debug.apk` on your Android 8.0+ (`minSdk 26`) device.
2. Open **Aagna Voice OS** and enter your `SARVAM_API_KEY` (stored locally in `EncryptedSharedPreferences`, never hardcoded or transmitted anywhere except `api.sarvam.ai`).
3. Optional: configure **Sarvam's latest TTS model** in Settings strictly for async task-complete sign-offs and `"Read screen aloud"` mode. Leave empty to use `bulbul:v4-flash`.
4. Enable:
   - **Accessibility Service** → *Aagna Voice OS Control*
   - **Display over other apps** (*Floating Mascot Overlay*)
   - **Microphone** permission
   - **Disable Battery Optimization** (recommended on MIUI/HyperOS, Realme, Samsung)
5. Tap **Launch Floating Mascot**. The cute right-edge tab will appear over WhatsApp, Swiggy, Blinkit, Uber, Ola, and Home.

---

## Safety Guarantees

- **Zero Unconfirmed Irreversible Actions:** Every Send, Pay, Place Order, Confirm Ride, Delete, or Credential tap triggers **`SAFETY GATE: HOLD`** with grounded target/amount readback and both voice confirmation and manual Cancel/Confirm controls.
- **Immediate Human Handoff:** `FLAG_SECURE` screens, UPI PIN, MPIN, OTP, CAPTCHA, and biometric prompts hand off to the user immediately with zero automation attempts.
- **Fail-Closed:** Any `sarvam-prism` timeout or HTTP error fails closed to `HARD_PAUSE`.

---

## Build & Test

### Local Gradle
```bash
gradle testDebugUnitTest assembleDebug --no-daemon
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

### GitHub Actions CI
Every push to `main` / `master` runs unit tests, builds the debug APK, and uploads **`aagna-voice-os-debug.apk`** as a workflow artifact via [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml).

---

## Security & Privacy

- API keys are never committed to source control or git history.
- Sensitive on-screen content (passwords, OTPs, Aadhaar, PAN, card numbers, UPI IDs) is redacted locally before leaving the device.
