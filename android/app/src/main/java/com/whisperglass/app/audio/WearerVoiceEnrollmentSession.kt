package com.whisperglass.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

data class EnrollmentOutcome(
    val success: Boolean,
    val sessionCount: Int,
    val templateCount: Int,
    val speechDurationMs: Int,
    val message: String
)

data class LiveVoiceTestOutcome(
    val heardSpeech: Boolean,
    val score: NeuralVoiceScore,
    val capturedCleanSpeech: FloatArray?
)

/**
 * Effortless, live-matched Voice Enrollment & Instant Verification Engine (v2.1.0):
 * - Uses the EXACT same AudioSource (VOICE_RECOGNITION / SCO), AGC, 85 Hz High-Pass Filter,
 *   and Silero VAD v5 speech mask as live translation — ZERO acoustic channel mismatch!
 * - Auto-waits until you start speaking and fills progress ONLY on verified speech frames
 *   (no awkward countdown timer recording room silence!).
 */
class WearerVoiceEnrollmentSession(private val context: Context) {

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = SileroVadEngine.FRAME_SAMPLES // 512 = 32 ms
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val TARGET_ENROLL_SPEECH_FRAMES = 105 // 3.36 s of PURE verified speech
        private const val MIN_ENROLL_SPEECH_FRAMES = 42     // 1.34 s minimum fallback if user stops early
        private const val MAX_ENROLL_WAIT_MS = 14_000L
        private const val VAD_SPEECH_PROB = 0.40f
        private const val MIN_ENROLL_DB = -48
    }

    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    /**
     * Records pure Silero-VAD speech (using the exact live audio chain) and enrolls multi-window
     * CAM++ embeddings (full + 1st half + 2nd half + centroid).
     */
    @SuppressLint("MissingPermission")
    fun runAutoEnrollment(
        useBluetoothSco: Boolean,
        replaceExisting: Boolean,
        onProgress: (pct: Int, statusText: String, hearingVoice: Boolean) -> Unit
    ): EnrollmentOutcome {
        cancelled.set(false)
        val vad = SileroVadEngine(context)
        val verifier = NeuralSpeakerVerifier(context)
        var recorder: AudioRecord? = null
        var agc: AutomaticGainControl? = null

        try {
            val pair = openMatchedAudioRecord(useBluetoothSco)
            if (pair == null) {
                return EnrollmentOutcome(false, 0, 0, 0, "Mikrofon başlatılamadı.")
            }
            recorder = pair.first
            agc = pair.second

            val collected = ArrayList<FloatArray>(TARGET_ENROLL_SPEECH_FRAMES + 10)
            val rawBytes = ByteArray(FRAME_BYTES)
            val floatFrame = FloatArray(FRAME_SAMPLES)
            var hpfPrevX = 0f
            var hpfPrevY = 0f
            var trailingSilenceFrames = 0
            val startedAt = SystemClock.elapsedRealtime()

            onProgress(0, "Konuşmaya başlayın (TR + isterseniz 1 kısa İngilizce cümle)...", false)
            recorder.startRecording()

            while (!cancelled.get() && collected.size < TARGET_ENROLL_SPEECH_FRAMES) {
                if (SystemClock.elapsedRealtime() - startedAt > MAX_ENROLL_WAIT_MS) break

                var offset = 0
                while (offset < FRAME_BYTES && !cancelled.get()) {
                    val r = recorder.read(rawBytes, offset, FRAME_BYTES - offset)
                    if (r <= 0) break
                    offset += r
                }
                if (offset < FRAME_BYTES) continue

                val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
                var sumSq = 0.0
                val filtered = FloatArray(FRAME_SAMPLES)
                for (i in 0 until FRAME_SAMPLES) {
                    val x = bb.short / 32768f
                    val y = 0.967f * (hpfPrevY + x - hpfPrevX)
                    hpfPrevX = x
                    hpfPrevY = y
                    filtered[i] = y
                    floatFrame[i] = y
                    sumSq += y * y
                }
                val rms = sqrt(sumSq / FRAME_SAMPLES)
                val db = if (rms > 1e-6) (20.0 * log10(rms)).toInt().coerceIn(-72, 0) else -72
                val prob = vad.processFrame(floatFrame)
                val isSpeech = prob >= VAD_SPEECH_PROB && db >= MIN_ENROLL_DB

                if (isSpeech) {
                    collected.add(filtered)
                    trailingSilenceFrames = 0
                    val pct = ((collected.size * 92) / TARGET_ENROLL_SPEECH_FRAMES).coerceIn(2, 92)
                    val sec = String.format("%.1f", (collected.size * 32) / 1000f)
                    onProgress(pct, "Sesiniz alınıyor (${sec} sn) — doğal konuşmaya devam edin...", true)
                } else if (collected.isNotEmpty()) {
                    trailingSilenceFrames++
                    // If user already spoke >= 2.2s and then paused cleanly for 1.5s, finish automatically!
                    if (collected.size >= 70 && trailingSilenceFrames >= 47) {
                        break
                    }
                }
            }

            if (cancelled.get()) {
                return EnrollmentOutcome(false, verifier.enrolledSessions(), verifier.templateCount(), 0, "İptal edildi.")
            }

            if (collected.size < MIN_ENROLL_SPEECH_FRAMES) {
                return EnrollmentOutcome(
                    false,
                    verifier.enrolledSessions(),
                    verifier.templateCount(),
                    collected.size * 32,
                    "Yeterli konuşma algılanamadı. Normal sesle 3-4 saniye konuşarak tekrar deneyin."
                )
            }

            onProgress(96, "Nöral ses izi oluşturuluyor (WeSpeaker CAM++)...", false)
            val cleanAudio = concat(collected)
            val ok = verifier.enrollCleanSpeech(cleanAudio, replaceExisting = replaceExisting)
            return if (ok) {
                EnrollmentOutcome(
                    success = true,
                    sessionCount = verifier.enrolledSessions(),
                    templateCount = verifier.templateCount(),
                    speechDurationMs = collected.size * 32,
                    message = "Ses iziniz kaydedildi ✓"
                )
            } else {
                EnrollmentOutcome(false, verifier.enrolledSessions(), verifier.templateCount(), 0, "Ses izi çıkarılamadı.")
            }
        } finally {
            try { agc?.release() } catch (_: Throwable) {}
            try {
                recorder?.stop()
                recorder?.release()
            } catch (_: Throwable) {}
            vad.close()
            verifier.close()
        }
    }

    /**
     * Instant Live Verification Test: listens for ONE sentence (TR or EN), runs the exact same
     * Silero VAD + CAM++ verifier used in live mode, and returns the exact score + verdict!
     */
    @SuppressLint("MissingPermission")
    fun runSingleUtteranceTest(
        useBluetoothSco: Boolean,
        threshold: Float,
        onStatus: (text: String, hearingVoice: Boolean) -> Unit
    ): LiveVoiceTestOutcome {
        cancelled.set(false)
        val vad = SileroVadEngine(context)
        val verifier = NeuralSpeakerVerifier(context)
        var recorder: AudioRecord? = null
        var agc: AutomaticGainControl? = null

        try {
            val pair = openMatchedAudioRecord(useBluetoothSco)
                ?: return LiveVoiceTestOutcome(false, NeuralVoiceScore(false, 0f, 0, (threshold * 100).toInt()), null)
            recorder = pair.first
            agc = pair.second

            val collected = ArrayList<FloatArray>(100)
            val rawBytes = ByteArray(FRAME_BYTES)
            var hpfPrevX = 0f
            var hpfPrevY = 0f
            var inSpeech = false
            var silenceRun = 0
            val startedAt = SystemClock.elapsedRealtime()

            onStatus("Test için Türkçe veya İngilizce 1 cümle söyleyin...", false)
            recorder.startRecording()

            while (!cancelled.get() && collected.size < 95) {
                if (SystemClock.elapsedRealtime() - startedAt > 7500L) break

                var offset = 0
                while (offset < FRAME_BYTES && !cancelled.get()) {
                    val r = recorder.read(rawBytes, offset, FRAME_BYTES - offset)
                    if (r <= 0) break
                    offset += r
                }
                if (offset < FRAME_BYTES) continue

                val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
                var sumSq = 0.0
                val filtered = FloatArray(FRAME_SAMPLES)
                for (i in 0 until FRAME_SAMPLES) {
                    val x = bb.short / 32768f
                    val y = 0.967f * (hpfPrevY + x - hpfPrevX)
                    hpfPrevX = x
                    hpfPrevY = y
                    filtered[i] = y
                    sumSq += y * y
                }
                val rms = sqrt(sumSq / FRAME_SAMPLES)
                val db = if (rms > 1e-6) (20.0 * log10(rms)).toInt().coerceIn(-72, 0) else -72
                val prob = vad.processFrame(filtered)
                val isSpeech = prob >= (if (inSpeech) 0.28f else 0.40f) && db >= -50

                if (isSpeech) {
                    inSpeech = true
                    silenceRun = 0
                    collected.add(filtered)
                    onStatus("Dinleniyor...", true)
                } else if (inSpeech) {
                    silenceRun++
                    if (silenceRun >= 16 && collected.size >= 14) break
                }
            }

            if (collected.size < 12) {
                return LiveVoiceTestOutcome(false, NeuralVoiceScore(false, 0f, 0, (threshold * 100).toInt()), null)
            }

            onStatus("Nöral karşılaştırma yapılıyor...", false)
            val cleanAudio = concat(collected)
            val score = verifier.verifyCleanSpeech(cleanAudio, baseThreshold = threshold, stickyTurnBoost = false)
            return LiveVoiceTestOutcome(true, score, cleanAudio)
        } finally {
            try { agc?.release() } catch (_: Throwable) {}
            try {
                recorder?.stop()
                recorder?.release()
            } catch (_: Throwable) {}
            vad.close()
            verifier.close()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openMatchedAudioRecord(useBluetoothSco: Boolean): Pair<AudioRecord, AutomaticGainControl?>? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val recBuf = max(minBuf * 2, FRAME_BYTES * 8)
        val preferredSource = if (useBluetoothSco) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val rec = createRecord(preferredSource, recBuf) ?: createRecord(MediaRecorder.AudioSource.MIC, recBuf)
            ?: return null
        val agc = try {
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true }
            } else null
        } catch (_: Throwable) {
            null
        }
        return Pair(rec, agc)
    }

    @SuppressLint("MissingPermission")
    private fun createRecord(source: Int, bufSize: Int): AudioRecord? {
        return try {
            val r = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (r.state == AudioRecord.STATE_INITIALIZED) r else {
                r.release()
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun concat(frames: List<FloatArray>): FloatArray {
        val out = FloatArray(frames.size * FRAME_SAMPLES)
        var off = 0
        for (f in frames) {
            System.arraycopy(f, 0, out, off, FRAME_SAMPLES)
            off += FRAME_SAMPLES
        }
        return out
    }
}
