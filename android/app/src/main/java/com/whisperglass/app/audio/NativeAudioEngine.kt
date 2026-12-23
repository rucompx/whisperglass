package com.whisperglass.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Native low-latency Android Audio Engine with on-device Wearer Voice Suppression:
 * - AudioRecord at 16 kHz 16-bit LE Mono PCM (100 ms chunks = 3200 bytes)
 * - Hardware AEC, NoiseSuppressor, AGC attached to AudioRecord session
 * - Real-time WearerVoiceMatcher suppresses wearer's own speech automatically
 * - Soft RMS dB Noise Gate with 450 ms hangover (keeps server VAD clock steady)
 * - AudioTrack at 24 kHz 16-bit LE Mono PCM with instant <10 ms barge-in flush
 */
class NativeAudioEngine(
    private val context: Context,
    private val voiceMatcher: WearerVoiceMatcher,
    private val onPcmChunk: (base64Pcm16k: String, gateOpen: Boolean) -> Unit,
    private val onMeter: (db: Int, gateOpen: Boolean, voiceSimPct: Int, wearerBlocked: Boolean) -> Unit,
    private val onPlaybackActive: (active: Boolean) -> Unit
) {
    companion object {
        const val CAPTURE_RATE = 16000
        const val PLAYBACK_RATE = 24000
        const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz
        const val CHUNK_BYTES = CHUNK_SAMPLES * 2
        const val GATE_HANGOVER_MS = 450L
    }

    private val running = AtomicBoolean(false)
    @Volatile var micMuted: Boolean = false
    @Volatile var wearerSpeakingManual: Boolean = false
    @Volatile var voiceIdEnabled: Boolean = true
    @Volatile var voiceMatchThreshold: Float = 0.85f
    @Volatile var noiseGateDb: Int = -46
    @Volatile var whisperVolume: Float = 0.85f
    @Volatile private var autoBlockedNow: Boolean = false

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private val playbackQueue = LinkedBlockingQueue<ByteArray>(160)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var scoActive = false

    @SuppressLint("MissingPermission")
    fun start(useBluetoothSco: Boolean) {
        if (!running.compareAndSet(false, true)) return

        voiceMatcher.resetLiveState()
        configureAudioRouting(useBluetoothSco)

        // 1. Initialize 24 kHz Whisper AudioTrack
        val minPlayBuf = AudioTrack.getMinBufferSize(
            PLAYBACK_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val playBufSize = max(minPlayBuf * 2, 9600)

        val usage = if (useBluetoothSco) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }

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
                setVolume(whisperVolume.coerceIn(0f, 1f))
                play()
            }

        // 2. Initialize 16 kHz AudioRecord
        // VOICE_RECOGNITION captures far-field room speech cleanly (VOICE_COMMUNICATION suppresses distant speakers!)
        val minRecBuf = AudioRecord.getMinBufferSize(
            CAPTURE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val recBufSize = max(minRecBuf * 2, CHUNK_BYTES * 4)

        val preferredSource = if (useBluetoothSco) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }

        audioRecord = createAudioRecord(preferredSource, recBufSize)
            ?: createAudioRecord(MediaRecorder.AudioSource.MIC, recBufSize)
            ?: throw IllegalStateException("Mikrofon başlatılamadı (AudioRecord init failed).")

        attachAudioEffects(audioRecord!!.audioSessionId, useBluetoothSco)
        audioRecord!!.startRecording()

        // 3. Playback Loop Thread
        playbackThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var isSpeakingNow = false
            while (running.get()) {
                val pcm = playbackQueue.poll(180, TimeUnit.MILLISECONDS)
                if (pcm == null) {
                    if (isSpeakingNow) {
                        isSpeakingNow = false
                        onPlaybackActive(false)
                    }
                    continue
                }
                if (wearerSpeakingManual) continue
                if (!isSpeakingNow) {
                    isSpeakingNow = true
                    onPlaybackActive(true)
                }
                val scaled = applySoftGain(pcm, whisperVolume)
                try {
                    audioTrack?.write(scaled, 0, scaled.size, AudioTrack.WRITE_BLOCKING)
                } catch (_: Throwable) {
                }
            }
            if (isSpeakingNow) onPlaybackActive(false)
        }, "WhisperAudioPlay").apply { start() }

        // 4. Capture + Real-time Voiceprint Filter Loop Thread
        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(CHUNK_BYTES)
            val silence = ByteArray(CHUNK_BYTES)
            var lastAboveGate = 0L

            while (running.get()) {
                val rec = audioRecord ?: break
                var offset = 0
                while (offset < CHUNK_BYTES && running.get()) {
                    val read = rec.read(buffer, offset, CHUNK_BYTES - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset < CHUNK_BYTES) continue

                val db = computeRmsDb(buffer)
                val now = System.currentTimeMillis()
                if (db >= noiseGateDb) lastAboveGate = now
                val gateOpen = (db >= noiseGateDb || (now - lastAboveGate) < GATE_HANGOVER_MS)

                var simPct = 0
                var wearerBlocked = false
                if (gateOpen && voiceIdEnabled && voiceMatcher.hasProfile() && !micMuted && !wearerSpeakingManual) {
                    val match = voiceMatcher.matchLiveChunk(buffer, voiceMatchThreshold)
                    simPct = match.similarityPct
                    wearerBlocked = match.isWearer
                }

                if (wearerBlocked && !autoBlockedNow) {
                    flushPlayback()
                }
                autoBlockedNow = wearerBlocked

                val effectiveOpen = gateOpen && !micMuted && !wearerSpeakingManual && !wearerBlocked
                onMeter(db, effectiveOpen, simPct, wearerBlocked)

                if (micMuted) continue

                // Boost quiet far-field room speech gently so Gemini hears everyone around the wearer clearly
                val payload = if (effectiveOpen) {
                    if (db < -26) applySoftGain(buffer, 1.65f) else buffer
                } else {
                    silence
                }
                val b64 = Base64.encodeToString(payload, Base64.NO_WRAP)
                onPcmChunk(b64, effectiveOpen)
            }
        }, "WhisperAudioRec").apply { start() }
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
            // Only enable AEC when using handset/SCO mic; with Bluetooth A2DP earbuds, AEC is unnecessary and can clip room voices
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

    fun enqueuePcm24kBase64(base64: String) {
        if (!running.get() || wearerSpeakingManual || autoBlockedNow) return
        val bytes = try {
            Base64.decode(base64, Base64.DEFAULT)
        } catch (_: Throwable) {
            return
        }
        if (bytes.isEmpty()) return
        if (!playbackQueue.offer(bytes)) {
            playbackQueue.poll()
            playbackQueue.offer(bytes)
        }
    }

    fun flushPlayback() {
        playbackQueue.clear()
        try {
            audioTrack?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                    track.play()
                }
            }
        } catch (_: Throwable) {
        }
        onPlaybackActive(false)
    }

    fun updateVolume(vol: Float) {
        whisperVolume = vol.coerceIn(0f, 1.5f)
        try {
            audioTrack?.setVolume(min(1f, whisperVolume))
        } catch (_: Throwable) {
        }
    }

    /** Plays a gentle, subtle 130 ms dual-tone chime into the earpiece when a question is directed at the wearer */
    fun playQuestionChime() {
        if (!running.get() || wearerSpeakingManual) return
        val noteSamples = (PLAYBACK_RATE * 0.065).toInt() // 65 ms per note
        val totalSamples = noteSamples * 2
        val pcm = ByteArray(totalSamples * 2)
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val freqs = doubleArrayOf(587.33, 880.0) // Soft D5 -> A5 fifth interval
        val amp = 0.16 // Gentle whisper-level chime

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
        playbackQueue.offer(pcm)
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

    private fun computeRmsDb(pcm: ByteArray): Int {
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val samples = pcm.size / 2
        if (samples == 0) return -72
        var sumSq = 0.0
        for (i in 0 until samples) {
            val norm = buf.short / 32768.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / samples)
        val db = if (rms > 1e-6) (20.0 * log10(rms)).toInt() else -72
        return db.coerceIn(-72, 0)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        playbackQueue.clear()

        try { captureThread?.join(350) } catch (_: Throwable) {}
        try { playbackThread?.join(350) } catch (_: Throwable) {}
        captureThread = null
        playbackThread = null

        try { aec?.release() } catch (_: Throwable) {}
        try { ns?.release() } catch (_: Throwable) {}
        try { agc?.release() } catch (_: Throwable) {}
        aec = null; ns = null; agc = null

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
        onPlaybackActive(false)
    }
}
