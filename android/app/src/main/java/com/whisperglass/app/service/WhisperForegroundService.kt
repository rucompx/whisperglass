package com.whisperglass.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.whisperglass.app.BuildConfig
import com.whisperglass.app.R
import com.whisperglass.app.audio.LiveStreamGate
import com.whisperglass.app.audio.NativeAudioEngine
import com.whisperglass.app.audio.NeuralSpeakerVerifier
import com.whisperglass.app.audio.NeuralSpeechEnhancer
import com.whisperglass.app.audio.QueuedUtterance
import com.whisperglass.app.audio.ReplySpeaker
import com.whisperglass.app.audio.SPEAKER_ECHO_MS
import com.whisperglass.app.audio.SileroVadEngine
import com.whisperglass.app.audio.SpeakerTracker
import com.whisperglass.app.audio.SpeechSegmentPipeline
import com.whisperglass.app.config.ConfigStore
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.history.HistoryRecorder
import com.whisperglass.app.history.HistoryStore
import com.whisperglass.app.network.GeminiLiveClient
import com.whisperglass.app.network.ReplyTranslator
import com.whisperglass.app.network.TurnTracker
import com.whisperglass.app.network.TurnTranslationGate
import com.whisperglass.app.ui.MainActivity
import com.whisperglass.app.usage.UsageMeter
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class WhisperForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "whisperglass_live_channel"
        const val NOTIF_ID = 7071

        // The model needs about this long to start talking, so the next clip goes out this much earlier.
        private const val WHISPER_OVERLAP_MS = 1500L
        private const val LATE_TRANSCRIPT_MS = 150L
        private val YOU_WORD = Regex("\\b(you|your|yours)\\b", RegexOption.IGNORE_CASE)

        const val ACTION_START = "com.whisperglass.ACTION_START"
        const val ACTION_STOP = "com.whisperglass.ACTION_STOP"
        const val ACTION_TOGGLE_WEARER_SPEAKING = "com.whisperglass.ACTION_TOGGLE_WEARER_SPEAKING"
        const val ACTION_TOGGLE_MIC_MUTE = "com.whisperglass.ACTION_TOGGLE_MIC_MUTE"
        const val ACTION_UPDATE_TUNING = "com.whisperglass.ACTION_UPDATE_TUNING"
        const val ACTION_TEACH_LAST_VOICE = "com.whisperglass.ACTION_TEACH_LAST_VOICE"

        const val ACTION_TOGGLE_REPLY = "com.whisperglass.ACTION_TOGGLE_REPLY"

        private const val CONNECTION_LOST_AFTER_MS = 4_000L // a normal change of connection takes less
        private const val SAVE_EVERY_MS = 15_000L
        private const val REPLY_LIMIT_MS = 60_000L

        // The transcript on the screen outlives the service, so its line numbers must do so too.
        private val turnIds = AtomicLong(0L)
        private val historyRecorder = HistoryRecorder()

        @Volatile
        private var activeInstance: WhisperForegroundService? = null

        fun sendCameraFrame(jpegBytes: ByteArray) {
            activeInstance?.pushCameraFrame(jpegBytes)
        }

        fun start(context: Context) {
            val intent = Intent(context, WhisperForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, WhisperForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun toggleWearerSpeaking(context: Context) {
            val intent = Intent(context, WhisperForegroundService::class.java).apply {
                action = ACTION_TOGGLE_WEARER_SPEAKING
            }
            context.startService(intent)
        }

        /** Starts a spoken reply, ends it so that the phone says it in Turkish, or cancels the Turkish. */
        fun toggleReply(context: Context) {
            if (activeInstance == null) return
            context.startService(
                Intent(context, WhisperForegroundService::class.java).apply { action = ACTION_TOGGLE_REPLY }
            )
        }

        fun toggleMicMute(context: Context) {
            val intent = Intent(context, WhisperForegroundService::class.java).apply {
                action = ACTION_TOGGLE_MIC_MUTE
            }
            context.startService(intent)
        }

        fun updateTuning(context: Context) {
            if (activeInstance == null) return
            val intent = Intent(context, WhisperForegroundService::class.java).apply {
                action = ACTION_UPDATE_TUNING
            }
            context.startService(intent)
        }

        fun teachLastVoiceAsWearer(context: Context) {
            if (activeInstance == null) return
            val intent = Intent(context, WhisperForegroundService::class.java).apply {
                action = ACTION_TEACH_LAST_VOICE
            }
            context.startService(intent)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val initExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WhisperServiceInit")
    }

    // Sleep / Doze survival handles
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mediaSession: MediaSession? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var activeNetworkId: Long = -1L

    // Neural audio pipeline & Gemini live client
    @Volatile private var sileroVad: SileroVadEngine? = null
    @Volatile private var neuralVerifier: NeuralSpeakerVerifier? = null
    @Volatile private var speechEnhancer: NeuralSpeechEnhancer? = null
    @Volatile private var pipeline: SpeechSegmentPipeline? = null
    @Volatile private var audioEngine: NativeAudioEngine? = null
    @Volatile private var liveClient: GeminiLiveClient? = null
    @Volatile private var turnGate: TurnTranslationGate? = null
    private var consumerThread: Thread? = null
    private val sessionActive = AtomicBoolean(false)
    private val sessionGen = java.util.concurrent.atomic.AtomicLong(0L)

    // One clip is with the translator at a time. Every callback uses these to find its own turn.
    private class LiveTurn(val id: Long, val heardLabel: String, val sentAtMs: Long)
    private val turnTracker = TurnTracker { SystemClock.elapsedRealtime() }
    @Volatile private var currentTurn = LiveTurn(0L, "AMBIENT", 0L)
    @Volatile private var previousTurn = LiveTurn(0L, "AMBIENT", 0L)

    // Continuous translation: no clips and no turns, only a stream in and a stream out.
    private val liveTranscript = LiveTranscript { turnIds.incrementAndGet() }
    @Volatile private var liveSpeechStartedMs = 0L
    @Volatile private var lastAlertedLine = 0L

    private var currentConfig: WhisperConfig = WhisperConfig()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    @Volatile private var questionAlertedThisTurn = false
    @Volatile private var lastMeterUiUpdateMs = 0L

    private class Reply(val id: Long, val translator: ReplyTranslator, val speaker: ReplySpeaker) {
        @Volatile var hasSound = false
    }
    @Volatile private var reply: Reply? = null
    private val replyLimitRunnable = Runnable { finishReply() }
    private val replyOverRunnable = Runnable {
        audioEngine?.divertMic = null
        WhisperStateBus.update { it.copy(replyState = ReplyState.IDLE) }
        repeatLostTone()
        refreshNotification()
    }

    // Main thread only.
    private var connectionTimerRuns = false
    private val connectionLostRunnable = Runnable {
        connectionTimerRuns = false
        if (!sessionActive.get()) return@Runnable
        WhisperStateBus.update { it.copy(connectionLost = true) }
        WhisperStateBus.addLog("[${nowStr()}] No connection. Nobody is translated now.")
        audioEngine?.playConnectionTone(connected = false)
    }

    private val saveRunnable = object : Runnable {
        override fun run() {
            initExecutor.execute { saveTexts(sessionEnds = false) }
            mainHandler.postDelayed(this, SAVE_EVERY_MS)
        }
    }

    private val clearWearerBlockedRunnable = Runnable {
        WhisperStateBus.update { it.copy(wearerVoiceAutoBlocked = false) }
    }

    private fun isDirectedQuestionCue(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return lower.contains("question for you") ||
            lower.contains("sana soru") ||
            lower.contains("asked you") ||
            lower.contains("sana sordu")
    }

    @Suppress("DEPRECATION")
    private fun triggerGentleHaptic() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager
                vm.defaultVibrator.vibrate(
                    android.os.VibrationEffect.createOneShot(65L, android.os.VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                val v = getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(android.os.VibrationEffect.createOneShot(65L, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    v.vibrate(65L)
                }
            }
        } catch (_: Throwable) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession()
                stopSelf(startId) // not stopSelf(): a new start that is already on its way must survive
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_WEARER_SPEAKING -> {
                val next = !WhisperStateBus.state.value.wearerSpeaking
                audioEngine?.wearerSpeakingManual = next
                if (next) {
                    audioEngine?.flushPlayback()
                    pipeline?.onMicPaused()
                }
                WhisperStateBus.update { it.copy(wearerSpeaking = next) }
                if (!next) repeatLostTone()
                refreshNotification()
                return START_STICKY
            }
            ACTION_TOGGLE_REPLY -> {
                when (WhisperStateBus.state.value.replyState) {
                    ReplyState.IDLE -> startReply()
                    ReplyState.LISTENING -> finishReply()
                    ReplyState.SPEAKING -> endReply()
                }
                return START_STICKY
            }
            ACTION_TOGGLE_MIC_MUTE -> {
                val next = !WhisperStateBus.state.value.micMuted
                audioEngine?.micMuted = next
                if (next) pipeline?.onMicPaused()
                WhisperStateBus.update { it.copy(micMuted = next) }
                refreshNotification()
                return START_STICKY
            }
            ACTION_UPDATE_TUNING -> {
                val cfg = ConfigStore.load(this)
                currentConfig = cfg
                pipeline?.minSpeechDb = cfg.noiseGateDb
                pipeline?.voiceIdEnabled = cfg.voiceIdEnabled
                pipeline?.voiceMatchThreshold = cfg.voiceMatchThreshold
                pipeline?.musicFilterEnabled = cfg.musicFilterEnabled
                audioEngine?.updateVolume(cfg.whisperVolume)
                return START_STICKY
            }
            ACTION_TEACH_LAST_VOICE -> {
                audioEngine?.flushPlayback()
                pipeline?.teachLastUtteranceAsWearer { newCount ->
                    mainHandler.post {
                        if (newCount > 0) {
                            WhisperStateBus.update {
                                it.copy(
                                    enrolledTemplates = newCount,
                                    wearerVoiceAutoBlocked = true,
                                    latestWhisper = "[LEARNED ✓] Added last clip to your voice profile ($newCount vectors). It will stay muted."
                                )
                            }
                            WhisperStateBus.addLog("[${nowStr()}] Live learn: added last clip to wearer profile ($newCount vectors).")
                            android.widget.Toast.makeText(
                                applicationContext,
                                "Voice learned ✓ ($newCount vectors saved)",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            android.widget.Toast.makeText(
                                applicationContext,
                                "No recent speech clip to learn yet.",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                return START_STICKY
            }
            ACTION_START, null -> {
                startSession()
                return START_STICKY
            }
        }
        return START_STICKY
    }

    private fun startSession() {
        val cfg = ConfigStore.load(this)
        currentConfig = cfg

        if (cfg.apiKey.isBlank()) {
            WhisperStateBus.update {
                it.copy(
                    isRunning = false,
                    connectionState = "error",
                    statusDetail = "Gemini API key required"
                )
            }
            stopSelf()
            return
        }

        startForegroundSafe(cfg)
        acquireSleepProtectionLocks()

        teardownPipelineAndNetwork()
        val myGen = sessionGen.incrementAndGet()
        sessionActive.set(true)

        WhisperStateBus.update {
            it.copy(
                isRunning = true,
                connectionState = "connecting",
                statusDetail = "Loading neural voice engine...",
                wearerSpeaking = false,
                replyState = ReplyState.IDLE,
                micMuted = false,
                wearerVoiceAutoBlocked = false,
                voiceSimilarityPct = 0,
                queueDepth = 0,
                lastDistanceTag = "",
                connectionLost = false,
                sleepProtectionActive = true,
                framesSent = 0,
                framesSkipped = 0
            )
        }

        mainHandler.postDelayed(saveRunnable, SAVE_EVERY_MS)
        initExecutor.execute { HistoryStore.of(this).dropOldDays(LocalDate.now()) }
        initExecutor.execute {
            if (!sessionActive.get() || sessionGen.get() != myGen) return@execute
            try {
                val vad = SileroVadEngine(this@WhisperForegroundService)
                val verifier = NeuralSpeakerVerifier(this@WhisperForegroundService)
                val enhancer = try {
                    NeuralSpeechEnhancer(this@WhisperForegroundService)
                } catch (_: Throwable) {
                    null
                }
                if (!sessionActive.get() || sessionGen.get() != myGen) {
                    vad.close()
                    verifier.close()
                    enhancer?.close()
                    return@execute
                }
                sileroVad = vad
                neuralVerifier = verifier
                speechEnhancer = enhancer

                val tplCount = verifier.templateCount()
                WhisperStateBus.update { it.copy(enrolledTemplates = tplCount) }

                val segPipeline = SpeechSegmentPipeline(
                    vad = vad,
                    speakerVerifier = verifier,
                    speechEnhancer = enhancer,
                    onVadMeter = { db, prob, inSpeech ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastMeterUiUpdateMs >= 80L) {
                            lastMeterUiUpdateMs = now
                            WhisperStateBus.update {
                                it.copy(
                                    rmsDb = db,
                                    vadProb = prob,
                                    gateOpen = inSpeech
                                )
                            }
                        }
                    },
                    onSpeakerChecked = { isWearer, simPct, isNear ->
                        val distTag = if (isNear) "NEAR" else "FAR"
                        WhisperStateBus.update {
                            it.copy(
                                voiceSimilarityPct = simPct,
                                wearerVoiceAutoBlocked = isWearer,
                                lastDistanceTag = distTag
                            )
                        }
                        if (isWearer) {
                            mainHandler.removeCallbacks(clearWearerBlockedRunnable)
                            mainHandler.postDelayed(clearWearerBlockedRunnable, 2200L)
                            WhisperStateBus.addLog("[${nowStr()}] Own voice blocked locally (CAM++ $simPct%)")
                        }
                    },
                    onQueueDepthChanged = { depth ->
                        WhisperStateBus.update { it.copy(queueDepth = depth) }
                        if (depth > 0) refreshNotification()
                    },
                    onBacklogDropped = { ms ->
                        WhisperStateBus.addLog("[${nowStr()}] Too far behind: skipped the oldest ${ms / 1000}s of speech.")
                    }
                ).apply {
                    voiceIdEnabled = cfg.voiceIdEnabled
                    voiceMatchThreshold = cfg.voiceMatchThreshold
                    minSpeechDb = cfg.noiseGateDb
                    musicFilterEnabled = cfg.musicFilterEnabled
                }
                pipeline = segPipeline

                val gate = TurnTranslationGate(
                    onApprovedAudio = { b64 ->
                        audioEngine?.enqueuePcm24kBase64(b64, currentTurn.id)
                    },
                    onFlushAudio = {
                        audioEngine?.flushTurn(currentTurn.id)
                    },
                    onRejectedLog = { reason ->
                        WhisperStateBus.removeTurnWhisper(currentTurn.id)
                        WhisperStateBus.addLog("[${nowStr()}] $reason")
                        WhisperStateBus.update { it.copy(wearerVoiceAutoBlocked = true) }
                        mainHandler.removeCallbacks(clearWearerBlockedRunnable)
                        mainHandler.postDelayed(clearWearerBlockedRunnable, 1800L)
                    }
                )
                turnGate = gate

                val streamGate = LiveStreamGate(
                    send = { pcm, hasSpeech -> liveClient?.sendLiveAudio(pcm, hasSpeech) == true },
                    onSpeechStart = {
                        // Measure only from silence: while a whisper plays, the next audio is not an answer yet.
                        if (audioEngine?.isCurrentlyPlaying != true) liveSpeechStartedMs = SystemClock.elapsedRealtime()
                    },
                    onIdle = { liveClient?.onStreamIdle() }
                )

                val client = GeminiLiveClient(
                    onState = { st, detail ->
                        WhisperStateBus.update {
                            it.copy(
                                connectionState = st,
                                statusDetail = detail,
                                isRunning = st != "error" && st != "idle"
                            )
                        }
                        refreshNotification(detail)
                        mainHandler.post { watchConnection(st) }
                        if (st == "error") {
                            mainHandler.post {
                                stopSession()
                                stopSelf()
                            }
                        }
                    },
                    onAudioPcm24k = audio@{ b64 ->
                        if (pipeline?.live != null) {
                            if (streamGate.isOwnVoiceEcho()) return@audio
                            val audible = audioEngine?.enqueuePcm24kBase64(b64, 0L) == true
                            val since = liveSpeechStartedMs
                            if (audible && since > 0L) {
                                liveSpeechStartedMs = 0L
                                val ms = (SystemClock.elapsedRealtime() - since).toInt()
                                if (ms < 20_000) WhisperStateBus.update { it.copy(latencyMs = ms) }
                            }
                            return@audio
                        }
                        turnTracker.onServerContent(isOutput = true)
                        turnGate?.onAudioChunk(b64)
                    },
                    onInputTranscript = heard@{ delta ->
                        if (pipeline?.live != null) {
                            onLiveHeard(delta)
                            return@heard
                        }
                        // Transcripts have no guaranteed order. Text that arrives sooner than the network can
                        // answer the new clip still belongs to the clip before it.
                        val current = currentTurn
                        val isLate = SystemClock.elapsedRealtime() - current.sentAtMs < LATE_TRANSCRIPT_MS
                        val turn = if (isLate && previousTurn.id > 0L) previousTurn else current
                        if (turn === current) {
                            turnTracker.onServerContent(isOutput = false)
                            turnGate?.onInputTranscript(delta)
                            WhisperStateBus.update { it.copy(questionForWearerAlert = false) }
                        }
                        WhisperStateBus.appendTurnText(
                            turnId = turn.id,
                            isWhisper = false,
                            label = turn.heardLabel,
                            delta = delta,
                            timestamp = nowStr()
                        )
                    },
                    onOutputTranscript = { delta ->
                        if (pipeline?.live != null) {
                            if (!streamGate.isOwnVoiceEcho()) onLiveWhisper(delta)
                            return@GeminiLiveClient
                        }
                        turnTracker.onServerContent(isOutput = true)
                        val turn = currentTurn
                        val keep = turnGate?.onOutputTranscript(delta) ?: true
                        if (!keep) return@GeminiLiveClient
                        val trimmedUpper = delta.trim().uppercase(Locale.ROOT)
                        if (trimmedUpper == "SKIP" || trimmedUpper == "SKIP.") return@GeminiLiveClient

                        WhisperStateBus.appendTurnText(
                            turnId = turn.id,
                            isWhisper = true,
                            label = "WHISPER",
                            delta = delta,
                            timestamp = nowStr()
                        )
                        val latest = WhisperStateBus.state.value.latestWhisper
                        if (!questionAlertedThisTurn && isDirectedQuestionCue(latest)) {
                            questionAlertedThisTurn = true
                            WhisperStateBus.update { it.copy(questionForWearerAlert = true) }
                            audioEngine?.playQuestionChime(turn.id)
                            triggerGentleHaptic()
                        }
                        refreshNotification(latest)
                    },
                    onInterrupted = {
                        if (pipeline?.live == null) audioEngine?.flushTurn(currentTurn.id)
                    },
                    onGenerationComplete = { turnTracker.onGenerationComplete() },
                    onTurnComplete = { turnTracker.onTurnComplete() },
                    onWaitingForInput = { turnTracker.onWaitingForInput() },
                    onConnectionLost = { turnTracker.onConnectionLost() },
                    onReady = { streaming -> pipeline?.live = if (streaming) streamGate else null },
                    onLatencyMs = { ms ->
                        WhisperStateBus.update { it.copy(latencyMs = ms) }
                    },
                    onLog = { msg ->
                        WhisperStateBus.addLog("[${nowStr()}] $msg")
                    }
                )
                liveClient = client

                val engine = NativeAudioEngine(
                    context = this@WhisperForegroundService,
                    onFrame512 = { frame ->
                        segPipeline.feedFrame512(frame)
                    },
                    onPlaybackActive = { active ->
                        setMediaPlaybackActive(active)
                        val speaker = audioEngine?.onPhoneSpeaker == true
                        if (active && speaker && !WhisperStateBus.state.value.onPhoneSpeaker) {
                            WhisperStateBus.addLog("[${nowStr()}] No earphones: the microphone pauses while the phone speaks.")
                        }
                        WhisperStateBus.update { it.copy(isWhispering = active, onPhoneSpeaker = speaker) }
                    }
                ).apply {
                    whisperVolume = cfg.whisperVolume
                }
                audioEngine = engine

                if (!sessionActive.get()) {
                    teardownPipelineAndNetwork()
                    return@execute
                }

                segPipeline.start()
                engine.start(cfg.useBluetoothSco)
                client.connect(cfg, enrolledVoiceActive = verifier.hasProfile())
                // Speech during the first connection waits in the gate and is not lost.
                if (client.isStreaming()) segPipeline.live = streamGate
                startQueueConsumerThread()

                WhisperStateBus.addLog(
                    "[${nowStr()}] v${BuildConfig.VERSION_NAME} Engine started (CAM++ ${verifier.enrolledSessions()}/3, $tplCount vectors + EN/SKIP Gate · Sleep Guard)."
                )
            } catch (t: Throwable) {
                WhisperStateBus.addLog("[${nowStr()}] Start error: ${t.message}")
                WhisperStateBus.update {
                    it.copy(
                        isRunning = false,
                        connectionState = "error",
                        statusDetail = "Engine error: ${t.message}"
                    )
                }
                mainHandler.post {
                    stopSession()
                    stopSelf()
                }
            }
        }
    }

    /** Tells the wearer by sound when nobody is translated, and when it works again. */
    private fun watchConnection(state: String) {
        if (state == "connecting") {
            if (!connectionTimerRuns && !WhisperStateBus.state.value.connectionLost) {
                connectionTimerRuns = true
                mainHandler.postDelayed(connectionLostRunnable, CONNECTION_LOST_AFTER_MS)
            }
            return
        }
        stopWatchingConnection()
        if (!WhisperStateBus.state.value.connectionLost) return
        WhisperStateBus.update { it.copy(connectionLost = false) }
        if (state == "connected") audioEngine?.playConnectionTone(connected = true)
    }

    /** No tone can play during a reply or while the wearer speaks. The wearer still has to hear it. */
    private fun repeatLostTone() {
        if (WhisperStateBus.state.value.connectionLost) audioEngine?.playConnectionTone(connected = false)
    }

    private fun stopWatchingConnection() {
        mainHandler.removeCallbacks(connectionLostRunnable)
        connectionTimerRuns = false
    }

    /** Finished sentences go to the history, if the wearer wants one. The minutes of use are always counted. */
    private fun saveTexts(sessionEnds: Boolean) {
        try {
            UsageMeter.save(this)
            val lines = historyRecorder.take(WhisperStateBus.state.value.entries, sessionEnds)
            if (currentConfig.keepHistory) HistoryStore.of(this).add(LocalDate.now(), lines)
        } catch (t: Throwable) {
            WhisperStateBus.addLog("[${nowStr()}] History not saved: ${t.message}")
        }
    }

    // ==================== SPOKEN REPLY (EN -> TR, phone speaker). Main thread. ====================

    private fun startReply() {
        val engine = audioEngine ?: return
        if (!sessionActive.get()) return
        mainHandler.removeCallbacks(replyOverRunnable)
        val id = turnIds.incrementAndGet()
        val speaker = ReplySpeaker(this) { mainHandler.post { if (reply?.id == id) endReply() } }
        val translator = ReplyTranslator(
            config = currentConfig,
            onHeard = { WhisperStateBus.appendTurnText(id, isWhisper = false, "YOU", it, nowStr()) },
            onTurkish = { WhisperStateBus.appendTurnText(id, isWhisper = true, "REPLY (TR)", it, nowStr()) },
            onAudio = {
                reply?.takeIf { r -> r.id == id }?.hasSound = true
                speaker.add(it)
            },
            onEnd = { error -> mainHandler.post { onReplyTranslated(id, error) } }
        )
        reply = Reply(id, translator, speaker)
        // Without earphones the microphone still hears the end of a whisper that plays now.
        val echo = engine.onPhoneSpeaker && engine.playbackRemainingMs() > 0L
        val listenFrom = SystemClock.elapsedRealtime() + if (echo) SPEAKER_ECHO_MS else 0L
        engine.divertMic = { pcm -> if (SystemClock.elapsedRealtime() >= listenFrom) translator.send(pcm) }
        engine.flushPlayback()
        pipeline?.onMicPaused()
        translator.start()
        mainHandler.postDelayed(replyLimitRunnable, REPLY_LIMIT_MS)
        WhisperStateBus.update { it.copy(replyState = ReplyState.LISTENING) }
        refreshNotification()
    }

    private fun finishReply() {
        val r = reply ?: return
        if (WhisperStateBus.state.value.replyState != ReplyState.LISTENING) return
        mainHandler.removeCallbacks(replyLimitRunnable)
        audioEngine?.divertMic = {} // the microphone must not hear the Turkish from the phone speaker
        r.translator.finish()
        r.speaker.begin()
        WhisperStateBus.update { it.copy(replyState = ReplyState.SPEAKING) }
        refreshNotification()
    }

    private fun onReplyTranslated(id: Long, error: String?) {
        val r = reply?.takeIf { it.id == id } ?: return
        if (error != null) {
            WhisperStateBus.addLog("[${nowStr()}] Reply: $error.")
            if (!r.hasSound) {
                WhisperStateBus.update { it.copy(latestWhisper = "[REPLY NOT SPOKEN] ${error.replaceFirstChar(Char::uppercase)}. Please try again.") }
                endReply()
                return
            }
            WhisperStateBus.appendTurnText(id, isWhisper = true, "REPLY (TR)", " [incomplete: $error]", nowStr())
        }
        finishReply()
        r.speaker.end()
    }

    /** The other people are translated again as soon as the echo of the Turkish is gone. */
    private fun endReply() {
        dropReply()
        mainHandler.removeCallbacks(replyOverRunnable)
        mainHandler.postDelayed(replyOverRunnable, SPEAKER_ECHO_MS)
    }

    private fun dropReply() {
        mainHandler.removeCallbacks(replyLimitRunnable)
        val r = reply ?: return
        reply = null
        r.translator.cancel()
        r.speaker.stop()
    }

    private fun onLiveHeard(delta: String) {
        val pipe = pipeline
        val who = pipe?.liveSpeakerId?.takeIf { it > SpeakerTracker.UNKNOWN }?.toString() ?: "?"
        val range = if (pipe?.liveIsNear != false) "NEAR" else "FAR"
        WhisperStateBus.appendTurnText(
            turnId = liveTranscript.onHeard(delta, SystemClock.elapsedRealtime()),
            isWhisper = false,
            label = "SPEAKER $who ($range)",
            delta = delta,
            timestamp = nowStr()
        )
    }

    private fun onLiveWhisper(delta: String) {
        val line = liveTranscript.onWhisper(delta, SystemClock.elapsedRealtime())
        WhisperStateBus.appendTurnText(
            turnId = line,
            isWhisper = true,
            label = "WHISPER",
            delta = delta,
            timestamp = nowStr()
        )
        val latest = WhisperStateBus.state.value.latestWhisper
        // The translation model cannot add "Question for you", so the text itself has to show it.
        val asksYou = pipeline?.liveIsNear == true && delta.contains('?') && YOU_WORD.containsMatchIn(latest)
        if (asksYou && line != lastAlertedLine) {
            lastAlertedLine = line
            audioEngine?.playQuestionChime(0L)
            triggerGentleHaptic()
        }
        WhisperStateBus.update { it.copy(questionForWearerAlert = line == lastAlertedLine) }
        refreshNotification(latest)
    }

    /**
     * Sends the clips one by one, in the order of speech. The next clip goes out when the model has finished
     * generating the last one and the whisper is almost over, so the next translation is ready in time.
     * While it waits, more speech of the same person can still join the waiting clip.
     */
    private fun startQueueConsumerThread() {
        consumerThread = Thread({
            var retry: QueuedUtterance? = null
            try {
                while (sessionActive.get()) {
                    val client = liveClient
                    val segPipe = pipeline
                    if (client == null || segPipe == null || !client.isReady() || segPipe.live != null ||
                        WhisperStateBus.state.value.wearerSpeaking ||
                        WhisperStateBus.state.value.replyState != ReplyState.IDLE
                    ) {
                        Thread.sleep(100L)
                        continue
                    }

                    val overlap = client.supportsOverlap()
                    val leadMs = if (overlap) WHISPER_OVERLAP_MS else 0L
                    if ((audioEngine?.playbackRemainingMs() ?: 0L) > leadMs) {
                        Thread.sleep(40L)
                        continue
                    }

                    val isRetry = retry != null
                    val item = retry ?: segPipe.pollNextUtterance(280L) ?: continue
                    retry = null
                    if (!sessionActive.get()) break

                    val distTag = if (item.isNear) "NEAR" else "FAR"
                    WhisperStateBus.update { it.copy(lastDistanceTag = distTag) }
                    val who = if (item.speakerId != SpeakerTracker.UNKNOWN) "SPEAKER ${item.speakerId}" else "SPEAKER ?"

                    previousTurn = currentTurn
                    currentTurn = LiveTurn(turnIds.incrementAndGet(), "$who ($distTag)", SystemClock.elapsedRealtime())
                    questionAlertedThisTurn = false
                    turnGate?.beginTurn(currentConfig.mode)
                    turnTracker.begin(releaseOnGenerationComplete = overlap)

                    val sent = client.sendUtteranceSegment(item.pcm16kBytes)
                    val outcome = if (sent) turnTracker.await() else TurnTracker.Outcome.LOST
                    // Release audio that the gate still holds back for its decision.
                    turnGate?.onTurnComplete()

                    when (outcome) {
                        TurnTracker.Outcome.LOST ->
                            if (!isRetry && !turnTracker.hasOutput()) retry = item
                        TurnTracker.Outcome.STALLED ->
                            WhisperStateBus.addLog("[${nowStr()}] Translation stopped halfway. Going on with the next sentence.")
                        else -> Unit
                    }
                }
            } catch (_: InterruptedException) {
                // Session stopped.
            }
        }, "WhisperQueueConsumer").apply { start() }
    }

    private fun startForegroundSafe(cfg: WhisperConfig) {
        val notification = buildNotification("Sleep-Protected Listening · ${cfg.mode.label}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (cfg.cameraEnabled && hasCamera) {
                serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            try {
                startForeground(NOTIF_ID, notification, serviceType)
            } catch (_: SecurityException) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            }
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun pushCameraFrame(jpegBytes: ByteArray) {
        if (!WhisperStateBus.state.value.isRunning) return
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        liveClient?.sendVideoFrameJpeg(b64)
        WhisperStateBus.update { it.copy(framesSent = it.framesSent + 1) }
    }

    private fun teardownPipelineAndNetwork() {
        sessionGen.incrementAndGet()
        sessionActive.set(false)
        turnTracker.onConnectionLost()
        mainHandler.removeCallbacks(clearWearerBlockedRunnable)
        mainHandler.removeCallbacks(saveRunnable)
        mainHandler.removeCallbacks(replyOverRunnable)
        stopWatchingConnection()
        dropReply()

        consumerThread?.interrupt()
        try { consumerThread?.join(350) } catch (_: Throwable) {}
        consumerThread = null

        liveClient?.disconnect()
        liveClient = null
        turnGate = null

        audioEngine?.stop()
        audioEngine = null

        pipeline?.shutdown()
        pipeline = null

        try { sileroVad?.close() } catch (_: Throwable) {}
        sileroVad = null

        try { speechEnhancer?.close() } catch (_: Throwable) {}
        speechEnhancer = null

        try { neuralVerifier?.close() } catch (_: Throwable) {}
        neuralVerifier = null
    }

    private fun stopSession() {
        val wasActive = sessionActive.get()
        teardownPipelineAndNetwork()
        releaseSleepProtectionLocks()
        if (wasActive) saveTexts(sessionEnds = true)
        WhisperStateBus.update {
            it.copy(
                isRunning = false,
                connectionState = if (it.connectionState == "error") "error" else "idle",
                statusDetail = if (it.connectionState == "error") it.statusDetail else "Stopped",
                isWhispering = false,
                wearerSpeaking = false,
                replyState = ReplyState.IDLE,
                connectionLost = false,
                wearerVoiceAutoBlocked = false,
                voiceSimilarityPct = 0,
                queueDepth = 0,
                lastDistanceTag = "",
                sleepProtectionActive = false,
                rmsDb = -72,
                vadProb = 0f,
                gateOpen = false
            )
        }
    }

    // ==================== SLEEP / DOZE SURVIVAL STACK ====================

    @Suppress("DEPRECATION")
    private fun acquireSleepProtectionLocks() {
        try {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperGlass::CpuAudioLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Throwable) {}

        try {
            if (wifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "WhisperGlass::WifiLowLatencyLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Throwable) {}

        // 3. On-Demand MediaSession + Transient AudioFocus (starts PAUSED so smart-glasses LED stays OFF while idle!)
        try {
            if (mediaSession == null) {
                mediaSession = MediaSession(this, "WhisperGlassLiveSession").apply {
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
                            .setState(PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                            .build()
                    )
                    isActive = false
                }
            }
        } catch (_: Throwable) {}

        try {
            if (networkCallback == null) {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val netId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            network.networkHandle
                        } else {
                            network.hashCode().toLong()
                        }
                        val prev = activeNetworkId
                        activeNetworkId = netId
                        if (prev != -1L && prev != netId && sessionActive.get()) {
                            liveClient?.forceReconnect("Network switch detected")
                        }
                    }

                    override fun onLost(network: Network) {
                        if (sessionActive.get()) {
                            WhisperStateBus.addLog("[${nowStr()}] Network lost, waiting to reconnect...")
                        }
                    }
                }
                networkCallback = cb
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    cm.registerDefaultNetworkCallback(cb)
                } else {
                    val req = NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                    cm.registerNetworkCallback(req, cb)
                }
            }
        } catch (_: Throwable) {}
    }

    @Suppress("DEPRECATION")
    private fun setMediaPlaybackActive(active: Boolean) {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (active) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setWillPauseWhenDucked(false)
                        .setOnAudioFocusChangeListener { }
                        .build()
                        .also { audioFocusRequest = it }
                    am.requestAudioFocus(req)
                } else {
                    am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                }
                mediaSession?.apply {
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
                            .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                            .build()
                    )
                    isActive = true
                }
            } else {
                mediaSession?.apply {
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
                            .setState(PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                            .build()
                    )
                    isActive = false
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                } else {
                    am.abandonAudioFocus(null)
                }
            }
        } catch (_: Throwable) {}
    }

    @Suppress("DEPRECATION")
    private fun releaseSleepProtectionLocks() {
        try {
            networkCallback?.let { cb ->
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            }
        } catch (_: Throwable) {}
        networkCallback = null
        activeNetworkId = -1L

        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Throwable) {}
        mediaSession = null

        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            }
        } catch (_: Throwable) {}
        audioFocusRequest = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {}
        wifiLock = null

        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
        wakeLock = null
    }

    // ==================== PERSISTENT NOTIFICATION ====================

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "WhisperGlass Live Translation",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps live earpiece translation active even when your screen is locked."
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val speakPending = PendingIntent.getService(
            this,
            1,
            Intent(this, WhisperForegroundService::class.java).apply {
                action = ACTION_TOGGLE_WEARER_SPEAKING
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPending = PendingIntent.getService(
            this,
            2,
            Intent(this, WhisperForegroundService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val st = WhisperStateBus.state.value
        val speakLabel = if (st.wearerSpeaking) "Resume" else "I'm Speaking"
        val title = if (st.queueDepth > 0) {
            "WhisperGlass · Sleep Guard · Queue: ${st.queueDepth}"
        } else {
            "WhisperGlass · Sleep Guard"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_whisper_notif)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, speakLabel, speakPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    private fun refreshNotification(textOverride: String? = null) {
        val st = WhisperStateBus.state.value
        val msg = textOverride ?: when {
            st.replyState == ReplyState.LISTENING -> "Reply: speak English now"
            st.replyState == ReplyState.SPEAKING -> "The phone says your reply in Turkish"
            st.connectionLost -> "No connection · Nobody is translated now"
            st.wearerSpeaking -> "You're speaking · Whisper temporarily muted"
            st.micMuted -> "Microphone muted"
            else -> "${st.statusDetail} · ${currentConfig.mode.label}"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(msg))
    }

    private fun nowStr(): String = timeFmt.format(Date())

    override fun onDestroy() {
        stopSession()
        initExecutor.shutdownNow()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
