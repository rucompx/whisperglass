package com.whisperglass.app.history

import com.whisperglass.app.service.TranscriptEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

class HistoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val day = LocalDate.of(2026, 12, 29)

    private fun heard(id: Long, text: String) = TranscriptEntry(isWhisper = false, label = "SPEAKER 1", text = text, timestamp = "10:00:0$id", turnId = id)
    private fun whisper(id: Long, text: String) = TranscriptEntry(isWhisper = true, label = "WHISPER", text = text, timestamp = "10:00:0$id", turnId = id)

    @Test
    fun `each sentence is taken once, the newest ones wait`() {
        val r = HistoryRecorder()
        val all = (1L..5L).flatMap { listOf(heard(it, "tr$it"), whisper(it, "en$it")) }
        assertEquals(listOf("tr1", "tr2"), r.take(all).map { it.heard })
        assertEquals(emptyList<HistoryLine>(), r.take(all))
        assertEquals(listOf("en3", "en4", "en5"), r.take(all, sessionEnds = true).map { it.translated })
    }

    @Test
    fun `test lines without a number are ignored`() {
        val r = HistoryRecorder()
        assertEquals(emptyList<HistoryLine>(), r.take(listOf(whisper(0L, "demo")), sessionEnds = true))
        assertNull(r.latest(listOf(whisper(0L, "demo"))))
    }

    @Test
    fun `latest is the newest translated sentence`() {
        val l = HistoryRecorder().latest(listOf(heard(1, "a"), whisper(1, "b"), heard(2, "c")))
        assertEquals(HistoryLine("10:00:01", "SPEAKER 1", "a", "b"), l)
    }

    @Test
    fun `write, read, reports and delete`() {
        val s = HistoryStore(tmp.root)
        val line = HistoryLine("10:00:00", "SPEAKER 1", "Şu \"çay\"\nkaç lira?", "How much is this tea?")
        s.add(day, listOf(line))
        s.add(day, listOf(line))
        s.reportWrong(day, line)
        assertEquals(listOf("2026-12-29"), s.days())
        assertEquals(listOf(line, line), s.read("2026-12-29"))
        assertEquals("2026-12-29 10:00:00", s.reports().single().time)
        s.deleteAll()
        assertEquals(emptyList<String>(), s.days())
        assertEquals(emptyList<HistoryLine>(), s.reports())
    }

    @Test
    fun `old days go away and a broken line is skipped`() {
        val s = HistoryStore(tmp.root)
        val line = HistoryLine("10:00:00", "SPEAKER 1", "a", "b")
        s.add(day.minusDays(HistoryStore.KEEP_DAYS + 1), listOf(line))
        s.add(day.minusDays(HistoryStore.KEEP_DAYS), listOf(line))
        s.add(day, listOf(line))
        assertEquals(listOf("2026-12-29", "2026-11-29"), s.days())
        File(tmp.root, "2026-12-29.jsonl").appendText("{\"t\":\"10")
        assertEquals(listOf(line), s.read("2026-12-29"))
    }

    @Test
    fun `text for sharing`() {
        assertEquals(
            "[1] A\nx\n→ y",
            HistoryStore.asText(listOf(HistoryLine("1", "A", "x", "y")))
        )
    }
}
