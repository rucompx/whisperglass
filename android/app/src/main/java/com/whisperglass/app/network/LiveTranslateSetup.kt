package com.whisperglass.app.network

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** Where the Gemini Live API is. The device tests replace [host] with a server on the test phone. */
object GeminiEndpoint {
    const val DEFAULT_HOST = "wss://generativelanguage.googleapis.com"

    @Volatile
    internal var host = DEFAULT_HOST

    fun liveUrl(apiVersion: String, apiKey: String): String =
        "$host/ws/google.ai.generativelanguage.$apiVersion.GenerativeService.BidiGenerateContent" +
            "?key=${URLEncoder.encode(apiKey.trim(), "UTF-8")}"
}

/**
 * Setup message for continuous speech translation. No temperature here: low values make these models send
 * silent audio. No session resumption or context window either, the server does that itself.
 */
object LiveTranslateSetup {
    /**
     * Best first. gemini-4-live-translate starts sooner, but in Turkish it often loses the first word after a
     * pause (reported on the Google AI forum in December 2026 and confirmed by Google: 19 of 78 sentences,
     * against 0 of 26 with 3.5).
     */
    val MODELS = listOf(
        "gemini-3.5-live-translate-preview",
        "gemini-4-live-translate"
    )

    /**
     * @param target language of the spoken translation. Speech that is already in it stays silent.
     * @param voice null = the default voice of the server
     * @param sourceHint language of the transcript, or null when the server does not accept the newer fields
     */
    fun build(model: String, target: String, voice: String?, sourceHint: String?, instruction: String?): JSONObject {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "translationConfig",
                JSONObject().put("targetLanguageCode", target).put("echoTargetLanguage", false)
            )
        if (voice != null) {
            generationConfig.put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice.ifBlank { "Kore" }))
                )
            )
        }
        val transcription = JSONObject()
        if (sourceHint != null) transcription.put("languageCodes", JSONArray().put(sourceHint))
        val setup = JSONObject()
            .put("model", if (model.startsWith("models/")) model else "models/$model")
            .put("generationConfig", generationConfig)
            .put("inputAudioTranscription", transcription)
            .put("outputAudioTranscription", JSONObject())
        if (sourceHint != null) {
            setup.put("realtimeInputConfig", JSONObject().put("activityHandling", "NO_INTERRUPTION"))
        }
        if (instruction != null) {
            setup.put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instruction)))
            )
        }
        return setup
    }
}
