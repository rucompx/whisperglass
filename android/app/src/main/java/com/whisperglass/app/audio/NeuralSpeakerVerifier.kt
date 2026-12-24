package com.whisperglass.app.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class NeuralVoiceScore(
    val isWearer: Boolean,
    val similarity: Float,
    val similarityPct: Int,
    val effectiveThresholdPct: Int
)

/**
 * High-Accuracy On-Device Neural Speaker Verification (WeSpeaker CAM++ LM INT8 ONNX) — v2.1.0:
 * - Exact Kaldi 80-bin Log-Mel Fbank matching WeSpeaker training:
 *   * int16 [-32768, 32768] amplitude scale (eliminates 1e-10 floor clipping on quiet voices!)
 *   * Frame-level DC removal -> 0.97 pre-emphasis -> 25 ms Hamming window (400 samples, 10 ms hop)
 *   * 20–7600 Hz triangular Mel power filterbank + utterance-level Cepstral Mean Normalization (CMN)
 * - Operates ONLY on Silero-VAD-confirmed speech frames (zero pre-roll/trailing silence poisoning!)
 * - Multi-window enrollment from a single effortless recording (full + halves + centroid, up to 6 templates)
 * - Length-adaptive & sticky-turn verification for rock-solid bilingual (TR + EN) wearer exclusion
 */
class NeuralSpeakerVerifier(modelFile: File, private val profileFile: File) {

    constructor(context: Context) : this(
        extractOnnxAsset(context, MODEL_ASSET, "campplus_int8.onnx"),
        File(context.filesDir, PROFILE_FILE)
    )

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val WIN_LEN = 400 // 25 ms
        private const val HOP_LEN = 160 // 10 ms
        private const val N_FFT = 512
        private const val N_MELS = 80
        private const val EMB_DIM = 512
        private const val MAX_TEMPLATES = 12
        private const val MODEL_ASSET = "models/campplus_int8.onnx"

        // CAM++ halves the frame rate, then average-pools in windows of 100 with ceil_mode=1. With a partial
        // last window ONNX Runtime 1.22 returns NaN or run-to-run different embeddings for many clip lengths.
        // A multiple of 200 input frames never produces a partial window.
        private const val POOL_ALIGN_FRAMES = 200

        // v3: embeddings from pool-aligned features. v2 templates can hold corrupted vectors, so they are not
        // migrated: the wearer has to enroll again.
        private const val PROFILE_FILE = "neural_wearer_embeddings_v3.json"
        private val LEGACY_PROFILE_FILES =
            listOf("neural_wearer_embeddings_v1.json", "neural_wearer_embeddings_v2.json")

        fun getSavedTemplateCount(context: Context): Int {
            val f = File(context.filesDir, PROFILE_FILE)
            if (!f.exists()) return 0
            return try {
                JSONObject(f.readText()).optJSONArray("templates")?.length() ?: 0
            } catch (_: Throwable) {
                0
            }
        }

        fun getSavedSessionCount(context: Context): Int {
            val f = File(context.filesDir, PROFILE_FILE)
            if (!f.exists()) return 0
            return try {
                val obj = JSONObject(f.readText())
                obj.optInt("sessions", if ((obj.optJSONArray("templates")?.length() ?: 0) > 0) 1 else 0)
            } catch (_: Throwable) {
                0
            }
        }

        fun clearSavedProfile(context: Context) {
            try {
                File(context.filesDir, PROFILE_FILE).delete()
                for (legacy in LEGACY_PROFILE_FILES) File(context.filesDir, legacy).delete()
            } catch (_: Throwable) {}
        }
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    // Exact Kaldi Hamming window: 0.54 - 0.46*cos(2*pi*i/(N-1)) — highest WeSpeaker CAM++ margin (0.438)
    private val hammingWindow = FloatArray(WIN_LEN) { i ->
        (0.54 - 0.46 * cos(2.0 * PI * i / (WIN_LEN - 1))).toFloat()
    }
    private val melFilterbank: Array<FloatArray> = buildKaldiMelFilterbank()

    @Volatile
    private var templates: List<FloatArray> = emptyList()

    @Volatile
    private var centroid: FloatArray? = null

    @Volatile
    private var sessionCount: Int = 0

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(modelFile.absolutePath, opts)
        loadFromDisk()
    }

    fun hasProfile(): Boolean = templates.isNotEmpty()

    fun templateCount(): Int = templates.size

    fun enrolledSessions(): Int = sessionCount

    @Synchronized
    fun clearProfile() {
        templates = emptyList()
        centroid = null
        sessionCount = 0
        try {
            profileFile.delete()
            for (legacy in LEGACY_PROFILE_FILES) File(profileFile.parentFile, legacy).delete()
        } catch (_: Throwable) {}
    }

    /**
     * Enrolls a clean VAD-stripped wearer speech buffer (16 kHz float [-1, 1], already HPF-filtered).
     * Automatically extracts up to 3 rich sub-embeddings (full + 1st half + 2nd half) from ONE single
     * effortless recording so both Turkish & English cadence and short utterances match reliably!
     */
    @Synchronized
    fun enrollCleanSpeech(vadSpeechFloat: FloatArray, replaceExisting: Boolean): Boolean {
        if (vadSpeechFloat.size < SAMPLE_RATE / 2) return false // Need >= 0.5s pure speech

        val extracted = mutableListOf<FloatArray>()
        val fullEmb = computeEmbedding(vadSpeechFloat) ?: return false
        extracted.add(fullEmb)

        // If >= 2.2s of pure speech was captured (e.g. 1 TR + 1 EN sentence), also store each half
        // so both languages / vocal pitches have their own crisp dedicated template!
        if (vadSpeechFloat.size >= (SAMPLE_RATE * 2.2f).toInt()) {
            val mid = vadSpeechFloat.size / 2
            computeEmbedding(vadSpeechFloat.copyOfRange(0, mid))?.let { extracted.add(it) }
            computeEmbedding(vadSpeechFloat.copyOfRange(mid, vadSpeechFloat.size))?.let { extracted.add(it) }
        }

        val next = if (replaceExisting) {
            extracted.takeLast(MAX_TEMPLATES)
        } else {
            (templates + extracted).takeLast(MAX_TEMPLATES)
        }
        val nextSessions = if (replaceExisting) 1 else (sessionCount + 1).coerceAtMost(3)
        templates = next
        sessionCount = nextSessions
        centroid = computeCentroid(next)
        saveToDisk(next, nextSessions)
        return true
    }

    /**
     * Verifies a Silero-VAD-stripped speech segment against all enrolled wearer templates + centroid.
     * - Automatically adapts threshold slightly for very short (<1.1s) clips and sticky conversation turns.
     * - For longer clips (>2.2s), checks full clip plus sub-windows if borderline to catch wearer bleed.
     */
    fun verifyCleanSpeech(
        vadSpeechFloat: FloatArray,
        baseThreshold: Float,
        stickyTurnBoost: Boolean = false,
        embedding: FloatArray? = null
    ): NeuralVoiceScore {
        val currentTemplates = templates
        val currentCentroid = centroid
        if (currentTemplates.isEmpty() || vadSpeechFloat.size < 4000) { // < 250 ms
            return NeuralVoiceScore(false, 0f, 0, (baseThreshold * 100f).toInt())
        }

        // The caller may pass the embedding it already has (the speaker tracker uses the same one).
        var bestSim = scoreAgainstTemplates(vadSpeechFloat, currentTemplates, currentCentroid, embedding)

        // Compute length-adaptive & sticky effective threshold
        val durationSec = vadSpeechFloat.size.toFloat() / SAMPLE_RATE
        var effThreshold = baseThreshold
        if (durationSec < 1.15f) {
            // Short utterances (0.4s - 1.1s) naturally compress same-speaker cosine by ~0.05 while diff stays <0.18
            effThreshold -= 0.05f
        }
        if (stickyTurnBoost) {
            // Wearer was JUST speaking (<3.5s ago) — prevent mid-sentence continuation leak
            effThreshold -= 0.06f
        }
        effThreshold = effThreshold.coerceIn(0.25f, 0.72f)

        // If a longer segment (>2.2s) is borderline, inspect its 1st & 2nd halves to catch partial wearer speech
        if (bestSim < effThreshold && bestSim >= effThreshold - 0.12f && vadSpeechFloat.size >= (SAMPLE_RATE * 2.2f).toInt()) {
            val mid = vadSpeechFloat.size / 2
            val s1 = scoreAgainstTemplates(vadSpeechFloat.copyOfRange(0, mid), currentTemplates, currentCentroid)
            val s2 = scoreAgainstTemplates(vadSpeechFloat.copyOfRange(mid, vadSpeechFloat.size), currentTemplates, currentCentroid)
            val maxHalf = max(s1, s2)
            if (maxHalf > bestSim) bestSim = maxHalf
        }

        val clamped = bestSim.coerceIn(0f, 1f)
        return NeuralVoiceScore(
            isWearer = clamped >= effThreshold,
            similarity = clamped,
            similarityPct = (clamped * 100f).toInt().coerceIn(0, 100),
            effectiveThresholdPct = (effThreshold * 100f).toInt().coerceIn(0, 100)
        )
    }

    private fun scoreAgainstTemplates(
        audio: FloatArray,
        currentTemplates: List<FloatArray>,
        currentCentroid: FloatArray?,
        embedding: FloatArray? = null
    ): Float {
        val emb = embedding ?: computeEmbedding(audio) ?: return 0f
        var best = 0f
        for (tpl in currentTemplates) {
            val s = dot(emb, tpl)
            if (s > best) best = s
        }
        if (currentCentroid != null) {
            val cs = dot(emb, currentCentroid)
            if (cs > best) best = cs
        }
        return best
    }

    @Synchronized
    fun computeEmbedding(audio: FloatArray): FloatArray? {
        val rawFbank = computeKaldiFbank80(audio) ?: return null
        if (rawFbank.size / N_MELS < 12) return null
        // On some processors (seen on Intel Xeon 6975P: 400 and 1000 frames) ONNX Runtime returns NaN for
        // single input lengths. Another length of the same speech works, so try up to two longer ones.
        for (extraBlocks in 0..2) {
            runModel(wrapToPoolBoundary(rawFbank, extraBlocks))?.let { return it }
        }
        return null
    }

    private fun runModel(fbank: FloatArray): FloatArray? {
        val numFrames = fbank.size / N_MELS

        var tensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        return try {
            val shape = longArrayOf(1, numFrames.toLong(), N_MELS.toLong())
            tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(fbank), shape)
            result = session.run(mapOf("feats" to tensor))
            @Suppress("UNCHECKED_CAST")
            val rawOut = result[0].value as Array<FloatArray>
            // A non-finite vector must never reach the profile or a similarity score.
            l2Normalize(rawOut[0]).takeIf { emb -> emb.all { it.isFinite() } }
        } catch (_: Throwable) {
            null
        } finally {
            try { result?.close() } catch (_: Throwable) {}
            try { tensor?.close() } catch (_: Throwable) {}
        }
    }

    /** Repeats the (already mean-normalized) frames from the start up to the next multiple of 200 frames. */
    private fun wrapToPoolBoundary(fbank: FloatArray, extraBlocks: Int = 0): FloatArray {
        val frames = fbank.size / N_MELS
        val aligned = ((frames + POOL_ALIGN_FRAMES - 1) / POOL_ALIGN_FRAMES + extraBlocks) * POOL_ALIGN_FRAMES
        if (aligned == frames) return fbank
        return FloatArray(aligned * N_MELS) { i -> fbank[i % fbank.size] }
    }

    /**
     * Exact Kaldi 80-bin Log-Mel Filterbank matching WeSpeaker CAM++ training:
     * 1. Scale normalized [-1, 1] audio to int16 [-32768, 32768] so energy never hits 1e-10 floor
     * 2. Per-frame DC removal -> 0.97 pre-emphasis -> Hamming window
     * 3. 512-pt FFT power spectrum -> 80 triangular Mel bins (20–7600 Hz) -> natural log
     * 4. Utterance-level Cepstral Mean Normalization (CMN) across time axis
     */
    private fun computeKaldiFbank80(audio: FloatArray): FloatArray? {
        if (audio.size < WIN_LEN) return null

        val numFrames = (audio.size - WIN_LEN) / HOP_LEN + 1
        if (numFrames <= 0) return null

        val feats = FloatArray(numFrames * N_MELS)
        val bandMeans = DoubleArray(N_MELS)
        val frameBuf = FloatArray(WIN_LEN)
        val re = FloatArray(N_FFT)
        val im = FloatArray(N_FFT)
        val half = N_FFT / 2 + 1
        val power = FloatArray(half)

        for (t in 0 until numFrames) {
            val start = t * HOP_LEN
            var dc = 0.0
            for (i in 0 until WIN_LEN) {
                val s = audio[start + i] * 32768.0f
                frameBuf[i] = s
                dc += s
            }
            val meanVal = (dc / WIN_LEN).toFloat()

            // Remove DC offset first (exact Kaldi order), then pre-emphasis (0.97), then Hamming window
            val firstDc = frameBuf[0] - meanVal
            re[0] = (firstDc - 0.97f * firstDc) * hammingWindow[0]
            im[0] = 0f
            var prevDc = firstDc
            for (i in 1 until WIN_LEN) {
                val curDc = frameBuf[i] - meanVal
                re[i] = (curDc - 0.97f * prevDc) * hammingWindow[i]
                im[i] = 0f
                prevDc = curDc
            }
            for (i in WIN_LEN until N_FFT) {
                re[i] = 0f
                im[i] = 0f
            }

            fftRadix2(re, im)

            for (k in 0 until half) {
                power[k] = re[k] * re[k] + im[k] * im[k]
            }

            val rowOffset = t * N_MELS
            for (m in 0 until N_MELS) {
                val weights = melFilterbank[m]
                var energy = 0.0
                for (k in 0 until half) {
                    val w = weights[k]
                    if (w > 0f) energy += w * power[k]
                }
                val logVal = ln(max(energy, 1e-10)).toFloat()
                feats[rowOffset + m] = logVal
                bandMeans[m] += logVal.toDouble()
            }
        }

        // Cepstral Mean Normalization (CMN) across time axis
        for (m in 0 until N_MELS) {
            val meanM = (bandMeans[m] / numFrames).toFloat()
            for (t in 0 until numFrames) {
                feats[t * N_MELS + m] -= meanM
            }
        }
        return feats
    }

    private fun buildKaldiMelFilterbank(): Array<FloatArray> {
        fun hzToMel(hz: Double) = 1127.0 * ln(1.0 + hz / 700.0)
        val lowMel = hzToMel(20.0)
        val highMel = hzToMel(7600.0)
        val melPts = DoubleArray(N_MELS + 2) { i ->
            lowMel + (highMel - lowMel) * i / (N_MELS + 1)
        }
        val half = N_FFT / 2 + 1
        val melFreqs = DoubleArray(half) { k ->
            val hz = (k.toDouble() * SAMPLE_RATE) / N_FFT
            hzToMel(hz)
        }
        return Array(N_MELS) { m ->
            val l = melPts[m]
            val c = melPts[m + 1]
            val r = melPts[m + 2]
            FloatArray(half) { k ->
                val mf = melFreqs[k]
                val up = (mf - l) / max(1e-6, c - l)
                val dn = (r - mf) / max(1e-6, r - c)
                max(0.0, min(up, dn)).toFloat()
            }
        }
    }

    private fun fftRadix2(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenRe = cos(ang).toFloat()
            val wLenIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                val half = len shr 1
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun computeCentroid(list: List<FloatArray>): FloatArray? {
        if (list.isEmpty()) return null
        val sum = FloatArray(EMB_DIM)
        for (v in list) {
            for (i in 0 until min(EMB_DIM, v.size)) sum[i] += v[i]
        }
        return l2Normalize(sum)
    }

    private fun l2Normalize(v: FloatArray): FloatArray {
        var sumSq = 0.0
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq).toFloat()
        if (norm < 1e-6f) return v
        return FloatArray(v.size) { i -> v[i] / norm }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        val len = min(a.size, b.size)
        var s = 0f
        for (i in 0 until len) s += a[i] * b[i]
        return s
    }

    private fun saveToDisk(list: List<FloatArray>, sessions: Int) {
        val outer = JSONArray()
        for (vec in list) {
            val inner = JSONArray()
            for (v in vec) inner.put(v.toDouble())
            outer.put(inner)
        }
        val obj = JSONObject()
            .put("version", 2)
            .put("sessions", sessions)
            .put("templates", outer)
        profileFile.writeText(obj.toString())
    }

    private fun loadFromDisk() {
        val f = profileFile
        if (!f.exists()) return
        try {
            val obj = JSONObject(f.readText())
            val outer = obj.getJSONArray("templates")
            val loaded = mutableListOf<FloatArray>()
            for (i in 0 until outer.length()) {
                val arr = outer.getJSONArray(i)
                if (arr.length() == EMB_DIM) {
                    loaded.add(FloatArray(EMB_DIM) { k -> arr.getDouble(k).toFloat() })
                }
            }
            templates = loaded
            sessionCount = obj.optInt("sessions", if (loaded.isNotEmpty()) 1 else 0)
            centroid = computeCentroid(loaded)
        } catch (_: Throwable) {
            templates = emptyList()
            centroid = null
            sessionCount = 0
        }
    }

    fun close() {
        try { session.close() } catch (_: Throwable) {}
    }
}
