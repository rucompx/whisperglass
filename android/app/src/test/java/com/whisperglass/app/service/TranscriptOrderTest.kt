package com.whisperglass.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptOrderTest {

    private var list = emptyList<TranscriptEntry>()

    private fun heard(turn: Long, text: String) {
        list = WhisperStateBus.withTurnText(list, turn, false, "SPEAKER 1", text, "10:00")
    }

    private fun whisper(turn: Long, text: String) {
        list = WhisperStateBus.withTurnText(list, turn, true, "WHISPER", text, "10:00")
    }

    private fun lines() = list.map { (if (it.isWhisper) "EN " else "TR ") + it.text }

    @Test
    fun alternatingPiecesStayInOneLineEach() {
        heard(1, "Yarın"); whisper(1, "The meet"); heard(1, " toplantı var"); whisper(1, "ing is tomorrow")
        assertEquals(listOf("TR Yarın toplantı var", "EN The meeting is tomorrow"), lines())
    }

    @Test
    fun lateTurkishTextGoesAboveItsTranslation() {
        whisper(1, "Hello"); heard(1, "Merhaba")
        assertEquals(listOf("TR Merhaba", "EN Hello"), lines())
    }

    @Test
    fun lateTextOfAnOlderTurnDoesNotGoToTheEnd() {
        heard(1, "Bir"); whisper(1, "One"); heard(2, "İki"); heard(1, " tane"); whisper(2, "Two")
        assertEquals(listOf("TR Bir tane", "EN One", "TR İki", "EN Two"), lines())
        whisper(4, "Four"); heard(3, "Üç")
        assertEquals("TR Üç", lines()[4])
    }
}
