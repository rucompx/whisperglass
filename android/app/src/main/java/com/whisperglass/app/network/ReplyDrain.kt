package com.whisperglass.app.network

/** Decides when the spoken translation of a reply is complete. The server sends no end mark for it. */
class ReplyDrain {
    enum class Result { WAIT, DONE, NO_ANSWER }

    companion object {
        const val QUIET_MS = 1_800L
        const val NO_ANSWER_MS = 9_000L
        const val LIMIT_MS = 25_000L
    }

    private var finishedAt = 0L
    private var lastAudioAt = 0L

    val isFinished: Boolean get() = finishedAt > 0L

    /** Only for sound that can be heard. The model may send endless silence. */
    fun onAudio(nowMs: Long) {
        lastAudioAt = nowMs
    }

    /** The wearer has said everything. */
    fun onFinished(nowMs: Long) {
        if (finishedAt == 0L) finishedAt = nowMs
    }

    fun poll(nowMs: Long): Result {
        if (finishedAt == 0L) return Result.WAIT
        val waited = nowMs - finishedAt
        if (lastAudioAt == 0L) return if (waited >= NO_ANSWER_MS) Result.NO_ANSWER else Result.WAIT
        val quietFor = nowMs - maxOf(lastAudioAt, finishedAt)
        return if (quietFor >= QUIET_MS || waited >= LIMIT_MS) Result.DONE else Result.WAIT
    }
}
