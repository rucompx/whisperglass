package com.whisperglass.app.replay

import com.whisperglass.app.audio.Endpointing
import com.whisperglass.app.audio.LiveStreamGate
import com.whisperglass.app.audio.NeuralSpeakerVerifier
import com.whisperglass.app.audio.NeuralSpeechEnhancer
import com.whisperglass.app.audio.SileroVadEngine
import com.whisperglass.app.audio.SpeakerTracker
import com.whisperglass.app.audio.SpeechSegmentPipeline
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.log10
import kotlin.math.sqrt

/** One speech segment the pipeline cut out of the audio. */
data class ReplaySegment(
    /** Position in the replayed audio where the pipeline closed the segment. */
    val endMs: Int,
    /** Length of the clip that would go to Gemini. Null when the segment was blocked as the wearer. */
    val durationMs: Int?,
    val isNear: Boolean,
    /** Best CAM++ cosine similarity to the wearer profile, 0-100. 0 when no profile is enrolled. */
    val similarityPct: Int,
    val blockedAsWearer: Boolean
)

data class ReplayResult(val audioMs: Int, val segments: List<ReplaySegment>) {
    /** Segments that would be sent for translation. */
    val passed: List<ReplaySegment> get() = segments.filter { !it.blockedAsWearer }
    val blocked: List<ReplaySegment> get() = segments.filter { it.blockedAsWearer }
}

/** One clip as the translator would get it, in sending order. */
class SentClip(
    val seqId: Long,
    val speakerId: Int,
    /** First and last speech in the clip, as positions in the replayed audio. */
    val startMs: Int,
    val endMs: Int,
    /** Audio position where the (simulated) translator was free and took it. */
    val sentAtMs: Int,
    val durationMs: Int,
    val samples: FloatArray
)

/**
 * Runs recorded audio through the real on-device chain, off-device and faster than real time:
 * 140 Hz HPF -> GTCRN -> Silero VAD -> Turkish SOV endpointing -> CAM++ own-voice check -> queue.
 *
 * It uses the production classes with the bundled ONNX models. Only two things differ from the phone:
 * the clock is the audio position, and speaker verification runs inline instead of on a worker thread.
 * It stops where the network starts: nothing is sent to Gemini.
 */
class ReplayHarness(
    workDir: File,
    modelsDir: File = File("src/main/assets/models"),
    endpointing: Endpointing = Endpointing(),
    speakers: SpeakerTracker = SpeakerTracker()
) : AutoCloseable {

    companion object {
        private const val FRAME = SileroVadEngine.FRAME_SAMPLES
        private const val FRAME_MS = 32

        // The phone clock counts from boot and is never near 0. Start well above the 3.5 s sticky window.
        private const val CLOCK_ORIGIN_MS = 1_000_000L

        // Mirror of WearerVoiceEnrollmentSession.runAutoEnrollment. Keep in step with that file.
        private const val ENROLL_HPF_ALPHA = 0.967f
        private const val ENROLL_VAD_PROB = 0.40f
        private const val ENROLL_MIN_DB = -48
        private const val ENROLL_TARGET_FRAMES = 105
        private const val ENROLL_MIN_FRAMES = 42
        private const val ENROLL_EARLY_STOP_FRAMES = 70
        private const val ENROLL_TRAILING_SILENCE_FRAMES = 47
    }

    private val vad = SileroVadEngine(File(modelsDir, "silero_vad.onnx"))
    private val enrollVad = SileroVadEngine(File(modelsDir, "silero_vad.onnx"))
    private val enhancer = NeuralSpeechEnhancer(File(modelsDir, "gtcrn_simple.onnx"))
    val verifier = NeuralSpeakerVerifier(
        File(modelsDir, "campplus_int8.onnx"),
        File(workDir.apply { mkdirs() }, "wearer_profile.json")
    )

    private class SpeakerCheck(val isWearer: Boolean, val simPct: Int, val isNear: Boolean)

    private var audioClockMs = CLOCK_ORIGIN_MS
    private val newChecks = ArrayList<SpeakerCheck>()

    internal val pipeline = SpeechSegmentPipeline(
        vad = vad,
        speakerVerifier = verifier,
        speechEnhancer = enhancer,
        onVadMeter = { _, _, _ -> },
        onSpeakerChecked = { isWearer, simPct, isNear -> newChecks.add(SpeakerCheck(isWearer, simPct, isNear)) },
        onQueueDepthChanged = { },
        clock = { audioClockMs },
        verifyExecutor = Executor { it.run() },
        endpointing = endpointing,
        speakers = speakers
    )

    var voiceMatchThreshold: Float
        get() = pipeline.voiceMatchThreshold
        set(value) { pipeline.voiceMatchThreshold = value }

    var musicFilterEnabled: Boolean
        get() = pipeline.musicFilterEnabled
        set(value) { pipeline.musicFilterEnabled = value }

    /**
     * Enrolls the wearer from one recording, the way the in-app enrollment does:
     * 85 Hz HPF, Silero VAD speech frames only, no GTCRN, at most 3.36 s of speech.
     */
    fun enroll(samples16k: FloatArray, replaceExisting: Boolean, sameFilters: Boolean = false): Boolean {
        enrollVad.reset()
        if (sameFilters) enhancer.reset()
        val hpfAlpha = if (sameFilters) 0.946f else ENROLL_HPF_ALPHA
        val collected = ArrayList<FloatArray>(ENROLL_TARGET_FRAMES)
        var prevX = 0f
        var prevY = 0f
        var trailingSilence = 0
        var pos = 0
        while (pos + FRAME <= samples16k.size && collected.size < ENROLL_TARGET_FRAMES) {
            var filtered = FloatArray(FRAME)
            var sumSq = 0.0
            for (i in 0 until FRAME) {
                val x = samples16k[pos + i]
                val y = hpfAlpha * (prevY + x - prevX)
                prevX = x
                prevY = y
                filtered[i] = y
                sumSq += y * y
            }
            pos += FRAME
            val rms = sqrt(sumSq / FRAME)
            val db = if (rms > 1e-6) (20.0 * log10(rms)).toInt().coerceIn(-72, 0) else -72
            if (sameFilters) filtered = enhancer.processFrame512(filtered)
            val prob = enrollVad.processFrame(filtered)
            if (prob >= ENROLL_VAD_PROB && db >= ENROLL_MIN_DB) {
                collected.add(filtered)
                trailingSilence = 0
            } else if (collected.isNotEmpty()) {
                trailingSilence++
                if (collected.size >= ENROLL_EARLY_STOP_FRAMES && trailingSilence >= ENROLL_TRAILING_SILENCE_FRAMES) break
            }
        }
        if (collected.size < ENROLL_MIN_FRAMES) return false

        val speech = FloatArray(collected.size * FRAME)
        collected.forEachIndexed { i, f -> System.arraycopy(f, 0, speech, i * FRAME, FRAME) }
        return verifier.enrollCleanSpeech(speech, replaceExisting = replaceExisting)
    }

    /**
     * Replays one recording from a clean pipeline state. One second of silence is appended so the last
     * utterance reaches its 544 ms end-of-speech pause.
     */
    fun replay(samples16k: FloatArray, tailSilenceMs: Int = 1000): ReplayResult {
        val padded = samples16k.copyOf(samples16k.size + tailSilenceMs * 16)
        val segments = ArrayList<ReplaySegment>()
        pipeline.joinPieces = false // count the raw pieces; replayLive() measures the joined sentences
        pipeline.start()
        try {
            var pos = 0
            while (pos + FRAME <= padded.size) {
                val frame = padded.copyOfRange(pos, pos + FRAME)
                pos += FRAME
                audioClockMs += FRAME_MS
                newChecks.clear()
                pipeline.feedFrame512(frame)
                for (check in newChecks) {
                    // Verification ran inline, so a passed segment is already in the queue.
                    val queued = if (check.isWearer) null else pipeline.pollNextUtterance(0)
                    segments.add(
                        ReplaySegment(
                            endMs = pos / 16,
                            durationMs = queued?.durationMs,
                            isNear = check.isNear,
                            similarityPct = check.simPct,
                            blockedAsWearer = check.isWearer
                        )
                    )
                }
            }
        } finally {
            pipeline.stop()
        }
        return ReplayResult(audioMs = samples16k.size / 16, segments = segments)
    }

    /**
     * Replays one recording against a translator that is busy for a while after each clip, as on the phone:
     * [modelMs] until the whisper starts, then the whisper plays for [playbackFactor] x the clip length.
     * The next clip goes out [overlapMs] before the whisper ends (WHISPER_OVERLAP_MS in the service).
     */
    fun replayLive(
        samples16k: FloatArray,
        modelMs: Int = 900,
        playbackFactor: Double = 0.8,
        overlapMs: Int = 1500
    ): List<SentClip> {
        val sent = ArrayList<SentClip>()
        var freeAtMs = 0
        var whisperEndMs = 0
        var pos = 0
        val originMs = audioClockMs
        pipeline.joinPieces = true
        pipeline.start()
        try {
            val tailEnd = samples16k.size + 90 * 16000
            var idleSince = samples16k.size
            while (pos < tailEnd && (pos < samples16k.size || pos - idleSince < 3 * 16000)) {
                val frame = FloatArray(FRAME) { i -> if (pos + i < samples16k.size) samples16k[pos + i] else 0f }
                pos += FRAME
                audioClockMs += FRAME_MS
                pipeline.feedFrame512(frame)
                val nowMs = pos / 16
                if (pipeline.queueSize() > 0) idleSince = maxOf(idleSince, pos)
                if (nowMs < freeAtMs) continue
                val u = pipeline.pollNextUtterance(0) ?: continue
                val pcm = java.nio.ByteBuffer.wrap(u.pcm16kBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                sent.add(
                    SentClip(
                        seqId = u.seqId,
                        speakerId = u.speakerId,
                        startMs = (u.speechStartMs - originMs).toInt(),
                        endMs = (u.speechEndMs - originMs).toInt(),
                        sentAtMs = nowMs,
                        durationMs = u.durationMs,
                        samples = FloatArray(pcm.remaining()) { pcm.get(it) / 32768f }
                    )
                )
                whisperEndMs = maxOf(whisperEndMs, nowMs + modelMs) + (u.durationMs * playbackFactor).toInt()
                freeAtMs = maxOf(nowMs + modelMs, whisperEndMs - overlapMs)
            }
        } finally {
            pipeline.stop()
        }
        return sent
    }

    /** What the live translator gets: one continuous stream, sent while people speak. */
    class LiveStream(val samples: FloatArray, val chunksWithSpeech: Int, val speechFrames: Int, val mutedFrames: Int)

    fun replayStream(samples16k: FloatArray, tailSilenceMs: Int = 2000): LiveStream {
        val sent = java.io.ByteArrayOutputStream()
        var speechChunks = 0
        pipeline.live = LiveStreamGate(send = { pcm, hasSpeech ->
            sent.write(pcm)
            if (hasSpeech) speechChunks++
            true
        })
        pipeline.start()
        var speech = 0
        var muted = 0
        try {
            var pos = 0
            while (pos < samples16k.size + tailSilenceMs * 16) {
                val frame = FloatArray(FRAME) { i -> if (pos + i < samples16k.size) samples16k[pos + i] else 0f }
                pos += FRAME
                audioClockMs += FRAME_MS
                pipeline.feedFrame512(frame)
                if (pipeline.isTalking) {
                    speech++
                    if (pipeline.isWearerTalking) muted++
                }
            }
        } finally {
            pipeline.stop()
            pipeline.live = null
        }
        val pcm = java.nio.ByteBuffer.wrap(sent.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return LiveStream(FloatArray(pcm.remaining()) { pcm.get(it) / 32768f }, speechChunks, speech, muted)
    }

    override fun close() {
        pipeline.shutdown()
        vad.close()
        enrollVad.close()
        enhancer.close()
        verifier.close()
    }
}
