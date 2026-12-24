package com.whisperglass.app.replay

import com.whisperglass.app.audio.QueuedUtterance
import com.whisperglass.app.audio.SpeechSegmentPipeline
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The order of speech, and which pieces become one sentence. */
class SpeechQueueTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var harness: ReplayHarness
    private lateinit var pipeline: SpeechSegmentPipeline
    private var seq = 0L

    /** The harness clock stands still here, just after the last words of the test. */
    private val now = 1_000_000L

    @Before
    fun setUp() {
        harness = ReplayHarness(tmp.newFolder("queue"))
        pipeline = harness.pipeline
        pipeline.start()
    }

    @After
    fun tearDown() = harness.close()

    /** A piece of speech from [startMs] to [endMs], both relative to now. */
    private fun say(speaker: Int, startMs: Long, endMs: Long, db: Int = -25) {
        val ms = (endMs - startMs).toInt()
        pipeline.enqueue(
            QueuedUtterance(
                seqId = ++seq, isNear = db >= -30, pcm16kBytes = ByteArray(ms * 32), originalDb = db,
                durationMs = ms, speakerSimPct = 0, speakerId = speaker,
                speechStartMs = now + startMs, speechEndMs = now + endMs, trailingSilenceMs = 0, overlapMs = 0
            )
        )
    }

    private fun drain(): List<QueuedUtterance> = generateSequence { pipeline.pollNextUtterance(0L) }.toList()

    /** Up to v2.5.0 loud speech (NEAR) went ahead of quiet speech (FAR), so a conversation was shuffled. */
    @Test
    fun quietSpeechKeepsItsPlaceBeforeLoudSpeech() {
        say(1, -20_000, -18_000, db = -45)
        say(2, -17_000, -15_000, db = -20)
        say(1, -14_000, -12_000, db = -45)
        say(3, -11_000, -9_000, db = -20)
        assertEquals(listOf(1L, 2L, 3L, 4L), drain().map { it.seqId })
    }

    @Test
    fun brokenSentenceOfOnePersonBecomesOneClip() {
        say(1, -9_000, -7_500)
        say(1, -6_300, -5_000)
        val clips = drain()
        assertEquals(1, clips.size)
        assertEquals(2_800, clips[0].durationMs)
    }

    @Test
    fun twoPeopleAreNeverJoined() {
        say(1, -9_000, -7_500)
        say(2, -7_200, -5_500)
        say(1, -5_300, -4_000)
        assertEquals(listOf(1, 2, 1), drain().map { it.speakerId })
    }

    @Test
    fun aLongPauseStartsANewSentence() {
        say(1, -12_000, -10_000)
        say(1, -7_000, -5_000)
        assertEquals(2, drain().size)
    }

    @Test
    fun aPieceWaitsWhileItsSpeakerMayGoOn() {
        say(1, -2_300, -300)
        assertNull(pipeline.pollNextUtterance(0L))
        say(2, -250, -50) // another person talks now, so the first sentence is over
        assertEquals(1, pipeline.pollNextUtterance(0L)?.speakerId)
    }
}
