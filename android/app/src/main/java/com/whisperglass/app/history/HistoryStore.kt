package com.whisperglass.app.history

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

/** One heard sentence with its translation. Text only: the app never stores sound. */
data class HistoryLine(val time: String, val label: String, val heard: String, val translated: String)

/**
 * Text files in the private folder of the app: one per day, and one with the translations that the wearer
 * marked as wrong. Nothing leaves the phone unless the wearer shares it.
 */
class HistoryStore(private val dir: File) {
    companion object {
        const val KEEP_DAYS = 30L

        @Volatile
        private var shared: HistoryStore? = null

        /** One object for the whole app, so that writing and deleting never overlap. */
        fun of(context: Context): HistoryStore = shared ?: synchronized(this) {
            shared ?: HistoryStore(File(context.applicationContext.filesDir, "history")).also { shared = it }
        }

        private const val REPORTS = "wrong.jsonl"
        private val DAY = Regex("\\d{4}-\\d{2}-\\d{2}\\.jsonl")

        fun asText(lines: List<HistoryLine>): String = lines.joinToString("\n\n") { l ->
            listOf("[${l.time}] ${l.label}", l.heard, "→ ${l.translated}").filter { it.isNotBlank() }.joinToString("\n")
        }
    }

    @Synchronized
    fun add(day: LocalDate, lines: List<HistoryLine>) {
        if (lines.isEmpty()) return
        write("$day.jsonl", lines)
        dropOldDays(day)
    }

    /** Also runs when the history is off: the texts from before must not stay longer than promised. */
    @Synchronized
    fun dropOldDays(today: LocalDate) {
        val oldest = today.minusDays(KEEP_DAYS).toString()
        dayFiles().filter { it.nameWithoutExtension < oldest }.forEach { it.delete() }
    }

    @Synchronized
    fun reportWrong(day: LocalDate, line: HistoryLine) = write(REPORTS, listOf(line.copy(time = "$day ${line.time}")))

    /** Newest day first. */
    @Synchronized
    fun days(): List<String> = dayFiles().map { it.nameWithoutExtension }.sortedDescending()

    @Synchronized
    fun read(day: String): List<HistoryLine> = parse(File(dir, "$day.jsonl"))

    @Synchronized
    fun reports(): List<HistoryLine> = parse(File(dir, REPORTS))

    @Synchronized
    fun deleteAll() {
        dayFiles().forEach { it.delete() }
        File(dir, REPORTS).delete()
    }

    private fun dayFiles(): List<File> = dir.listFiles { f -> DAY.matches(f.name) }?.toList().orEmpty()

    private fun write(name: String, lines: List<HistoryLine>) {
        dir.mkdirs()
        File(dir, name).appendText(lines.joinToString("") { l ->
            JSONObject().put("t", l.time).put("l", l.label).put("h", l.heard).put("e", l.translated).toString() + "\n"
        })
    }

    /** A line that was cut off by a crash is skipped. */
    private fun parse(file: File): List<HistoryLine> {
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { raw ->
            try {
                val j = JSONObject(raw)
                HistoryLine(j.getString("t"), j.getString("l"), j.getString("h"), j.getString("e"))
            } catch (_: Throwable) {
                null
            }
        }
    }
}
