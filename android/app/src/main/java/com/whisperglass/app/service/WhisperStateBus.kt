package com.whisperglass.app.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class TranscriptEntry(
    val id: Long = System.nanoTime(),
    val isWhisper: Boolean,
    val label: String,
    val text: String,
    val timestamp: String,
    /** Which translated clip this line belongs to. 0 = not part of a live turn. */
    val turnId: Long = 0L
)

/** The wearer answers in English and the phone says it in Turkish. */
enum class ReplyState { IDLE, LISTENING, SPEAKING }

data class WhisperUiState(
    val isRunning: Boolean = false,
    val connectionState: String = "idle",
    val statusDetail: String = "Ready",
    val latencyMs: Int? = null,
    val rmsDb: Int = -72,
    val vadProb: Float = 0f,
    val gateOpen: Boolean = false,
    val voiceSimilarityPct: Int = 0,
    val wearerVoiceAutoBlocked: Boolean = false,
    val queueDepth: Int = 0,
    val lastDistanceTag: String = "",
    val enrolledTemplates: Int = 0,
    val sleepProtectionActive: Boolean = false,
    val questionForWearerAlert: Boolean = false,
    val isWhispering: Boolean = false,
    /** No earphones: the microphone pauses while the phone speaker whispers. */
    val onPhoneSpeaker: Boolean = false,
    val wearerSpeaking: Boolean = false,
    val micMuted: Boolean = false,
    val replyState: ReplyState = ReplyState.IDLE,
    /** No connection for some seconds: nobody is translated now. */
    val connectionLost: Boolean = false,
    val latestWhisper: String = "Enroll your voice once, then tap Start. Your own voice and English speech stay muted while nearby and distant Turkish is queued and whispered in English.",
    val framesSent: Int = 0,
    val framesSkipped: Int = 0,
    val entries: List<TranscriptEntry> = emptyList(),
    val logs: List<String> = emptyList()
)

object WhisperStateBus {
    private val _state = MutableStateFlow(WhisperUiState())
    val state: StateFlow<WhisperUiState> = _state

    fun update(transform: (WhisperUiState) -> WhisperUiState) {
        _state.update(transform)
    }

    fun appendEntry(entry: TranscriptEntry) {
        _state.update { cur ->
            val updated = (cur.entries + entry).takeLast(40)
            cur.copy(entries = updated)
        }
    }

    /**
     * Adds transcript text to its own turn. The Turkish text and the English whisper arrive in small pieces
     * that alternate, so each turn has exactly one "heard" line followed by one "whisper" line.
     */
    fun appendTurnText(turnId: Long, isWhisper: Boolean, label: String, delta: String, timestamp: String) {
        _state.update { cur ->
            val list = withTurnText(cur.entries, turnId, isWhisper, label, delta, timestamp).takeLast(40)
            val latestText = if (isWhisper) {
                list.lastOrNull { it.turnId == turnId && it.isWhisper }?.text?.trim() ?: cur.latestWhisper
            } else {
                cur.latestWhisper
            }
            cur.copy(entries = list, latestWhisper = latestText)
        }
    }

    internal fun withTurnText(
        entries: List<TranscriptEntry>,
        turnId: Long,
        isWhisper: Boolean,
        label: String,
        delta: String,
        timestamp: String
    ): List<TranscriptEntry> {
        val list = entries.toMutableList()
        val same = list.indexOfLast { it.turnId == turnId && it.isWhisper == isWhisper }
        if (same >= 0) {
            list[same] = list[same].copy(text = list[same].text + delta)
            return list
        }
        val entry = TranscriptEntry(
            isWhisper = isWhisper, label = label, text = delta, timestamp = timestamp, turnId = turnId
        )
        // The first Turkish words can arrive after the first English ones. They still go above them.
        // A late transcript of an older turn goes to its place, not to the end.
        val at = list.indexOfFirst { (it.turnId == turnId && it.isWhisper) || it.turnId > turnId }
        if (at >= 0) list.add(at, entry) else list.add(entry)
        return list
    }

    /** Removes the whisper line of a turn that was muted (SKIP, English speech...). */
    fun removeTurnWhisper(turnId: Long) {
        _state.update { cur ->
            cur.copy(entries = cur.entries.filterNot { it.turnId == turnId && it.isWhisper })
        }
    }

    fun addLog(line: String) {
        _state.update { cur ->
            cur.copy(logs = (listOf(line) + cur.logs).take(35))
        }
    }
}
