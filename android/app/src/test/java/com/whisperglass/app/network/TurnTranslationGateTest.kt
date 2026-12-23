package com.whisperglass.app.network

import com.whisperglass.app.config.WhisperMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnTranslationGateTest {

    private val played = ArrayList<String>()
    private val rejections = ArrayList<String>()
    private var flushes = 0

    private val gate = TurnTranslationGate(
        onApprovedAudio = { played.add(it) },
        onFlushAudio = { flushes++ },
        onRejectedLog = { rejections.add(it) }
    )

    @Test
    fun turkishSentenceStartingWithHerIsNotRejectedOnPartialTranscript() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onInputTranscript("Her")
        assertFalse("\"Her\" alone must not be treated as English", gate.isTurnRejected())

        gate.onAudioChunk("chunk-1")
        gate.onInputTranscript(" şey yolunda mı?")
        assertTrue(gate.onOutputTranscript("Question for you: Is everything okay?"))
        gate.onAudioChunk("chunk-2")
        gate.onTurnComplete()

        assertEquals(listOf("chunk-1", "chunk-2"), played)
        assertTrue(rejections.isEmpty())
    }

    @Test
    fun turkishSentenceWithoutTurkishLettersStartingWithOnIsApproved() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onInputTranscript("On")
        gate.onInputTranscript(" dakika sonra geliyorum")
        assertTrue(gate.onOutputTranscript("I'll be there in ten minutes."))
        gate.onAudioChunk("chunk-1")
        gate.onTurnComplete()

        assertEquals(listOf("chunk-1"), played)
        assertFalse(gate.isTurnRejected())
    }

    @Test
    fun ambiguousWordsAloneAreApprovedAtTheForcedDecision() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onInputTranscript("Can")
        gate.onAudioChunk("chunk-1")
        gate.onTurnComplete()

        assertEquals(listOf("chunk-1"), played)
        assertFalse(gate.isTurnRejected())
    }

    @Test
    fun capitalDottedIStaysOneToken() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onInputTranscript("İyi akşamlar")
        assertTrue(gate.onOutputTranscript("Good evening."))
        gate.onAudioChunk("chunk-1")
        gate.onTurnComplete()

        assertEquals(listOf("chunk-1"), played)
    }

    @Test
    fun clearEnglishSentenceIsRejectedMidStream() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onAudioChunk("chunk-1")
        gate.onInputTranscript("What time is it?")

        assertTrue(gate.isTurnRejected())
        assertFalse(gate.onOutputTranscript("What time is it?"))
        gate.onAudioChunk("chunk-2")
        gate.onTurnComplete()

        assertTrue(played.isEmpty())
        assertEquals(1, rejections.size)
    }

    @Test
    fun singleEnglishWordWaitsThenIsRejectedAtTheForcedDecision() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onInputTranscript("Hello.")
        assertFalse("one English word is not enough mid-stream", gate.isTurnRejected())

        gate.onAudioChunk("chunk-1")
        gate.onTurnComplete()

        assertTrue(gate.isTurnRejected())
        assertTrue(played.isEmpty())
    }

    @Test
    fun englishAfterApprovalFlushesPlayback() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onInputTranscript("Tamam")
        assertTrue(gate.onOutputTranscript("Okay."))
        gate.onAudioChunk("chunk-1")
        assertEquals(listOf("chunk-1"), played)

        gate.onInputTranscript(" what are you doing today my friend")

        assertTrue(gate.isTurnRejected())
        assertEquals(1, flushes)
    }

    @Test
    fun skipSentinelIsRejected() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onAudioChunk("chunk-1")
        assertFalse(gate.onOutputTranscript("SKIP"))
        gate.onTurnComplete()

        assertTrue(played.isEmpty())
        assertTrue(gate.isTurnRejected())
    }

    @Test
    fun englishEchoIsRejected() {
        gate.beginTurn(WhisperMode.TR_TO_EN)
        gate.onInputTranscript("Stop it now")
        gate.onAudioChunk("chunk-1")
        assertFalse(gate.onOutputTranscript("Stop it now"))

        assertTrue(played.isEmpty())
        assertTrue(gate.isTurnRejected())
    }
}
