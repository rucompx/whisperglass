package com.whisperglass.app.audio

import kotlin.math.min
import kotlin.math.sqrt

/**
 * Tells the people around the wearer apart ("Speaker 1", "Speaker 2"...) from CAM++ embeddings.
 * Everything stays in memory on the phone: no voice print of another person is stored or sent.
 *
 * It answers one question for the pipeline: are these two clips the same voice? Only then may they be
 * joined into one sentence. A clip that is too short to be sure gets [UNKNOWN] instead of a guess.
 */
class SpeakerTracker(
    private val joinThreshold: Float = 0.42f,
    private val shortClipThreshold: Float = 0.32f,
    private val maxSpeakers: Int = 6
) {
    companion object {
        const val UNKNOWN = 0
        private const val MIN_NEW_SPEAKER_MS = 1200
        private const val MIN_LEARN_MS = 900
        private const val MAX_WEIGHT = 12f
    }

    private class Voice(val id: Int, var centroid: FloatArray, var weight: Float, var lastHeard: Long)

    private val voices = ArrayList<Voice>()
    private var nextId = 1
    private var tick = 0L

    @Synchronized
    fun reset() {
        voices.clear()
        nextId = 1
        tick = 0L
    }

    /** Returns the speaker number, and learns from the clip. */
    @Synchronized
    fun assign(embedding: FloatArray?, speechMs: Int): Int {
        if (embedding == null) return UNKNOWN
        tick++
        val best = nearest(embedding)
        if (best != null && dot(embedding, best.centroid) >= thresholdFor(speechMs)) {
            best.lastHeard = tick
            if (speechMs >= MIN_LEARN_MS) learn(best, embedding)
            return best.id
        }
        if (speechMs < MIN_NEW_SPEAKER_MS) return UNKNOWN
        if (voices.size >= maxSpeakers) voices.minByOrNull { it.lastHeard }?.let { voices.remove(it) }
        val voice = Voice(nextId++, embedding.copyOf(), 1f, tick)
        voices.add(voice)
        return voice.id
    }

    /** Same as [assign] but changes nothing. Used on the first second of a sentence that is still going on. */
    @Synchronized
    fun peek(embedding: FloatArray?, speechMs: Int): Int {
        if (embedding == null) return UNKNOWN
        val best = nearest(embedding) ?: return UNKNOWN
        return if (dot(embedding, best.centroid) >= thresholdFor(speechMs)) best.id else UNKNOWN
    }

    private fun thresholdFor(speechMs: Int) = if (speechMs < 1500) shortClipThreshold else joinThreshold

    private fun nearest(e: FloatArray): Voice? = voices.maxByOrNull { dot(e, it.centroid) }

    private fun learn(v: Voice, e: FloatArray) {
        val mixed = FloatArray(v.centroid.size) { i -> v.centroid[i] * v.weight + e[i] }
        var sum = 0.0
        for (x in mixed) sum += x * x
        val norm = sqrt(sum).toFloat()
        if (norm < 1e-6f) return
        for (i in mixed.indices) mixed[i] /= norm
        v.centroid = mixed
        v.weight = min(MAX_WEIGHT, v.weight + 1f)
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in 0 until min(a.size, b.size)) s += a[i] * b[i]
        return s
    }
}
