package com.whisperglass.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue

/**
 * Plays the Turkish reply on the speaker of the phone, also while earphones or glasses are connected: the
 * other person has to hear it. Sound can be added before [begin]; it then waits.
 */
class ReplySpeaker(private val context: Context, private val onFinished: () -> Unit) {
    private companion object {
        const val RATE = 24_000
        const val SLICE = RATE * 2 / 10 // 100 ms, so that stop() acts at once
        val END = ByteArray(0)
    }

    private val queue = LinkedBlockingQueue<ByteArray>()
    private var thread: Thread? = null
    @Volatile private var stopped = false

    fun add(pcm: ByteArray) {
        if (pcm.isNotEmpty()) queue.offer(pcm)
    }

    fun end() {
        queue.offer(END)
    }

    @Synchronized
    fun begin() {
        if (thread != null || stopped) return
        thread = Thread({ run() }, "WhisperReplyPlay").apply { start() }
    }

    /** Stops at once. [onFinished] is not called. */
    @Synchronized
    fun stop() {
        stopped = true
        thread?.interrupt()
    }

    private fun run() {
        var track: AudioTrack? = null
        try {
            val buffer = maxOf(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), 9600)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(buffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { track.preferredDevice = it }
            track.play()
            var frames = 0
            while (!stopped) {
                val pcm = queue.take()
                if (pcm === END) break
                var at = 0
                while (at < pcm.size && !stopped) {
                    val written = track.write(pcm, at, minOf(SLICE, pcm.size - at), AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) return
                    at += written
                }
                frames += pcm.size / 2
            }
            if (!stopped) {
                // A short reply does not fill the buffer. Without this silence the track would not start.
                track.write(ByteArray(buffer), 0, buffer, AudioTrack.WRITE_BLOCKING)
                val limit = SystemClock.elapsedRealtime() + buffer / 48 + 2_000L
                while (track.playbackHeadPosition < frames && SystemClock.elapsedRealtime() < limit) Thread.sleep(20L)
            }
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
            // No sound is possible now. The Turkish text is on the screen.
        } finally {
            try { track?.pause(); track?.flush(); track?.release() } catch (_: Throwable) {}
            if (!stopped) onFinished()
        }
    }
}
