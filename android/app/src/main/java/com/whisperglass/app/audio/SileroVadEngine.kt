package com.whisperglass.app.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Silero VAD v5 ONNX runner (16 kHz, 512 samples = 32 ms per step).
 * Runs in <1 ms per frame on mobile CPU; detects quiet distant human speech down to -52 dB
 * while rejecting keyboard clicks, traffic, dishes, and ambient rumble.
 */
class SileroVadEngine(context: Context) {

    companion object {
        const val SAMPLE_RATE = 16000L
        const val FRAME_SAMPLES = 512 // 32 ms at 16 kHz
        private const val CONTEXT_SAMPLES = 64
        private const val MODEL_ASSET = "models/silero_vad.onnx"
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private var state = FloatArray(2 * 1 * 128)
    private var contextTail = FloatArray(CONTEXT_SAMPLES)
    private val srShape = longArrayOf()
    private val inputShape = longArrayOf(1, (CONTEXT_SAMPLES + FRAME_SAMPLES).toLong())
    private val stateShape = longArrayOf(2, 1, 128)

    init {
        val modelFile = ensureAssetFile(context, MODEL_ASSET, "silero_vad.onnx")
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(modelFile.absolutePath, opts)
    }

    @Synchronized
    fun reset() {
        state.fill(0f)
        contextTail.fill(0f)
    }

    /**
     * Evaluates a 512-sample (32 ms) normalized [-1, 1] float frame.
     * Returns speech probability in [0.0, 1.0].
     */
    @Synchronized
    fun processFrame(frame512: FloatArray): Float {
        if (frame512.size != FRAME_SAMPLES) return 0f

        val combined = FloatArray(CONTEXT_SAMPLES + FRAME_SAMPLES)
        System.arraycopy(contextTail, 0, combined, 0, CONTEXT_SAMPLES)
        System.arraycopy(frame512, 0, combined, CONTEXT_SAMPLES, FRAME_SAMPLES)
        System.arraycopy(frame512, FRAME_SAMPLES - CONTEXT_SAMPLES, contextTail, 0, CONTEXT_SAMPLES)

        var inputTensor: OnnxTensor? = null
        var stateTensor: OnnxTensor? = null
        var srTensor: OnnxTensor? = null
        var results: OrtSession.Result? = null

        return try {
            inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(combined), inputShape)
            stateTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(state), stateShape)
            srTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(SAMPLE_RATE)), srShape)

            val inputs = mapOf(
                "input" to inputTensor,
                "state" to stateTensor,
                "sr" to srTensor
            )
            results = session.run(inputs)

            @Suppress("UNCHECKED_CAST")
            val probArr = results[0].value as Array<FloatArray>
            val prob = probArr[0][0].coerceIn(0f, 1f)

            @Suppress("UNCHECKED_CAST")
            val nextState = results[1].value as Array<Array<FloatArray>>
            var idx = 0
            for (d0 in 0 until 2) {
                for (d2 in 0 until 128) {
                    state[idx++] = nextState[d0][0][d2]
                }
            }
            prob
        } catch (_: Throwable) {
            0f
        } finally {
            try { results?.close() } catch (_: Throwable) {}
            try { inputTensor?.close() } catch (_: Throwable) {}
            try { stateTensor?.close() } catch (_: Throwable) {}
            try { srTensor?.close() } catch (_: Throwable) {}
        }
    }

    fun close() {
        try { session.close() } catch (_: Throwable) {}
    }

    private fun ensureAssetFile(context: Context, assetPath: String, outName: String): File {
        val dir = File(context.filesDir, "onnx_models").apply { mkdirs() }
        val dst = File(dir, outName)
        if (!dst.exists() || dst.length() < 1000) {
            context.assets.open(assetPath).use { inp ->
                dst.outputStream().use { out -> inp.copyTo(out) }
            }
        }
        return dst
    }
}
