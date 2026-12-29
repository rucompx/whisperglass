package com.whisperglass.app.audio

import android.media.AudioDeviceInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun onlyThePhoneItselfCountsAsSpeaker() {
        val speaker = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        val glasses = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        assertTrue(playsOnPhoneSpeaker(speaker, listOf(speaker, glasses)))
        assertFalse(playsOnPhoneSpeaker(glasses, listOf(speaker, glasses)))
        // Android has not chosen an output yet.
        assertTrue(playsOnPhoneSpeaker(null, listOf(speaker)))
        assertFalse(playsOnPhoneSpeaker(null, listOf(speaker, glasses)))
    }

    /**
     * One sentence, then silence. Whatever the microphone hears is translated again after 1.5 s.
     * On the phone speaker this must end after the first whisper, and earphones must never mute anything.
     */
    @Test
    fun theWhisperOfThePhoneSpeakerIsNotTranslatedAgain() {
        fun whispers(guard: Boolean): Int {
            val startDelay = 300L // audio track and speaker
            var count = 1
            var from = 0L
            while (count < 20) {
                val endsAt = from + 1_200L
                val heard = (from..endsAt + 600L step 32).any { t ->
                    t in from + startDelay..endsAt + startDelay + 200L && !micHearsWhisper(guard, endsAt, t)
                }
                if (!heard) return count
                count++
                from = endsAt + 1_500L
            }
            return count
        }
        assertEquals(1, whispers(guard = true))
        assertEquals(20, whispers(guard = false))
        assertFalse(micHearsWhisper(true, 0L, 100L)) // nothing has played yet
        assertFalse(micHearsWhisper(true, 1_000L, 1_000L + SPEAKER_ECHO_MS))
    }

    @Test
    fun waitingWhispersPlayFaster() {
        assertEquals(1.0f, catchUpSpeed(0), 0f)
        assertTrue(catchUpSpeed(3_000) > catchUpSpeed(1_500))
        assertTrue(catchUpSpeed(60_000) <= 1.5f)
    }
}
