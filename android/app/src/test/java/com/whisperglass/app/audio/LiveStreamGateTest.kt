package com.whisperglass.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LiveStreamGateTest {

    private val sent = ArrayList<ByteArray>()
    private var online = true
    private var idle = 0
    private var starts = 0
    private val gate = LiveStreamGate(
        send = { pcm, _ -> if (online) sent.add(pcm) else false },
        onSpeechStart = { starts++ },
        onIdle = { idle++ }
    )

    private fun feed(frames: Int, level: Float, speech: Boolean, wearer: Boolean = false) =
        repeat(frames) { gate.onFrame(FloatArray(512) { i -> if (i % 2 == 0) level else -level }, speech, wearer) }

    private fun peak(from: Int = 0): Int = sent.drop(from).maxOf { pcm ->
        (pcm.indices step 2).maxOf { abs((pcm[it].toInt() and 0xFF) or (pcm[it + 1].toInt() shl 8)) }
    }

    @Test
    fun silenceSendsNothing() {
        feed(500, 0.001f, speech = false)
        assertTrue(sent.isEmpty())
    }

    /** Speech goes out while it is spoken, with the second before it: no first word is lost. */
    @Test
    fun speechGoesOutAtOnceWithTheSecondBeforeIt() {
        feed(100, 0.001f, speech = false)
        feed(4, 0.1f, speech = true) // 128 ms
        val ms = sent.size * 100
        assertTrue("$ms ms sent", ms in 1000..1200)
        assertEquals(1, starts)
    }

    @Test
    fun aPauseInsideASentenceDoesNotStopTheStream() {
        feed(30, 0.1f, speech = true)
        feed(90, 0.001f, speech = false) // 2.9 s
        feed(30, 0.1f, speech = true)
        assertEquals(150 * 32 / 100, sent.size)
        assertEquals(0, idle)
    }

    @Test
    fun theStreamStopsAfterALongSilence() {
        feed(30, 0.1f, speech = true)
        feed(1000, 0.001f, speech = false)
        assertEquals(1, idle)
        assertTrue(sent.size * 100 in 8_500..9_200)
    }

    @Test
    fun speechDuringAReconnectIsSentLater() {
        online = false
        feed(60, 0.1f, speech = true) // 1.9 s
        assertTrue(sent.isEmpty())
        online = true
        feed(4, 0.1f, speech = true)
        assertEquals(64 * 32 / 100, sent.size)
    }

    @Test
    fun aDistantVoiceGetsLouderAndANearVoiceStays() {
        feed(200, 0.01f, speech = true) // -40 dBFS
        assertTrue("peak ${peak(40)}", peak(40) in 1800..2700) // about -23 dBFS
        sent.clear()
        gate.reset()
        val near = LiveStreamGate(send = { pcm, _ -> sent.add(pcm) })
        repeat(200) { near.onFrame(FloatArray(512) { i -> if (i % 2 == 0) 0.3f else -0.3f }, true, false) }
        assertTrue("peak ${peak()}", peak() in 9_700..9_900)
    }

    @Test
    fun theWearerIsReplacedBySilence() {
        feed(32, 0.1f, speech = true)
        val before = sent.size
        feed(60, 0.1f, speech = true, wearer = true)
        assertEquals(0, peak(before + 1))
    }

    @Test
    fun aWhisperOfTheOwnVoiceIsKnown() {
        feed(200, 0.001f, speech = false)
        feed(32, 0.1f, speech = true)
        assertFalse(gate.isOwnVoiceEcho())
        feed(40, 0.1f, speech = true, wearer = true)
        assertTrue(gate.isOwnVoiceEcho())
        feed(80, 0.001f, speech = false)
        assertFalse(gate.isOwnVoiceEcho())
    }

    /** The wearer answers while the translation of the other person is still on its way. */
    @Test
    fun theWhisperOfAnotherPersonIsNeverMutedByAnAnswer() {
        feed(60, 0.1f, speech = true)
        feed(25, 0.001f, speech = false)
        feed(32, 0.1f, speech = true)
        feed(40, 0.1f, speech = true, wearer = true)
        assertFalse(gate.isOwnVoiceEcho())
    }
}
