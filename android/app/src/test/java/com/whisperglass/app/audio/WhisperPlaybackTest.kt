package com.whisperglass.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhisperPlaybackTest {

    private fun tone(ms: Int) = ByteArray(ms * 48) { i -> if (i % 2 == 1) 20 else 0 }
    private fun silence(ms: Int) = ByteArray(ms * 48)

    /** Endless silent audio from the server must not keep the glasses awake (LED). */
    @Test
    fun endlessSilenceIsDropped() {
        val trimmer = SilenceTrimmer(24000)
        assertEquals(0, trimmer.filter(silence(500)).size)
        trimmer.filter(tone(200))
        val kept = (1..50).sumOf { trimmer.filter(silence(100)).size } / 48
        assertTrue("$kept ms kept", kept in 200..260)
    }

    @Test
    fun speechAndShortPausesStay() {
        val trimmer = SilenceTrimmer(24000)
        val speech = tone(100) + silence(200) + tone(100)
        assertArrayEquals(speech, trimmer.filter(speech))
    }

    @Test
    fun waitingWhispersPlayFaster() {
        assertEquals(1.0f, catchUpSpeed(0), 0f)
        assertTrue(catchUpSpeed(3_000) > catchUpSpeed(1_500))
        assertTrue(catchUpSpeed(60_000) <= 1.5f)
    }
}
