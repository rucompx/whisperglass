package com.whisperglass.app.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class TranscriptEntry(
    val id: Long = System.nanoTime(),
    val isWhisper: Boolean,
    val label: String,
    val text: String,
    val timestamp: String
)

data class WhisperUiState(
    val isRunning: Boolean = false,
    val connectionState: String = "idle",
    val statusDetail: String = "Hazır",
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
    val wearerSpeaking: Boolean = false,
    val micMuted: Boolean = false,
    val latestWhisper: String = "Önce sesinizi tanıtın; sonra Başlat'a basın. Yapay zeka ses tanıma kendi sesinizi engeller, yakın ve uzak konuşmaları sıraya alıp ekran kapalıyken bile fısıldar.",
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

    fun updateLastEntryOrAdd(isWhisper: Boolean, label: String, delta: String, timestamp: String) {
        _state.update { cur ->
            val list = cur.entries.toMutableList()
            val last = list.lastOrNull()
            if (last != null && last.isWhisper == isWhisper && last.label == label) {
                list[list.lastIndex] = last.copy(text = last.text + delta)
            } else {
                list.add(TranscriptEntry(isWhisper = isWhisper, label = label, text = delta, timestamp = timestamp))
            }
            val latestText = if (isWhisper) list.last().text.trim() else cur.latestWhisper
            cur.copy(entries = list.takeLast(40), latestWhisper = latestText)
        }
    }

    fun addLog(line: String) {
        _state.update { cur ->
            cur.copy(logs = (listOf(line) + cur.logs).take(35))
        }
    }
}
