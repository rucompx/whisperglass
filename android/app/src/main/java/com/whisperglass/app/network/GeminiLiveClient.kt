package com.whisperglass.app.network

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import com.whisperglass.app.config.DEFAULT_MODEL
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Bulletproof Gemini Multimodal Live API WebSocket client (v2.3.3):
 * - Uses monotonic `connectionId` captured BEFORE `newWebSocket()` — 100% immune to assignment
 *   ordering races or stale-socket `onClosed` callbacks.
 * - Matches official Dec 2026 `BidiGenerateContent` setup spec (drops unsupported `languageCode`
 *   on native-audio models so Level 0 connects cleanly on the very first attempt!).
 * - 3-level progressive setup compatibility ladder (L0 Full manual-VAD -> L1 Auto-VAD -> L2 Bare official spec)
 *   + automatic multi-model fallback chain (`gemini-live-1` -> `gemini-4-live` -> `gemini-2.5-flash-native-audio-preview-12-2025`).
 * - 55-second silent PCM keepalive defeats Gemini's official 120-second client inactivity timeout (code 1008)
 *   during quiet periods and sleep mode!
 */
class GeminiLiveClient(
    private val onState: (state: String, detail: String) -> Unit,
    private val onAudioPcm24k: (base64: String) -> Unit,
    private val onInputTranscript: (chunk: String) -> Unit,
    private val onOutputTranscript: (chunk: String) -> Unit,
    private val onInterrupted: () -> Unit,
    /** The model finished the translation. The audio may still be playing on the phone. */
    private val onGenerationComplete: () -> Unit,
    private val onTurnComplete: () -> Unit,
    /** The server waits for more speech and will not answer the last clip. */
    private val onWaitingForInput: () -> Unit,
    private val onConnectionLost: () -> Unit,
    /** Connected. Streaming = the model translates while people speak, so it wants audio all the time. */
    private val onReady: (streaming: Boolean) -> Unit,
    private val onLatencyMs: (ms: Int) -> Unit,
    private val onLog: (msg: String) -> Unit
) {
    companion object {
        private const val SETUP_TIMEOUT_MS = 8500L
        private const val KEEPALIVE_INTERVAL_MS = 55_000L
        private const val ROLLOVER_WAIT_MS = 30_000L // GoAway comes ~50 s before the server closes
        private const val MAX_UNSENT_BYTES = 200_000L // ~4.5 s of audio stuck in a slow network
        private const val NO_ANSWER_SPEECH_MS = 15_000
        private const val NO_ANSWER_RETRY_MS = 60_000L

        /**
         * Continuous speech translation, best first. gemini-4-live-translate starts sooner, but in Turkish it
         * often loses the first word after a pause (reported on the Google AI forum in December 2026 and
         * confirmed by Google: 19 of 78 sentences, against 0 of 26 with 3.5).
         */
        private val TRANSLATE_MODELS = listOf(
            "gemini-3.5-live-translate-preview",
            "gemini-4-live-translate"
        )

        private fun isTranslateModel(name: String) = name.contains("translate", ignoreCase = true)
        private val FALLBACK_MODELS = listOf(
            "gemini-live-1",
            "gemini-4-live",
            "gemini-2.5-flash-native-audio-preview-12-2025"
        )
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    private val connectionIdGen = AtomicLong(0L)

    @Volatile private var ws: WebSocket? = null
    @Volatile private var isSetupComplete = false
    @Volatile private var config: WhisperConfig? = null
    @Volatile private var modelChain: List<String> = FALLBACK_MODELS
    @Volatile private var modelIndex = 0
    @Volatile private var hasEnrolledVoice = false
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var useProactiveCurrent = false
    @Volatile private var setupLevel = 0

    // Newer setup fields at level 0: no interruption by the next clip, and language hints for the transcript.
    // If the server rejects the setup, they are the first thing to go, before the level steps down.
    @Volatile private var turnExtras = true
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastSpeechSentAt = 0L
    @Volatile private var lastClientMsgAt = 0L
    @Volatile private var awaitingFirstAudio = false
    @Volatile private var speechMsWithoutAnswer = 0
    @Volatile private var lastNoAnswerAt = 0L
    @Volatile private var rolloverPending = false
    @Volatile private var lastForceReconnectAt = 0L

    private val silentKeepalivePayload: String by lazy {
        val silenceB64 = Base64.encodeToString(ByteArray(640), Base64.NO_WRAP) // 20 ms silence
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", silenceB64)
            )
        ).toString()
    }

    private val reconnectRunnable = Runnable {
        if (active.get()) openSocket()
    }

    private val rolloverRunnable = Runnable { rollOver() }

    private val setupTimeoutRunnable = Runnable {
        if (!active.get() || isSetupComplete) return@Runnable
        val curModel = currentModel()
        onLog("Setup timeout (${SETUP_TIMEOUT_MS}ms) on $curModel (L$setupLevel) — stepping fallback...")
        advanceFallback()
        connectionIdGen.incrementAndGet()
        val stale = ws
        ws = null
        try { stale?.cancel() } catch (_: Throwable) {}
        scheduleReconnect(300L, "Timeout on $curModel, retrying...")
    }

    /**
     * Prevents Gemini Live API's 120-second client inactivity timeout (WS 1008) when the room is quiet
     * or the phone is in pocket sleep mode. WebSocket Ping frames do NOT reset that server timer;
     * sending a 20 ms silent PCM frame resets it cleanly without triggering a response.
     */
    private val inactivityKeepaliveRunnable = object : Runnable {
        override fun run() {
            if (!active.get() || !isSetupComplete) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastClientMsgAt >= KEEPALIVE_INTERVAL_MS - 3000L) {
                val ok = try {
                    ws?.send(silentKeepalivePayload) == true
                } catch (_: Throwable) {
                    false
                }
                if (ok) {
                    lastClientMsgAt = now
                }
            }
            mainHandler.postDelayed(this, KEEPALIVE_INTERVAL_MS)
        }
    }

    private fun currentModel(): String = modelChain.getOrElse(modelIndex) { "gemini-live-1" }

    /** True when the model in use translates a continuous stream ([sendLiveAudio]) and not single clips. */
    fun isStreaming(): Boolean = isTranslateModel(currentModel())

    /**
     * True when the next clip can be sent while the previous whisper is still playing. Without
     * NO_INTERRUPTION the start of a clip would cut the whisper off.
     */
    fun supportsOverlap(): Boolean = setupLevel == 0 && turnExtras

    private fun advanceFallback() {
        if (setupLevel == 0 && turnExtras) {
            turnExtras = false
            resumptionHandle = null
        } else if (setupLevel < 2) {
            setupLevel++
            useProactiveCurrent = false
            resumptionHandle = null
        } else if (modelIndex < modelChain.lastIndex) {
            nextModel()
        }
    }

    private fun nextModel() {
        modelIndex++
        setupLevel = 0
        turnExtras = true
        useProactiveCurrent = false
        resumptionHandle = null
    }

    fun isReady(): Boolean = active.get() && isSetupComplete && ws != null

    fun connect(cfg: WhisperConfig, enrolledVoiceActive: Boolean) {
        config = cfg
        // The translation models know one direction and no rules, so the other modes need a conversation model.
        val canStream = cfg.mode == WhisperMode.TR_TO_EN
        val primary = cfg.model.ifBlank { DEFAULT_MODEL }.takeIf { canStream || !isTranslateModel(it) }
        modelChain = when {
            primary == null -> FALLBACK_MODELS
            isTranslateModel(primary) -> (listOf(primary) + TRANSLATE_MODELS + FALLBACK_MODELS).distinct()
            else -> (listOf(primary) + FALLBACK_MODELS).distinct()
        }
        modelIndex = 0
        hasEnrolledVoice = enrolledVoiceActive
        useProactiveCurrent = cfg.proactiveAudio
        setupLevel = 0
        turnExtras = true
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
        mainHandler.removeCallbacks(inactivityKeepaliveRunnable)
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
        mainHandler.removeCallbacks(inactivityKeepaliveRunnable)
        mainHandler.removeCallbacks(rolloverRunnable)
        rolloverPending = false
        isSetupComplete = false

        // Increment connectionId BEFORE closing previous socket & BEFORE calling newWebSocket()!
        // Guarantees 100% immunity to stale callbacks and thread-ordering races.
        val myConnId = connectionIdGen.incrementAndGet()
        val previous = ws
        ws = null
        try { previous?.close(1000, "reconnecting") } catch (_: Throwable) {}
        onConnectionLost()

        val modelLabel = currentModel()
        val encodedKey = URLEncoder.encode(cfg.apiKey.trim(), "UTF-8")
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.${cfg.apiVersion}.GenerativeService.BidiGenerateContent" +
            "?key=$encodedKey"

        onState("connecting", "Connecting ($modelLabel · L$setupLevel)...")
        onLog("Opening WS -> $modelLabel (L$setupLevel)")

        mainHandler.postDelayed(setupTimeoutRunnable, SETUP_TIMEOUT_MS)

        val request = Request.Builder().url(url).build()
        ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (connectionIdGen.get() != myConnId || !active.get()) {
                    try { webSocket.close(1000, "stale") } catch (_: Throwable) {}
                    return
                }
                ws = webSocket
                onLog("WS open -> sending setup ($modelLabel · L$setupLevel)")
                sendSetup(webSocket, cfg, modelLabel)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (connectionIdGen.get() != myConnId || !active.get()) return
                handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (connectionIdGen.get() != myConnId || !active.get()) return
                handleMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (connectionIdGen.get() != myConnId) return
                ws = null
                mainHandler.removeCallbacks(setupTimeoutRunnable)
                mainHandler.removeCallbacks(inactivityKeepaliveRunnable)

                val wasReady = isSetupComplete
                isSetupComplete = false
                onConnectionLost()

                val cleanReason = reason.trim().ifBlank { "code $code" }
                onLog("WS closed ($code · $modelLabel): $cleanReason")

                if (!active.get()) {
                    onState("idle", "Stopped")
                    return
                }

                // Clear API key / billing / quota rejection -> stop immediately and show real reason!
                if (!wasReady && (reason.contains("API key", ignoreCase = true) ||
                        reason.contains("API_KEY_INVALID", ignoreCase = true) ||
                        reason.contains("unauthenticated", ignoreCase = true) ||
                        reason.contains("quota", ignoreCase = true) ||
                        reason.contains("billing", ignoreCase = true))
                ) {
                    active.set(false)
                    onState("error", "API error ($code): $cleanReason")
                    return
                }

                // Pre-setup rejection (1007 invalid arg, 1008 model not found/policy) -> step down setup or model
                if (!wasReady && (code == 1007 || code == 1008)) {
                    val hadMoreFallback = (setupLevel < 2) || (modelIndex < modelChain.lastIndex)
                    if (hadMoreFallback) {
                        if (code == 1008 && modelIndex < modelChain.lastIndex) {
                            nextModel()
                        } else {
                            advanceFallback()
                        }
                        val nextM = currentModel()
                        onLog("Fallback -> $nextM (L$setupLevel) after $code")
                        scheduleReconnect(300L, "Trying $nextM (L$setupLevel)...")
                        return
                    } else {
                        active.set(false)
                        onState("error", "Setup failed ($code): $cleanReason")
                        return
                    }
                }

                scheduleReconnect(detailOverride = "Reconnecting ($code: ${cleanReason.take(36)})...")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (connectionIdGen.get() != myConnId) return
                ws = null
                mainHandler.removeCallbacks(setupTimeoutRunnable)
                mainHandler.removeCallbacks(inactivityKeepaliveRunnable)

                isSetupComplete = false
                onConnectionLost()

                val httpCode = response?.code
                val errDetail = t.message ?: response?.message ?: "Network error"
                onLog("WS fail (http=${httpCode ?: "-"} · $modelLabel): $errDetail")

                if (!active.get()) {
                    onState("idle", "Stopped")
                    return
                }

                if (httpCode == 400 || httpCode == 401 || httpCode == 403) {
                    active.set(false)
                    onState("error", "API key rejected (HTTP $httpCode): $errDetail")
                    return
                }

                scheduleReconnect(detailOverride = "Retry (${httpCode ?: errDetail.take(28)})...")
            }
        })
    }

    private fun scheduleReconnect(overrideDelayMs: Long? = null, detailOverride: String? = null) {
        if (!active.get()) return
        reconnectAttempt++
        val delay = overrideDelayMs ?: when (reconnectAttempt) {
            1 -> 600L
            2 -> 1500L
            3 -> 3000L
            else -> 5000L
        }
        onState("connecting", detailOverride ?: "Reconnecting (#$reconnectAttempt)...")
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    private fun sendSetup(webSocket: WebSocket, cfg: WhisperConfig, modelName: String) {
        val modelPath = if (modelName.startsWith("models/")) modelName else "models/$modelName"
        if (isTranslateModel(modelName)) {
            webSocket.send(JSONObject().put("setup", translateSetup(modelPath, cfg)).toString())
            return
        }

        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))

        // Low temperature (0.2) locks Gemini strictly onto faithful translation and prevents chatty AI-assistant drift!
        if (setupLevel < 2) {
            generationConfig.put("temperature", 0.2)
            val speechConfig = JSONObject().put(
                "voiceConfig",
                JSONObject().put(
                    "prebuiltVoiceConfig",
                    JSONObject().put("voiceName", cfg.voiceName.ifBlank { "Kore" })
                )
            )
            generationConfig.put("speechConfig", speechConfig)
        }

        val setup = JSONObject()
            .put("model", modelPath)
            .put("generationConfig", generationConfig)
            .put(
                "inputAudioTranscription",
                // A hint for the transcript only. This is NOT speechConfig.languageCode, which is not allowed.
                if (setupLevel == 0 && turnExtras) {
                    JSONObject().put("languageCodes", JSONArray().put("tr-TR").put("en-US"))
                } else {
                    JSONObject()
                }
            )
            .put("outputAudioTranscription", JSONObject())

        if (setupLevel < 2) {
            val sessionResumption = JSONObject()
            resumptionHandle?.let { sessionResumption.put("handle", it) }
            setup.put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            setup.put("sessionResumption", sessionResumption)
        }

        if (setupLevel == 0) {
            val vadConfig = JSONObject().put("disabled", true)
            val realtimeInput = JSONObject().put("automaticActivityDetection", vadConfig)
            if (turnExtras) realtimeInput.put("activityHandling", "NO_INTERRUPTION")
            setup.put("realtimeInputConfig", realtimeInput)
        }

        val instruction = PromptEngine.buildSystemInstruction(cfg, hasEnrolledVoice = hasEnrolledVoice)
        setup.put("systemInstruction", textContent(instruction))
        if (setupLevel == 0 && useProactiveCurrent) {
            setup.put("proactivity", JSONObject().put("proactiveAudio", true))
        }

        webSocket.send(JSONObject().put("setup", setup).toString())
    }

    private fun textContent(text: String) =
        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))

    /**
     * Setup for continuous translation into English. No temperature here: low values make this model send
     * silent audio. No session resumption or context window either, the server does that itself.
     */
    private fun translateSetup(modelPath: String, cfg: WhisperConfig): JSONObject {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "translationConfig",
                // English speech stays silent: the wearer understands it.
                JSONObject().put("targetLanguageCode", "en").put("echoTargetLanguage", false)
            )
        if (setupLevel < 2) {
            generationConfig.put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", cfg.voiceName.ifBlank { "Kore" })
                    )
                )
            )
        }
        val hints = setupLevel == 0 && turnExtras
        val setup = JSONObject()
            .put("model", modelPath)
            .put("generationConfig", generationConfig)
            .put(
                "inputAudioTranscription",
                if (hints) JSONObject().put("languageCodes", JSONArray().put("tr-TR")) else JSONObject()
            )
            .put("outputAudioTranscription", JSONObject())
        if (hints) setup.put("realtimeInputConfig", JSONObject().put("activityHandling", "NO_INTERRUPTION"))
        if (setupLevel == 0) {
            setup.put("systemInstruction", textContent(PromptEngine.buildLiveTranslateInstruction(cfg)))
        }
        return setup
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
            lastClientMsgAt = SystemClock.elapsedRealtime()

            // Start 55s inactivity keepalive to prevent 120s idle 1008 disconnect!
            mainHandler.removeCallbacks(inactivityKeepaliveRunnable)
            mainHandler.postDelayed(inactivityKeepaliveRunnable, KEEPALIVE_INTERVAL_MS)

            speechMsWithoutAnswer = 0
            onReady(isStreaming())

            val modeLabel = when {
                isStreaming() -> "live stream L$setupLevel"
                setupLevel == 0 -> "manual"
                else -> "auto-L$setupLevel"
            }
            onState("connected", "Live · ${currentModel()}")
            onLog("Connected ✓ (${currentModel()} · $modeLabel)")
            return
        }

        msg.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val handle = upd.optString("newHandle", "")
            if (handle.isNotBlank()) resumptionHandle = handle
        }

        if (msg.has("goAway")) {
            if (isStreaming()) {
                // There is still time: change the connection in the next pause, not in the middle of a sentence.
                if (!rolloverPending) {
                    rolloverPending = true
                    mainHandler.postDelayed(rolloverRunnable, ROLLOVER_WAIT_MS)
                }
            } else {
                rollOver()
            }
            return
        }

        val sc = msg.optJSONObject("serverContent") ?: return
        speechMsWithoutAnswer = 0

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

        // One message can hold several of these. Keep the order: generation first, then the turn.
        val generationDone = sc.optBoolean("generationComplete", false)
        val turnDone = sc.optBoolean("turnComplete", false)
        if (generationDone || turnDone) awaitingFirstAudio = false
        if (generationDone) onGenerationComplete()
        if (turnDone) onTurnComplete()
        if (!generationDone && !turnDone && sc.optBoolean("waitingForInput", false)) onWaitingForInput()
    }

    private fun rollOver() {
        if (!active.get()) return
        onLog("Server session rollover (GoAway) — resuming seamlessly...")
        mainHandler.removeCallbacks(rolloverRunnable)
        rolloverPending = false
        connectionIdGen.incrementAndGet()
        isSetupComplete = false
        val current = ws
        ws = null
        try { current?.close(1000, "goAway-resumption") } catch (_: Throwable) {}
        onConnectionLost()
        scheduleReconnect(200L, "Renewing session...")
    }

    /** Nobody speaks now. A waiting change of connection happens here, where it costs no words. */
    fun onStreamIdle() {
        if (rolloverPending) mainHandler.post(rolloverRunnable)
    }

    /** One 100 ms chunk for a streaming model. False = not possible now, keep it and try again. */
    fun sendLiveAudio(pcm16k: ByteArray, hasSpeech: Boolean): Boolean {
        val socket = ws ?: return false
        if (!isSetupComplete || !isStreaming() || socket.queueSize() > MAX_UNSENT_BYTES) return false
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", Base64.encodeToString(pcm16k, Base64.NO_WRAP))
            )
        )
        if (!socket.send(payload.toString())) return false
        val now = SystemClock.elapsedRealtime()
        lastClientMsgAt = now
        if (hasSpeech) {
            speechMsWithoutAnswer += 100
            if (speechMsWithoutAnswer >= NO_ANSWER_SPEECH_MS && now - lastNoAnswerAt > NO_ANSWER_RETRY_MS) {
                lastNoAnswerAt = now
                speechMsWithoutAnswer = 0
                forceReconnect("No answer to ${NO_ANSWER_SPEECH_MS / 1000}s of speech")
            }
        }
        return true
    }

    fun sendUtteranceSegment(pcm16kBytes: ByteArray): Boolean {
        val socket = ws ?: return false
        if (!isSetupComplete || pcm16kBytes.isEmpty()) return false

        val now = SystemClock.elapsedRealtime()
        lastSpeechSentAt = now
        lastClientMsgAt = now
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
        lastClientMsgAt = SystemClock.elapsedRealtime()
        return true
    }

    fun sendVideoFrameJpeg(base64Jpeg: String) {
        if (!isSetupComplete || isStreaming()) return // the translation models take audio only
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", base64Jpeg)
            )
        )
        if (ws?.send(payload.toString()) == true) {
            lastClientMsgAt = SystemClock.elapsedRealtime()
        }
    }

    fun disconnect() {
        active.set(false)
        connectionIdGen.incrementAndGet()
        isSetupComplete = false
        resumptionHandle = null
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(setupTimeoutRunnable)
        mainHandler.removeCallbacks(inactivityKeepaliveRunnable)
        mainHandler.removeCallbacks(rolloverRunnable)
        val current = ws
        ws = null
        try { current?.close(1000, "user-stop") } catch (_: Throwable) {}
        onConnectionLost()
        onState("idle", "Stopped")
    }
}
