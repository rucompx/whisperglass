package com.whisperglass.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Low-latency Native Audio I/O Engine for v2.0.0:
 * - 16 kHz AudioRecord (VOICE_RECOGNITION far-field pickup) emitting exact 512-sample (32 ms) float frames
 *   directly into SpeechSegmentPipeline (Silero VAD + CAM++ Neural Speaker Verifier + Priority Queue)
 * - 24 kHz AudioTrack HD Bluetooth A2DP whisper playback with instant flush & soft question chime
 */
class NativeAudioEngine(
    private val context: Context,
    private val onFrame512: (frame: FloatArray) -> Unit,
    private val onPlaybackActive: (active: Boolean) -> Unit
) {
    companion object {
        const val CAPTURE_RATE = 16000
        const val PLAYBACK_RATE = 24000
        const val FRAME_SAMPLES = SileroVadEngine.FRAME_SAMPLES // 512 = 32 ms
        const val FRAME_BYTES = FRAME_SAMPLES * 2

        // Slack after the estimated end of the scheduled audio: 60 ms wake lead-in + track start + Bluetooth.
        private const val PLAYBACK_TAIL_MARGIN_MS = 250L
    }

    private val running = AtomicBoolean(false)
    @Volatile var micMuted: Boolean = false
    @Volatile var wearerSpeakingManual: Boolean = false

    /** While it is set, the microphone goes only here (16 kHz PCM16), and no whisper plays. */
    @Volatile var divertMic: ((pcm: ByteArray) -> Unit)? = null
    private val whispersOff get() = wearerSpeakingManual || divertMic != null
    @Volatile var whisperVolume: Float = 0.95f
    @Volatile var isCurrentlyPlaying: Boolean = false
        private set

    /** The whisper comes out of the phone itself, so the microphone hears it. */
    @Volatile var onPhoneSpeaker: Boolean = false
        private set

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var agc: AutomaticGainControl? = null

    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    /** Whisper audio of one turn. The turn number lets a rejected turn be removed without touching others. */
    private class PlaybackChunk(val turnId: Long, val pcm: ByteArray)

    private val playbackQueue = LinkedBlockingQueue<PlaybackChunk>(2000)
    @Volatile private var playingTurnId = 0L
    private val playbackLock = Any()
    private val silenceTrimmer = SilenceTrimmer(PLAYBACK_RATE)
    private var playbackSpeed = 1f // playback thread only

    // Estimated SystemClock.elapsedRealtime() at which all audio enqueued so far has been played.
    private val playbackEndsAtMs = AtomicLong(0L)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var scoActive = false

    @SuppressLint("MissingPermission")
    fun start(useBluetoothSco: Boolean) {
        if (!running.compareAndSet(false, true)) return
        configureAudioRouting(useBluetoothSco)

        // 1. 24 kHz HD Whisper AudioTrack
        val minPlayBuf = AudioTrack.getMinBufferSize(
            PLAYBACK_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val playBufSize = max(minPlayBuf * 2, 9600)
        val usage = if (useBluetoothSco) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(PLAYBACK_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(playBufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply {
                setVolume(min(1f, whisperVolume))
                // Stay paused while idle so smart-glasses Bluetooth DAC & status LED turn OFF between whispers!
                addOnRoutingChangedListener(
                    AudioRouting.OnRoutingChangedListener { refreshOutputRoute() },
                    Handler(Looper.getMainLooper())
                )
            }
        refreshOutputRoute()

        // 2. 16 kHz Far-Field Room AudioRecord
        val minRecBuf = AudioRecord.getMinBufferSize(
            CAPTURE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val recBufSize = max(minRecBuf * 2, FRAME_BYTES * 8)
        val preferredSource = if (useBluetoothSco) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }

        audioRecord = createAudioRecord(preferredSource, recBufSize)
            ?: createAudioRecord(MediaRecorder.AudioSource.MIC, recBufSize)
            ?: throw IllegalStateException("Microphone could not be started (AudioRecord init failed).")

        attachAudioEffects(audioRecord!!.audioSessionId, useBluetoothSco)
        audioRecord!!.startRecording()

        // 3. On-Demand Playback Worker Thread (idles & pauses AudioTrack ~1s after whisper ends)
        playbackThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var idlePolls = 0
            val btWakeLeadIn = ByteArray((PLAYBACK_RATE * 2 * 60) / 1000) // 60 ms silent wake ramp for A2DP glasses
            while (running.get()) {
                val chunk = playbackQueue.poll(180, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    if (isCurrentlyPlaying) {
                        idlePolls++
                        // Pause AudioTrack after ~1.08s of silence -> smart-glasses LED turns OFF & battery saved!
                        if (idlePolls >= 6) {
                            idlePolls = 0
                            pauseTrackIdle()
                        }
                    }
                    continue
                }
                idlePolls = 0
                if (whispersOff) continue
                val pcm = chunk.pcm
                playingTurnId = chunk.turnId
                val needWake = !isCurrentlyPlaying || (audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING)
                if (needWake) {
                    var transitionedToActive = false
                    synchronized(playbackLock) {
                        if (!isCurrentlyPlaying) {
                            isCurrentlyPlaying = true
                            transitionedToActive = true
                        }
                        try {
                            audioTrack?.let { tr ->
                                if (tr.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                    tr.play()
                                    // Brief silent lead-in wakes Bluetooth A2DP glasses cleanly without clipping word #1
                                    tr.write(btWakeLeadIn, 0, btWakeLeadIn.size, AudioTrack.WRITE_BLOCKING)
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                    refreshOutputRoute()
                    if (transitionedToActive) {
                        onPlaybackActive(true)
                    }
                }
                followBacklog(pcm.size)
                val scaled = applySoftGain(pcm, whisperVolume)
                try {
                    audioTrack?.write(scaled, 0, scaled.size, AudioTrack.WRITE_BLOCKING)
                } catch (_: Throwable) {
                }
            }
            pauseTrackIdle()
        }, "WhisperAudioPlay").apply { start() }

        // 4. Capture Worker Thread (emits exact 512-sample / 32 ms float frames)
        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val rawBytes = ByteArray(FRAME_BYTES)
            val floatFrame = FloatArray(FRAME_SAMPLES)

            while (running.get()) {
                val rec = audioRecord ?: break
                var offset = 0
                while (offset < FRAME_BYTES && running.get()) {
                    val read = rec.read(rawBytes, offset, FRAME_BYTES - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset < FRAME_BYTES) continue
                val divert = divertMic
                if (divert != null) {
                    divert(rawBytes.copyOf())
                    continue
                }
                if (micMuted || wearerSpeakingManual) continue

                val buf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until FRAME_SAMPLES) {
                    floatFrame[i] = buf.short / 32768f
                }
                // Without earphones the microphone hears our own whisper. Translating it again never ends.
                if (micHearsWhisper(onPhoneSpeaker, playbackEndsAtMs.get(), SystemClock.elapsedRealtime())) {
                    floatFrame.fill(0f)
                }
                onFrame512(floatFrame)
            }
        }, "WhisperAudioRec").apply { start() }
    }

    /**
     * How long the whisper audio received so far will still be audible, or 0.
     * This does NOT follow [isCurrentlyPlaying]: that flag stays true for ~1.08 s after the last chunk
     * (the idle-pause timer that turns the glasses LED off), and the queue consumer must not wait that long
     * before it sends the next utterance.
     */
    fun playbackRemainingMs(): Long =
        max(0L, playbackEndsAtMs.get() + PLAYBACK_TAIL_MARGIN_MS - SystemClock.elapsedRealtime())

    private fun refreshOutputRoute() {
        try {
            val connected = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
            onPhoneSpeaker = playsOnPhoneSpeaker(audioTrack?.routedDevice?.type, connected)
        } catch (_: Throwable) {
        }
    }

    /** Plays a little faster while more whisper audio is waiting, so that the delay does not grow. */
    private fun followBacklog(pcmByteCount: Int) {
        val wanted = catchUpSpeed(playbackEndsAtMs.get() - SystemClock.elapsedRealtime())
        if (wanted != playbackSpeed) {
            try {
                audioTrack?.playbackParams = PlaybackParams().setSpeed(wanted).setPitch(1f)
                playbackSpeed = wanted
            } catch (_: Throwable) {
                // Some devices do not support it. The whisper then plays at normal speed.
            }
        }
        val savedMs = (pcmByteCount * 1000L / (PLAYBACK_RATE * 2) * (1f - 1f / playbackSpeed)).toLong()
        if (savedMs > 0L) playbackEndsAtMs.updateAndGet { max(0L, it - savedMs) }
    }

    private fun notePlaybackScheduled(pcmByteCount: Int) {
        val durationMs = pcmByteCount * 1000L / (PLAYBACK_RATE * 2)
        val now = SystemClock.elapsedRealtime()
        playbackEndsAtMs.updateAndGet { prev -> max(prev, now) + durationMs }
    }

    /** Returns true when there was something to hear in it. */
    fun enqueuePcm24kBase64(base64: String, turnId: Long): Boolean {
        if (!running.get() || whispersOff) return false
        val bytes = try {
            silenceTrimmer.filter(Base64.decode(base64, Base64.DEFAULT))
        } catch (_: Throwable) {
            return false
        }
        if (bytes.isEmpty()) return false
        notePlaybackScheduled(bytes.size)
        val chunk = PlaybackChunk(turnId, bytes)
        if (!playbackQueue.offer(chunk)) {
            playbackQueue.poll()
            playbackQueue.offer(chunk)
        }
        return true
    }

    /** Plays a subtle 130 ms dual-tone chime into the earpiece when a question is directed at the wearer */
    fun playQuestionChime(turnId: Long) = playTwoNotes(turnId, 587.33, 880.0)

    /** Two falling notes = no connection, two rising notes = the translation works again. */
    fun playConnectionTone(connected: Boolean) =
        if (connected) playTwoNotes(0L, 392.0, 523.25) else playTwoNotes(0L, 392.0, 261.63)

    private fun playTwoNotes(turnId: Long, first: Double, second: Double) {
        if (!running.get() || whispersOff) return
        val noteSamples = (PLAYBACK_RATE * 0.065).toInt()
        val totalSamples = noteSamples * 2
        val pcm = ByteArray(totalSamples * 2)
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val freqs = doubleArrayOf(first, second)
        val amp = 0.16

        for (n in 0 until 2) {
            val f = freqs[n]
            for (i in 0 until noteSamples) {
                val t = i.toDouble() / PLAYBACK_RATE
                val env = kotlin.math.sin(Math.PI * i.toDouble() / noteSamples)
                val sample = (kotlin.math.sin(2.0 * Math.PI * f * t) * env * amp * 32767.0).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buf.putShort(sample.toShort())
            }
        }
        notePlaybackScheduled(pcm.size)
        playbackQueue.offer(PlaybackChunk(turnId, pcm))
    }

    /**
     * Drops the audio of one turn. The whisper of an earlier turn may still be playing: it goes on.
     * Turns play in order, so once this turn is audible nothing older is left in the queue.
     */
    fun flushTurn(turnId: Long) {
        if (playingTurnId == turnId) {
            flushPlayback()
            return
        }
        var bytes = 0L
        playbackQueue.removeIf { chunk ->
            (chunk.turnId == turnId).also { if (it) bytes += chunk.pcm.size }
        }
        val droppedMs = bytes * 1000L / (PLAYBACK_RATE * 2)
        playbackEndsAtMs.updateAndGet { max(0L, it - droppedMs) }
    }

    private fun pauseTrackIdle() {
        var transitionedToIdle = false
        synchronized(playbackLock) {
            if (isCurrentlyPlaying) {
                isCurrentlyPlaying = false
                transitionedToIdle = true
            }
            try {
                audioTrack?.let { track ->
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                        track.flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }
        if (transitionedToIdle) {
            onPlaybackActive(false)
        }
    }

    fun flushPlayback() {
        playbackQueue.clear()
        playbackEndsAtMs.set(0L)
        pauseTrackIdle()
    }

    fun updateVolume(vol: Float) {
        whisperVolume = vol.coerceIn(0f, 1.5f)
        try {
            audioTrack?.setVolume(min(1f, whisperVolume))
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int, bufSize: Int): AudioRecord? {
        return try {
            val rec = AudioRecord(
                source,
                CAPTURE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) rec else {
                rec.release()
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun attachAudioEffects(sessionId: Int, enableAec: Boolean) {
        try {
            if (enableAec && AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    private fun configureAudioRouting(useBluetoothSco: Boolean) {
        try {
            if (useBluetoothSco) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val btDevice = audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    }
                    if (btDevice != null) {
                        audioManager.setCommunicationDevice(btDevice)
                        scoActive = true
                    }
                } else {
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                    scoActive = true
                }
            } else {
                audioManager.mode = AudioManager.MODE_NORMAL
                if (scoActive) releaseSco()
            }
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseSco() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {
        }
        scoActive = false
    }

    private fun applySoftGain(pcm: ByteArray, gain: Float): ByteArray {
        if (gain >= 0.98f && gain <= 1.02f) return pcm
        val out = ByteArray(pcm.size)
        val inBuf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val count = pcm.size / 2
        for (i in 0 until count) {
            val s = (inBuf.short * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            outBuf.putShort(s.toShort())
        }
        return out
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        playbackQueue.clear()
        playbackEndsAtMs.set(0L)

        try { captureThread?.join(350) } catch (_: Throwable) {}
        try { playbackThread?.join(350) } catch (_: Throwable) {}
        captureThread = null
        playbackThread = null

        try { aec?.release() } catch (_: Throwable) {}
        try { agc?.release() } catch (_: Throwable) {}
        aec = null; agc = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Throwable) {}
        audioRecord = null

        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        } catch (_: Throwable) {}
        audioTrack = null

        if (scoActive) releaseSco()
        isCurrentlyPlaying = false
        onPlaybackActive(false)
    }
}
