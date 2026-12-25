package com.whisperglass.app.replay

import com.whisperglass.app.audio.Endpointing
import com.whisperglass.app.audio.SpeakerTracker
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
        // One scenario, or "voices". Empty = everything. CI gives each part its own machine.
        val part = System.getenv("WG_BENCH_PART").orEmpty()

        val items = JSONArray()
        ReplayHarness(workDir = tmp.newFolder("speech"), endpointing = variant()).use { harness ->
            bench.getJSONArray("items").forEachObject { item ->
                if (part.isNotEmpty() && item.getString("scenario") != part) return@forEachObject
                val file = item.getString("file")
                val refs = item.getJSONArray("refs")
                if (live) {
                    // One endless stream: it starts with the speech, so there is no waiting time to measure.
                    val wav = file.removeSuffix(".wav") + "_live.wav"
                    val stream = harness.replayStream(WavIo.read16kMono(File(dir, file)))
                    WavIo.writeMono16(File(out, wav), stream.samples, 16000)
                    val clip = JSONObject().put("wav", wav).put("durationMs", stream.samples.size / 16)
                    items.put(
                        JSONObject().put("file", file).put("scenario", item.getString("scenario")).put("refs", refs)
                            .put("clips", JSONArray().put(clip)).put("waitsMs", JSONArray()).put("outOfOrder", 0)
                    )
                    return@forEachObject
                }
                val clips = harness.replayLive(WavIo.read16kMono(File(dir, file)))
                val clipJson = JSONArray()
                clips.forEachIndexed { i, c ->
                    val wav = file.removeSuffix(".wav") + "_$i.wav"
                    WavIo.writeMono16(File(out, wav), c.samples, 16000)
                    clipJson.put(
                        JSONObject().put("wav", wav).put("durationMs", c.durationMs).put("sentAtMs", c.sentAtMs)
                            .put("speaker", c.speakerId)
                    )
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
            .put("items", items)
        if (part.isEmpty() || part == "voices") {
            result.put("speakers", speakers(bench.getJSONArray("voices"), dir!!))
                .put("voices", voices(bench.getJSONArray("voices"), dir))
        }
        File(out, "results.json").writeText(result.toString(), Charsets.UTF_8)
    }

    /** WG_BENCH_VARIANT compares sentence-end settings, for example "holdMs=600,softPauseFrames=11". */
    private val settings: Map<String, Int> = (System.getenv("WG_BENCH_VARIANT") ?: "").split(",").filter { "=" in it }
        .associate { it.substringBefore("=").trim() to it.substringAfter("=").trim().toInt() }

    /** WG_BENCH_VARIANT "live=1" measures the continuous stream for the live translation models. */
    private val live = settings["live"] == 1

    private fun variant(): Endpointing {
        val d = Endpointing()
        return Endpointing(
            endSilenceFrames = settings["endSilenceFrames"] ?: d.endSilenceFrames,
            holdMs = settings["holdMs"] ?: d.holdMs,
            softFrames = settings["softFrames"] ?: d.softFrames,
            softPauseFrames = settings["softPauseFrames"] ?: d.softPauseFrames,
            lateFrames = settings["lateFrames"] ?: d.lateFrames,
            latePauseFrames = settings["latePauseFrames"] ?: d.latePauseFrames,
            hardMaxFrames = settings["hardMaxFrames"] ?: d.hardMaxFrames
        )
    }

    /**
     * Three people talk in turns (A B C A B C...), 700 ms apart, no enrolled wearer. Counts clips that got
     * the number of another person, clips without a number, and clips that hold two people at once.
     */
    private fun speakers(voices: JSONArray, dir: File): JSONObject {
        var clips = 0; var wrong = 0; var unknown = 0; var mixed = 0; var groups = 0; var numbers = 0
        for (g in 0 until voices.length() / 3) {
            val people = (0 until 3).map { voices.getJSONObject(g * 3 + it).getJSONArray("own") }
            val audio = ArrayList<FloatArray>()
            val spans = ArrayList<Triple<Int, Int, Int>>() // person, start ms, end ms
            var at = 0
            for (k in 0 until 4) for (p in 0 until 3) {
                val x = WavIo.read16kMono(File(dir, people[p].getString(k)))
                spans.add(Triple(p, at / 16, (at + x.size) / 16))
                audio.add(x)
                audio.add(FloatArray(3200))
                at += x.size + 3200
            }
            val all = FloatArray(at)
            var o = 0
            for (a in audio) { System.arraycopy(a, 0, all, o, a.size); o += a.size }
            val sent = ReplayHarness(workDir = tmp.newFolder("spk$g"), speakers = tracker()).use { it.replayLive(all) }
            groups++
            // The first clip with a number decides which person the number stands for.
            val owner = HashMap<Int, Int>()
            for (c in sent) {
                val inside = spans.filter { (_, s, e) -> minOf(e, c.endMs) - maxOf(s, c.startMs) > 400 }.map { it.first }.distinct()
                clips++
                if (inside.size > 1) mixed++
                if (c.speakerId == 0) { unknown++; continue }
                val person = inside.singleOrNull() ?: continue
                if (owner.getOrPut(c.speakerId) { person } != person) wrong++
            }
            numbers += owner.size
        }
        return JSONObject().put("clips", clips).put("wrong", wrong).put("unknown", unknown).put("mixed", mixed)
            .put("groups", groups).put("numbers", numbers)
    }

    private fun tracker(): SpeakerTracker =
        if ("join" in settings) SpeakerTracker(settings.getValue("join") / 100f, settings.getValue("short") / 100f) else SpeakerTracker()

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
        // Live stream: how much of the speech was replaced by silence?
        var ownSpeech = 0; var ownMuted = 0; var otherSpeech = 0; var otherMuted = 0
        list.forEachObject { v ->
            ReplayHarness(workDir = tmp.newFolder("v" + v.getString("id"))).use { h ->
                fun wav(name: String) = WavIo.read16kMono(File(dir, name))
                if (!h.enroll(wav(v.getString("enroll")), replaceExisting = true, sameFilters = settings["sameFilters"] == 1)) {
                    enrollFailed++
                    return@forEachObject
                }
                val ownFiles = v.getJSONArray("own")
                for (i in 0 until ownFiles.length()) {
                    val s = h.replayStream(wav(ownFiles.getString(i)))
                    ownSpeech += s.speechFrames; ownMuted += s.mutedFrames
                }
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
                    val stream = h.replayStream(clip)
                    otherSpeech += stream.speechFrames; otherMuted += stream.mutedFrames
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
            .put("live", JSONObject().put("ownSpeech", ownSpeech).put("ownMuted", ownMuted)
                .put("otherSpeech", otherSpeech).put("otherMuted", otherMuted))
    }

    private fun JSONArray.forEachObject(block: (JSONObject) -> Unit) {
        for (i in 0 until length()) block(getJSONObject(i))
    }
}
