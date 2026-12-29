package com.whisperglass.app.network

import com.whisperglass.app.network.ReplyDrain.Result
import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyDrainTest {
    @Test
    fun `waits while the wearer speaks, even when Turkish already arrives`() {
        val d = ReplyDrain()
        d.onAudio(1_000L)
        assertEquals(Result.WAIT, d.poll(60_000L))
    }

    @Test
    fun `is done after a quiet time`() {
        val d = ReplyDrain()
        d.onFinished(5_000L)
        d.onAudio(6_000L)
        assertEquals(Result.WAIT, d.poll(6_000L + ReplyDrain.QUIET_MS - 1))
        assertEquals(Result.DONE, d.poll(6_000L + ReplyDrain.QUIET_MS))
    }

    @Test
    fun `Turkish that came before the end does not end the reply at once`() {
        val d = ReplyDrain()
        d.onAudio(1_000L)
        d.onFinished(5_000L)
        // The last sentence is still being translated.
        assertEquals(Result.WAIT, d.poll(5_000L + ReplyDrain.LATE_MS - 1))
        assertEquals(Result.DONE, d.poll(5_000L + ReplyDrain.LATE_MS))
    }

    @Test
    fun `speech that waited for the connection gets more time`() {
        val d = ReplyDrain()
        d.onFinished(20_000L, waitedMs = 6_000L)
        assertEquals(Result.WAIT, d.poll(20_000L + ReplyDrain.NO_ANSWER_MS + 5_999L))
        assertEquals(Result.NO_ANSWER, d.poll(20_000L + ReplyDrain.NO_ANSWER_MS + 6_000L))
    }

    @Test
    fun `gives up when no Turkish comes`() {
        val d = ReplyDrain()
        d.onFinished(1_000L)
        assertEquals(Result.WAIT, d.poll(1_000L + ReplyDrain.NO_ANSWER_MS - 1))
        assertEquals(Result.NO_ANSWER, d.poll(1_000L + ReplyDrain.NO_ANSWER_MS))
    }

    @Test
    fun `never runs forever`() {
        val d = ReplyDrain()
        d.onFinished(0L + 1)
        d.onAudio(ReplyDrain.LIMIT_MS)
        assertEquals(Result.DONE, d.poll(ReplyDrain.LIMIT_MS + 1))
    }
}
