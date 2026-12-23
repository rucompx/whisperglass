package com.whisperglass.app.network

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.config.WhisperMode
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
 * Always-on resilient Gemini Multimodal Live API WebSocket client for v2.0.0:
 * - Manual VAD mode (`automaticActivityDetection.disabled = true`) with explicit
 *   `activityStart` -> normalized 16 kHz PCM chunks -> `activityEnd` turns so queued
 *   near/far sentences NEVER get cut off by barge-in!
 * - Automatic `1007` fallback to server auto-VAD (+ 800 ms trailing silence) for full model compatibility
 * - 18s OkHttp WebSocket ping keepalive + `forceReconnect()` hook for sleep/Wi-Fi↔4G handoffs
 * - `contextWindowCompression.slidingWindow` + `sessionResumption` for multi-hour unattended operation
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
        .pingInterval(18, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var isSetupComplete = false
    @Volatile private var config: WhisperConfig? = null
    @Volatile private var hasEnrolledVoice = false
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var useProactiveCurrent = false
    @Volatile private var useManualVad = true
    @Volatile private var useMinimalSetup = false
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastSpeechSentAt = 0L
    @Volatile private var awaitingFirstAudio = false
    @Volatile private var lastForceReconnectAt = 0L

    private val reconnectRunnable = Runnable {
        if (active.get()) openSocket()
    }

    fun isReady(): Boolean = active.get() && isSetupComplete && ws != null

    fun connect(cfg: WhisperConfig, enrolledVoiceActive: Boolean) {
        config = cfg
        hasEnrolledVoice = enrolledVoiceActive
        useProactiveCurrent = cfg.proactiveAudio
        useManualVad = true
        useMinimalSetup = false
        resumptionHandle = null
        reconnectAttempt = 0
        active.set(true)
        openSocket()
    }

    /**
     * Triggered by ConnectivityManager.NetworkCallback when device transitions Wi-Fi <-> 4G/5G
     * (especially critical when phone is locked in sleep mode).
     */
    fun forceReconnect(reason: String = "Ağ değişti") {
        if (!active.get()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastForceReconnectAt < 1800L) return
        lastForceReconnectAt = now
        onLog("$reason — kesintisiz yeniden bağlanılıyor...")
        reconnectAttempt = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, 350L)
    }

    private fun openSocket() {
        val cfg = config ?: return
        if (cfg.apiKey.isBlank()) {
            onState("error", "Gemini API anahtarı boş.")
            return
        }

        mainHandler.removeCallbacks(reconnectRunnable)
        isSetupComplete = false
        try { ws?.close(1000, "reconnecting") } catch (_: Throwable) {}

        val encodedKey = URLEncoder.encode(cfg.apiKey.trim(), "UTF-8")
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.${cfg.apiVersion}.GenerativeService.BidiGenerateContent" +
            "?key=$encodedKey"

        onState("connecting", "${cfg.model} bağlanıyor...")
        onLog("WebSocket açılıyor (${cfg.model} · manuel-turn=$useManualVad)")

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
                onTurnComplete() // Unblock any waiting queue consumer immediately
                onLog("Bağlantı kapandı ($code): ${reason.ifBlank { "kapandı" }}")

                if (!active.get()) {
                    onState("idle", "Durduruldu")
                    return
                }

                // Graceful 1007 fallback if a model rejects manual VAD or languageCode
                if (!wasReady && code == 1007 && (useManualVad || !useMinimalSetup || useProactiveCurrent)) {
                    useManualVad = false
                    useProactiveCurrent = false
                    useMinimalSetup = true
                    onLog("Uyumlu otomatik-VAD kurulumuna geçiliyor...")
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
                onTurnComplete() // Unblock any waiting queue consumer immediately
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
            1 -> 500L
            2 -> 1200L
            3 -> 2500L
            else -> 4500L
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
        if (!useMinimalSetup && cfg.mode == WhisperMode.TR_TO_EN) {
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

        if (!useMinimalSetup && useManualVad) {
            val vadConfig = JSONObject().put("disabled", true)
            setup.put(
                "realtimeInputConfig",
                JSONObject().put("automaticActivityDetection", vadConfig)
            )
        }

        if (!isTranslateOnly) {
            val instruction = PromptEngine.buildSystemInstruction(cfg, hasEnrolledVoice = hasEnrolledVoice)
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
            onState("connected", "Canlı · Uyku Korumalı")
            onLog("Oturum hazır (${cfg?.model}, kuyruk-modu=${if (useManualVad) "manuel" else "oto"})")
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

        if (sc.optBoolean("interrupted", false)) {
            awaitingFirstAudio = false
            onInterrupted()
        }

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

        if (sc.optBoolean("turnComplete", false)) {
            awaitingFirstAudio = false
            onTurnComplete()
        }
    }

    /**
     * Sends a verified, loudness-normalized 16 kHz PCM speech segment as one clean atomic turn.
     * In manual-VAD mode, frames with `activityStart` + chunks + `activityEnd` for instant zero-cutoff response.
     * In auto-VAD fallback mode, appends 800 ms of silence to trigger immediate turn generation.
     */
    fun sendUtteranceSegment(pcm16kBytes: ByteArray): Boolean {
        val socket = ws ?: return false
        if (!isSetupComplete || pcm16kBytes.isEmpty()) return false

        lastSpeechSentAt = SystemClock.elapsedRealtime()
        awaitingFirstAudio = true

        if (useManualVad && !useMinimalSetup) {
            val startPayload = JSONObject().put(
                "realtimeInput",
                JSONObject().put("activityStart", JSONObject())
            )
            if (!socket.send(startPayload.toString())) return false
        }

        // Stream in 3200-byte (100 ms) frames
        val chunkSize = 3200
        var offset = 0
        while (offset < pcm16kBytes.size) {
            val len = minOf(chunkSize, pcm16kBytes.size - offset)
            val b64 = Base64.encodeToString(pcm16kBytes, offset, len, Base64.NO_WRAP)
            val payload = JSONObject().put(
                "realtimeInput",
                JSONObject().put(
                    "audio",
                    JSONObject()
                        .put("mimeType", "audio/pcm;rate=16000")
                        .put("data", b64)
                )
            )
            if (!socket.send(payload.toString())) return false
            offset += len
        }

        if (useManualVad && !useMinimalSetup) {
            val endPayload = JSONObject().put(
                "realtimeInput",
                JSONObject().put("activityEnd", JSONObject())
            )
            if (!socket.send(endPayload.toString())) return false
        } else {
            // Auto-VAD fallback: send 800 ms of zero silence so server endpoint triggers reliably
            val silenceB64 = Base64.encodeToString(ByteArray(3200), Base64.NO_WRAP)
            val silencePayload = JSONObject().put(
                "realtimeInput",
                JSONObject().put(
                    "audio",
                    JSONObject()
                        .put("mimeType", "audio/pcm;rate=16000")
                        .put("data", silenceB64)
                )
            ).toString()
            repeat(8) {
                if (!socket.send(silencePayload)) return false
            }
        }
        return true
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
        resumptionHandle = null
        mainHandler.removeCallbacks(reconnectRunnable)
        try { ws?.close(1000, "user-stop") } catch (_: Throwable) {}
        ws = null
        onTurnComplete()
        onState("idle", "Durduruldu")
    }
}
