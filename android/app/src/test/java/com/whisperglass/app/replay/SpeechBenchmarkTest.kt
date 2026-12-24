package com.whisperglass.app.replay

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Runs the public speech benchmark (scripts/bench) through the real chain and saves every clip that
 * would go to the translator, in the order the translator would get it. scripts/bench/score_bench.py
 * then measures them. Skipped unless WG_BENCH_DIR points to a folder made by make_bench.py.
 */
class SpeechBenchmarkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun exportClips() {
        val dir = System.getenv("WG_BENCH_DIR")?.let { File(it) }?.takeIf { File(it, "bench.json").isFile }
        assumeTrue("WG_BENCH_DIR is not set", dir != null)
        val bench = JSONObject(File(dir, "bench.json").readText(Charsets.UTF_8))
        val out = File("build/reports/bench").apply { deleteRecursively(); mkdirs() }

        val items = JSONArray()
        ReplayHarness(workDir = tmp.newFolder("speech")).use { harness ->
            bench.getJSONArray("items").forEachObject { item ->
                val file = item.getString("file")
                val refs = item.getJSONArray("refs")
                val clips = harness.replayLive(WavIo.read16kMono(File(dir, file)))
                val clipJson = JSONArray()
                clips.forEachIndexed { i, c ->
                    val wav = file.removeSuffix(".wav") + "_$i.wav"
                    WavIo.writeMono16(File(out, wav), c.samples, 16000)
                    clipJson.put(JSONObject().put("wav", wav).put("durationMs", c.durationMs).put("sentAtMs", c.sentAtMs))
                }
                val waits = JSONArray()
                for (r in 0 until refs.length()) {
                    val end = refs.getJSONObject(r).getInt("endMs")
                    // How long after its last word the sentence went to the translator (waiting for a pause,
                    // and for earlier translations to finish).
                    clips.map { it.sentAtMs }.filter { it >= end - 200 }.minOrNull()?.let { waits.put(maxOf(0, it - end)) }
                }
                items.put(
                    JSONObject().put("file", file).put("scenario", item.getString("scenario")).put("refs", refs)
                        .put("clips", clipJson).put("waitsMs", waits)
                        .put("outOfOrder", clips.zipWithNext().count { (a, b) -> b.seqId < a.seqId })
                )
            }
        }

        val result = JSONObject().put("version", System.getenv("WG_BENCH_LABEL") ?: "local")
            .put("items", items).put("voices", voices(bench.getJSONArray("voices"), dir!!))
        File(out, "results.json").writeText(result.toString(), Charsets.UTF_8)
    }

    private class Tally {
        var total = 0
        var wrong = 0
        val sims = JSONArray()
        fun json(): JSONObject = JSONObject().put("total", total).put("wrong", wrong).put("sims", sims)
    }

    private fun voices(list: JSONArray, dir: File): JSONObject {
        val own = Tally()
        val others = Tally()
        val reply = Tally()
        var enrollFailed = 0
        list.forEachObject { v ->
            ReplayHarness(workDir = tmp.newFolder("v" + v.getString("id"))).use { h ->
                fun wav(name: String) = WavIo.read16kMono(File(dir, name))
                if (!h.enroll(wav(v.getString("enroll")), replaceExisting = true)) {
                    enrollFailed++
                    return@forEachObject
                }
                val ownFiles = v.getJSONArray("own")
                for (i in 0 until ownFiles.length()) {
                    for (s in h.replay(wav(ownFiles.getString(i))).segments) {
                        own.total++
                        if (!s.blockedAsWearer) own.wrong++
                        own.sims.put(s.similarityPct)
                    }
                }
                val otherFiles = v.getJSONArray("others")
                val question = wav(ownFiles.getString(0))
                for (i in 0 until otherFiles.length()) {
                    val clip = wav(otherFiles.getString(i))
                    for (s in h.replay(clip).segments) {
                        others.total++
                        if (s.blockedAsWearer) others.wrong++
                        others.sims.put(s.similarityPct)
                    }
                    // The wearer speaks, and the other person answers 0.8 s later (0.3 s + 0.5 s lead-in).
                    val answerStart = question.size + 4800
                    val both = question.copyOf(answerStart + clip.size)
                    System.arraycopy(clip, 0, both, answerStart, clip.size)
                    for (s in h.replay(both).segments.filter { it.endMs > answerStart / 16 + 700 }) {
                        reply.total++
                        if (s.blockedAsWearer) reply.wrong++
                    }
                }
            }
        }
        return JSONObject().put("own", own.json()).put("others", others.json()).put("reply", reply.json())
            .put("enrollFailed", enrollFailed)
    }

    private fun JSONArray.forEachObject(block: (JSONObject) -> Unit) {
        for (i in 0 until length()) block(getJSONObject(i))
    }
}
