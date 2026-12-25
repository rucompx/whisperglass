package com.whisperglass.app.audio

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Microphone audio for a model that translates while people still speak (Gemini Live Translate).
 *
 * - Speech goes out at once, in 100 ms chunks. Nothing waits for the end of a sentence.
 * - The sound is the microphone signal with a slow volume correction. It is NOT the noise-filtered signal:
 *   the model removes noise itself, and a filter also removes soft consonants of fast and distant speech.
 * - After the last speech the real room sound keeps flowing for [TAIL_FRAMES], because the model needs
 *   to hear the pause to finish its sentence. Then the stream stops, which saves data and money.
 * - Speech that starts again takes the second before it along, so that no first word is lost.
 * - While the wearer talks, silence goes out instead.
 * - Without a connection the last seconds are kept and sent later.
 */
class LiveStreamGate(
    /** Sends 16 kHz PCM16. False = no connection now, the gate keeps the chunk. */
    private val send: (pcm: ByteArray, hasSpeech: Boolean) -> Boolean,
    /** People start to talk after at least [NEW_SPEECH_GAP_FRAMES] of silence. */
    private val onSpeechStart: () -> Unit = {},
    /** The stream stopped: a good moment to renew the connection. */
    private val onIdle: () -> Unit = {}
) {
    companion object {
        private const val FRAME = SileroVadEngine.FRAME_SAMPLES // 512 = 32 ms
        const val CHUNK_BYTES = 3200 // 100 ms
        private const val PRE_ROLL_FRAMES = 31 // 1 s
        private const val TAIL_FRAMES = 250 // 8 s
        private const val NEW_SPEECH_GAP_FRAMES = 47 // 1.5 s
        private const val MAX_WAITING_CHUNKS = 80 // 8 s
        private const val PAUSE_SILENCE_CHUNKS = 15 // 1.5 s
        private const val TARGET_DB = -23.0
        private const val MAX_GAIN_DB = 24.0
        private const val LEVEL_SMOOTHING = 0.12
        private const val RUN_END_FRAMES = 17 // 544 ms without speech
        private const val OTHERS_DONE_FRAMES = 125 // 4 s: whispers of earlier speech are over by then
        private const val CHECK_KNOWS_FRAMES = 64 // 2 s: the voice check has recognized the wearer by then
        private const val OWN_ECHO_FRAMES = 78 // 2.5 s: a whisper of the own voice comes this late
    }

    private class Chunk(val pcm: ByteArray, val hasSpeech: Boolean)

    private val preRoll = ArrayDeque<FloatArray>(PRE_ROLL_FRAMES + 1)
    private val waiting = ArrayDeque<Chunk>()
    private var chunk = ByteArray(CHUNK_BYTES)
    private var chunkFill = 0
    private var chunkHasSpeech = false
    private var open = false
    private var framesSinceSpeech = Int.MAX_VALUE / 2
    private var speechLevelDb = Double.NaN
    private var gain = 1f

    // Whose speech can the next whisper belong to?
    private var frameNo = 0L
    private var inRun = false
    private var runIsWearer = false
    private var runStartedAt = 0L
    private var lastOtherSpeechAt = Long.MIN_VALUE / 2
    private var ownVoiceUntil = Long.MIN_VALUE / 2

    /**
     * The first second of the wearer's own speech goes out before the voice check can know it. True while a
     * whisper can only come from that second: nobody else has spoken shortly before.
     */
    @Synchronized
    fun isOwnVoiceEcho(): Boolean = frameNo <= ownVoiceUntil

    /** One 32 ms microphone frame. The array is not kept. */
    @Synchronized
    fun onFrame(raw: FloatArray, isSpeech: Boolean, isWearer: Boolean) {
        noteSpeaker(isSpeech, isWearer)
        if (isSpeech) {
            if (framesSinceSpeech >= NEW_SPEECH_GAP_FRAMES && !isWearer) onSpeechStart()
            framesSinceSpeech = 0
            if (!isWearer) followLevel(raw)
        } else if (framesSinceSpeech < Int.MAX_VALUE / 2) {
            framesSinceSpeech++
        }

        if (!open) {
            if (!isSpeech) {
                if (preRoll.size >= PRE_ROLL_FRAMES) preRoll.removeFirst()
                preRoll.addLast(raw.copyOf())
                return
            }
            open = true
            for (f in preRoll) write(f, mute = false, isSpeech = false)
            preRoll.clear()
        }

        write(raw, mute = isWearer, isSpeech = isSpeech && !isWearer)
        if (framesSinceSpeech >= TAIL_FRAMES) close()
    }

    /** The microphone was paused by the user. A short silence lets the model finish the last sentence. */
    @Synchronized
    fun onMicPaused() {
        if (!open) return
        repeat(PAUSE_SILENCE_CHUNKS) { push(Chunk(ByteArray(CHUNK_BYTES), hasSpeech = false)) }
        close()
    }

    @Synchronized
    fun reset() {
        preRoll.clear()
        waiting.clear()
        chunkFill = 0
        chunkHasSpeech = false
        open = false
        framesSinceSpeech = Int.MAX_VALUE / 2
    }

    private fun noteSpeaker(isSpeech: Boolean, isWearer: Boolean) {
        frameNo++
        if (isSpeech) {
            if (!inRun) {
                runIsWearer = false
                runStartedAt = frameNo
            }
            inRun = true
            if (isWearer) {
                // Recognized late: someone else was speaking at the start of this run.
                if (!runIsWearer && frameNo - runStartedAt > CHECK_KNOWS_FRAMES) lastOtherSpeechAt = frameNo
                runIsWearer = true
                if (frameNo - lastOtherSpeechAt > OTHERS_DONE_FRAMES) ownVoiceUntil = frameNo + OWN_ECHO_FRAMES
            }
        } else if (inRun && framesSinceSpeech + 1 >= RUN_END_FRAMES) {
            inRun = false
            if (!runIsWearer) lastOtherSpeechAt = frameNo
        }
    }

    private fun close() {
        open = false
        chunkFill = 0
        chunkHasSpeech = false
        onIdle()
    }

    /** Distant people get louder, near people stay as they are. Follows speech only, never the noise. */
    private fun followLevel(frame: FloatArray) {
        var sum = 0.0
        for (s in frame) sum += s * s
        val rms = sqrt(sum / frame.size)
        if (rms < 1e-5) return
        val db = 20.0 * log10(rms)
        speechLevelDb = if (speechLevelDb.isNaN()) db else speechLevelDb + LEVEL_SMOOTHING * (db - speechLevelDb)
    }

    private fun targetGain(): Float {
        if (speechLevelDb.isNaN()) return 1f
        return 10.0.pow((TARGET_DB - speechLevelDb).coerceIn(0.0, MAX_GAIN_DB) / 20.0).toFloat()
    }

    private fun write(frame: FloatArray, mute: Boolean, isSpeech: Boolean) {
        val from = gain
        val to = targetGain()
        gain = to
        for (i in frame.indices) {
            val v = if (mute) 0f else limit(frame[i] * (from + (to - from) * i / FRAME))
            val s = (v * 32767f).toInt()
            chunk[chunkFill++] = s.toByte()
            chunk[chunkFill++] = (s shr 8).toByte()
            if (chunkFill == CHUNK_BYTES) {
                push(Chunk(chunk, chunkHasSpeech || isSpeech))
                chunk = ByteArray(CHUNK_BYTES)
                chunkFill = 0
                chunkHasSpeech = false
            }
        }
        if (isSpeech && chunkFill > 0) chunkHasSpeech = true
    }

    /** Leaves normal speech untouched and rounds off only the peaks near full scale. */
    private fun limit(x: Float): Float = when {
        x > 0.7f -> 0.7f + 0.3f * tanh((x - 0.7f) / 0.3f)
        x < -0.7f -> -0.7f + 0.3f * tanh((x + 0.7f) / 0.3f)
        else -> x
    }

    private fun push(c: Chunk) {
        waiting.addLast(c)
        while (waiting.size > MAX_WAITING_CHUNKS) waiting.removeFirst()
        while (waiting.isNotEmpty()) {
            val next = waiting.first()
            if (!send(next.pcm, next.hasSpeech)) return
            waiting.removeFirst()
        }
    }
}
