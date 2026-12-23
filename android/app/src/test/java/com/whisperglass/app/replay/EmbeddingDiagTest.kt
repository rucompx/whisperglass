package com.whisperglass.app.replay

import com.whisperglass.app.audio.NeuralSpeakerVerifier
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

/** TEMPORARY diagnostics: why does CAM++ return non-finite embeddings in CI? Remove before merge. */
class EmbeddingDiagTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun embeddingFiniteness() {
        val verifier = NeuralSpeakerVerifier(
            File("src/main/assets/models/campplus_int8.onnx"),
            File(tmp.newFolder("diag"), "p.json")
        )
        fun describe(label: String, audio: FloatArray) {
            var nan = 0
            var mn = Float.MAX_VALUE
            var mx = -Float.MAX_VALUE
            for (s in audio) {
                if (!s.isFinite()) nan++ else { if (s < mn) mn = s; if (s > mx) mx = s }
            }
            val emb = verifier.computeEmbedding(audio)
            val bad = emb?.count { !it.isFinite() }
            val head = emb?.take(4)?.joinToString(",")
            println("DIAG $label: samples=${audio.size} nonFiniteSamples=$nan min=$mn max=$mx -> emb=${emb?.size} nonFinite=$bad head=[$head]")
        }

        val rnd = Random(7)
        describe("noise3s", FloatArray(48000) { (0.1 * rnd.nextGaussian()).toFloat() })
        describe("noise1s", FloatArray(16000) { (0.1 * rnd.nextGaussian()).toFloat() })
        describe("sine3s", FloatArray(48000) { i -> (0.3 * sin(2 * PI * 300 * i / 16000.0)).toFloat() })
        describe("quietNoise3s", FloatArray(48000) { (0.0005 * rnd.nextGaussian()).toFloat() })

        val corpus = File("build/synthetic-corpus")
        corpus.listFiles { f -> f.name.endsWith(".wav") }?.sortedBy { it.name }?.forEach { f ->
            val a = WavIo.read16kMono(f)
            describe(f.name, a)
            describe(f.name + "[first1.5s]", a.copyOfRange(0, minOf(a.size, 24000)))
            describe(f.name + "[mid]", a.copyOfRange(minOf(a.size / 4, a.size), minOf(a.size, a.size / 4 + 40000)))
        }
        verifier.close()
    }
}
