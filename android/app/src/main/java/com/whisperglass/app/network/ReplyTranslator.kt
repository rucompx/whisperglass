package com.whisperglass.app.network

import android.os.SystemClock
import android.util.Base64
import com.whisperglass.app.audio.SilenceTrimmer
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.usage.UsageMeter
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One spoken reply of the wearer: English in, Turkish out. It has its own connection, so the translation of
 * the other people keeps its session. Speech that comes before the connection is ready waits here.
 */
class ReplyTranslator(
    private val config: WhisperConfig,
    private val onHeard: (String) -> Unit,
    private val onTurkish: (String) -> Unit,
    /** Audible 24 kHz PCM16. */
    private val onAudio: (ByteArray) -> Unit,
    /** Called once. Null = everything was translated, otherwise the reason. */
    private val onEnd: (error: String?) -> Unit
) {
    private class Attempt(val model: String, val full: Boolean)

    private companion object {
        const val CHUNK_BYTES = 3200 // 100 ms
        const val MAX_WAITING_BYTES = 32_000 * 30
        const val SETUP_TIMEOUT_MS = 8_500L
        val ATTEMPTS = listOf(
            Attempt(LiveTranslateSetup.MODELS[0], full = true),
            Attempt(LiveTranslateSetup.MODELS[0], full = false),
            Attempt(LiveTranslateSetup.MODELS[1], full = true)
        )
    }

    private val lock = Any()
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "WhisperReply") }
    private val drain = ReplyDrain()
    private val trimmer = SilenceTrimmer(24_000)
    private val waiting = ByteArrayOutputStream()
    private var socket: WebSocket? = null
    private var ready = false
    private var ended = false
    private var finishing = false
    private var attempt = 0
    private var attemptStartedAt = 0L
    private var sentAtOnceMs = 0L // speech that waited for the connection

    fun start() {
        // The ticker first: without a network all attempts can fail at once, and that stops the ticker.
        synchronized(lock) {
            ticker.scheduleWithFixedDelay({ tick() }, 100L, 100L, TimeUnit.MILLISECONDS)
            open()
        }
    }

    /** 16 kHz PCM16 of the wearer. */
    fun send(pcm: ByteArray) = synchronized(lock) {
        if (ended || finishing) return@synchronized
        if (waiting.size() < MAX_WAITING_BYTES) waiting.write(pcm)
        flushWaiting(all = false)
    }

    /** The wearer has finished speaking. The rest of the translation still comes. */
    fun finish() = synchronized(lock) { finishing = true }

    fun cancel() = close()

    private fun now() = SystemClock.elapsedRealtime()

    private fun open() {
        val a = ATTEMPTS[attempt]
        ready = false
        attemptStartedAt = now()
        val request = Request.Builder().url(GeminiEndpoint.liveUrl(config.apiVersion, config.apiKey)).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setup = LiveTranslateSetup.build(
                    model = a.model,
                    target = "tr",
                    voice = if (a.full) config.voiceName else null,
                    sourceHint = if (a.full) "en-US" else null,
                    instruction = null
                )
                webSocket.send(JSONObject().put("setup", setup).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) = onServer(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onServer(webSocket, bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                onLost(webSocket, reason.ifBlank { "closed ($code)" })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                onLost(webSocket, response?.let { "HTTP ${it.code}" } ?: "no connection")
        })
    }

    private fun onLost(from: WebSocket, reason: String) {
        val error = synchronized(lock) {
            if (ended || socket !== from) return
            socket = null
            // After the setup the speech is already gone, so a new connection cannot save this reply.
            if (!ready && attempt < ATTEMPTS.lastIndex) {
                attempt++
                open()
                return
            }
            reason
        }
        end(error)
    }

    private fun onServer(from: WebSocket, raw: String) {
        val msg = try { JSONObject(raw) } catch (_: Throwable) { return }
        synchronized(lock) {
            if (ended || socket !== from) return
            if (msg.has("setupComplete")) {
                ready = true
                sentAtOnceMs = waiting.size() / 32L
                flushWaiting(all = false)
                return
            }
        }
        val sc = msg.optJSONObject("serverContent") ?: return
        sc.optJSONObject("inputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let(onHeard)
        sc.optJSONObject("outputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let(onTurkish)
        val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val data = parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data", "").orEmpty()
            if (data.isEmpty()) continue
            val pcm = try { Base64.decode(data, Base64.DEFAULT) } catch (_: Throwable) { continue }
            UsageMeter.addReceived(pcm.size / 48L)
            val audible = trimmer.filter(pcm)
            if (audible.isEmpty()) continue
            synchronized(lock) { drain.onAudio(now()) }
            onAudio(audible)
        }
    }

    private fun tick() {
        var error: String? = null
        val over = synchronized(lock) {
            if (ended) return
            if (!ready) {
                if (now() - attemptStartedAt < SETUP_TIMEOUT_MS) return
                val stale = socket
                socket = null
                stale?.cancel()
                if (attempt < ATTEMPTS.lastIndex) {
                    attempt++
                    open()
                    return
                }
                error = "no connection"
                true
            } else {
                if (finishing) {
                    if (!drain.isFinished) {
                        flushWaiting(all = true)
                        drain.onFinished(now(), waitedMs = sentAtOnceMs)
                    }
                    // The model needs to hear the pause to finish its last sentence.
                    sendAudio(ByteArray(CHUNK_BYTES))
                }
                when (drain.poll(now())) {
                    ReplyDrain.Result.WAIT -> false
                    ReplyDrain.Result.DONE -> true
                    ReplyDrain.Result.NO_ANSWER -> true.also { error = "nothing to translate" }
                }
            }
        }
        if (over) end(error)
    }

    private fun flushWaiting(all: Boolean) {
        if (!ready || waiting.size() == 0) return
        val pcm = waiting.toByteArray()
        waiting.reset()
        var at = 0
        while (pcm.size - at >= CHUNK_BYTES) {
            sendAudio(pcm.copyOfRange(at, at + CHUNK_BYTES))
            at += CHUNK_BYTES
        }
        if (at == pcm.size) return
        if (all) sendAudio(pcm.copyOfRange(at, pcm.size)) else waiting.write(pcm, at, pcm.size - at)
    }

    private fun sendAudio(pcm: ByteArray) {
        val audio = JSONObject()
            .put("mimeType", "audio/pcm;rate=16000")
            .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
        socket?.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
        UsageMeter.addSent(pcm.size / 32L)
    }

    private fun end(error: String?) {
        if (close()) onEnd(error)
    }

    /** False when it was closed before. */
    private fun close(): Boolean {
        val open = synchronized(lock) {
            if (ended) return false
            ended = true
            socket.also { socket = null }
        }
        try { open?.close(1000, "reply done") } catch (_: Throwable) {}
        ticker.shutdown()
        http.dispatcher.executorService.shutdown()
        return true
    }
}
