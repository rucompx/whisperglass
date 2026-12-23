package com.whisperglass.app.replay

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Off-device tests of the on-device audio chain (GTCRN, Silero VAD, endpointing, CAM++).
 * They load the bundled ONNX models with the desktop ONNX Runtime; no phone and no network.
 */
class ReplayPipelineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var harness: ReplayHarness

    @Before
    fun setUp() {
        harness = ReplayHarness(workDir = tmp.newFolder("profile"))
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun silenceCutsNoSegment() {
        val result = harness.replay(FloatArray(5 * 16000))
        assertEquals(emptyList<ReplaySegment>(), result.segments)
    }

    @Test
    fun steadyChordWithNoiseCutsNoSegment() {
        val rnd = Random(42)
        val audio = FloatArray(6 * 16000) { i ->
            val t = i / 16000.0
            val chord = sin(2 * PI * 220 * t) + sin(2 * PI * 277.18 * t) + sin(2 * PI * 329.63 * t)
            (0.06 * chord + 0.01 * rnd.nextGaussian()).toFloat()
        }
        val result = harness.replay(audio)
        assertEquals(emptyList<ReplaySegment>(), result.segments)
    }

    @Test
    fun wavReaderResamplesAndRemovesAliasing() {
        val rate = 44100
        fun tone(hz: Double) = FloatArray(rate) { i -> (0.5 * sin(2 * PI * hz * i / rate)).toFloat() }

        val speechBand = File(tmp.root, "tone1k.wav")
        WavIo.writeMono16(speechBand, tone(1000.0), rate)
        val kept = WavIo.read16kMono(speechBand)
        assertTrue("1 s at 44.1 kHz must become ~16000 samples, got ${kept.size}", abs(kept.size - 16000) <= 2)
        assertEquals("a 1 kHz tone keeps its level", rms(tone(1000.0)), rms(kept), 0.02)

        val aboveNyquist = File(tmp.root, "tone12k.wav")
        WavIo.writeMono16(aboveNyquist, tone(12000.0), rate)
        val removed = WavIo.read16kMono(aboveNyquist)
        assertTrue("a 12 kHz tone must not alias into the 16 kHz signal", rms(removed) < 0.02)
    }

    /**
     * CAM++ returned NaN or run-to-run different vectors for many clip lengths (partial pooling window).
     * Every length the pipeline can produce (0.4 s to 10.5 s) must give a finite, repeatable embedding.
     */
    @Test
    fun speakerEmbeddingIsFiniteAndRepeatableAtEveryLength() {
        val rnd = Random(7)
        val noise = FloatArray(11 * 16000) { (0.1 * rnd.nextGaussian()).toFloat() }
        val problems = ArrayList<String>()
        for (frames512 in (12..80 step 2) + (85..328 step 9)) {
            val clip = noise.copyOf(frames512 * 512)
            val first = harness.verifier.computeEmbedding(clip)
            val second = harness.verifier.computeEmbedding(clip)
            if (first == null || second == null) {
                problems.add("${frames512 * 32} ms: no finite embedding")
            } else {
                val diff = first.indices.maxOf { abs(first[it] - second[it]) }
                if (diff > 1e-4f) problems.add("${frames512 * 32} ms: differs by $diff")
            }
        }
        assertEquals(emptyList<String>(), problems)
    }

    /**
     * Runs every corpus it can find and writes one report per corpus to build/reports/replay/.
     * - WG_CORPUS_DIR: your own recordings (private, outside the repository).
     * - build/synthetic-corpus: espeak-ng speech made by scripts/make-synthetic-corpus.sh (CI builds it).
     */
    @Test
    fun recordedCorpora() {
        val candidates = listOfNotNull(
            System.getenv("WG_CORPUS_DIR")?.takeIf { it.isNotBlank() }?.let { File(it) },
            File("build/synthetic-corpus")
        ).filter { File(it, "corpus.json").isFile }
        assumeTrue("no corpus found (set WG_CORPUS_DIR or run scripts/make-synthetic-corpus.sh)", candidates.isNotEmpty())

        val reportDir = File("build/reports/replay").apply { mkdirs() }
        val failures = ArrayList<String>()
        for ((index, dir) in candidates.withIndex()) {
            ReplayHarness(workDir = tmp.newFolder("corpus$index")).use { corpusHarness ->
                val run = ReplayCorpus(dir).run(corpusHarness)
                val report = ReplayReport.render(run)
                File(reportDir, run.name.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".md").writeText(report)
                println(report)
                failures.addAll(run.failures.map { "[${run.name}] $it" })
            }
        }
        assertTrue("Replay corpus expectations failed:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    private fun rms(samples: FloatArray): Double {
        var sum = 0.0
        for (s in samples) sum += s * s
        return sqrt(sum / samples.size)
    }
}
