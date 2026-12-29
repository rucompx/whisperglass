package com.whisperglass.app.history

import com.whisperglass.app.service.TranscriptEntry

/**
 * Takes finished sentences out of the live transcript, each one once. The English text comes seconds after the
 * Turkish text, so a sentence counts as finished when some newer sentences exist, or when the session ends.
 */
class HistoryRecorder {
    private companion object {
        const val NEWER_LINES = 3
    }

    private var savedUpTo = 0L

    @Synchronized
    fun take(entries: List<TranscriptEntry>, sessionEnds: Boolean = false): List<HistoryLine> {
        val ids = entries.map { it.turnId }.filter { it > savedUpTo }.distinct().sorted()
        val done = if (sessionEnds) ids else ids.dropLast(NEWER_LINES)
        if (done.isEmpty()) return emptyList()
        savedUpTo = done.last()
        return done.mapNotNull { pair(entries, it) }
    }

    /** The newest sentence that has a translation, for "Wrong Translation". */
    fun latest(entries: List<TranscriptEntry>): HistoryLine? {
        val id = entries.lastOrNull { it.isWhisper && it.turnId > 0L }?.turnId ?: return null
        return pair(entries, id)
    }

    private fun pair(entries: List<TranscriptEntry>, id: Long): HistoryLine? {
        val heard = entries.firstOrNull { it.turnId == id && !it.isWhisper }
        val whisper = entries.firstOrNull { it.turnId == id && it.isWhisper }
        val any = heard ?: whisper ?: return null
        return HistoryLine(any.timestamp, any.label, heard?.text?.trim().orEmpty(), whisper?.text?.trim().orEmpty())
    }
}
