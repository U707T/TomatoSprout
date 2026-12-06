package com.u707t.tomatosprout.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate

/** 历史页首次定位：今天没记录时回退到最近一天，显式日期与手动选择不被打断。 */
class HistorySelectionTest {
    private val today = LocalDate.parse("2026-12-06")

    @Test
    fun `keeps today when today has records`() {
        val picked = HistoryDateSelection.initial(
            today = today,
            recordDates = setOf(LocalDate.parse("2026-12-01"), today),
            explicit = null,
        )
        assertEquals(today, picked)
    }

    @Test
    fun `falls back to the most recent day with records`() {
        val picked = HistoryDateSelection.initial(
            today = today,
            recordDates = setOf(
                LocalDate.parse("2026-11-28"),
                LocalDate.parse("2026-12-03"),
                LocalDate.parse("2026-12-01"),
            ),
            explicit = null,
        )
        assertEquals(LocalDate.parse("2026-12-03"), picked)
    }

    @Test
    fun `future records do not pull the selection forward`() {
        val picked = HistoryDateSelection.initial(
            today = today,
            recordDates = setOf(today.plusDays(2), LocalDate.parse("2026-12-04")),
            explicit = null,
        )
        assertEquals(LocalDate.parse("2026-12-04"), picked)
    }

    @Test
    fun `explicit route date always wins`() {
        val explicit = LocalDate.parse("2026-11-20")
        assertEquals(
            explicit,
            HistoryDateSelection.initial(today, setOf(LocalDate.parse("2026-12-05")), explicit),
        )
    }

    @Test
    fun `no records at all stays on today`() {
        assertEquals(today, HistoryDateSelection.initial(today, emptySet(), null))
    }
}
