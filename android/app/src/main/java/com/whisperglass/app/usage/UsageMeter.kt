package com.whisperglass.app.usage

import android.content.Context
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong

/** Minutes of sound per day that went to Gemini and came back. The numbers stay on the phone. */
data class Usage(val sentMs: Long = 0L, val receivedMs: Long = 0L) {
    operator fun plus(o: Usage) = Usage(sentMs + o.sentMs, receivedMs + o.receivedMs)
}

object UsageMeter {
    private const val PREFS = "whisperglass_usage"
    private const val KEEP_DAYS = 62L

    private val sent = AtomicLong(0L)
    private val received = AtomicLong(0L)

    fun addSent(ms: Long) { sent.addAndGet(ms) }
    fun addReceived(ms: Long) { received.addAndGet(ms) }

    /** Writes what came in since the last call to the day of today. */
    @Synchronized
    fun save(context: Context, today: LocalDate = LocalDate.now()) {
        val new = Usage(sent.getAndSet(0L), received.getAndSet(0L))
        if (new.sentMs == 0L && new.receivedMs == 0L) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit().putString(today.toString(), encode(decode(prefs.getString(today.toString(), null)) + new))
        prefs.all.keys.filter { isOld(it, today) }.forEach { edit.remove(it) }
        edit.apply()
    }

    fun summary(context: Context, today: LocalDate = LocalDate.now()): String {
        val days = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
            .mapValues { decode(it.value as? String) }
        return describe(days, today)
    }

    internal fun describe(days: Map<String, Usage>, today: LocalDate): String {
        val month = days.filterKeys { it.startsWith(today.toString().take(7)) }.values.fold(Usage(), Usage::plus)
        val day = days[today.toString()] ?: Usage()
        return "Sent to Gemini today: ${time(day.sentMs)} · this month: ${time(month.sentMs)}\n" +
            "Received from Gemini this month: ${time(month.receivedMs)}"
    }

    internal fun time(ms: Long): String {
        val min = (ms + 30_000L) / 60_000L
        return when {
            ms in 1L until 60_000L -> "under 1 min"
            min < 60L -> "$min min"
            else -> "${min / 60} h ${min % 60} min"
        }
    }

    internal fun isOld(day: String, today: LocalDate): Boolean = day < today.minusDays(KEEP_DAYS).toString()

    internal fun encode(u: Usage) = "${u.sentMs};${u.receivedMs}"

    internal fun decode(s: String?): Usage {
        val p = s?.split(';') ?: return Usage()
        return Usage(p.getOrNull(0)?.toLongOrNull() ?: 0L, p.getOrNull(1)?.toLongOrNull() ?: 0L)
    }
}
