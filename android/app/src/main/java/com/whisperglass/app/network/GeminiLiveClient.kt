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
 * Bulletproof Gemini Multimodal Live API WebSocket client (v2.3.2):
 * - Guards EVERY WebSocketListener callback with `if (webSocket !== ws) return` to eliminate
 *   stale-socket reconnect races that caused infinite CONNECTING loops.
 * - Explicit 7-second `setupComplete` handshake timeout so it can NEVER hang silently.
 * - 3-level progressive setup compatibility fallback (0: Full manual-VAD -> 1: Auto-VAD -> 2: Ultra-minimal)
 *   PLUS automatic fallback to `gemini-2.5-flash-native-audio-preview-12-2025` if the configured
 *   model is rejected (1008 / not found) by the user's API key.
 * - 18s WebSocket ping keepalive + debounced `forceReconnect()` for sleep/Wi-Fi↔4G handoffs.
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
    companion object {
        private const val SETUP_TIMEOUT_MS = 7500L
        private const val FALLBACK_MODEL = "gemini-2.5-flash-native-audio-preview-12-2025"
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(18, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var isSetupComplete = false
    @Volatile private var config: WhisperConfig? = null
    @Volatile private var activeModelName: String = "gemini-live-1"
    @Volatile private var hasEnrolledVoice = false
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var useProactiveCurrent = false
    /**
     * Setup compatibility level:
     * 0 = Full v2.3 (manual VAD + languageCode + slidingWindow + sessionResumption)
     * 1 = Compatible Auto-VAD (no realtimeInputConfig, no languageCode)
     * 2 = Ultra-minimal (no compression/resumption — maximum compatibility)
     */
    @Volatile private var setupLevel = 0
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastSpeechSentAt = 0L
    @Volatile private var awaitingFirstAudio = false
    @Volatile private var lastForceReconnectAt = 0L

    private val reconnectRunnable = Runnable {
        if (active.get()) openSocket()
    }

    private val setupTimeoutRunnable = Runnable {
        if (!active.get() || isSetupComplete) return@Runnable
        onLog("Setup handshake timed out (${SETUP_TIMEOUT_MS}ms) on $activeModelName — retrying with compatible mode...")
        if (setupLevel < 2) {
            setupLevel++
        } else if (activeModelName != FALLBACK_MODEL) {
            activeModelName = FALLBACK_MODEL
            setupLevel = 1
        }
        val stale = ws
        ws = null
        try { stale?.cancel() } catch (_: Throwable) {}
        scheduleReconnect(300L, "Handshake timeout, retrying...")
    }

    fun isReady(): Boolean = active.get() && isSetupComplete && ws != null

    fun connect(cfg: WhisperConfig, enrolledVoiceActive: Boolean) {
        config = cfg
        activeModelName = cfg.model.ifBlank { "gemini-live-1" }
        hasEnrolledVoice = enrolledVoiceActive
        useProactiveCurrent = cfg.proactiveAudio
        setupLevel = 0
        resumptionHandle = null
        reconnectAttempt = 0
        active.set(true)
        openSocket()
    }

    fun forceReconnect(reason: String = "Network changed") {
        if (!active.get()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastForceReconnectAt < 2500L) return
        lastForceReconnectAt = now
        onLog("$reason — reconnecting seamlessly...")
        reconnectAttempt = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(setupTimeoutRunnable)
        mainHandler.postDelayed(reconnectRunnable, 350L)
    }

    private fun openSocket() {
        val cfg = config ?: return
        if (cfg.apiKey.isBlank()) {
            onState("error", "Gemini API key is missing.")
            return
        }

        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(setupTimeoutRunnable)
        isSetupComplete = false

        // Detach old socket FIRST so its async onClosed/onFailure can NEVER clobber the new socket!
        val previous = ws
        ws = null
        try { previous?.close(1000, "reconnecting") } catch (_: Throwable) {}

        val encodedKey = URLEncoder.encode(cfg.apiKey.trim(), "UTF-8")
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.${cfg.apiVersion}.GenerativeService.BidiGenerateContent" +
            "?key=$encodedKey"

        val modelLabel = activeModelName
        onState("connecting", "Connecting to $modelLabel...")
        onLog("Opening WebSocket ($modelLabel · level=$setupLevel)")

        mainHandler.postDelayed(setupTimeoutRunnable, SETUP_TIMEOUT_MS)

        val request = Request.Builder().url(url).build()
        val newSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws || !active.get()) {
                    try { webSocket.close(1000, "stale") } catch (_: Throwable) {}
                    return
                }
                onLog("Socket open, sending setup (level=$setupLevel)...")
                sendSetup(webSocket, cfg, modelLabel)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws || !active.get()) return
                handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== ws || !active.get()) return
                handleMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // CRITICAL: Ignore callbacks from already-replaced sockets!
                if (webSocket !== ws) return
                ws = null
                mainHandler.removeCallbacks(setupTimeoutRunnable)

                val wasReady = isSetupComplete
                isSetupComplete = false
                onTurnComplete()

                val cleanReason = reason.trim().ifBlank { "code $code" }
                onLog("Socket closed ($code): $cleanReason")

                if (!active.get()) {
                    onState("idle", "Stopped")
                    return
                }

                // Invalid API key -> stop immediately with clear message
                if (!wasReady && (reason.contains("API key", ignoreCase = true) ||
                        reason.contains("API_KEY_INVALID", ignoreCase = true) ||
                        reason.contains("unauthenticated", ignoreCase = true))
                ) {
                    active.set(false)
                    onState("error", "Invalid API key: $cleanReason")
                    return
                }

                // Setup rejected (1007 invalid argument / unsupported field) -> step down compatibility level
                if (!wasReady && code == 1007 && setupLevel < 2) {
                    setupLevel++
                    useProactiveCurrent = false
                    resumptionHandle = null
                    onLog("Setup rejected (1007), stepping to compatibility level $setupLevel...")
                    scheduleReconnect(250L, "Adjusting setup (L$setupLevel)...")
                    return
                }

                // Model not found / not supported (1008 or 1007 at max level) -> auto-fallback to GA native-audio model!
                if (!wasReady && (code == 1008 || code == 1007 || reason.contains("not found", ignoreCase = true)) &&
                    activeModelName != FALLBACK_MODEL
                ) {
                    onLog("Model $activeModelName unavailable ($code: $cleanReason) — switching to $FALLBACK_MODEL...")
                    activeModelName = FALLBACK_MODEL
                    setupLevel = 0
                    resumptionHandle = null
                    scheduleReconnect(300L, "Switching to fallback model...")
                    return
                }

                if (!wasReady && code == 1008) {
                    active.set(false)
                    onState("error", "Model access error ($code): $cleanReason")
                    return
                }

                scheduleReconnect(detailOverride = "Reconnecting ($code)...")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // CRITICAL: Ignore callbacks from already-replaced sockets!
                if (webSocket !== ws) return
                ws = null
                mainHandler.removeCallbacks(setupTimeoutRunnable)

                isSetupComplete = false
                onTurnComplete()

                val httpCode = response?.code
                val errDetail = t.message ?: response?.message ?: "Network error"
                onLog("WebSocket failure (http=${httpCode ?: "-"}): $errDetail")

                if (!active.get()) {
                    onState("idle", "Stopped")
                    return
                }

                if (httpCode == 400 || httpCode == 401 || httpCode == 403) {
                    active.set(false)
                    onState("error", "API key rejected (HTTP $httpCode)")
                    return
                }

                scheduleReconnect(detailOverride = "Retrying ($errDetail)...")
            }
        })
        ws = newSocket
    }

    private fun scheduleReconnect(overrideDelayMs: Long? = null, detailOverride: String? = null) {
        if (!active.get()) return
        reconnectAttempt++
        val delay = overrideDelayMs ?: when (reconnectAttempt) {
            1 -> 500L
            2 -> 1200L
            3 -> 2500L
            else -> 4500L
        }
        onState("connecting", detailOverride ?: "Reconnecting (#$reconnectAttempt)...")
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    private fun sendSetup(webSocket: WebSocket, cfg: WhisperConfig, modelName: String) {
        val modelPath = if (modelName.startsWith("models/")) modelName else "models/$modelName"
        val isTranslateOnly = modelName.contains("translate", ignoreCase = true)

        val speechConfig = JSONObject().put(
            "voiceConfig",
            JSONObject().put(
                "prebuiltVoiceConfig",
                JSONObject().put("voiceName", cfg.voiceName.ifBlank { "Kore" })
            )
        )
        if (setupLevel == 0 && cfg.mode == WhisperMode.TR_TO_EN) {
            speechConfig.put("languageCode", "en-US")
        }

        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", speechConfig)

        val setup = JSONObject()
            .put("model", modelPath)
            .put("generationConfig", generationConfig)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())

        if (setupLevel < 2) {
            val sessionResumption = JSONObject()
            resumptionHandle?.let { sessionResumption.put("handle", it) }
            setup.put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            setup.put("sessionResumption", sessionResumption)
        }

        if (setupLevel == 0) {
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
            if (setupLevel == 0 && useProactiveCurrent) {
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
            mainHandler.removeCallbacks(setupTimeoutRunnable)
            isSetupComplete = true
            reconnectAttempt = 0
            val modeLabel = if (setupLevel == 0) "manual" else "auto-L$setupLevel"
            onState("connected", "Live · Sleep Guard On")
            onLog("Session ready ($activeModelName · $modeLabel)")
            return
        }

        msg.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val handle = upd.optString("newHandle", "")
            if (handle.isNotBlank()) resumptionHandle = handle
        }

        if (msg.has("goAway")) {
            onLog("Server session rollover (GoAway) — resuming seamlessly...")
            val current = ws
            ws = null
            try { current?.close(1000, "goAway-resumption") } catch (_: Throwable) {}
            scheduleReconnect(200L, "Renewing session...")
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

    fun sendUtteranceSegment(pcm16kBytes: ByteArray): Boolean {
        val socket = ws ?: return false
        if (!isSetupComplete || pcm16kBytes.isEmpty()) return false

        lastSpeechSentAt = SystemClock.elapsedRealtime()
        awaitingFirstAudio = true

        val useManual = (setupLevel == 0)
        if (useManual) {
            val startPayload = JSONObject().put(
                "realtimeInput",
                JSONObject().put("activityStart", JSONObject())
            )
            if (!socket.send(startPayload.toString())) return false
        }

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

        if (useManual) {
            val endPayload = JSONObject().put(
                "realtimeInput",
                JSONObject().put("activityEnd", JSONObject())
            )
            if (!socket.send(endPayload.toString())) return false
        } else {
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
        mainHandler.removeCallbacks(setupTimeoutRunnable)
        val current = ws
        ws = null
        try { current?.close(1000, "user-stop") } catch (_: Throwable) {}
        onTurnComplete()
        onState("idle", "Stopped")
    }
}
