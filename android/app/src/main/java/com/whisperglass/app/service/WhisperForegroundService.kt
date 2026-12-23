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
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.whisperglass.app.R
import com.whisperglass.app.audio.NativeAudioEngine
import com.whisperglass.app.audio.WearerVoiceMatcher
import com.whisperglass.app.config.ConfigStore
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.network.GeminiLiveClient
import com.whisperglass.app.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WhisperForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "whisperglass_live_channel"
        const val NOTIF_ID = 7071

        const val ACTION_START = "com.whisperglass.ACTION_START"
        const val ACTION_STOP = "com.whisperglass.ACTION_STOP"
        const val ACTION_TOGGLE_WEARER_SPEAKING = "com.whisperglass.ACTION_TOGGLE_WEARER_SPEAKING"
        const val ACTION_TOGGLE_MIC_MUTE = "com.whisperglass.ACTION_TOGGLE_MIC_MUTE"
        const val ACTION_UPDATE_TUNING = "com.whisperglass.ACTION_UPDATE_TUNING"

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
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var voiceMatcher: WearerVoiceMatcher? = null
    private var audioEngine: NativeAudioEngine? = null
    private var liveClient: GeminiLiveClient? = null
    private var currentConfig: WhisperConfig = WhisperConfig()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    @Volatile private var questionAlertedThisTurn = false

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
        voiceMatcher = WearerVoiceMatcher(this)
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
                if (next) audioEngine?.flushPlayback()
                WhisperStateBus.update { it.copy(wearerSpeaking = next) }
                refreshNotification()
                return START_STICKY
            }
            ACTION_TOGGLE_MIC_MUTE -> {
                val next = !WhisperStateBus.state.value.micMuted
                audioEngine?.micMuted = next
                WhisperStateBus.update { it.copy(micMuted = next) }
                refreshNotification()
                return START_STICKY
            }
            ACTION_UPDATE_TUNING -> {
                val cfg = ConfigStore.load(this)
                currentConfig = cfg
                audioEngine?.noiseGateDb = cfg.noiseGateDb
                audioEngine?.voiceIdEnabled = cfg.voiceIdEnabled
                audioEngine?.voiceMatchThreshold = cfg.voiceMatchThreshold
                audioEngine?.updateVolume(cfg.whisperVolume)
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

        // Reload enrolled voice profile from disk in case user just enrolled
        val matcher = WearerVoiceMatcher(this)
        voiceMatcher = matcher

        startForegroundSafe(cfg)
        acquireWakeLock()

        audioEngine?.stop()
        liveClient?.disconnect()

        WhisperStateBus.update {
            it.copy(
                isRunning = true,
                connectionState = "connecting",
                statusDetail = "${cfg.model} bağlanıyor...",
                wearerSpeaking = false,
                micMuted = false,
                wearerVoiceAutoBlocked = false,
                voiceSimilarityPct = 0,
                framesSent = 0,
                framesSkipped = 0
            )
        }

        liveClient = GeminiLiveClient(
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
                    stopSession()
                    stopSelf()
                }
            },
            onAudioPcm24k = { b64 ->
                audioEngine?.enqueuePcm24kBase64(b64)
            },
            onInputTranscript = { delta ->
                WhisperStateBus.update { it.copy(questionForWearerAlert = false) }
                WhisperStateBus.updateLastEntryOrAdd(
                    isWhisper = false,
                    label = "ORTAM",
                    delta = delta,
                    timestamp = nowStr()
                )
            },
            onOutputTranscript = { delta ->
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
                questionAlertedThisTurn = false
            },
            onLatencyMs = { ms ->
                WhisperStateBus.update { it.copy(latencyMs = ms) }
            },
            onLog = { msg ->
                WhisperStateBus.addLog("[${nowStr()}] $msg")
            }
        )

        audioEngine = NativeAudioEngine(
            context = this,
            voiceMatcher = matcher,
            onPcmChunk = { b64, gateOpen ->
                liveClient?.sendAudioPcm16k(b64, gateOpen)
            },
            onMeter = { db, gateOpen, simPct, wearerBlocked ->
                WhisperStateBus.update {
                    it.copy(
                        rmsDb = db,
                        gateOpen = gateOpen,
                        voiceSimilarityPct = simPct,
                        wearerVoiceAutoBlocked = wearerBlocked
                    )
                }
            },
            onPlaybackActive = { active ->
                WhisperStateBus.update { it.copy(isWhispering = active) }
            }
        ).apply {
            noiseGateDb = cfg.noiseGateDb
            whisperVolume = cfg.whisperVolume
            voiceIdEnabled = cfg.voiceIdEnabled
            voiceMatchThreshold = cfg.voiceMatchThreshold
        }

        try {
            audioEngine?.start(cfg.useBluetoothSco)
            val wavRef = if (cfg.voiceIdEnabled) matcher.getReferenceWavBase64() else null
            liveClient?.connect(cfg, enrolledVoiceWavBase64 = wavRef)
            WhisperStateBus.addLog("[${nowStr()}] Sürekli aktif servis başlatıldı (Ses izi: ${matcher.hasProfile()}).")
        } catch (t: Throwable) {
            WhisperStateBus.addLog("[${nowStr()}] Ses başlatma hatası: ${t.message}")
            WhisperStateBus.update {
                it.copy(
                    isRunning = false,
                    connectionState = "error",
                    statusDetail = "Mikrofon hatası: ${t.message}"
                )
            }
            stopSession()
            stopSelf()
        }
    }

    private fun startForegroundSafe(cfg: WhisperConfig) {
        val notification = buildNotification("Dinleniyor · ${cfg.mode.label}")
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

    private fun stopSession() {
        liveClient?.disconnect()
        liveClient = null
        audioEngine?.stop()
        audioEngine = null
        releaseWakeLock()
        WhisperStateBus.update {
            it.copy(
                isRunning = false,
                connectionState = if (it.connectionState == "error") "error" else "idle",
                statusDetail = if (it.connectionState == "error") it.statusDetail else "Durduruldu",
                isWhispering = false,
                wearerSpeaking = false,
                wearerVoiceAutoBlocked = false,
                voiceSimilarityPct = 0,
                rmsDb = -72,
                gateOpen = false
            )
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperGlass::LiveAudioLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
        wakeLock = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "WhisperGlass Canlı Fısıltı Servisi",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ekran kapalıyken bile canlı çeviri ve kulak arkası fısıltıyı aktif tutar."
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

        val speaking = WhisperStateBus.state.value.wearerSpeaking
        val speakLabel = if (speaking) "Dinlemeye Dön" else "Ben Konuşuyorum"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_whisper_notif)
            .setContentTitle("WhisperGlass Sürekli Aktif")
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
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
