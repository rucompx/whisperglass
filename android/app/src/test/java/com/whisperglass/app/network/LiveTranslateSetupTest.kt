package com.whisperglass.app.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTranslateSetupTest {
    @Test
    fun `full setup`() {
        val s = LiveTranslateSetup.build("gemini-x", "tr", "Kore", "en-US", "hello")
        assertEquals("models/gemini-x", s.getString("model"))
        val g = s.getJSONObject("generationConfig")
        assertEquals("tr", g.getJSONObject("translationConfig").getString("targetLanguageCode"))
        assertFalse(g.getJSONObject("translationConfig").getBoolean("echoTargetLanguage"))
        assertEquals("en-US", s.getJSONObject("inputAudioTranscription").getJSONArray("languageCodes").getString(0))
        assertEquals("NO_INTERRUPTION", s.getJSONObject("realtimeInputConfig").getString("activityHandling"))
        assertTrue(s.has("systemInstruction"))
        assertFalse(g.has("temperature")) // it makes the translation models silent
    }

    @Test
    fun `bare setup has no optional field`() {
        val s = LiveTranslateSetup.build("models/gemini-x", "en", null, null, null)
        assertEquals("models/gemini-x", s.getString("model"))
        assertFalse(s.getJSONObject("generationConfig").has("speechConfig"))
        assertEquals(0, s.getJSONObject("inputAudioTranscription").length())
        assertFalse(s.has("realtimeInputConfig"))
        assertFalse(s.has("systemInstruction"))
    }

    @Test
    fun `address of the server`() {
        assertEquals(
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=a%2Bb",
            GeminiEndpoint.liveUrl("v1beta", " a+b ")
        )
    }
}
