package com.whisperglass.app.network

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.prompt.PromptEngine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Always-on resilient Gemini Multimodal Live API WebSocket client (BidiGenerateContent):
 * - 20s OkHttp ping keepalive prevents mobile carrier NAT drops
 * - Optional silent wearer voice reference calibration right after setupComplete
 * - Modern realtimeInput.audio & realtimeInput.video
 * - Native proactivity.proactiveAudio + automatic fallback
 * - contextWindowCompression.slidingWindow + sessionResumption + auto-reconnect
 */
class GeminiLiveClient(
    private val onState: (state: String, detail: String) -> Unit,
    private val onAudioPcm24k: (base64: String) -> Unit,
    private val onInputTranscript: (chunk: String) -> Unit,
    private val onOutputTranscript: (chunk: String) -> Unit,
    private val onInterrupted: () -> Unit,
    private val onTurnComplete: () -> Unit,
    private val onLatencyMs: (ms: Int) -> Unit,
    private val onLog: (msg: String) -> Unit
) {
    private val httpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var isSetupComplete = false
    @Volatile private var config: WhisperConfig? = null
    @Volatile private var wearerWavBase64: String? = null
    @Volatile private var suppressCalibrationUntilMs = 0L
    @Volatile private var awaitingCalibrationDone = false
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var useProactiveCurrent = true
    @Volatile private var useMinimalSetup = false
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastSpeechSentAt = 0L
    @Volatile private var awaitingFirstAudio = false

    private val reconnectRunnable = Runnable {
        if (active.get()) openSocket()
    }

    fun connect(cfg: WhisperConfig, enrolledVoiceWavBase64: String? = null) {
        config = cfg
        wearerWavBase64 = enrolledVoiceWavBase64
        useProactiveCurrent = cfg.proactiveAudio
        useMinimalSetup = false
        resumptionHandle = null
        reconnectAttempt = 0
        active.set(true)
        openSocket()
    }

    private fun openSocket() {
        val cfg = config ?: return
        if (cfg.apiKey.isBlank()) {
            onState("error", "Gemini API anahtarı boş.")
            return
        }

        mainHandler.removeCallbacks(reconnectRunnable)
        isSetupComplete = false
        awaitingCalibrationDone = false
        try { ws?.close(1000, "reconnecting") } catch (_: Throwable) {}

        val encodedKey = URLEncoder.encode(cfg.apiKey.trim(), "UTF-8")
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.${cfg.apiVersion}.GenerativeService.BidiGenerateContent" +
            "?key=$encodedKey"

        onState("connecting", "${cfg.model} bağlanıyor...")
        onLog("WebSocket açılıyor (${cfg.model} · ${cfg.apiVersion})")

        val request = Request.Builder().url(url).build()
        ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onLog("Bağlantı açık, kurulum gönderiliyor...")
                sendSetup(webSocket, cfg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val wasReady = isSetupComplete
                isSetupComplete = false
                onLog("Bağlantı kapandı ($code): ${reason.ifBlank { "kapandı" }}")

                if (!active.get()) {
                    onState("idle", "Durduruldu")
                    return
                }

                if (!wasReady && code == 1007 && (!useMinimalSetup || useProactiveCurrent)) {
                    useProactiveCurrent = false
                    useMinimalSetup = true
                    onLog("Uyumlu sade kurulumla yeniden bağlanılıyor...")
                    scheduleReconnect(250L)
                    return
                }

                if (!wasReady && (code == 1008 || reason.contains("API key", ignoreCase = true))) {
                    active.set(false)
                    onState("error", "API anahtarı veya model erişim hatası ($code): $reason")
                    return
                }

                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isSetupComplete = false
                val errDetail = t.message ?: response?.message ?: "Ağ hatası"
                onLog("WebSocket hata: $errDetail")
                if (!active.get()) {
                    onState("idle", "Durduruldu")
                    return
                }
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect(overrideDelayMs: Long? = null) {
        if (!active.get()) return
        reconnectAttempt++
        val delay = overrideDelayMs ?: when (reconnectAttempt) {
            1 -> 600L
            2 -> 1500L
            3 -> 3000L
            else -> 5000L
        }
        onState("connecting", "Yeniden bağlanıyor (#$reconnectAttempt)...")
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    private fun sendSetup(webSocket: WebSocket, cfg: WhisperConfig) {
        val modelPath = if (cfg.model.startsWith("models/")) cfg.model else "models/${cfg.model}"
        val isTranslateOnly = cfg.model.contains("translate", ignoreCase = true)

        val speechConfig = JSONObject().put(
            "voiceConfig",
            JSONObject().put(
                "prebuiltVoiceConfig",
                JSONObject().put("voiceName", cfg.voiceName.ifBlank { "Kore" })
            )
        )
        if (!useMinimalSetup && cfg.mode == com.whisperglass.app.config.WhisperMode.TR_TO_EN) {
            speechConfig.put("languageCode", "en-US")
        }

        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", speechConfig)

        val sessionResumption = JSONObject()
        resumptionHandle?.let { sessionResumption.put("handle", it) }

        val setup = JSONObject()
            .put("model", modelPath)
            .put("generationConfig", generationConfig)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            .put("sessionResumption", sessionResumption)

        if (!useMinimalSetup) {
            val vadConfig = JSONObject()
                .put("disabled", false)
                .put("silenceDurationMs", 550)
            setup.put(
                "realtimeInputConfig",
                JSONObject().put("automaticActivityDetection", vadConfig)
            )
        }

        if (!isTranslateOnly) {
            val hasVoice = !wearerWavBase64.isNullOrBlank() && cfg.voiceIdEnabled
            val instruction = PromptEngine.buildSystemInstruction(cfg, hasEnrolledVoice = hasVoice)
            setup.put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instruction)))
            )
            if (useProactiveCurrent) {
                setup.put("proactivity", JSONObject().put("proactiveAudio", true))
            }
        }

        webSocket.send(JSONObject().put("setup", setup).toString())
    }

    private fun sendWearerVoiceCalibration(wavBase64: String) {
        val cfg = config ?: return
        if (cfg.model.contains("translate", ignoreCase = true)) return
        try {
            awaitingCalibrationDone = true
            suppressCalibrationUntilMs = SystemClock.elapsedRealtime() + 3500L

            val parts = JSONArray()
                .put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "audio/wav")
                            .put("data", wavBase64)
                    )
                )
                .put(
                    JSONObject().put(
                        "text",
                        "SESSİZ SES KALİBRASYONU: Yukarıdaki ses kaydı kullanıcının (takıcının) KENDİ SESİDİR. Bu ses tonunda konuşan kişiyi oturum boyunca KULLANICI olarak tanı ve onun söylediklerini (Türkçe veya İngilizce) ASLA çevirme, ASLA cevaplama. Yalnızca BAŞKA KİŞİLER konuştuğunda çalış. Şimdi sesli yanıt verme."
                    )
                )

            val turn = JSONObject()
                .put("role", "user")
                .put("parts", parts)

            val payload = JSONObject().put(
                "clientContent",
                JSONObject()
                    .put("turns", JSONArray().put(turn))
                    .put("turnComplete", true)
            )
            ws?.send(payload.toString())
            onLog("Kullanıcı ses referansı modele kalibre edildi.")
        } catch (t: Throwable) {
            awaitingCalibrationDone = false
            onLog("Ses kalibrasyonu atlandı: ${t.message}")
        }
    }

    private fun handleMessage(raw: String) {
        val msg = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return
        }

        if (msg.has("setupComplete")) {
            isSetupComplete = true
            reconnectAttempt = 0
            val cfg = config
            val wav = wearerWavBase64
            if (resumptionHandle == null && cfg?.voiceIdEnabled == true && !wav.isNullOrBlank()) {
                sendWearerVoiceCalibration(wav)
            }
            val label = if (!wav.isNullOrBlank() && cfg?.voiceIdEnabled == true) {
                "Canlı · Ses İzi Aktif"
            } else {
                "Canlı · Fısıltı Aktif"
            }
            onState("connected", label)
            onLog("Oturum hazır (${cfg?.model})")
            return
        }

        msg.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val handle = upd.optString("newHandle", "")
            if (handle.isNotBlank()) resumptionHandle = handle
        }

        if (msg.has("goAway")) {
            onLog("Sunucu oturum yenileme bildirimi (GoAway) — kesintisiz devrediliyor...")
            ws?.close(1000, "goAway-resumption")
            return
        }

        val sc = msg.optJSONObject("serverContent") ?: return

        val suppressingCalib = awaitingCalibrationDone && SystemClock.elapsedRealtime() < suppressCalibrationUntilMs

        if (sc.optBoolean("interrupted", false)) {
            awaitingFirstAudio = false
            onInterrupted()
        }

        if (!suppressingCalib) {
            sc.optJSONObject("inputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let {
                onInputTranscript(it)
            }

            sc.optJSONObject("outputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let {
                onOutputTranscript(it)
            }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType", "")
                    val data = inline.optString("data", "")
                    if (mime.startsWith("audio/") && data.isNotEmpty()) {
                        if (awaitingFirstAudio && lastSpeechSentAt > 0L) {
                            val ms = (SystemClock.elapsedRealtime() - lastSpeechSentAt).toInt()
                            if (ms in 40..15000) onLatencyMs(ms)
                            awaitingFirstAudio = false
                        }
                        onAudioPcm24k(data)
                    }
                }
            }
        }

        if (sc.optBoolean("turnComplete", false)) {
            if (awaitingCalibrationDone) {
                awaitingCalibrationDone = false
            }
            awaitingFirstAudio = false
            onTurnComplete()
        }
    }

    fun sendAudioPcm16k(base64Pcm: String, speechDetected: Boolean) {
        if (!isSetupComplete) return
        if (speechDetected) {
            lastSpeechSentAt = SystemClock.elapsedRealtime()
            awaitingFirstAudio = true
        }
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", base64Pcm)
            )
        )
        ws?.send(payload.toString())
    }

    fun sendVideoFrameJpeg(base64Jpeg: String) {
        if (!isSetupComplete) return
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", base64Jpeg)
            )
        )
        ws?.send(payload.toString())
    }

    fun disconnect() {
        active.set(false)
        isSetupComplete = false
        awaitingCalibrationDone = false
        resumptionHandle = null
        mainHandler.removeCallbacks(reconnectRunnable)
        try { ws?.close(1000, "user-stop") } catch (_: Throwable) {}
        ws = null
        onState("idle", "Durduruldu")
    }
}
