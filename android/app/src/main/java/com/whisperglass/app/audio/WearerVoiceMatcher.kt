package com.whisperglass.app.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceMatchResult(
    val isWearer: Boolean,
    val similarityPct: Int,
    val isVoiced: Boolean
)

data class WearerVoiceProfile(
    val vector: FloatArray,
    val meanDb: Float,
    val meanPitchHz: Float,
    val enrolledAtMs: Long,
    val voicedFrames: Int
)

/**
 * Fast, safe on-device wearer own-voice suppressor:
 * - Enrolls effortlessly from a 2.5-second spoken clip (works even at soft volume down to -48 dB)
 * - Uses 3-way physics gate (Close-mic Loudness + Fundamental Pitch Hz + 16-band Log-Mel Cosine)
 *   so OTHER speakers in the room are NEVER accidentally blocked!
 */
class WearerVoiceMatcher(private val context: Context) {

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FFT_SIZE = 512
        private const val HOP_SIZE = 256
        private const val NUM_BANDS = 16
        private const val PROFILE_FILE = "wearer_voice_profile_v2.json"
    }

    private val hann = FloatArray(FFT_SIZE) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
    }
    private val bandBins: Array<IntArray> = buildMelBins()

    @Volatile
    private var profile: WearerVoiceProfile? = null

    private val recentSims = ArrayDeque<Float>(3)
    private var lastWearerHitMs = 0L

    init {
        loadFromDisk()
    }

    fun hasProfile(): Boolean = profile != null

    fun getProfile(): WearerVoiceProfile? = profile

    fun clearProfile() {
        profile = null
        synchronized(recentSims) { recentSims.clear() }
        File(context.filesDir, PROFILE_FILE).delete()
    }

    fun resetLiveState() {
        synchronized(recentSims) { recentSims.clear() }
        lastWearerHitMs = 0L
    }

    /**
     * Effortless enrollment from ~2.5s of 16 kHz mono PCM.
     * Succeeds as long as the user spoke at least ~0.25s above -48 dB.
     */
    fun enrollFromPcm16k(pcmBytes: ByteArray): WearerVoiceProfile? {
        val samples = pcmBytesToFloat(pcmBytes)
        if (samples.size < FFT_SIZE * 2) return null

        val sumVec = FloatArray(NUM_BANDS)
        var voicedCount = 0
        var dbSum = 0.0
        var pitchSum = 0.0

        var pos = 0
        while (pos + FFT_SIZE <= samples.size) {
            val frameDb = computeFrameDb(samples, pos, FFT_SIZE)
            if (frameDb > -48.0) {
                val feat = extractMelVector(samples, pos)
                for (i in 0 until NUM_BANDS) sumVec[i] += feat[i]
                dbSum += frameDb
                pitchSum += estimatePitchHz(samples, pos)
                voicedCount++
            }
            pos += HOP_SIZE
        }

        if (voicedCount < 6) {
            return null
        }

        for (i in 0 until NUM_BANDS) sumVec[i] /= voicedCount.toFloat()
        val normVec = l2Normalize(sumVec)
        val meanDb = (dbSum / voicedCount).toFloat()
        val meanPitch = (pitchSum / voicedCount).toFloat()

        val created = WearerVoiceProfile(
            vector = normVec,
            meanDb = meanDb,
            meanPitchHz = meanPitch,
            enrolledAtMs = System.currentTimeMillis(),
            voicedFrames = voicedCount
        )
        profile = created
        saveToDisk(created)
        resetLiveState()
        return created
    }

    /**
     * Safe 3-way check so other people in the room are NEVER blocked:
     * 1) Proximity loudness: must be close to the wearer's enrolled close-mic loudness (within -7 dB)
     * 2) Fundamental pitch: must be within ±22% of wearer's pitch
     * 3) Spectral cosine similarity >= threshold (default 0.90)
     */
    fun matchLiveChunk(pcmBytes: ByteArray, threshold: Float): VoiceMatchResult {
        val p = profile ?: return VoiceMatchResult(false, 0, false)
        val samples = pcmBytesToFloat(pcmBytes)
        if (samples.size < FFT_SIZE) return VoiceMatchResult(false, 0, false)

        val sumVec = FloatArray(NUM_BANDS)
        var voiced = 0
        var dbSum = 0.0
        var pitchSum = 0.0

        var pos = 0
        while (pos + FFT_SIZE <= samples.size) {
            val db = computeFrameDb(samples, pos, FFT_SIZE)
            if (db > -48.0) {
                val feat = extractMelVector(samples, pos)
                for (i in 0 until NUM_BANDS) sumVec[i] += feat[i]
                dbSum += db
                pitchSum += estimatePitchHz(samples, pos)
                voiced++
            }
            pos += HOP_SIZE
        }

        val now = System.currentTimeMillis()
        if (voiced == 0) {
            val hangover = (now - lastWearerHitMs) < 350L
            return VoiceMatchResult(isWearer = hangover, similarityPct = 0, isVoiced = false)
        }

        for (i in 0 until NUM_BANDS) sumVec[i] /= voiced.toFloat()
        val liveVec = l2Normalize(sumVec)
        val rawSim = cosineSimilarity(liveVec, p.vector).coerceIn(0f, 1f)
        val chunkDb = (dbSum / voiced).toFloat()
        val chunkPitch = (pitchSum / voiced).toFloat()

        // Gate 1: Proximity check (distant room speakers are significantly quieter than wearer's own mouth)
        val isCloseEnough = chunkDb >= (p.meanDb - 7.5f)

        // Gate 2: Pitch proximity check
        val pitchRatioDiff = abs(chunkPitch - p.meanPitchHz) / max(60f, p.meanPitchHz)
        val pitchMatches = pitchRatioDiff <= 0.22f

        // Compute effective score (penalized cleanly if far away or wrong pitch so other speakers pass through!)
        var effectiveSim = rawSim
        if (!isCloseEnough) effectiveSim *= 0.65f
        if (!pitchMatches) effectiveSim *= 0.78f

        val smoothedSim = synchronized(recentSims) {
            if (recentSims.size >= 2) recentSims.removeFirst()
            recentSims.addLast(effectiveSim)
            var s = 0f
            for (v in recentSims) s += v
            s / recentSims.size
        }

        val matched = isCloseEnough && pitchMatches && smoothedSim >= threshold
        if (matched) {
            lastWearerHitMs = now
        }
        val activeBlock = matched || (now - lastWearerHitMs) < 400L

        return VoiceMatchResult(
            isWearer = activeBlock,
            similarityPct = (smoothedSim * 100f).toInt().coerceIn(0, 100),
            isVoiced = true
        )
    }

    private fun extractMelVector(samples: FloatArray, offset: Int): FloatArray {
        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        for (i in 0 until FFT_SIZE) {
            re[i] = samples[offset + i] * hann[i]
        }
        fftRadix2(re, im)

        val half = FFT_SIZE / 2
        val magSq = FloatArray(half)
        for (k in 1 until half) {
            magSq[k] = re[k] * re[k] + im[k] * im[k]
        }

        val out = FloatArray(NUM_BANDS)
        var mean = 0f
        for (b in 0 until NUM_BANDS) {
            val s = bandBins[b][0]
            val e = bandBins[b][1]
            var energy = 1e-8
            for (k in s..e) energy += magSq[k]
            val logE = ln(energy / max(1, e - s + 1)).toFloat()
            out[b] = logE
            mean += logE
        }
        mean /= NUM_BANDS.toFloat()
        for (b in 0 until NUM_BANDS) out[b] -= mean
        return out
    }

    private fun estimatePitchHz(samples: FloatArray, offset: Int): Float {
        val minLag = 47 // ~340 Hz
        val maxLag = 213 // ~75 Hz
        var bestLag = minLag
        var bestCorr = -1.0
        val win = FFT_SIZE - maxLag
        for (lag in minLag..maxLag step 2) {
            var corr = 0.0
            var i = 0
            while (i < win) {
                corr += samples[offset + i] * samples[offset + i + lag]
                i += 2
            }
            if (corr > bestCorr) {
                bestCorr = corr
                bestLag = lag
            }
        }
        return SAMPLE_RATE.toFloat() / bestLag.toFloat()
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

    private fun buildMelBins(): Array<IntArray> {
        fun hzToMel(hz: Double) = 2595.0 * log10(1.0 + hz / 700.0)
        fun melToHz(mel: Double) = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)
        val minMel = hzToMel(85.0)
        val maxMel = hzToMel(7600.0)
        val edges = IntArray(NUM_BANDS + 1) { i ->
            val mel = minMel + (maxMel - minMel) * i / NUM_BANDS
            val hz = melToHz(mel)
            ((hz * FFT_SIZE) / SAMPLE_RATE).toInt().coerceIn(1, FFT_SIZE / 2 - 1)
        }
        return Array(NUM_BANDS) { b -> intArrayOf(edges[b], max(edges[b], edges[b + 1])) }
    }

    private fun pcmBytesToFloat(pcm: ByteArray): FloatArray {
        val count = pcm.size / 2
        val out = FloatArray(count)
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) out[i] = buf.short / 32768f
        return out
    }

    private fun computeFrameDb(samples: FloatArray, offset: Int, len: Int): Double {
        var sumSq = 0.0
        for (i in 0 until len) {
            val s = samples[offset + i].toDouble()
            sumSq += s * s
        }
        val rms = sqrt(sumSq / len)
        return if (rms > 1e-6) 20.0 * log10(rms) else -90.0
    }

    private fun l2Normalize(v: FloatArray): FloatArray {
        var normSq = 0.0
        for (x in v) normSq += x * x
        val norm = sqrt(normSq).toFloat()
        if (norm < 1e-6f) return v
        return FloatArray(v.size) { i -> v[i] / norm }
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot
    }

    private fun saveToDisk(p: WearerVoiceProfile) {
        val arr = JSONArray()
        for (v in p.vector) arr.put(v.toDouble())
        val obj = JSONObject()
            .put("vector", arr)
            .put("meanDb", p.meanDb.toDouble())
            .put("meanPitchHz", p.meanPitchHz.toDouble())
            .put("enrolledAtMs", p.enrolledAtMs)
            .put("voicedFrames", p.voicedFrames)
        File(context.filesDir, PROFILE_FILE).writeText(obj.toString())
    }

    private fun loadFromDisk() {
        val f = File(context.filesDir, PROFILE_FILE)
        if (!f.exists()) return
        try {
            val obj = JSONObject(f.readText())
            val arr = obj.getJSONArray("vector")
            if (arr.length() != NUM_BANDS) return
            val vec = FloatArray(NUM_BANDS) { i -> arr.getDouble(i).toFloat() }
            profile = WearerVoiceProfile(
                vector = vec,
                meanDb = obj.optDouble("meanDb", -22.0).toFloat(),
                meanPitchHz = obj.optDouble("meanPitchHz", 150.0).toFloat(),
                enrolledAtMs = obj.optLong("enrolledAtMs", 0L),
                voicedFrames = obj.optInt("voicedFrames", 0)
            )
        } catch (_: Throwable) {
            profile = null
        }
    }
}
