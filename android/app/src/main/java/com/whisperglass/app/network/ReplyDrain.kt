package com.whisperglass.app.network

/** Decides when the spoken translation of a reply is complete. The server sends no end mark for it. */
class ReplyDrain {
    enum class Result { WAIT, DONE, NO_ANSWER }

    companion object {
        const val QUIET_MS = 1_800L
        const val LATE_MS = 4_500L // the last sentence can come this long after the wearer has finished
        const val NO_ANSWER_MS = 9_000L
        const val LIMIT_MS = 25_000L
    }

    private var finishedAt = 0L
    private var speechWaitedMs = 0L
    private var lastAudioAt = 0L

    val isFinished: Boolean get() = finishedAt > 0L

    /** Only for sound that can be heard. The model may send endless silence. */
    fun onAudio(nowMs: Long) {
        lastAudioAt = nowMs
    }

    /**
     * The server has everything that the wearer said. On a slow connection this is later than the tap on Done,
     * and [waitedMs] of speech went out only now, so the server needs longer for it.
     */
    fun onFinished(nowMs: Long, waitedMs: Long = 0L) {
        if (finishedAt > 0L) return
        finishedAt = nowMs
        speechWaitedMs = waitedMs
    }

    fun poll(nowMs: Long): Result {
        if (finishedAt == 0L) return Result.WAIT
        val waited = nowMs - finishedAt
        if (lastAudioAt == 0L) return if (waited >= NO_ANSWER_MS + speechWaitedMs) Result.NO_ANSWER else Result.WAIT
        val quiet = if (lastAudioAt > finishedAt) nowMs - lastAudioAt >= QUIET_MS else waited >= LATE_MS + speechWaitedMs
        return if (quiet || waited >= LIMIT_MS + speechWaitedMs) Result.DONE else Result.WAIT
    }
}
