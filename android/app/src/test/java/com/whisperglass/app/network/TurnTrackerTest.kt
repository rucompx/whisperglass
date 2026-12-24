package com.whisperglass.app.network

import com.whisperglass.app.network.TurnTracker.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TurnTrackerTest {

    private var now = 1_000L
    private val tracker = TurnTracker { now }

    @Test
    fun nextClipMayGoOutWhenGenerationIsComplete() {
        tracker.begin(releaseOnGenerationComplete = true)
        tracker.onServerContent(isOutput = true)
        assertNull(tracker.poll())
        tracker.onGenerationComplete()
        assertEquals(Outcome.DONE, tracker.poll())
    }

    /** turnComplete arrives late (the server waits for playback). It must not end the clip after it. */
    @Test
    fun lateTurnCompleteDoesNotEndTheNextClip() {
        tracker.begin(true)
        tracker.onServerContent(true)
        tracker.onGenerationComplete()

        tracker.begin(true)
        tracker.onTurnComplete() // belongs to the first clip
        assertNull(tracker.poll())
        tracker.onServerContent(true)
        tracker.onGenerationComplete()
        assertEquals(Outcome.DONE, tracker.poll())
    }

    @Test
    fun withoutOverlapOnlyTurnCompleteEndsTheClip() {
        tracker.begin(releaseOnGenerationComplete = false)
        tracker.onServerContent(true)
        tracker.onGenerationComplete()
        assertNull(tracker.poll())
        tracker.onTurnComplete()
        assertEquals(Outcome.DONE, tracker.poll())
    }

    @Test
    fun silentModelDoesNotBlockTheConversation() {
        tracker.begin(true)
        now += 1_000
        tracker.onServerContent(isOutput = false) // only the Turkish transcript
        now += TurnTracker.NO_ANSWER_MS - 1
        assertNull(tracker.poll())
        now += 1
        assertEquals(Outcome.SILENT, tracker.poll())
    }

    @Test
    fun waitingForInputOfThePreviousClipIsIgnored() {
        tracker.begin(true)
        tracker.onWaitingForInput()
        assertNull(tracker.poll())
        now += 1_500
        tracker.onWaitingForInput()
        assertEquals(Outcome.SILENT, tracker.poll())
    }

    @Test
    fun longAnswerIsNotCutWhileItKeepsComing() {
        tracker.begin(true)
        repeat(5) {
            now += TurnTracker.STALL_MS - 500
            tracker.onServerContent(true)
            assertNull(tracker.poll())
        }
        now += TurnTracker.STALL_MS
        assertEquals(Outcome.STALLED, tracker.poll())
    }

    @Test
    fun lostConnectionIsReported() {
        tracker.begin(true)
        tracker.onConnectionLost()
        assertEquals(Outcome.LOST, tracker.poll())
    }
}
