package com.whisperglass.app.audio

import kotlin.math.abs

/**
 * Removes long silence from the whisper audio. A live translation model may send silent audio while
 * nobody speaks. Playing it would keep the smart-glasses LED on and delay the next words.
 */
class SilenceTrimmer(private val sampleRate: Int, private val keepMs: Int = 240) {
    companion object {
        private const val BLOCK_MS = 20
        private const val SILENT_PEAK = 60 // of 32767, about -55 dBFS
    }

    private var silentMs = keepMs

    /** [pcm] is PCM16 mono. Returns the part to play, which can be empty. */
    fun filter(pcm: ByteArray): ByteArray {
        val block = sampleRate * BLOCK_MS / 1000 * 2
        val out = ByteArray(pcm.size)
        var size = 0
        var at = 0
        while (at < pcm.size) {
            val end = minOf(at + block, pcm.size)
            val ms = (end - at) / 2 * 1000 / sampleRate
            if (isSilent(pcm, at, end)) silentMs += ms else silentMs = 0
            if (silentMs <= keepMs) {
                System.arraycopy(pcm, at, out, size, end - at)
                size += end - at
            }
            at = end
        }
        return if (size == pcm.size) pcm else out.copyOf(size)
    }

    /** The next audio starts a new whisper: no silence in front of it. */
    fun reset() {
        silentMs = keepMs
    }

    private fun isSilent(pcm: ByteArray, from: Int, to: Int): Boolean {
        var i = from
        while (i + 1 < to) {
            val s = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            if (abs(s) > SILENT_PEAK) return false
            i += 2
        }
        return true
    }
}

/** How fast the whisper plays when translations pile up. The voice keeps its pitch. */
fun catchUpSpeed(waitingMs: Long): Float = when {
    waitingMs < 1200L -> 1.0f
    waitingMs < 2500L -> 1.12f
    waitingMs < 5000L -> 1.25f
    else -> 1.4f
}
