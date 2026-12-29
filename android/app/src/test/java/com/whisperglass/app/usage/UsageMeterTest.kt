package com.whisperglass.app.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class UsageMeterTest {
    private val today = LocalDate.of(2026, 12, 29)

    @Test
    fun `adds the days of this month only`() {
        val days = mapOf(
            "2026-11-30" to Usage(3_600_000L, 3_600_000L),
            "2026-12-01" to Usage(3_600_000L, 600_000L),
            "2026-12-29" to Usage(300_000L, 60_000L)
        )
        assertEquals(
            "Sent to Gemini today: 5 min · this month: 1 h 5 min\nReceived from Gemini this month: 11 min",
            UsageMeter.describe(days, today)
        )
    }

    @Test
    fun `short and empty times`() {
        assertEquals("0 min", UsageMeter.time(0L))
        assertEquals("under 1 min", UsageMeter.time(40_000L))
        assertEquals("1 h 0 min", UsageMeter.time(3_599_000L))
    }

    @Test
    fun `stored value survives, broken value counts as zero`() {
        val u = Usage(12L, 34L)
        assertEquals(u, UsageMeter.decode(UsageMeter.encode(u)))
        assertEquals(Usage(), UsageMeter.decode("x"))
        assertEquals(Usage(), UsageMeter.decode(null))
    }

    @Test
    fun `old days are dropped`() {
        assertTrue(UsageMeter.isOld("2026-10-01", today))
        assertFalse(UsageMeter.isOld("2026-12-01", today))
    }
}
