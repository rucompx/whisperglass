package com.whisperglass.app.service

/**
 * Splits the endless text of a live translation into lines. The model sends no turn numbers, so a new line
 * starts after a pause, or after a full sentence when the line is long. The English line follows the Turkish
 * line with the same number.
 */
class LiveTranscript(private val nextId: () -> Long) {
    companion object {
        private const val HEARD_PAUSE_MS = 1800L
        private const val WHISPER_PAUSE_MS = 1200L
        private const val LONG_LINE = 160
    }

    private class Line(var id: Long = 0L, var lastAt: Long = 0L, var length: Int = 0, var ended: Boolean = false)

    private val heard = Line()
    private val whisper = Line()

    fun onHeard(text: String, nowMs: Long): Long {
        if (heard.id == 0L || needsNew(heard, nowMs, HEARD_PAUSE_MS)) start(heard, nextId())
        note(heard, text, nowMs)
        return heard.id
    }

    fun onWhisper(text: String, nowMs: Long): Long {
        if (whisper.id == 0L) {
            // The first English words can arrive before the Turkish transcript. Both use the same number.
            if (heard.id == 0L) start(heard, nextId()).also { heard.lastAt = nowMs }
            start(whisper, heard.id)
        } else if (whisper.id < heard.id && needsNew(whisper, nowMs, WHISPER_PAUSE_MS)) {
            start(whisper, heard.id)
        }
        note(whisper, text, nowMs)
        return whisper.id
    }

    private fun needsNew(line: Line, nowMs: Long, pauseMs: Long): Boolean =
        nowMs - line.lastAt > pauseMs || (line.ended && line.length > LONG_LINE)

    private fun start(line: Line, id: Long) {
        line.id = id
        line.length = 0
        line.ended = false
    }

    private fun note(line: Line, text: String, nowMs: Long) {
        line.lastAt = nowMs
        line.length += text.length
        text.trimEnd().lastOrNull()?.let { line.ended = it in ".?!…" }
    }
}
