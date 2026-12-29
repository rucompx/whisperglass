# AGENTS.md — AI Coding Agent Guide for WhisperGlass

This file gives any AI coding agent (Antigravity, Claude Code, Cursor, Codex, GitHub Copilot, etc.) the exact context, invariants, and build workflow needed to work safely on **WhisperGlass**.

---

## 1. Product Goal & Core Rules (DO NOT VIOLATE)

**WhisperGlass** (`com.whisperglass.app`) is a native Kotlin Android live simultaneous translator built for smart glasses / Bluetooth earpieces.

- **Target Wearer:** An **English speaker who does NOT speak Turkish**, living/visiting in Türkiye. People around them speak **Turkish** (near or far, sometimes with regional dialects/`şive` or background music/cafe noise).
- **Mandatory Behavioral Rules:**
  1. **Translate ambient Turkish spoken by OTHER people → natural, concise English** whispered into the glasses/earpiece. On direct questions aimed at the wearer, play a soft 130 ms dual-tone chime + 65 ms haptic + `"Question for you: "` cue.
  2. **NEVER translate, echo, or reply to the wearer's own voice** (whether speaking English OR attempting broken Turkish).
  3. **NEVER translate English speech in `TR → EN` mode.**
  4. **NEVER answer Turkish questions as an AI assistant** — ONLY translate the question itself into English.
  5. **Keep long Turkish SOV sentences intact** (verbs come at the end of Turkish sentences — do NOT chop mid-sentence at 3–4s).
  6. **App UI Language MUST remain 100% pure English**, with a visible version badge in the Top App Bar (`tvAppVersion`) and Settings (`tvSettingsVersion`), Android 15 edge-to-edge `WindowInsetsCompat` Top App Bar separation, and a one-time `"What's New"` dialog on version updates (`ConfigStore.getLastSeenVersionCode`).
  7. **Smart-Glasses Idle LED & Battery Saver:** Never keep `AudioTrack` permanently in `PLAYSTATE_PLAYING` or `MediaSession` permanently in `STATE_PLAYING` during silence — that lights the smart glasses' status LED nonstop and drains battery.

---

## 2. Repository Layout

```text
whisperglass/
├── AGENTS.md                   # This agent handoff guide
├── CLAUDE.md                   # Pointer to AGENTS.md for Claude Code
├── ARCHITECTURE.md             # Full v2.8.0 system & neural pipeline architecture
├── README.md                   # User overview, APK download links & quick start
├── android/                    # Native Kotlin Android project (compileSdk 35, minSdk 26, JDK 17)
│   ├── gradlew / gradlew.bat   # Portable Gradle 8.8 wrapper
│   ├── app/build.gradle.kts    # Version info, ONNX Runtime 1.22.0, OkHttp, CameraX
│   └── app/src/main/
│       ├── assets/models/      # Bundled uncompressed ONNX models (noCompress += "onnx")
│       │   ├── gtcrn_simple.onnx   (524 KB — streaming 16kHz speech enhancement / music filter)
│       │   ├── silero_vad.onnx     (2.2 MB — 16kHz 512-sample/32ms VAD)
│       │   └── campplus_int8.onnx  (8.0 MB — WeSpeaker CAM++ INT8 speaker verification)
│       └── java/com/whisperglass/app/
│           ├── audio/
│           │   ├── NativeAudioEngine.kt             # 16kHz AudioRecord + on-demand 24kHz AudioTrack (60ms BT wake lead-in, ~1s idle pause)
│           │   ├── NeuralSpeechEnhancer.kt          # Streaming GTCRN ONNX (n_fft=512, hop=256, periodic sqrt-Hann COLA)
│           │   ├── SileroVadEngine.kt               # Silero VAD v5 ONNX wrapper (512 samples + 64-sample context)
│           │   ├── NeuralSpeakerVerifier.kt         # WeSpeaker CAM++ INT8 + exact Kaldi 80-bin Log-Mel Fbank + online learning
│           │   ├── SpeechSegmentPipeline.kt         # Dual-stream pipeline, Turkish SOV clause endpointing, queue in order of speech, joins broken sentences
│           │   ├── LiveStreamGate.kt                # Continuous stream for the live translation models (default path)
│           │   ├── WhisperPlayback.kt               # SilenceTrimmer (LED) + catch-up speed
│           │   ├── SpeakerTracker.kt                # Speaker 1 / 2 / 3... from CAM++ embeddings (memory only)
│           │   ├── ReplySpeaker.kt                  # Turkish reply on the phone speaker
│           │   └── WearerVoiceEnrollmentSession.kt  # Auto-VAD bilingual voice enrollment + instant live TR/EN verifier
│           ├── config/
│           │   └── WhisperConfig.kt                 # SharedPreferences persistence (API key, mode, thresholds, musicFilterEnabled, etc.)
│           ├── network/
│           │   ├── GeminiLiveClient.kt              # Gemini Live BidiGenerateContent WebSocket, 3-level setup fallback, 55s silent keepalive
│           │   ├── TurnTracker.kt                   # When the next clip may go out (generationComplete / turnComplete / time limits)
│           │   ├── LiveTranslateSetup.kt            # Setup message of the live translation models + server address
│           │   ├── ReplyTranslator.kt / ReplyDrain.kt  # Spoken reply EN → TR on its own connection
│           │   └── TurnTranslationGate.kt           # Deterministic SKIP sentinel + TR-vs-EN classifier + echo & AI-reply blocker
│           ├── prompt/
│           │   └── PromptEngine.kt                  # Strict translator-only system instructions, Turkish dialect/lyrics/anti-assistant rules
│           ├── history/                             # Text history + wrong translations, on the phone only
│           ├── usage/UsageMeter.kt                  # Minutes of sound per day
│           ├── service/
│           │   ├── WhisperForegroundService.kt      # Full lifecycle, Sleep/Doze locks, on-demand MediaSession/AudioFocus, dynamic turn timeouts
│           │   └── WhisperStateBus.kt               # StateFlow UI state & live log ring buffer
│           └── ui/
│               └── MainActivity.kt                  # 100% English Material UI, inset-safe Top App Bar, version badge, What's New dialog (+ SetupDialogs.kt, HistoryDialogs.kt)
├── android/app/src/androidTest/ # Emulator test: the real app with FakeGemini in place of the server
├── android/app/src/test/       # JVM unit tests (./gradlew testDebugUnitTest): output gate + replay harness
├── scripts/make-synthetic-corpus.sh  # espeak-ng speech corpus for the replay harness in CI
├── .github/workflows/android.yml  # CI: unit tests + debug build on every push to main and every pull request
└── web/                        # Early browser prototype (reference only)
```

`releases/WhisperGlass-latest.apk` is the ONLY APK in git. Its raw URL is the public download link and must keep working: `https://raw.githubusercontent.com/rucompx/whisperglass/main/releases/WhisperGlass-latest.apk`. Versions up to v2.4.3 stay downloadable from their tags.

---

## 3. Critical Technical Invariants (Read Before Editing!)

### On-Device Neural Audio Stack
1. **GTCRN (`NeuralSpeechEnhancer.kt`):**
   - Uses exact 16 kHz STFT (`n_fft=512`, `hop=256`, periodic `sqrt(Hann)` analysis & synthesis window for COLA) + 140 Hz vocal HPF.
   - Suppresses pure music by ~18.6 dB while preserving ~97.7% of quiet distant speech (`~2.5 ms/hop`).
2. **CAM++ Speaker Verification (`NeuralSpeakerVerifier.kt`):**
   - **DO NOT** feed pre-roll/trailing silence frames into CAM++ — silence poisons Cepstral Mean Normalization (CMN) and drops same-speaker cosine similarity from `~0.67` down to `~0.33`. `SpeechSegmentPipeline` intentionally maintains a separate pure-VAD speech buffer for CAM++.
   - **DO NOT** change the Kaldi Fbank parameters: `Hamming` window, `32768f` int16 amplitude scaling, DC removal before `0.97` pre-emphasis, 80 Mel bins (`20–7600 Hz`), per-utterance CMN.
   - **DO NOT** remove `wrapToPoolBoundary()`. CAM++ has 52 `AveragePool` nodes (window 100, `ceil_mode=1`) after a 2x frame reduction. With a partial last window, ONNX Runtime 1.22 returns NaN or different values on every run. Features must be a multiple of 200 frames.
   - Default threshold is `0.40f`: in the speech benchmark (LibriSpeech voices) 0.35 muted 9.3% of the clips of other people, 0.40 mutes 5.6%, and the wearer's own voice leaks 3.8% instead of 1.9% (stored under key `voiceMatchThreshold_v22`), with up to `12` online-learned templates (`neural_wearer_embeddings_v3.json`).
3. **Turkish SOV Long-Speech Endpointing (`SpeechSegmentPipeline.kt`):**
   - Keeps continuous speech intact up to **5.5s** (`SOFT_CLAUSE_SPLIT_FRAMES`), splits on the first **160 ms** natural breath between **5.5s–10.5s**, and hard-splits at **10.5s** (`MAX_SPEECH_FRAMES`) with **384 ms** (`OVERLAP_CARRY_FRAMES`) overlap carry-over so the sentence-final Turkish verb is never severed.
   - **The queue is in the order of speech. Never sort it by loudness or distance.** NEAR/FAR is only a label and a sound setting: one person moves around the -30 dB line all the time, and sorting by it shuffled conversations (up to v2.5.0).
   - A pause of 544 ms cuts a piece. The piece then waits until `Endpointing.holdMs` of silence. If the same voice (`SpeakerTracker`) goes on, the pieces become one clip. Never join two voices: the translation would mix two people.
   - Sentence-end settings live in `Endpointing`. Change them only with a before/after run of the speech benchmark.
4. **Smart-Glasses Idle LED & Battery (`NativeAudioEngine.kt` & `WhisperForegroundService.kt`):**
   - `AudioTrack` starts paused, wakes on demand with a **60 ms** silent lead-in (`btWakeLeadIn`) so Bluetooth A2DP glasses never clip word #1, and pauses/flushes via `pauseTrackIdle()` (guarded by `playbackLock`) after ~1.08s of silence.
   - `MediaSession` starts in `STATE_PAUSED` (`isActive = false`) and requests `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` only during active playback.
   - `playbackRemainingMs()` follows the scheduled audio duration (`playbackEndsAtMs` + 250 ms), NOT `isCurrentlyPlaying`. The idle-pause timer keeps `isCurrentlyPlaying` true for ~1.08s; if the queue consumer waits on it, every turn loses ~1s.
5. **Output Gate (`TurnTranslationGate.kt`):**
   - The input transcript arrives in pieces and a rejection is final. Reject mid-stream only on confident English (two or more distinct unambiguous English words). Weak evidence waits for the forced decision.
   - Words in `AMBIGUOUS_WORDS` (`her`, `on`, `at`, `can`, `he`...) are also everyday Turkish words. They count as English only next to an unambiguous English word. Add every new collision there, and add a case to `TurnTranslationGateTest`.

### Live translation stream (default path, TR → EN)
- **Do not make `gemini-4-live-translate` the first model without a new test.** In Turkish it often loses the first word after a pause ([forum report](https://discuss.ai.google.dev/t/bug-gemini-4-live-translate-drops-or-misrecognizes-first-words-after-pauses-regression-from-3-5/215384), confirmed by Google on 2026-12-23): 19 of 78 sentences, against 0 of 26 with `gemini-3.5-live-translate-preview`.
- **NEVER send `temperature` to a translation model.** Low values make it send silent audio.
- `systemInstruction` may only hold register, names and topic (`buildLiveTranslateInstruction`). No output-format rules, no SKIP.
- **Never send the GTCRN-filtered sound.** The filter is only for the VAD and the voice check.
- **Never play silent server audio** (`SilenceTrimmer`): it would keep the glasses LED on.
- **On the phone speaker the microphone pauses while a whisper plays** (`micHearsWhisper()`). Without this the app translates its own whisper in an endless loop: `echoTargetLanguage = false` does not stop it. With earphones or glasses nothing is paused.
- The voice check needs ~1 s of speech, so the first second of the wearer's own voice goes out. English stays silent (`echoTargetLanguage = false`), and `isOwnVoiceEcho()` drops a whisper that can only come from the wearer.
- **Real test:** `scripts/bench/gemini_eval.mjs`, workflow `gemini-eval.yml` (manual, needs the secret `GEMINI_API_KEY`, set only by the owner). Keep its setup message in step with `LiveTranslateSetup`.

### Spoken reply, history, privacy
- **While a reply runs, `NativeAudioEngine.divertMic` is set.** The microphone goes to the reply only, and later nowhere, until the Turkish and its echo are over. Every way out of a reply (end, error, cancel, stop, restart) must set it back to null, or the app stays deaf.
- The reply plays on the phone speaker even when glasses are connected: the other person has to hear it.
- The history is off by default and holds text only. If you change what is stored or sent, change the notice in `SetupDialogs` too: it must stay true.
- Line numbers (`turnIds`) belong to the process, not to the service. The transcript on the screen outlives the service.

### Gemini Live API (`GeminiLiveClient.kt`)
- **No message has a turn id.** `turnComplete` can arrive as late as the end of playback, after the next clip was sent. All turn logic goes through `TurnTracker` (with tests). Screen text goes through `WhisperStateBus.appendTurnText(turnId, ...)`, because Turkish and English pieces alternate.
- `activityHandling: NO_INTERRUPTION` is needed to send a clip while a whisper is playing. If the server rejects it, the client drops it (`turnExtras`) and waits for the whisper to end, as before.
- Endpoint: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=...`
- Model fallback chain: `gemini-live-1` → `gemini-4-live` → `gemini-2.5-flash-native-audio-preview-12-2025`.
- **NEVER send `speechConfig.languageCode`** on native-audio models (causes WebSocket close `1007`).
- **Keep the 55-second silent PCM keepalive** — Gemini Live drops idle sessions with `1008` after 120 seconds of client inactivity (WebSocket Ping frames do NOT reset this timer).
- **Keep `connectionIdGen`** incremented *before* `okHttpClient.newWebSocket(...)` to prevent fast-TLS `onOpen` stale-socket race conditions.
- **Keep `temperature = 0.2`** for the conversation models in `generationConfig` (levels L0/L1; omitted on bare L2 fallback) to prevent AI-assistant drift.

---

## 4. Building & Testing

### Prerequisites
- **JDK 17** (`JAVA_HOME` pointing to OpenJDK 17)
- **Android SDK** (`ANDROID_HOME` with `platforms;android-35` and `build-tools;35.0.0`)

### Build Commands
```bash
cd android

# Debug APK (works anywhere, no keystore required)
./gradlew assembleDebug --no-daemon

# Release APK (signs with android/app/whisperglass-release.jks; no keystore = debug signing)
./gradlew assembleRelease --no-daemon

# Unit tests (pure JVM, no device)
./gradlew testDebugUnitTest --no-daemon
```

Release signing reads `WG_STORE_PASS` and `WG_KEY_PASS` from the environment, or from Gradle properties of the same name in `~/.gradle/gradle.properties`. If the keystore is present and a password is missing, the release build fails on purpose.

### Emulator test (the real app, no Gemini key)

The CI job `emulator` installs the debug APK on a virtual phone and runs `AppFlowTest`: first start, key, translation, spoken reply, lost connection, history, settings. `FakeGemini` answers in place of the server, so it proves that the parts work together, NOT that a translation is good. Screenshots are in the artifact `emulator-shots`. With an own emulator: `./gradlew assembleDebug assembleDebugAndroidTest`, then `bash scripts/emulator-test.sh`.

### Replay harness (measure audio changes without a phone)

`android/app/src/test/java/com/whisperglass/app/replay/` runs WAV recordings through the real on-device chain on the JVM: 140 Hz HPF → GTCRN → Silero VAD → SOV endpointing → CAM++ own-voice check → queue. It uses the production classes and the bundled ONNX models. It stops where the network starts: nothing is sent to Gemini, so it does not measure translation quality or end-to-end latency.

- **Any change to `SpeechSegmentPipeline`, `NeuralSpeakerVerifier`, `NeuralSpeechEnhancer`, `SileroVadEngine` or their thresholds must run the harness before and after, and report both numbers.**
- A corpus is a folder of WAV files (any sample rate, mono or stereo) plus `corpus.json`. The format is documented at the top of `ReplayCorpus.kt`. Each recording is `other` (must pass), `wearer` (must be muted) or `none` (music/noise: no segment at all).
- Your own corpus: `WG_CORPUS_DIR=/path/to/corpus ./gradlew testDebugUnitTest --no-daemon`. The report goes to `android/app/build/reports/replay/<name>.md` and to the build log.
- **Recordings of real people are private. NEVER commit them to this public repository.** Keep the corpus outside the repo (`corpus/` is git-ignored as a safety net).
- **Speech benchmark** (`scripts/bench/`, workflow `speech-benchmark.yml`): real Turkish sentences (FLEURS) that are clean, broken by pauses, far in noise, 1.5 x faster, or said by three people in a row, and real voices (LibriSpeech). It reports words right, translation score, order, wait, own-voice errors and speaker numbers. It transcribes and translates each clip alone with open models, NOT with Gemini: use it to compare two versions of the app. The datasets are downloaded in CI and never enter the repository.
- CI builds a synthetic corpus with `scripts/make-synthetic-corpus.sh` (espeak-ng voices, no real person). It proves that speech flows through the chain and guards the endpointing rules. It is NOT evidence of real-world accuracy: formant-synthesis voices are not human speakers.
- `ReplayHarness.enroll()` copies the constants of `WearerVoiceEnrollmentSession.runAutoEnrollment` (85 Hz HPF, VAD 0.40, -48 dB, 105 frames). If you change one, change the other.

Output APKs:
- Debug: `android/app/build/outputs/apk/debug/app-debug.apk`
- Release: `android/app/build/outputs/apk/release/app-release.apk`

---

## 5. Security & Release Rules

- **NEVER commit `*.jks`, `*.keystore`, `local.properties`, keystore passwords, or any Gemini API keys** to this public repository. Do not add a password fallback to `build.gradle.kts`.
- **NEVER commit any `*.apk` except `releases/WhisperGlass-latest.apk`**, and that one only for a real release: each new copy adds ~48 MB to the git history forever. Sign it with the release key, or installed apps cannot update (see `test_key` below).
- When bumping a release:
  1. Increment `versionCode` and update `versionName` in `android/app/build.gradle.kts`.
  2. Update `showWhatsNewDialog()` in `android/app/src/main/java/com/whisperglass/app/ui/MainActivity.kt` (keep 100% English).
  3. Update `README.md` with the new version link.
  4. Merge to `main`, then run the **Signed release** workflow (Actions tab, or `gh workflow run release.yml`). It runs the tests, builds with the release key, checks signature / certificate / versionCode against the published APK (`scripts/check-release-apk.sh`), replaces `releases/WhisperGlass-latest.apk` on `main` and creates the GitHub Release. `-f publish=false` builds and checks only. `-f test_key=true` signs with a throwaway key and needs no secrets: a different key on every run, so users must uninstall first. Use it only when the owner asks. v2.5.0 and v2.6.0 were published this way; the next release-key version also needs one uninstall.
  5. The workflow needs the repository secrets `WG_KEYSTORE_B64`, `WG_STORE_PASS` and `WG_KEY_PASS`. Only the repository owner sets them. NEVER print them in a log or add them to a `pull_request` workflow.
