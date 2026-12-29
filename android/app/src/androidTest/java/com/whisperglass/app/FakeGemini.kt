package com.whisperglass.app

import android.util.Base64
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.sin

/** Speaks the part of the Gemini Live protocol that the app uses. It does not understand any speech. */
class FakeGemini {
    companion object {
        const val TURKISH = "Yarın saat üçte doktora gideceğim."
        const val ENGLISH = "I am going to the doctor at three tomorrow."
        const val SOUND_MS = 5_000 // a slow emulator must have time to see the screen while the sound plays
        const val REPLY_ENGLISH = "See you tomorrow."
        const val REPLY_TURKISH = "Yarın görüşürüz."
    }

    /** True: every new connection is refused, as with a dead network. */
    @Volatile var offline = false
    val setups = CopyOnWriteArrayList<JSONObject>()
    val audioChunks = ConcurrentHashMap<String, Int>()
    private val open = CopyOnWriteArrayList<WebSocket>()
    private val server = MockWebServer()

    fun start(): String {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (offline) MockResponse().setResponseCode(503) else MockResponse().withWebSocketUpgrade(Session())
        }
        server.start()
        return "ws://127.0.0.1:${server.port}"
    }

    fun dropAll() {
        offline = true
        open.forEach { it.close(1001, "gone") } // cancel() does not work on the server side
        open.clear()
    }

    /** Somebody speaks Turkish and the model translates it. */
    fun sayToWearer() = open.forEach { ws ->
        ws.send(content(JSONObject().put("inputTranscription", JSONObject().put("text", TURKISH))))
        ws.send(content(JSONObject().put("outputTranscription", JSONObject().put("text", ENGLISH))))
        ws.send(tone(ms = SOUND_MS))
    }

    fun stop() {
        try { server.shutdown() } catch (_: Throwable) {}
    }

    private inner class Session : WebSocketListener() {
        private var target = "?"
        private var answered = false

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = JSONObject(text)
            msg.optJSONObject("setup")?.let { setup ->
                setups.add(setup)
                target = setup.getJSONObject("generationConfig").getJSONObject("translationConfig")
                    .getString("targetLanguageCode")
                if (target == "en") open.add(webSocket)
                webSocket.send("{\"setupComplete\":{}}")
                return
            }
            val chunks = audioChunks.merge(target, 1, Int::plus) ?: 0
            if (target == "tr" && chunks >= 10 && !answered) {
                answered = true
                webSocket.send(content(JSONObject().put("inputTranscription", JSONObject().put("text", REPLY_ENGLISH))))
                webSocket.send(content(JSONObject().put("outputTranscription", JSONObject().put("text", REPLY_TURKISH))))
                webSocket.send(tone(ms = SOUND_MS))
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            open.remove(webSocket)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            open.remove(webSocket)
            webSocket.close(1000, null)
        }
    }

    private fun content(body: JSONObject) = JSONObject().put("serverContent", body).toString()

    private fun tone(ms: Int): String {
        val samples = 24 * ms
        val pcm = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) pcm.putShort((sin(2 * PI * 440 * i / 24_000) * 6_000).toInt().toShort())
        val inline = JSONObject()
            .put("mimeType", "audio/pcm;rate=24000")
            .put("data", Base64.encodeToString(pcm.array(), Base64.NO_WRAP))
        val parts = JSONArray().put(JSONObject().put("inlineData", inline))
        return content(JSONObject().put("modelTurn", JSONObject().put("parts", parts)))
    }
}
