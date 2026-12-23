package com.whisperglass.app.replay

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/** WAV input/output for the replay harness. Everything the pipeline sees is 16 kHz mono float [-1, 1]. */
object WavIo {

    const val PIPELINE_RATE = 16000

    /** Reads a PCM (16/24/32-bit) or 32-bit float WAV, mixes it to mono and resamples it to 16 kHz. */
    fun read16kMono(file: File): FloatArray {
        val bytes = file.readBytes()
        require(bytes.size >= 12 && tag(bytes, 0) == "RIFF" && tag(bytes, 8) == "WAVE") {
            "${file.name}: not a RIFF/WAVE file"
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        var format = 0
        var channels = 0
        var sampleRate = 0
        var bits = 0
        var dataStart = -1
        var dataLen = 0

        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = tag(bytes, pos)
            val declared = buf.getInt(pos + 4).toLong() and 0xFFFFFFFFL
            val body = pos + 8
            // A streamed WAV can declare a size past the end of the file: clamp it.
            val size = min(declared, (bytes.size - body).toLong()).toInt()
            if (id == "fmt " && size >= 16) {
                format = buf.getShort(body).toInt() and 0xFFFF
                channels = buf.getShort(body + 2).toInt() and 0xFFFF
                sampleRate = buf.getInt(body + 4)
                bits = buf.getShort(body + 14).toInt() and 0xFFFF
                if (format == 0xFFFE && size >= 26) {
                    // WAVE_FORMAT_EXTENSIBLE: the real format is the first field of the sub-format GUID.
                    format = buf.getShort(body + 24).toInt() and 0xFFFF
                }
            } else if (id == "data") {
                dataStart = body
                dataLen = size
                break
            }
            pos = body + size + (size and 1)
        }

        require(dataStart >= 0 && channels > 0 && sampleRate > 0) { "${file.name}: missing fmt or data chunk" }
        val isFloat = format == 3 && bits == 32
        val isPcm = format == 1 && (bits == 16 || bits == 24 || bits == 32)
        require(isFloat || isPcm) { "${file.name}: unsupported WAV encoding (format=$format, bits=$bits)" }

        val bytesPerSample = bits / 8
        val frames = dataLen / (bytesPerSample * channels)
        val mono = FloatArray(frames)
        var p = dataStart
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += when {
                    isFloat -> buf.getFloat(p)
                    bits == 16 -> buf.getShort(p) / 32768f
                    bits == 24 -> {
                        val v = (bytes[p].toInt() and 0xFF) or
                            ((bytes[p + 1].toInt() and 0xFF) shl 8) or
                            (bytes[p + 2].toInt() shl 16)
                        v / 8388608f
                    }
                    else -> buf.getInt(p) / 2147483648f
                }
                p += bytesPerSample
            }
            mono[i] = sum / channels
        }
        return resample(mono, sampleRate, PIPELINE_RATE)
    }

    /** Writes 16-bit PCM mono. */
    fun writeMono16(file: File, samples: FloatArray, sampleRate: Int) {
        val dataLen = samples.size * 2
        val buf = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataLen)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        buf.putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII)).putInt(dataLen)
        for (s in samples) {
            buf.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        file.parentFile?.mkdirs()
        file.writeBytes(buf.array())
    }

    /**
     * Hann-windowed sinc resampler. When it downsamples, the cutoff moves to the new Nyquist frequency,
     * so phone recordings at 44.1 / 48 kHz do not alias into the speech band.
     */
    fun resample(input: FloatArray, inRate: Int, outRate: Int): FloatArray {
        if (inRate == outRate || input.isEmpty()) return input
        val step = inRate.toDouble() / outRate
        val cutoff = min(1.0, outRate.toDouble() / inRate)
        val halfWidth = 16.0 / cutoff
        val outLen = (input.size / step).toInt()
        val out = FloatArray(outLen)
        for (n in 0 until outLen) {
            val center = n * step
            val lo = ceil(center - halfWidth).toInt().coerceAtLeast(0)
            val hi = floor(center + halfWidth).toInt().coerceAtMost(input.size - 1)
            var acc = 0.0
            var weightSum = 0.0
            for (k in lo..hi) {
                val x = k - center
                val arg = PI * x * cutoff
                val sinc = if (abs(arg) < 1e-9) 1.0 else sin(arg) / arg
                val window = 0.5 + 0.5 * cos(PI * x / halfWidth)
                val w = sinc * window
                acc += input[k] * w
                weightSum += w
            }
            out[n] = if (abs(weightSum) > 1e-9) (acc / weightSum).toFloat() else 0f
        }
        return out
    }

    private fun tag(bytes: ByteArray, offset: Int): String = String(bytes, offset, 4, Charsets.US_ASCII)
}
