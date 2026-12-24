package com.whisperglass.app.network

/**
 * Knows when the translator is free for the next clip.
 *
 * Gemini Live sends no turn id. It ends a turn with `generationComplete`, and later with `turnComplete`,
 * which it can delay by the length of the spoken answer (it assumes real-time playback). So:
 * - the next clip may go out at `generationComplete`;
 * - the late `turnComplete` of the previous clip must not end the clip that is in progress now;
 * - a model that stays silent (proactive audio) may send no end at all, so silence has a time limit.
 */
class TurnTracker(private val clock: () -> Long) {

    enum class Outcome {
        /** The server said that the turn is finished. */
        DONE,
        /** The model sent no translation: it had nothing to say, or it stopped answering. */
        SILENT,
        /** The translation started and then stopped coming. */
        STALLED,
        /** The connection closed. The clip can be sent again if nothing was heard of it. */
        LOST
    }

    companion object {
        const val NO_ANSWER_MS = 6_000L
        const val STALL_MS = 4_000L
        const val HARD_LIMIT_MS = 30_000L
        private const val MIN_ANSWER_MS = 700L
    }

    private val lock = Object()
    private var active = false
    private var releaseOnGeneration = true
    private var outcome: Outcome? = null
    private var hasOutput = false
    private var startedAt = 0L
    private var lastSignAt = 0L
    private var owesTurnComplete = false

    fun begin(releaseOnGenerationComplete: Boolean) = synchronized(lock) {
        active = true
        releaseOnGeneration = releaseOnGenerationComplete
        outcome = null
        hasOutput = false
        startedAt = clock()
        lastSignAt = startedAt
    }

    /** Any message about the turn: transcript or audio. [isOutput] = part of the translation itself. */
    fun onServerContent(isOutput: Boolean) = synchronized(lock) {
        lastSignAt = clock()
        if (isOutput) hasOutput = true
    }

    fun onGenerationComplete() = synchronized(lock) {
        if (!active || !releaseOnGeneration) return@synchronized
        owesTurnComplete = true
        finish(Outcome.DONE)
    }

    fun onTurnComplete() = synchronized(lock) {
        if (owesTurnComplete) {
            owesTurnComplete = false
            return@synchronized
        }
        finish(Outcome.DONE)
    }

    /**
     * The server waits for more speech, so there will be no answer to this clip.
     * Right after a clip was sent, the message can still be about the clip before it: ignore it then.
     */
    fun onWaitingForInput() = synchronized(lock) {
        val aboutPrevious = owesTurnComplete || clock() - startedAt < MIN_ANSWER_MS
        if (!hasOutput && !aboutPrevious) finish(Outcome.SILENT)
    }

    fun onConnectionLost() = synchronized(lock) {
        owesTurnComplete = false
        finish(Outcome.LOST)
    }

    fun hasOutput(): Boolean = synchronized(lock) { hasOutput }

    /** Null while the turn is still in progress. */
    fun poll(): Outcome? = synchronized(lock) {
        outcome?.let { return it }
        if (!active) return Outcome.DONE
        val now = clock()
        when {
            now - startedAt >= HARD_LIMIT_MS -> finish(Outcome.STALLED)
            !hasOutput && now - lastSignAt >= NO_ANSWER_MS -> finish(Outcome.SILENT)
            hasOutput && now - lastSignAt >= STALL_MS -> finish(Outcome.STALLED)
        }
        outcome
    }

    @Throws(InterruptedException::class)
    fun await(): Outcome = synchronized(lock) {
        while (true) {
            poll()?.let { return it }
            lock.wait(100L)
        }
        @Suppress("UNREACHABLE_CODE")
        Outcome.DONE
    }

    private fun finish(result: Outcome) {
        if (!active) return
        active = false
        outcome = result
        lock.notifyAll()
    }
}
