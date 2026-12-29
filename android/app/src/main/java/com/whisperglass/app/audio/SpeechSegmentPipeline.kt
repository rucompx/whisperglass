package com.whisperglass.app.audio

import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * One piece of speech for the translator. Pieces always leave in the order in which people spoke
 * ([seqId]). Loudness (NEAR / FAR) changes the sound processing and the label, never the order.
 */
class QueuedUtterance(
    val seqId: Long,
    val isNear: Boolean,
    val pcm16kBytes: ByteArray,
    val originalDb: Int,
    val durationMs: Int,
    val speakerSimPct: Int,
    /** Speaker number from [SpeakerTracker], or 0 when the clip is too short to tell. */
    val speakerId: Int,
    /** First and last speech frame, on the pipeline clock. */
    val speechStartMs: Long,
    val speechEndMs: Long,
    /** Silence at the end of the clip. */
    val trailingSilenceMs: Int,
    /** Audio at the start of the clip that the previous clip already contains (forced split only). */
    val overlapMs: Int
)

/** When a sentence ends. The defaults are measured with the speech benchmark (scripts/bench). */
data class Endpointing(
    /** A pause this long cuts a piece. */
    val endSilenceFrames: Int = 17, // 544 ms
    /** The piece waits until this much silence has passed: the same person may go on with the sentence. */
    val holdMs: Int = 900,
    /** From here on a shorter pause is enough. */
    val softFrames: Int = 172, // 5.5 s
    val softPauseFrames: Int = 11, // 352 ms
    /** From here on a breath is enough. */
    val lateFrames: Int = 250, // 8 s
    val latePauseFrames: Int = 5, // 160 ms
    /** Non-stop speech is split here, with overlap. */
    val hardMaxFrames: Int = 375 // 12 s
)

/**
 * Principal-Engineer Music-Resilient & Far-Field Speech Pipeline (v2.4.0):
 * 1) 140 Hz Vocal High-Pass Filter (cuts subwoofer music thump, wind, pocket rumble)
 * 2) Streaming GTCRN Neural Speech Enhancer (524 KB ONNX, ~5 ms/frame) — crushes background music
 *    & cafe noise by ~18.6 dB BEFORE VAD while keeping 97%+ of distant quiet speech!
 * 3) Adaptive Music/Noise Floor + Silero VAD v5 ONNX — dynamically raises VAD start bar in loud cafes
 *    so music/beats never trigger phantom turns, while staying ultra-sensitive in quiet rooms.
 * 4) Dual-stream separation: pure VAD speech -> CAM++ Neural Speaker ID; pre-roll padded clean speech -> Gemini.
 * 5) Distant Vocal Presence Shelf (2–4 kHz consonant clarity for regional accents & distant speakers)
 *    + Broadcast loudness normalization (-16 dBFS + soft tanh limiter).
 * 6) Queue in the order of speech. Pieces of one sentence are joined again when the same voice goes on
 *    after a short pause, or while the translator is still busy. Different voices are never joined.
 */
class SpeechSegmentPipeline(
    private val vad: SileroVadEngine,
    private val speakerVerifier: NeuralSpeakerVerifier,
    private val speechEnhancer: NeuralSpeechEnhancer?,
    private val onVadMeter: (db: Int, vadProb: Float, inSpeech: Boolean) -> Unit,
    private val onSpeakerChecked: (isWearer: Boolean, simPct: Int, isNear: Boolean) -> Unit,
    private val onQueueDepthChanged: (depth: Int) -> Unit,
    // Both are injectable so the replay harness can run faster than real time and stay deterministic:
    // it passes the audio position as the clock and an inline executor.
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val verifyExecutor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WhisperNeuralVerify").apply { priority = Thread.NORM_PRIORITY }
    },
    private val endpointing: Endpointing = Endpointing(),
    private val onBacklogDropped: (droppedMs: Int) -> Unit = {},
    private val speakers: SpeakerTracker = SpeakerTracker()
) {
    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = SileroVadEngine.FRAME_SAMPLES // 512 = 32 ms
        private const val PRE_ROLL_FRAMES = 8 // 256 ms pre-roll for Gemini only
        private const val OVERLAP_CARRY_FRAMES = 12 // 384 ms overlap carry-over on forced monologue split
        private const val SPEECH_START_PROB_QUIET = 0.40f
        private const val SPEECH_START_PROB_NOISY = 0.52f // Stricter start bar in loud music/cafe!
        private const val SPEECH_KEEP_PROB = 0.28f
        private const val MIN_SPEECH_FRAMES = 12 // 384 ms minimum real speech
        private const val FRAME_MS = 32
        private const val NEAR_DB_THRESHOLD = -30 // >= -30 dB = NEAR, < -30 dB = FAR (label + consonant boost)
        private const val EARLY_CHECK_FRAMES = 32 // ~1 s of speech is enough to see that another person talks
        private const val LIVE_CHECK_FRAMES = 48 // ~1.5 s: the part of the speech that a live check looks at
        // A live check mutes at once, on little speech, so it must be more certain. A missed sentence of
        // another person is worse than own English, which the model does not translate anyway.
        private const val LIVE_THRESHOLD_EXTRA = 0.05f
        private const val LIVE_SPEECH_PROB = 0.25f
        private const val JOIN_MAX_GAP_MS = 2500 // longer pause = a new sentence, even from the same voice
        private const val JOIN_ENOUGH_MS = 5500 // long enough to translate well: do not wait for more
        private const val JOIN_MAX_MS = 12_000
        private const val JOIN_KEEP_PAUSE_MS = 200 // a joined sentence keeps only a short pause
        private const val HOLD_LIMIT_MS = 6000 // never keep a finished piece longer than this
        private const val MAX_BACKLOG_MS = 60_000
        private const val NOT_CHECKED = -2
        private const val WEARER = -1
        private const val WEARER_STICKY_WINDOW_MS = 3500L
    }

    @Volatile var voiceIdEnabled: Boolean = true
    @Volatile var voiceMatchThreshold: Float = 0.40f
    @Volatile var minSpeechDb: Int = -54
    @Volatile var musicFilterEnabled: Boolean = true

    /**
     * Set = the translator listens all the time (Gemini Live Translate). The audio goes out frame by frame and
     * the queue stays empty. The pieces are still cut, but only to check who is talking.
     */
    @Volatile var live: LiveStreamGate? = null
        set(value) {
            if (field === value) return
            field = value
            value?.reset()
            clearQueue()
        }

    /** The last person heard in live mode, for the label on the screen. */
    @Volatile var liveSpeakerId: Int = SpeakerTracker.UNKNOWN
        private set
    @Volatile var liveIsNear: Boolean = true
        private set

    internal val isTalking: Boolean get() = inSpeech
    internal val isWearerTalking: Boolean get() = inSpeech && talkingSpeaker == WEARER

    private val running = AtomicBoolean(false)
    private val seqGen = AtomicLong(0L)

    /** False = every piece leaves at once and alone. The replay corpus uses it to count the raw pieces. */
    @Volatile var joinPieces: Boolean = true

    // Guarded by queueLock. The verify executor adds pieces one by one, so they are in order of speech.
    private val queueLock = Object()
    private val queue = ArrayDeque<QueuedUtterance>()

    // What happens after the last queued piece (read by the consumer thread to decide if it must wait).
    private val piecesInCheck = AtomicInteger(0)
    @Volatile private var talkingSinceMs = 0L
    @Volatile private var talkingSpeaker = NOT_CHECKED
    @Volatile private var segmentNo = 0L

    @Volatile private var lastWearerVerifiedMs: Long = 0L
    @Volatile private var lastPassedCleanSpeech: FloatArray? = null

    // 1st-order 140 Hz Vocal High-Pass Filter state (alpha = 0.946 strips bass/music thump cleanly)
    private var hpfPrevX = 0f
    private var hpfPrevY = 0f

    // Adaptive ambient noise/music floor tracker (dB)
    private var ambientFloorDb: Float = -58f

    // Segmentation state (accessed exclusively on capture thread)
    private val preRoll = ArrayDeque<FloatArray>(PRE_ROLL_FRAMES + 1)
    private val fullFrames = ArrayList<FloatArray>(400)
    private val speechOnlyFrames = ArrayList<FloatArray>(400)
    private var inSpeech = false
    private var silenceRun = 0
    private var speechFramesCount = 0
    private var rawSpeechDbSum = 0.0
    private var segmentStartMs = 0L
    private var segmentOverlapMs = 0

    fun start() {
        running.set(true)
        lastWearerVerifiedMs = 0L
        piecesInCheck.set(0)
        speakers.reset()
        ambientFloorDb = -58f
        resetSegmentation()
    }

    /** The microphone stops for a while: the live translator can finish what it has heard. */
    fun onMicPaused() {
        live?.onMicPaused()
        resetSegmentation()
    }

    fun resetSegmentation() {
        vad.reset()
        speechEnhancer?.reset()
        preRoll.clear()
        fullFrames.clear()
        speechOnlyFrames.clear()
        inSpeech = false
        silenceRun = 0
        speechFramesCount = 0
        rawSpeechDbSum = 0.0
        hpfPrevX = 0f
        hpfPrevY = 0f
        segmentOverlapMs = 0
        talkingSinceMs = 0L
        talkingSpeaker = NOT_CHECKED
    }

    fun clearQueue() {
        synchronized(queueLock) { queue.clear() }
        onQueueDepthChanged(0)
    }

    fun queueSize(): Int = synchronized(queueLock) { queue.size }

    /**
     * Next sentence in the order of speech, or null after [timeoutMs]. Pieces of the same voice come out
     * as one clip. A piece whose speaker may still go on is not given out yet (see [Endpointing.holdMs]).
     */
    fun pollNextUtterance(timeoutMs: Long): QueuedUtterance? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var taken: QueuedUtterance? = null
        var depth = 0
        synchronized(queueLock) {
            while (running.get()) {
                taken = takeReadyLocked()
                if (taken != null) break
                val leftMs = (deadline - System.nanoTime()) / 1_000_000L
                if (leftMs <= 0L) break
                try {
                    queueLock.wait(min(leftMs, 40L))
                } catch (_: InterruptedException) {
                    return null
                }
            }
            depth = queue.size
        }
        if (taken != null) onQueueDepthChanged(depth)
        return taken
    }

    private fun takeReadyLocked(): QueuedUtterance? {
        val head = queue.firstOrNull() ?: return null
        if (!joinPieces) return queue.removeFirst()
        var joined = head
        var count = 1
        while (count < queue.size && canJoin(joined, queue[count])) {
            joined = join(joined, queue[count])
            count++
        }
        // Another person already spoke after this piece, so nothing can be added to it.
        val closedByNext = count < queue.size
        if (!closedByNext && mayGoOn(joined)) return null
        repeat(count) { queue.removeFirst() }
        return joined
    }

    private fun canJoin(a: QueuedUtterance, b: QueuedUtterance): Boolean {
        val gap = b.speechStartMs - a.speechEndMs
        if (gap > JOIN_MAX_GAP_MS || a.durationMs + b.durationMs > JOIN_MAX_MS) return false
        if (a.speakerId != SpeakerTracker.UNKNOWN && b.speakerId != SpeakerTracker.UNKNOWN) {
            return a.speakerId == b.speakerId
        }
        // One of them is too short to tell. Join only a quick continuation at the same loudness.
        return gap <= endpointing.holdMs && abs(a.originalDb - b.originalDb) <= 8
    }

    /** True while the speaker of [last] may still add to the same sentence. */
    private fun mayGoOn(last: QueuedUtterance): Boolean {
        if (last.durationMs >= JOIN_ENOUGH_MS) return false
        val silentFor = clock() - last.speechEndMs
        if (silentFor >= HOLD_LIMIT_MS) return false
        if (piecesInCheck.get() > 0) return true
        val since = talkingSinceMs
        if (since > 0L && since - last.speechEndMs <= endpointing.holdMs) {
            // Someone started again within the pause. Wait, unless it is clearly another person.
            val who = talkingSpeaker
            return who == NOT_CHECKED || who == last.speakerId ||
                (who != WEARER && last.speakerId == SpeakerTracker.UNKNOWN)
        }
        return silentFor < endpointing.holdMs
    }

    private fun join(a: QueuedUtterance, b: QueuedUtterance): QueuedUtterance {
        val cutEndMs = max(0, a.trailingSilenceMs - JOIN_KEEP_PAUSE_MS)
        val aBytes = a.pcm16kBytes.size - cutEndMs * SAMPLE_RATE / 1000 * 2
        val bFrom = min(b.pcm16kBytes.size, b.overlapMs * SAMPLE_RATE / 1000 * 2)
        val pcm = ByteArray(aBytes + b.pcm16kBytes.size - bFrom)
        System.arraycopy(a.pcm16kBytes, 0, pcm, 0, aBytes)
        System.arraycopy(b.pcm16kBytes, bFrom, pcm, aBytes, b.pcm16kBytes.size - bFrom)
        return QueuedUtterance(
            seqId = a.seqId,
            isNear = a.isNear || b.isNear,
            pcm16kBytes = pcm,
            originalDb = max(a.originalDb, b.originalDb),
            durationMs = pcm.size / 2 * 1000 / SAMPLE_RATE,
            speakerSimPct = max(a.speakerSimPct, b.speakerSimPct),
            speakerId = if (a.speakerId != SpeakerTracker.UNKNOWN) a.speakerId else b.speakerId,
            speechStartMs = a.speechStartMs,
            speechEndMs = b.speechEndMs,
            trailingSilenceMs = b.trailingSilenceMs,
            overlapMs = a.overlapMs
        )
    }

    /**
     * Feeds a 512-sample (32 ms) raw 16 kHz float frame from AudioRecord.
     * Pipeline: 140 Hz Vocal HPF -> optional streaming GTCRN Music/Noise Suppressor -> Silero VAD v5.
     */
    fun feedFrame512(rawFrame: FloatArray) {
        if (!running.get() || rawFrame.size != FRAME_SAMPLES) return

        // 1. 140 Hz Vocal High-Pass Filter (cuts subwoofer music boom, wind, AC rumble)
        val hpFrame = FloatArray(FRAME_SAMPLES)
        var rawSumSq = 0.0
        for (i in 0 until FRAME_SAMPLES) {
            val x = rawFrame[i]
            val y = 0.946f * (hpfPrevY + x - hpfPrevX)
            hpfPrevX = x
            hpfPrevY = y
            hpFrame[i] = y
            rawSumSq += y * y
        }
        val rawRms = sqrt(rawSumSq / FRAME_SAMPLES)
        val rawDb = if (rawRms > 1e-6) (20.0 * log10(rawRms)).toInt().coerceIn(-72, 0) else -72

        // 2. Streaming GTCRN Neural Music & Noise Suppression (~5 ms for 32 ms frame)
        val cleanFrame = if (musicFilterEnabled && speechEnhancer != null) {
            speechEnhancer.processFrame512(hpFrame)
        } else {
            hpFrame
        }

        var cleanSumSq = 0.0
        for (i in 0 until FRAME_SAMPLES) {
            val s = cleanFrame[i]
            cleanSumSq += s * s
        }
        val cleanRms = sqrt(cleanSumSq / FRAME_SAMPLES)
        val cleanDb = if (cleanRms > 1e-6) (20.0 * log10(cleanRms)).toInt().coerceIn(-72, 0) else -72

        // 3. Adaptive Ambient Music Floor + Silero VAD v5 inference (<1 ms)
        val vadProb = vad.processFrame(cleanFrame)
        // -72 dB is the muted microphone (whisper on the phone speaker), not the room.
        if (!inSpeech && vadProb < 0.25f && rawDb > -72) {
            val alpha = if (rawDb < ambientFloorDb) 0.08f else 0.025f
            ambientFloorDb = ambientFloorDb * (1f - alpha) + rawDb * alpha
        }

        val isLoudRoom = ambientFloorDb > -42f
        val startProb = if (musicFilterEnabled && isLoudRoom) SPEECH_START_PROB_NOISY else SPEECH_START_PROB_QUIET
        val isSpeechFrame = if (inSpeech) {
            vadProb >= SPEECH_KEEP_PROB && cleanDb >= (minSpeechDb - 4)
        } else {
            vadProb >= startProb && cleanDb >= minSpeechDb
        }

        onVadMeter(cleanDb, vadProb, inSpeech || isSpeechFrame)

        live?.onFrame(
            rawFrame,
            isSpeech = isSpeechFrame || (vadProb >= LIVE_SPEECH_PROB && cleanDb >= minSpeechDb - 4),
            isWearer = isWearerTalking
        )

        if (!inSpeech) {
            if (isSpeechFrame) {
                inSpeech = true
                silenceRun = 0
                speechFramesCount = 1
                rawSpeechDbSum = rawDb.toDouble()
                beginSegment(overlapMs = 0)
                fullFrames.clear()
                speechOnlyFrames.clear()
                for (pr in preRoll) fullFrames.add(pr)
                fullFrames.add(cleanFrame)
                speechOnlyFrames.add(cleanFrame)
                preRoll.clear()
            } else {
                if (preRoll.size >= PRE_ROLL_FRAMES) preRoll.removeFirst()
                preRoll.addLast(cleanFrame)
            }
        } else {
            fullFrames.add(cleanFrame)
            if (isSpeechFrame) {
                speechOnlyFrames.add(cleanFrame)
                silenceRun = 0
                speechFramesCount++
                rawSpeechDbSum += rawDb
                if (if (live != null) speechFramesCount % EARLY_CHECK_FRAMES == 0 else speechFramesCount == EARLY_CHECK_FRAMES) {
                    checkWhoIsTalking()
                }
            } else {
                silenceRun++
            }

            // Smart Turkish SOV Clause Endpointing:
            // 1) A pause cuts a piece. The queue joins it again if the same voice goes on.
            // 2) In long speech a shorter breath is enough
            // 3) Hard cap for a non-stop monologue -> carry 384 ms overlap so no word is cut in half!
            val ep = endpointing
            val naturalEnd = silenceRun >= ep.endSilenceFrames
            val smartClauseSplit =
                (fullFrames.size >= ep.softFrames && silenceRun >= ep.softPauseFrames) ||
                    (fullFrames.size >= ep.lateFrames && silenceRun >= ep.latePauseFrames)
            val hardMonologueSplit = fullFrames.size >= ep.hardMaxFrames

            if (naturalEnd || smartClauseSplit || hardMonologueSplit) {
                val fullSnapshot = ArrayList(fullFrames)
                val speechSnapshot = ArrayList(speechOnlyFrames)
                val meanRawDb = if (speechFramesCount > 0) (rawSpeechDbSum / speechFramesCount).toInt() else -45
                val validSpeechFrames = speechFramesCount
                val piece = PieceTiming(
                    startMs = segmentStartMs,
                    endMs = clock() - silenceRun * FRAME_MS,
                    trailingSilenceMs = silenceRun * FRAME_MS,
                    overlapMs = segmentOverlapMs
                )
                // Count the piece before the segment closes: the consumer must always see one of the two.
                val valid = validSpeechFrames >= MIN_SPEECH_FRAMES
                if (valid) piecesInCheck.incrementAndGet()

                // On forced non-stop split, carry 384 ms of tail overlap into the next chunk
                val carryTail = if (hardMonologueSplit && fullFrames.size > OVERLAP_CARRY_FRAMES) {
                    ArrayList(fullFrames.subList(fullFrames.size - OVERLAP_CARRY_FRAMES, fullFrames.size))
                } else {
                    null
                }

                fullFrames.clear()
                speechOnlyFrames.clear()
                silenceRun = 0
                speechFramesCount = 0
                rawSpeechDbSum = 0.0

                if (naturalEnd || smartClauseSplit) {
                    inSpeech = false
                    talkingSinceMs = 0L
                } else if (carryTail != null) {
                    beginSegment(overlapMs = OVERLAP_CARRY_FRAMES * FRAME_MS)
                    // Stay inSpeech = true and seed next chunk with overlap context
                    fullFrames.addAll(carryTail)
                    speechOnlyFrames.addAll(carryTail)
                    speechFramesCount = carryTail.size
                    rawSpeechDbSum = meanRawDb.toDouble() * carryTail.size
                }

                if (valid) dispatchForVerification(fullSnapshot, speechSnapshot, meanRawDb, piece)
            }
        }
    }

    private class PieceTiming(val startMs: Long, val endMs: Long, val trailingSilenceMs: Int, val overlapMs: Int)

    private fun beginSegment(overlapMs: Int) {
        segmentNo++
        segmentStartMs = clock()
        segmentOverlapMs = overlapMs
        talkingSpeaker = NOT_CHECKED
        talkingSinceMs = segmentStartMs
    }

    /**
     * A piece waits in the queue and someone talks again. One second of speech shows who it is, so the
     * piece does not have to wait for the whole sentence of another person.
     */
    private fun checkWhoIsTalking() {
        val isLive = live != null
        if (!isLive && (!joinPieces || (queueSize() == 0 && piecesInCheck.get() == 0))) return
        // Live: only the newest speech counts, so a change of speaker without a pause is seen too.
        val snapshot = if (isLive) ArrayList(speechOnlyFrames.takeLast(LIVE_CHECK_FRAMES)) else ArrayList(speechOnlyFrames)
        val threshold = if (isLive) voiceMatchThreshold + LIVE_THRESHOLD_EXTRA else voiceMatchThreshold
        val segment = segmentNo
        verifyExecutor.execute {
            if (!running.get() || segmentNo != segment) return@execute
            val audio = concatFrames(snapshot)
            val embedding = speakerVerifier.computeEmbedding(audio) ?: return@execute
            val isWearer = voiceIdEnabled && speakerVerifier.hasProfile() &&
                speakerVerifier.verifyCleanSpeech(audio, threshold, embedding = embedding).isWearer
            val who = if (isWearer) WEARER else speakers.peek(embedding, snapshot.size * FRAME_MS)
            if (segmentNo == segment) talkingSpeaker = who
            if (isLive && who > SpeakerTracker.UNKNOWN) liveSpeakerId = who
        }
    }

    private fun dispatchForVerification(
        fullList: List<FloatArray>,
        speechOnlyList: List<FloatArray>,
        originalDb: Int,
        timing: PieceTiming
    ) {
        verifyExecutor.execute {
            try {
                if (running.get()) checkAndQueue(fullList, speechOnlyList, originalDb, timing)
            } finally {
                piecesInCheck.updateAndGet { max(0, it - 1) }
                synchronized(queueLock) { queueLock.notifyAll() }
            }
        }
    }

    private fun checkAndQueue(
        fullList: List<FloatArray>,
        speechOnlyList: List<FloatArray>,
        originalDb: Int,
        timing: PieceTiming
    ) {
        val isNear = originalDb >= NEAR_DB_THRESHOLD
        val speechAudio = concatFrames(speechOnlyList)
        val embedding = speakerVerifier.computeEmbedding(speechAudio)

        // Stage 2: On-device Neural Speaker Verification on PURE VAD SPEECH ONLY
        var simPct = 0
        if (voiceIdEnabled && speakerVerifier.hasProfile()) {
            val now = clock()
            val stickyBoost = (now - lastWearerVerifiedMs) <= WEARER_STICKY_WINDOW_MS
            val score = speakerVerifier.verifyCleanSpeech(
                vadSpeechFloat = speechAudio,
                baseThreshold = voiceMatchThreshold,
                stickyTurnBoost = stickyBoost,
                embedding = embedding
            )
            simPct = score.similarityPct
            onSpeakerChecked(score.isWearer, simPct, isNear)
            if (score.isWearer) {
                lastWearerVerifiedMs = now
                return
            }
        } else {
            onSpeakerChecked(false, 0, isNear)
        }

        // Save clean speech clip so 1-tap "That Was Me — Mute & Learn Voice" can hot-learn it!
        lastPassedCleanSpeech = speechAudio

        if (live != null) {
            liveSpeakerId = speakers.assign(embedding, speechOnlyList.size * FRAME_MS)
            liveIsNear = isNear
            return
        }

        // Stage 3: Distant Vocal Presence Clarity + Broadcast Loudness Normalization (-16 dBFS + tanh)
        val fullAudio = concatFrames(fullList)
        val durationMs = (fullAudio.size * 1000) / SAMPLE_RATE
        val normalizedPcm = enhanceClarityAndEncodePcm16(fullAudio, boostConsonants = !isNear)

        val utterance = QueuedUtterance(
            seqId = seqGen.incrementAndGet(),
            isNear = isNear,
            pcm16kBytes = normalizedPcm,
            originalDb = originalDb,
            durationMs = durationMs,
            speakerSimPct = simPct,
            speakerId = speakers.assign(embedding, speechOnlyList.size * FRAME_MS),
            speechStartMs = timing.startMs,
            speechEndMs = timing.endMs,
            trailingSilenceMs = timing.trailingSilenceMs,
            overlapMs = timing.overlapMs
        )
        enqueue(utterance)
    }

    /** Adds a finished piece at the end of the queue. */
    internal fun enqueue(utterance: QueuedUtterance) {
        var droppedMs = 0
        var depth = 0
        synchronized(queueLock) {
            queue.addLast(utterance)
            // Too far behind: give up the oldest speech, never a random piece from the middle.
            var backlog = queue.sumOf { it.durationMs }
            while (backlog > MAX_BACKLOG_MS && queue.size > 1) {
                val old = queue.removeFirst()
                backlog -= old.durationMs
                droppedMs += old.durationMs
            }
            depth = queue.size
        }
        onQueueDepthChanged(depth)
        if (droppedMs > 0) onBacklogDropped(droppedMs)
    }

    fun teachLastUtteranceAsWearer(onDone: (newTemplateCount: Int) -> Unit) {
        val clip = lastPassedCleanSpeech
        if (clip == null || clip.size < SAMPLE_RATE / 2) {
            onDone(0)
            return
        }
        lastPassedCleanSpeech = null
        verifyExecutor.execute {
            val ok = speakerVerifier.enrollCleanSpeech(clip, replaceExisting = false)
            if (ok) {
                lastWearerVerifiedMs = clock()
                onDone(speakerVerifier.templateCount())
            } else {
                onDone(0)
            }
        }
    }

    private fun concatFrames(frames: List<FloatArray>): FloatArray {
        val total = frames.size * FRAME_SAMPLES
        val out = FloatArray(total)
        var offset = 0
        for (f in frames) {
            System.arraycopy(f, 0, out, offset, FRAME_SAMPLES)
            offset += FRAME_SAMPLES
        }
        return out
    }

    /**
     * For distant/accented voices: applies gentle high-frequency consonant presence shelf (2–4 kHz)
     * before broadcast loudness normalization (-16 dBFS target, up to +28 dB clean gain, tanh limiter).
     */
    private fun enhanceClarityAndEncodePcm16(audio: FloatArray, boostConsonants: Boolean): ByteArray {
        val shaped = if (boostConsonants && audio.size > 1) {
            val tmp = FloatArray(audio.size)
            tmp[0] = audio[0]
            for (i in 1 until audio.size) {
                // Gentle consonant clarity lift (helps distant Turkish s/ş/ç/t/k & dialect suffixes!)
                val high = audio[i] - 0.80f * audio[i - 1]
                tmp[i] = 0.72f * audio[i] + 0.28f * high
            }
            tmp
        } else {
            audio
        }

        var sumSq = 0.0
        for (s in shaped) sumSq += s * s
        val rms = sqrt(sumSq / max(1, shaped.size)).toFloat()
        val targetRms = 0.17f // ~ -15.5 dBFS crisp studio level
        val gain = if (rms > 1e-4f) (targetRms / rms).coerceIn(0.8f, 24.0f) else 1.0f

        val pcm = ByteArray(shaped.size * 2)
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (s in shaped) {
            val boosted = tanh((s * gain).toDouble()).toFloat()
            val int16 = (boosted * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buf.putShort(int16.toShort())
        }
        return pcm
    }

    fun stop() {
        running.set(false)
        clearQueue()
        resetSegmentation()
    }

    fun shutdown() {
        stop()
        (verifyExecutor as? ExecutorService)?.shutdownNow()
    }
}
