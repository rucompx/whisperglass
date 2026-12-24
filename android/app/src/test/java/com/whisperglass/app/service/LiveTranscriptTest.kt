package com.whisperglass.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LiveTranscriptTest {

    private var id = 0L
    private val transcript = LiveTranscript { ++id }

    @Test
    fun theTranslationGetsTheNumberOfItsSentence() {
        assertEquals(1L, transcript.onHeard("Yarın saat", 1_000))
        assertEquals(1L, transcript.onHeard(" onda geliyoruz.", 1_600))
        assertEquals(1L, transcript.onWhisper("We are coming", 3_000))
        assertEquals(1L, transcript.onWhisper(" at ten tomorrow.", 3_400))
    }

    @Test
    fun aPauseStartsANewLine() {
        transcript.onHeard("Merhaba.", 1_000)
        transcript.onWhisper("Hello.", 2_500)
        assertEquals(2L, transcript.onHeard("Nasılsın?", 4_000))
        assertEquals(2L, transcript.onWhisper("How are you?", 6_000))
    }

    /** The next person already talks while the last whisper is still coming in. */
    @Test
    fun aLateTranslationStaysOnItsOwnLine() {
        transcript.onHeard("İlk cümle.", 1_000)
        transcript.onWhisper("The first", 2_800)
        assertEquals(2L, transcript.onHeard("İkinci cümle.", 3_000))
        assertEquals(1L, transcript.onWhisper(" sentence.", 3_200))
        assertEquals(2L, transcript.onWhisper("The second sentence.", 5_000))
    }

    @Test
    fun nonStopSpeechIsSplitAtAFullSentence() {
        val first = transcript.onHeard("a".repeat(200), 1_000)
        assertEquals(first, transcript.onHeard(" bitti.", 1_200))
        assertNotEquals(first, transcript.onHeard(" Yeni", 1_400))
    }
}
