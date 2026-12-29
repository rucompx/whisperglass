# WhisperGlass v2.8.0

**Live Smart-Glasses / Bluetooth Earpiece Simultaneous Translator (Native Android Kotlin + On-Device ONNX Neural Stack + Gemini Live API)**

Built for an English-speaking wearer in Türkiye: whispers natural, concise English translations of ambient Turkish speech (near or far, regional dialects/`şive`, noisy cafes) while muting the wearer's own voice, surviving screen-off/Doze mode, and turning off smart-glasses status LEDs during silence.

---

## Direct APK Download (No GitHub Login Required)

- **Latest APK (Recommended):** [WhisperGlass-latest.apk](https://raw.githubusercontent.com/rucompx/whisperglass/main/releases/WhisperGlass-latest.apk)
  - **v2.8.0 is signed with a test key.** Uninstall the old WhisperGlass first (v2.7.1 too), or Android refuses the installation. This deletes the API key, the settings and the voice profile on the phone.
- **Previous version (release key):** [WhisperGlass-v2.4.3.apk](https://raw.githubusercontent.com/rucompx/whisperglass/v2.4.3/releases/WhisperGlass-v2.4.3.apk)
- **All Releases & Changelog:** [GitHub Releases](https://github.com/rucompx/whisperglass/releases)

---

## What changed in `v2.8.0`

- **Reply in Turkish:** tap the button, speak English, tap again. The phone says it in Turkish through its own speaker, also while earphones or glasses are connected. During a reply the other people are not translated.
- **History:** the text of the conversations stays on the phone for 30 days. It is off until you turn it on. Sound is never stored.
- **Last Translation Was Wrong:** one tap saves the sentence on the phone, to check or share later.
- **Connection sounds:** two falling notes when nobody is translated, two rising notes when it works again.
- **Minutes of use** in Settings, and a privacy notice before the first translation.

## What changed in `v2.7.1`

- Without earphones the app translated its own whisper again and again. The microphone now pauses while the phone speaker whispers. Speech during that time is lost, so use earphones or glasses.

## What changed in `v2.7.0`

- TR → EN mode translates while people speak. It streams the microphone to `gemini-3.5-live-translate-preview` and no longer waits for the end of a sentence.
- The model hears the microphone sound with a slow volume correction, not the noise-filtered sound.
- Waiting whispers play a little faster until they have caught up.
- Silent audio from the server is not played, so the glasses LED can turn off.
- The modes `TR ↔ EN` and `Only When Addressed` still translate sentence by sentence, because the translation models know one direction only.

## Key Capabilities

1. **Smart-Glasses Idle LED & Battery Saver (`v2.4.3`)**
   - On-demand `AudioTrack` with a **60 ms silent Bluetooth A2DP wake lead-in** (zero word clipping) that automatically pauses & flushes **~1s** after each whisper, plus on-demand `MediaSession` & `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`.
2. **Smart Turkish SOV Long-Speech Endpointing (`v2.4.2`)**
   - Keeps continuous Turkish sentences intact up to **5.5s**, splits on a **352 ms** pause up to **8s** and on a **160 ms** breath up to **12s**, and carries **384 ms** overlap at hard splits so the sentence-final Turkish verb is never cut off.
3. **Strict Translator-Only Lock (`v2.4.1`)**
   - `temperature = 0.2`, explicit anti-assistant prompt rules, and `TurnTranslationGate` prevent Gemini from answering Turkish questions instead of translating them.
4. **On-Device 3-Model Neural Audio Stack (`v2.0.0–v2.4.0`)**
   - **GTCRN (`gtcrn_simple.onnx`, 524 KB):** Streaming speech enhancement (`-18.6 dB` music suppression, `97.7%` distant voice preservation).
   - **Silero VAD v5 (`silero_vad.onnx`, 2.2 MB):** `<1 ms/frame` speech detection + adaptive loud-room threshold.
   - **WeSpeaker CAM++ INT8 (`campplus_int8.onnx`, 8.0 MB):** Kaldi 80-bin Log-Mel speaker verification + 1-tap live `"That Was Me — Mute & Learn Voice"` online learning.
5. **Resilient Gemini Live Connection & Sleep Mode Guard**
   - Race-free WebSocket reconnect, 3-model / 3-level setup fallback, **55-second silent PCM keepalive**, `ForegroundService`, `PARTIAL_WAKE_LOCK`, `WifiLock`, and `NetworkCallback`.

---

## Developer & AI Agent Quick Start

> **AI Agents (Antigravity, Claude Code, Cursor, Codex, etc.):** Start by reading [`AGENTS.md`](./AGENTS.md) and [`ARCHITECTURE.md`](./ARCHITECTURE.md) before modifying code.

### Build from Source (JDK 17 + Android SDK 35)
```bash
git clone https://github.com/rucompx/whisperglass.git
cd whisperglass/android

# Debug APK (no signing keystore needed)
./gradlew assembleDebug --no-daemon

# Release APK (signs with app/whisperglass-release.jks + WG_STORE_PASS / WG_KEY_PASS; no keystore = debug signing)
./gradlew assembleRelease --no-daemon

# Unit tests
./gradlew testDebugUnitTest --no-daemon
```

### Repository Structure
- [`AGENTS.md`](./AGENTS.md) — AI coding agent guide, invariants, and release workflow
- [`ARCHITECTURE.md`](./ARCHITECTURE.md) — Full `v2.8.0` neural & network architecture
- `android/` — Native Kotlin Android Studio / Gradle project + bundled ONNX models
- `releases/WhisperGlass-latest.apk` — Newest signed APK. Older versions stay available on their git tags (`vX.Y.Z`)
- `web/` — Early browser-based prototype
