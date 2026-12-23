package com.whisperglass.app.audio

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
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
    val enrolledAtMs: Long,
    val voicedFrames: Int
)

/**
 * Lightweight on-device speaker verification for wearer own-voice suppression:
 * - 512-point Radix-2 FFT + 16-band Log-Mel spectral envelope + Pitch/ZCR + Spectral Centroid (18 dims)
 * - Runs in <1.5 ms per 100 ms PCM chunk (16 kHz 16-bit mono)
 * - Saves both acoustic voiceprint JSON and a 16 kHz WAV clip for Gemini Live reference calibration
 */
class WearerVoiceMatcher(private val context: Context) {

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FFT_SIZE = 512
        private const val HOP_SIZE = 256
        private const val NUM_BANDS = 16
        private const val FEATURE_DIM = 18 // 16 log-mel + normalized pitch + spectral centroid
        private const val PROFILE_FILE = "wearer_voice_profile.json"
        private const val SAMPLE_WAV_FILE = "wearer_voice_sample.wav"
    }

    private val hann = FloatArray(FFT_SIZE) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
    }

    // Precompute mel filterbank bin ranges for 16 bands from 85 Hz to 7600 Hz
    private val bandBins: Array<IntArray> = buildMelBins()

    @Volatile
    private var profile: WearerVoiceProfile? = null

    // Smoothed rolling similarity window (last 3 voiced chunks) + hangover
    private val recentSims = ArrayDeque<Float>(4)
    private var lastWearerHitMs = 0L

    init {
        loadFromDisk()
    }

    fun hasProfile(): Boolean = profile != null

    fun getProfile(): WearerVoiceProfile? = profile

    fun getReferenceWavBase64(): String? {
        val f = File(context.filesDir, SAMPLE_WAV_FILE)
        if (!f.exists() || f.length() < 1000) return null
        return try {
            Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        }
    }

    fun clearProfile() {
        profile = null
        recentSims.clear()
        File(context.filesDir, PROFILE_FILE).delete()
        File(context.filesDir, SAMPLE_WAV_FILE).delete()
    }

    fun resetLiveState() {
        synchronized(recentSims) {
            recentSims.clear()
        }
        lastWearerHitMs = 0L
    }

    /**
     * Enrolls the wearer's voice from raw 16 kHz 16-bit LE mono PCM recorded over ~4-5 seconds.
     * Returns the enrolled profile, or null if not enough voiced speech was detected.
     */
    fun enrollFromPcm16k(pcmBytes: ByteArray): WearerVoiceProfile? {
        val samples = pcmBytesToFloat(pcmBytes)
        if (samples.size < FFT_SIZE * 4) return null

        val sumVec = FloatArray(FEATURE_DIM)
        var voicedCount = 0
        var dbSum = 0.0
        val voicedSamples = ByteArrayOutputStream()

        var pos = 0
        while (pos + FFT_SIZE <= samples.size) {
            val frameDb = computeFrameDb(samples, pos, FFT_SIZE)
            if (frameDb > -38.0) {
                val feat = extractFrameFeatures(samples, pos)
                for (i in 0 until FEATURE_DIM) sumVec[i] += feat[i]
                dbSum += frameDb
                voicedCount++

                // Collect up to 3.5 seconds of clean voiced audio for Gemini Live calibration
                if (voicedSamples.size() < SAMPLE_RATE * 2 * 35 / 10) {
                    val startByte = pos * 2
                    val lenBytes = min(HOP_SIZE * 2, pcmBytes.size - startByte)
                    if (lenBytes > 0) voicedSamples.write(pcmBytes, startByte, lenBytes)
                }
            }
            pos += HOP_SIZE
        }

        if (voicedCount < 18) {
            return null // Too quiet / user didn't speak enough
        }

        for (i in 0 until FEATURE_DIM) sumVec[i] /= voicedCount.toFloat()
        val normVec = l2Normalize(sumVec)
        val meanDb = (dbSum / voicedCount).toFloat()

        val created = WearerVoiceProfile(
            vector = normVec,
            meanDb = meanDb,
            enrolledAtMs = System.currentTimeMillis(),
            voicedFrames = voicedCount
        )
        profile = created
        saveToDisk(created, voicedSamples.toByteArray())
        resetLiveState()
        return created
    }

    /**
     * Matches a live 100 ms 16 kHz PCM chunk against the enrolled wearer voiceprint.
     * threshold: 0.75f .. 0.95f (default 0.85f).
     */
    fun matchLiveChunk(pcmBytes: ByteArray, threshold: Float): VoiceMatchResult {
        val p = profile ?: return VoiceMatchResult(false, 0, false)
        val samples = pcmBytesToFloat(pcmBytes)
        if (samples.size < FFT_SIZE) return VoiceMatchResult(false, 0, false)

        val sumVec = FloatArray(FEATURE_DIM)
        var voiced = 0
        var dbSum = 0.0

        var pos = 0
        while (pos + FFT_SIZE <= samples.size) {
            val db = computeFrameDb(samples, pos, FFT_SIZE)
            if (db > -44.0) {
                val feat = extractFrameFeatures(samples, pos)
                for (i in 0 until FEATURE_DIM) sumVec[i] += feat[i]
                dbSum += db
                voiced++
            }
            pos += HOP_SIZE
        }

        val now = System.currentTimeMillis()
        if (voiced == 0) {
            val stillInHangover = (now - lastWearerHitMs) < 550L
            return VoiceMatchResult(isWearer = stillInHangover, similarityPct = 0, isVoiced = false)
        }

        for (i in 0 until FEATURE_DIM) sumVec[i] /= voiced.toFloat()
        val liveVec = l2Normalize(sumVec)
        var sim = cosineSimilarity(liveVec, p.vector).coerceIn(0f, 1f)

        // Proximity boost/penalty: wearer's own mouth is consistently closer to mic than a distant speaker
        val chunkDb = (dbSum / voiced).toFloat()
        val dbDelta = chunkDb - p.meanDb
        if (dbDelta < -14f) {
            // Much quieter than wearer's enrolled close voice -> likely someone further away
            sim *= 0.88f
        }

        val smoothedSim = synchronized(recentSims) {
            if (recentSims.size >= 3) recentSims.removeFirst()
            recentSims.addLast(sim)
            var s = 0f
            for (v in recentSims) s += v
            s / recentSims.size
        }

        val matched = smoothedSim >= threshold
        if (matched) {
            lastWearerHitMs = now
        }
        val hangoverActive = matched || (now - lastWearerHitMs) < 650L
        return VoiceMatchResult(
            isWearer = hangoverActive,
            similarityPct = (smoothedSim * 100f).toInt().coerceIn(0, 100),
            isVoiced = true
        )
    }

    private fun extractFrameFeatures(samples: FloatArray, offset: Int): FloatArray {
        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        var zcrCount = 0

        for (i in 0 until FFT_SIZE) {
            val s = samples[offset + i]
            re[i] = s * hann[i]
            if (i > 0 && ((s >= 0f && samples[offset + i - 1] < 0f) || (s < 0f && samples[offset + i - 1] >= 0f))) {
                zcrCount++
            }
        }

        fftRadix2(re, im)

        val half = FFT_SIZE / 2
        val magSq = FloatArray(half)
        var weightedFreqSum = 0.0
        var magSum = 0.0
        for (k in 1 until half) {
            val pwr = re[k] * re[k] + im[k] * im[k]
            magSq[k] = pwr
            val m = sqrt(pwr.toDouble())
            weightedFreqSum += k * m
            magSum += m
        }

        val out = FloatArray(FEATURE_DIM)
        var bandMean = 0f
        for (b in 0 until NUM_BANDS) {
            val startBin = bandBins[b][0]
            val endBin = bandBins[b][1]
            var energy = 1e-8
            for (k in startBin..endBin) {
                energy += magSq[k]
            }
            val logE = ln(energy / max(1, endBin - startBin + 1)).toFloat()
            out[b] = logE
            bandMean += logE
        }
        bandMean /= NUM_BANDS.toFloat()
        // Zero-mean spectral shape (makes fingerprint volume-invariant!)
        for (b in 0 until NUM_BANDS) {
            out[b] -= bandMean
        }

        // Feature 16: Normalized pitch estimate via lightweight autocorrelation (75 Hz - 340 Hz)
        val pitchHz = estimatePitchHz(samples, offset)
        out[16] = ((pitchHz - 160f) / 100f).coerceIn(-1.5f, 2.0f)

        // Feature 17: Normalized spectral centroid + ZCR blend
        val centroidNorm = if (magSum > 1e-6) ((weightedFreqSum / magSum) / half).toFloat() else 0f
        val zcrNorm = zcrCount.toFloat() / FFT_SIZE.toFloat()
        out[17] = (centroidNorm * 2.0f + zcrNorm * 2.0f) - 0.6f

        return out
    }

    private fun estimatePitchHz(samples: FloatArray, offset: Int): Float {
        // 16000 / 340 ≈ 47, 16000 / 75 ≈ 213
        val minLag = 47
        val maxLag = 213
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
        return Array(NUM_BANDS) { b ->
            val start = edges[b]
            val end = max(start, edges[b + 1])
            intArrayOf(start, end)
        }
    }

    private fun pcmBytesToFloat(pcm: ByteArray): FloatArray {
        val count = pcm.size / 2
        val out = FloatArray(count)
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            out[i] = buf.short / 32768f
        }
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

    private fun saveToDisk(p: WearerVoiceProfile, voicedPcm: ByteArray) {
        val arr = JSONArray()
        for (v in p.vector) arr.put(v.toDouble())
        val obj = JSONObject()
            .put("vector", arr)
            .put("meanDb", p.meanDb.toDouble())
            .put("enrolledAtMs", p.enrolledAtMs)
            .put("voicedFrames", p.voicedFrames)
        File(context.filesDir, PROFILE_FILE).writeText(obj.toString())

        if (voicedPcm.size >= SAMPLE_RATE) {
            File(context.filesDir, SAMPLE_WAV_FILE).writeBytes(wrapAsWav16kMono(voicedPcm))
        }
    }

    private fun loadFromDisk() {
        val f = File(context.filesDir, PROFILE_FILE)
        if (!f.exists()) return
        try {
            val obj = JSONObject(f.readText())
            val arr = obj.getJSONArray("vector")
            if (arr.length() != FEATURE_DIM) return
            val vec = FloatArray(FEATURE_DIM) { i -> arr.getDouble(i).toFloat() }
            profile = WearerVoiceProfile(
                vector = vec,
                meanDb = obj.optDouble("meanDb", -22.0).toFloat(),
                enrolledAtMs = obj.optLong("enrolledAtMs", 0L),
                voicedFrames = obj.optInt("voicedFrames", 0)
            )
        } catch (_: Throwable) {
            profile = null
        }
    }

    private fun wrapAsWav16kMono(pcmData: ByteArray): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = SAMPLE_RATE * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(totalDataLen)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM chunk size
        header.putShort(1) // PCM format
        header.putShort(1) // Mono
        header.putInt(SAMPLE_RATE)
        header.putInt(byteRate)
        header.putShort(2) // Block align
        header.putShort(16) // Bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmData.size)

        val out = ByteArray(44 + pcmData.size)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcmData, 0, out, 44, pcmData.size)
        return out
    }
}
