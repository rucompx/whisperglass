package com.whisperglass.app.replay

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Test
import java.io.File
import java.nio.FloatBuffer
import java.util.Random
import kotlin.math.abs

/**
 * TEMPORARY diagnostics, remove before merge.
 * The first CI run got a non-finite CAM++ embedding, the second run on the same audio did not.
 * Feed identical features repeatedly at many lengths: is the output deterministic and finite, and
 * does that depend on the frame count, the thread count or the graph optimization level?
 */
class EmbeddingDiagTest {

    @Test
    fun repeatability() {
        val env = OrtEnvironment.getEnvironment()
        val model = File("src/main/assets/models/campplus_int8.onnx").absolutePath
        val levels = listOf(OrtSession.SessionOptions.OptLevel.ALL_OPT, OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        for (threads in listOf(1, 2)) for (level in levels) {
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                setOptimizationLevel(level)
            }
            env.createSession(model, opts).use { session ->
                val badLengths = ArrayList<String>()
                var runs = 0
                for (frames in 40..420 step 1) {
                    val rnd = Random(frames.toLong())
                    val feats = FloatArray(frames * 80) { (2.0 * rnd.nextGaussian()).toFloat() }
                    var ref: FloatArray? = null
                    var nonFinite = 0
                    var maxDiff = 0f
                    repeat(6) {
                        val out = OnnxTensor.createTensor(env, FloatBuffer.wrap(feats), longArrayOf(1, frames.toLong(), 80)).use { t ->
                            session.run(mapOf("feats" to t)).use { r ->
                                @Suppress("UNCHECKED_CAST")
                                (r[0].value as Array<FloatArray>)[0].copyOf()
                            }
                        }
                        runs++
                        if (out.any { !it.isFinite() }) nonFinite++
                        val base = ref
                        if (base == null) ref = out
                        else for (i in out.indices) {
                            val d = abs(out[i] - base[i])
                            if (d > maxDiff) maxDiff = d
                        }
                    }
                    if (nonFinite > 0 || maxDiff > 1e-3f) badLengths.add("$frames(nonFinite=$nonFinite,diff=$maxDiff)")
                }
                println("DIAG threads=$threads level=$level runs=$runs badLengths=${badLengths.size}: ${badLengths.take(40).joinToString(" ")}")
            }
        }
    }
}
