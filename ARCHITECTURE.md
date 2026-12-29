# WhisperGlass v2.8.0 — Technical Architecture

**WhisperGlass** (`com.whisperglass.app`) is an ultra-low-latency native Kotlin Android simultaneous translator for smart glasses and Bluetooth earpieces. It combines **three on-device ONNX neural models** with the **Gemini Live API (`BidiGenerateContent` WebSocket)** to whisper natural English translations of ambient Turkish speech while muting the wearer's own voice, filtering cafe/music noise, preserving long Turkish SOV sentences, surviving phone sleep/Doze mode, and keeping smart-glasses LEDs off during silence.

---

## 1. End-to-End Audio & Neural Pipeline

There are two paths. The mode and the model decide which one runs:

| | Live stream (default, TR → EN) | Single clips (TR ↔ EN, Only When Addressed, or a conversation model) |
|---|---|---|
| Model | `gemini-3.5-live-translate-preview` → `gemini-4-live-translate` | `gemini-live-1` → `gemini-4-live` → `gemini-2.5-flash-native-audio-preview-12-2025` |
| Audio leaves the phone | At once, in 100 ms chunks | After the end of a sentence |
| Sound | Microphone + slow volume correction | GTCRN-filtered, normalized clip |
| Turns | None | `TurnTracker`, `TurnTranslationGate` |

### 1a. Live stream

```text
[Mic 16 kHz] ──► [HPF + GTCRN + Silero VAD]  only decides: is someone speaking?
     │           [CAM++ every ~1 s on the newest 1.5 s]  is it the wearer? (threshold + 0.05)
     ▼
[LiveStreamGate]  1 s of pre-roll, 8 s of room sound after the last speech, silence instead of the wearer,
     │            up to 8 s kept while the connection is down
     ▼
[GeminiLiveClient.sendLiveAudio]  translationConfig: target "en", echoTargetLanguage = false (English stays silent)
     ▼
[NativeAudioEngine]  SilenceTrimmer (LED), catchUpSpeed 1.0–1.4x while whispers wait
[LiveTranscript]     splits the endless text into lines, because the server sends no turn numbers
```

If no translation model is available, the client falls back to a conversation model and the clip path takes over in the same session.

### 1b. Single clips

```text
[Phone Far-Field Mic (16 kHz PCM, VOICE_RECOGNITION)]
        │
        ▼
[140 Hz Vocal HPF + GTCRN Streaming Speech Enhancer (gtcrn_simple.onnx, 524 KB)]
   • n_fft=512, hop=256, periodic sqrt(Hann) COLA (~2.5 ms/hop)
   • -18.6 dB background music suppression, 97.7% quiet distant speech preservation
        │
        ├──► [Silero VAD v5 (silero_vad.onnx, 2.2 MB, 512-sample / 32 ms frames)]
        │       • Adaptive loud-room floor (0.40 → 0.52)
        │       • Pure-VAD speech buffer isolated for CAM++ (prevents silence CMN poisoning)
        │
        ├──► [WeSpeaker CAM++ INT8 (campplus_int8.onnx, 8.0 MB)]
        │       • Exact Kaldi 80-bin Log-Mel Fbank (Hamming, 32768 scale, 0.97 pre-emph, CMN)
        │       • Wearer voice rejected on-device (default threshold 0.40, up to 12 online-learned vectors)
        │       • 3.5s sticky turn window + 1-tap live "That Was Me — Mute & Learn Voice"
        │
        ▼
[SpeechSegmentPipeline — Turkish SOV Endpointing + Queue in Order of Speech]
   • Keeps continuous Turkish SOV clauses intact up to 5.5s
   • 5.5s–8s: splits on a 352 ms pause; 8s–12s: splits on the first 160 ms breath
   • 12s hard cap with 384 ms overlap carry-over (never chops final Turkish verb)
   • Distant voice boost (-16 dBFS + 2–4 kHz consonant presence shelf)
   • Queue: strictly in the order of speech. NEAR / FAR is only a label and a sound setting
   • SpeakerTracker: tells the people nearby apart (CAM++ clusters, in memory only)
   • Pieces of one sentence are joined when the same voice goes on; two voices are never joined
        │
        ▼
[GeminiLiveClient — BidiGenerateContent WebSocket]
   • Model fallback: gemini-live-1 → gemini-4-live → gemini-2.5-flash-native-audio-preview-12-2025
   • 3-level setup fallback (L0 → L1 → L2), temperature=0.2 (anti-assistant lock)
   • Race-free connectionIdGen guard + 55-second silent PCM keepalive (prevents 120s idle 1008 drop)
        │
        ▼
[TurnTracker — One Clip at a Time, Without Dead Time]
   • The next clip goes out at generationComplete, up to 1.5 s before the whisper ends (NO_INTERRUPTION)
   • Ignores the late turnComplete of the clip before; time limits for a silent or stalled model
        │
        ▼
[TurnTranslationGate — Deterministic Post-Filter]
   • Blocks SKIP sentinel, wearer English speech in TR→EN mode, echo loops, and accidental AI-assistant replies
   • Triggers 130 ms dual-tone chime + 65 ms haptic + "Question for you:" cue on direct questions
        │
        ▼
[NativeAudioEngine — On-Demand 24 kHz Bluetooth A2DP Whisper Playback]
   • Starts PAUSED; wakes with 60 ms silent BT lead-in so word #1 is never clipped
   • Auto-pauses & flushes ~1.08s after whisper ends → smart-glasses DAC sleeps & LED turns OFF
   • MediaSession + AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK active only during whispers
```

---

## 2. Phone Sleep / Screen-Off Survival Stack

Implemented in `WhisperForegroundService.kt`:
- `ForegroundService` (`FOREGROUND_SERVICE_TYPE_MICROPHONE | FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK`, optional `CAMERA`).
- `PowerManager.PARTIAL_WAKE_LOCK` (`WhisperGlass::CpuAudioLock`).
- `WifiManager.WIFI_MODE_FULL_LOW_LATENCY` lock.
- `ConnectivityManager.NetworkCallback` detecting Wi-Fi ↔ 4G/5G handovers and triggering immediate WebSocket reconnect.
- On-demand `MediaSession` + transient `AudioFocus` (active during whispers, paused when idle to keep smart-glasses LED off and save battery).

---

## 3. Core Source Modules

| Module | File | Responsibility |
|---|---|---|
| Audio I/O | `android/app/src/main/java/com/whisperglass/app/audio/NativeAudioEngine.kt` | 16 kHz capture, on-demand 24 kHz playback with 60 ms BT lead-in & ~1s idle pause, question chime |
| Music/Noise Filter | `android/app/src/main/java/com/whisperglass/app/audio/NeuralSpeechEnhancer.kt` | Streaming GTCRN ONNX inference (STFT/iSTFT) |
| VAD | `android/app/src/main/java/com/whisperglass/app/audio/SileroVadEngine.kt` | Silero VAD v5 frame speech probability |
| Speaker ID | `android/app/src/main/java/com/whisperglass/app/audio/NeuralSpeakerVerifier.kt` | Kaldi Fbank + CAM++ INT8 embedding & cosine verification |
| Segmenter & Queue | `android/app/src/main/java/com/whisperglass/app/audio/SpeechSegmentPipeline.kt` | Turkish SOV clause endpointing, queue in order of speech, joining of broken sentences, distant speech normalization |
| Live Stream | `android/app/src/main/java/com/whisperglass/app/audio/LiveStreamGate.kt` | What goes to a live translation model, and when |
| Whisper Playback | `android/app/src/main/java/com/whisperglass/app/audio/WhisperPlayback.kt` | Drops silent server audio, speeds up waiting whispers |
| Live Transcript | `android/app/src/main/java/com/whisperglass/app/service/LiveTranscript.kt` | Lines for a stream without turns |
| Speakers Nearby | `android/app/src/main/java/com/whisperglass/app/audio/SpeakerTracker.kt` | Speaker numbers from CAM++ embeddings, in memory only |
| Turn State | `android/app/src/main/java/com/whisperglass/app/network/TurnTracker.kt` | When the next clip may go out |
| Enrollment | `android/app/src/main/java/com/whisperglass/app/audio/WearerVoiceEnrollmentSession.kt` | Auto-VAD bilingual voice enrollment & instant live voice test |
| Live Client | `android/app/src/main/java/com/whisperglass/app/network/GeminiLiveClient.kt` | Resilient `BidiGenerateContent` WebSocket, fallback chain, 55s keepalive |
| Spoken Reply | `android/app/src/main/java/com/whisperglass/app/network/ReplyTranslator.kt` | One reply EN → TR on its own connection. `ReplyDrain` decides when it is complete |
| Reply Playback | `android/app/src/main/java/com/whisperglass/app/audio/ReplySpeaker.kt` | Turkish on the phone speaker, released after every reply |
| History | `android/app/src/main/java/com/whisperglass/app/history/HistoryStore.kt` | Text on the phone, 30 days, off by default, plus the marked wrong translations |
| Usage | `android/app/src/main/java/com/whisperglass/app/usage/UsageMeter.kt` | Minutes of sound to and from Gemini per day |
| Output Gate | `android/app/src/main/java/com/whisperglass/app/network/TurnTranslationGate.kt` | Deterministic `SKIP`, English-in-TR→EN blocker, echo & AI-reply guard |
| System Prompt | `android/app/src/main/java/com/whisperglass/app/prompt/PromptEngine.kt` | Translator-only lock, Turkish dialects (`şive`), song-lyrics ignore, anti-assistant few-shots |
| Background Service | `android/app/src/main/java/com/whisperglass/app/service/WhisperForegroundService.kt` | End-to-end orchestration, sleep/Doze locks, dynamic long-turn drain timeouts |
| UI | `android/app/src/main/java/com/whisperglass/app/ui/MainActivity.kt` | 100% English UI, Android 15 inset-safe Top App Bar, version badge, one-time What's New dialog |
