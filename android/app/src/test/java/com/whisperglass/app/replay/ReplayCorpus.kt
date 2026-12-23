package com.whisperglass.app.replay

import org.json.JSONObject
import java.io.File

/**
 * A corpus is a folder of WAV recordings plus a `corpus.json` manifest that says what each one is:
 *
 * ```json
 * {
 *   "name": "cafe-2026-12",
 *   "strict": true,
 *   "enroll": ["me_enroll.wav"],
 *   "cases": [
 *     { "file": "waiter_question.wav", "speaker": "other", "minUtterances": 1, "maxUtterances": 2 },
 *     { "file": "me_english.wav",      "speaker": "wearer" },
 *     { "file": "radio_song.wav",      "speaker": "none" }
 *   ]
 * }
 * ```
 *
 * speaker = "other":  somebody else talks. Every segment must pass, and their count must be in range.
 * speaker = "wearer": the glasses owner talks. No segment may pass.
 * speaker = "none":   music, noise or silence. The pipeline must cut no segment at all.
 *
 * `strict` (corpus default, or per case) decides whether a missed expectation fails the test or is
 * only reported. Real recordings of people are private: keep the corpus outside this public repository.
 */
class ReplayCorpus(private val dir: File) {

    class Case(
        val file: String,
        val speaker: String,
        val minUtterances: Int,
        val maxUtterances: Int,
        val strict: Boolean
    )

    class CaseOutcome(val case: Case, val result: ReplayResult, val problems: List<String>)

    class Run(val name: String, val enrolled: Boolean, val templates: Int, val outcomes: List<CaseOutcome>) {
        /** Problems in strict cases. A non-empty list fails the test. */
        val failures: List<String>
            get() = outcomes.filter { it.case.strict }.flatMap { o -> o.problems.map { "${o.case.file}: $it" } }
    }

    private val manifest = JSONObject(File(dir, "corpus.json").readText(Charsets.UTF_8))
    val name: String = manifest.optString("name", dir.name)

    fun run(harness: ReplayHarness): Run {
        val defaultStrict = manifest.optBoolean("strict", true)

        val enrollFiles = manifest.optJSONArray("enroll")
        var enrolled = false
        if (enrollFiles != null) {
            for (i in 0 until enrollFiles.length()) {
                val samples = WavIo.read16kMono(File(dir, enrollFiles.getString(i)))
                // The first recording replaces the profile, the next ones add to it (as in the app).
                if (harness.enroll(samples, replaceExisting = !enrolled)) enrolled = true
            }
        }

        val outcomes = ArrayList<CaseOutcome>()
        val cases = manifest.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val case = Case(
                file = c.getString("file"),
                speaker = c.getString("speaker"),
                minUtterances = c.optInt("minUtterances", 1),
                maxUtterances = c.optInt("maxUtterances", Int.MAX_VALUE),
                strict = c.optBoolean("strict", defaultStrict)
            )
            val result = harness.replay(WavIo.read16kMono(File(dir, case.file)))
            outcomes.add(CaseOutcome(case, result, check(case, result)))
        }
        return Run(name, enrolled, harness.verifier.templateCount(), outcomes)
    }

    private fun check(case: Case, r: ReplayResult): List<String> {
        val problems = ArrayList<String>()
        when (case.speaker) {
            "other" -> {
                if (r.blocked.isNotEmpty()) {
                    problems.add("${r.blocked.size} segment(s) of another speaker muted as the wearer")
                }
                if (r.passed.size < case.minUtterances) {
                    problems.add("${r.passed.size} utterance(s) passed, expected at least ${case.minUtterances}")
                }
                if (r.passed.size > case.maxUtterances) {
                    problems.add("${r.passed.size} utterance(s) passed, expected at most ${case.maxUtterances}")
                }
            }
            "wearer" -> if (r.passed.isNotEmpty()) {
                problems.add("${r.passed.size} segment(s) of the wearer's own voice passed to translation")
            }
            "none" -> if (r.segments.isNotEmpty()) {
                problems.add("${r.segments.size} segment(s) cut from audio that has no live speech")
            }
            else -> problems.add("unknown speaker \"${case.speaker}\" (use other, wearer or none)")
        }
        return problems
    }
}

/** Markdown report: one table row per recording, then the rates the product targets are written in. */
object ReplayReport {

    fun render(run: ReplayCorpus.Run): String {
        val sb = StringBuilder()
        sb.append("## Replay corpus: ${run.name}\n\n")
        sb.append(
            if (run.enrolled) "Wearer profile: ${run.templates} template(s).\n\n"
            else "Wearer profile: NONE (own-voice check is off for this run).\n\n"
        )
        sb.append("| Recording | Speaker | Audio s | Passed | Blocked | Passed clips (s) | Similarity % | Result |\n")
        sb.append("|---|---|---|---|---|---|---|---|\n")
        for (o in run.outcomes) {
            val r = o.result
            val durations = r.passed.joinToString(" ") { "%.1f".format(java.util.Locale.ROOT, (it.durationMs ?: 0) / 1000.0) }
            val sims = r.segments.joinToString(" ") { it.similarityPct.toString() }
            val verdict = when {
                o.problems.isEmpty() -> "ok"
                o.case.strict -> "FAIL: " + o.problems.joinToString("; ")
                else -> "note: " + o.problems.joinToString("; ")
            }
            sb.append("| ${o.case.file} | ${o.case.speaker} | ")
            sb.append("%.1f".format(java.util.Locale.ROOT, r.audioMs / 1000.0))
            sb.append(" | ${r.passed.size} | ${r.blocked.size} | $durations | $sims | $verdict |\n")
        }

        val other = run.outcomes.filter { it.case.speaker == "other" }
        val wearer = run.outcomes.filter { it.case.speaker == "wearer" }
        val none = run.outcomes.filter { it.case.speaker == "none" }
        sb.append("\n")
        sb.append("- Other speakers: ${other.count { it.result.passed.isEmpty() }} of ${other.size} recording(s) fully missed, ")
        sb.append(rate(other.sumOf { it.result.blocked.size }, other.sumOf { it.result.segments.size }))
        sb.append(" of their segments muted as the wearer.\n")
        sb.append("- Wearer: ")
        sb.append(rate(wearer.sumOf { it.result.passed.size }, wearer.sumOf { it.result.segments.size }))
        sb.append(" of own-voice segments leaked to translation.\n")
        sb.append("- No-speech audio: ${none.sumOf { it.result.segments.size }} false segment(s) in ${none.size} recording(s).\n")
        return sb.toString()
    }

    private fun rate(part: Int, total: Int): String =
        if (total == 0) "n/a (0 segments)" else "$part/$total (${part * 100 / total}%)"
}
