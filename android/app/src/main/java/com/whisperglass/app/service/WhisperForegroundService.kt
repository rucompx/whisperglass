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
import com.whisperglass.app.R
import com.whisperglass.app.audio.NativeAudioEngine
import com.whisperglass.app.audio.NeuralSpeakerVerifier
import com.whisperglass.app.audio.SileroVadEngine
import com.whisperglass.app.audio.SpeechSegmentPipeline
import com.whisperglass.app.config.ConfigStore
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.network.GeminiLiveClient
import com.whisperglass.app.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WhisperForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "whisperglass_live_channel"
        const val NOTIF_ID = 7071

        const val ACTION_START = "com.whisperglass.ACTION_START"
        const val ACTION_STOP = "com.whisperglass.ACTION_STOP"
        const val ACTION_TOGGLE_WEARER_SPEAKING = "com.whisperglass.ACTION_TOGGLE_WEARER_SPEAKING"
        const val ACTION_TOGGLE_MIC_MUTE = "com.whisperglass.ACTION_TOGGLE_MIC_MUTE"
        const val ACTION_UPDATE_TUNING = "com.whisperglass.ACTION_UPDATE_TUNING"
        const val ACTION_TEACH_LAST_VOICE = "com.whisperglass.ACTION_TEACH_LAST_VOICE"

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
    @Volatile private var pipeline: SpeechSegmentPipeline? = null
    @Volatile private var audioEngine: NativeAudioEngine? = null
    @Volatile private var liveClient: GeminiLiveClient? = null
    @Volatile private var turnGate: com.whisperglass.app.network.TurnTranslationGate? = null
    private var consumerThread: Thread? = null
    private val sessionActive = AtomicBoolean(false)
    @Volatile private var turnDoneLatch: CountDownLatch? = null

    private var currentConfig: WhisperConfig = WhisperConfig()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    @Volatile private var questionAlertedThisTurn = false
    @Volatile private var lastMeterUiUpdateMs = 0L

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
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_WEARER_SPEAKING -> {
                val next = !WhisperStateBus.state.value.wearerSpeaking
                audioEngine?.wearerSpeakingManual = next
                if (next) {
                    audioEngine?.flushPlayback()
                    pipeline?.resetSegmentation()
                }
                WhisperStateBus.update { it.copy(wearerSpeaking = next) }
                refreshNotification()
                return START_STICKY
            }
            ACTION_TOGGLE_MIC_MUTE -> {
                val next = !WhisperStateBus.state.value.micMuted
                audioEngine?.micMuted = next
                if (next) pipeline?.resetSegmentation()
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
                audioEngine?.updateVolume(cfg.whisperVolume)
                return START_STICKY
            }
            ACTION_TEACH_LAST_VOICE -> {
                // Immediately silence any ongoing whisper and hot-learn the last speech clip as wearer's own voice!
                audioEngine?.flushPlayback()
                pipeline?.teachLastUtteranceAsWearer { newCount ->
                    mainHandler.post {
                        if (newCount > 0) {
                            WhisperStateBus.update {
                                it.copy(
                                    enrolledTemplates = newCount,
                                    wearerVoiceAutoBlocked = true,
                                    latestWhisper = "[ÖĞRENİLDİ ✓] Son ses gözlük kullanıcısının sesi olarak eklendi ($newCount vektör)."
                                )
                            }
                            WhisperStateBus.addLog("[${nowStr()}] Canlı öğrenme: Son ses profile eklendi ($newCount vektör).")
                            android.widget.Toast.makeText(
                                applicationContext,
                                "Son ses gözlük kullanıcısına öğretildi ✓ ($newCount vektör)",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            android.widget.Toast.makeText(
                                applicationContext,
                                "Öğretilecek son konuşma bulunamadı.",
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
                    statusDetail = "Gemini API anahtarı gerekli"
                )
            }
            stopSelf()
            return
        }

        // Foreground + sleep survival locks MUST happen immediately on main thread
        startForegroundSafe(cfg)
        acquireSleepProtectionLocks()

        // Tear down any previous session cleanly before initializing new ONNX pipeline
        teardownPipelineAndNetwork()
        sessionActive.set(true)

        WhisperStateBus.update {
            it.copy(
                isRunning = true,
                connectionState = "connecting",
                statusDetail = "Nöral ses motoru yükleniyor...",
                wearerSpeaking = false,
                micMuted = false,
                wearerVoiceAutoBlocked = false,
                voiceSimilarityPct = 0,
                queueDepth = 0,
                lastDistanceTag = "",
                sleepProtectionActive = true,
                framesSent = 0,
                framesSkipped = 0
            )
        }

        initExecutor.execute {
            if (!sessionActive.get()) return@execute
            try {
                val vad = SileroVadEngine(this@WhisperForegroundService)
                val verifier = NeuralSpeakerVerifier(this@WhisperForegroundService)
                sileroVad = vad
                neuralVerifier = verifier

                val tplCount = verifier.templateCount()
                WhisperStateBus.update { it.copy(enrolledTemplates = tplCount) }

                val segPipeline = SpeechSegmentPipeline(
                    vad = vad,
                    speakerVerifier = verifier,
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
                        val distTag = if (isNear) "YAKIN" else "UZAK"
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
                            WhisperStateBus.addLog("[${nowStr()}] Kendi sesin engellendi (CAM++ %$simPct)")
                        }
                    },
                    onQueueDepthChanged = { depth ->
                        WhisperStateBus.update { it.copy(queueDepth = depth) }
                        if (depth > 0) refreshNotification()
                    }
                ).apply {
                    voiceIdEnabled = cfg.voiceIdEnabled
                    voiceMatchThreshold = cfg.voiceMatchThreshold
                    minSpeechDb = cfg.noiseGateDb
                }
                pipeline = segPipeline

                val gate = com.whisperglass.app.network.TurnTranslationGate(
                    onApprovedAudio = { b64 ->
                        audioEngine?.enqueuePcm24kBase64(b64)
                    },
                    onFlushAudio = {
                        audioEngine?.flushPlayback()
                    },
                    onRejectedLog = { reason ->
                        WhisperStateBus.addLog("[${nowStr()}] $reason")
                        WhisperStateBus.update { it.copy(wearerVoiceAutoBlocked = true) }
                        mainHandler.removeCallbacks(clearWearerBlockedRunnable)
                        mainHandler.postDelayed(clearWearerBlockedRunnable, 1800L)
                    }
                )
                turnGate = gate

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
                        if (st == "error") {
                            mainHandler.post {
                                stopSession()
                                stopSelf()
                            }
                        }
                    },
                    onAudioPcm24k = { b64 ->
                        turnGate?.onAudioChunk(b64)
                    },
                    onInputTranscript = { delta ->
                        turnGate?.onInputTranscript(delta)
                        WhisperStateBus.update { it.copy(questionForWearerAlert = false) }
                        val dist = WhisperStateBus.state.value.lastDistanceTag
                        val label = if (dist.isNotEmpty()) "ORTAM ($dist)" else "ORTAM"
                        WhisperStateBus.updateLastEntryOrAdd(
                            isWhisper = false,
                            label = label,
                            delta = delta,
                            timestamp = nowStr()
                        )
                    },
                    onOutputTranscript = { delta ->
                        val keep = turnGate?.onOutputTranscript(delta) ?: true
                        if (!keep) return@GeminiLiveClient
                        // Also suppress raw partial "SKIP" token from UI text
                        val trimmedUpper = delta.trim().uppercase(Locale.ROOT)
                        if (trimmedUpper == "SKIP" || trimmedUpper == "SKIP.") return@GeminiLiveClient

                        WhisperStateBus.updateLastEntryOrAdd(
                            isWhisper = true,
                            label = "KULAK FISILTISI",
                            delta = delta,
                            timestamp = nowStr()
                        )
                        val latest = WhisperStateBus.state.value.latestWhisper
                        if (!questionAlertedThisTurn && isDirectedQuestionCue(latest)) {
                            questionAlertedThisTurn = true
                            WhisperStateBus.update { it.copy(questionForWearerAlert = true) }
                            audioEngine?.playQuestionChime()
                            triggerGentleHaptic()
                        }
                        refreshNotification(latest)
                    },
                    onInterrupted = {
                        audioEngine?.flushPlayback()
                        questionAlertedThisTurn = false
                    },
                    onTurnComplete = {
                        turnGate?.onTurnComplete()
                        questionAlertedThisTurn = false
                        turnDoneLatch?.countDown()
                    },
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
                        WhisperStateBus.update { it.copy(isWhispering = active) }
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
                startQueueConsumerThread()

                WhisperStateBus.addLog(
                    "[${nowStr()}] v2.2.0 Motor başlatıldı (CAM++ ${verifier.enrolledSessions()}/3 profil, ${tplCount} vektör + İngilizce/SKIP Kapısı · Uyku Korumalı)."
                )
            } catch (t: Throwable) {
                WhisperStateBus.addLog("[${nowStr()}] Başlatma hatası: ${t.message}")
                WhisperStateBus.update {
                    it.copy(
                        isRunning = false,
                        connectionState = "error",
                        statusDetail = "Motor hatası: ${t.message}"
                    )
                }
                mainHandler.post {
                    stopSession()
                    stopSelf()
                }
            }
        }
    }

    /**
     * Dedicated Priority Queue Consumer:
     * Pulls verified speech utterances (NEAR Priority 1 jumps ahead of FAR Priority 2),
     * sends one atomic manual turn to Gemini, waits cleanly for turn completion + earpiece drain,
     * and moves immediately to the next queued sentence with ZERO mid-sentence cutoffs.
     */
    private fun startQueueConsumerThread() {
        consumerThread = Thread({
            while (sessionActive.get()) {
                val client = liveClient
                val segPipe = pipeline
                if (client == null || segPipe == null || !client.isReady() || WhisperStateBus.state.value.wearerSpeaking) {
                    try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
                    continue
                }

                val item = segPipe.pollNextUtterance(280L) ?: continue
                if (!sessionActive.get()) break

                val distTag = if (item.isNear) "YAKIN" else "UZAK"
                WhisperStateBus.update { it.copy(lastDistanceTag = distTag) }

                val latch = CountDownLatch(1)
                turnDoneLatch = latch
                questionAlertedThisTurn = false
                turnGate?.beginTurn(currentConfig.mode)

                val sent = client.sendUtteranceSegment(item.pcm16kBytes)
                if (!sent) {
                    turnDoneLatch = null
                    continue
                }

                // Wait for Gemini to finish generating this translation turn (max 9s safety cap)
                try {
                    latch.await(9000L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                turnDoneLatch = null

                // Let earpiece finish whispering cleanly before pulling next queued utterance
                val drainDeadline = SystemClock.elapsedRealtime() + 5000L
                while (sessionActive.get() &&
                    audioEngine?.isPlaybackBusy() == true &&
                    !WhisperStateBus.state.value.wearerSpeaking &&
                    SystemClock.elapsedRealtime() < drainDeadline
                ) {
                    try { Thread.sleep(60L) } catch (_: InterruptedException) { break }
                }
            }
        }, "WhisperQueueConsumer").apply { start() }
    }

    private fun startForegroundSafe(cfg: WhisperConfig) {
        val notification = buildNotification("Uyku Korumalı Dinleme · ${cfg.mode.label}")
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
        sessionActive.set(false)
        turnDoneLatch?.countDown()
        turnDoneLatch = null
        mainHandler.removeCallbacks(clearWearerBlockedRunnable)

        consumerThread?.interrupt()
        try { consumerThread?.join(350) } catch (_: Throwable) {}
        consumerThread = null

        liveClient?.disconnect()
        liveClient = null

        audioEngine?.stop()
        audioEngine = null

        pipeline?.shutdown()
        pipeline = null

        try { sileroVad?.close() } catch (_: Throwable) {}
        sileroVad = null

        try { neuralVerifier?.close() } catch (_: Throwable) {}
        neuralVerifier = null
    }

    private fun stopSession() {
        teardownPipelineAndNetwork()
        releaseSleepProtectionLocks()
        WhisperStateBus.update {
            it.copy(
                isRunning = false,
                connectionState = if (it.connectionState == "error") "error" else "idle",
                statusDetail = if (it.connectionState == "error") it.statusDetail else "Durduruldu",
                isWhispering = false,
                wearerSpeaking = false,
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
        // 1. CPU Partial WakeLock (keeps Silero VAD + CAM++ + AudioRecord running with screen locked)
        try {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperGlass::CpuAudioLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Throwable) {}

        // 2. Low-Latency WifiLock (stops Wi-Fi radio from sleeping during Doze)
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

        // 3. Active MediaSession + AudioFocus (prevents Samsung/Xiaomi/Pixel OEMs from freezing audio in sleep)
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }

            if (mediaSession == null) {
                mediaSession = MediaSession(this, "WhisperGlassLiveSession").apply {
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
                            .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                            .build()
                    )
                    isActive = true
                }
            }
        } catch (_: Throwable) {}

        // 4. NetworkCallback for seamless Wi-Fi <-> 4G/5G handoff while locked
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
                            liveClient?.forceReconnect("Ağ geçişi algılandı")
                        }
                    }

                    override fun onLost(network: Network) {
                        if (sessionActive.get()) {
                            WhisperStateBus.addLog("[${nowStr()}] Ağ bağlantısı koptu, bekleniyor...")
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
                "WhisperGlass Canlı Fısıltı Servisi",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ekran kapalıyken ve uyku modundayken canlı çeviri ve kulak arkası fısıltıyı aktif tutar."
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
        val speakLabel = if (st.wearerSpeaking) "Dinlemeye Dön" else "Ben Konuşuyorum"
        val title = if (st.queueDepth > 0) {
            "WhisperGlass · Uyku Korumalı · Kuyruk: ${st.queueDepth}"
        } else {
            "WhisperGlass · Uyku Korumalı"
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
            .addAction(0, "Durdur", stopPending)
            .build()
    }

    private fun refreshNotification(textOverride: String? = null) {
        val st = WhisperStateBus.state.value
        val msg = textOverride ?: when {
            st.wearerSpeaking -> "Siz konuşuyorsunuz · Fısıltı geçici susturuldu"
            st.micMuted -> "Mikrofon sessize alındı"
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
