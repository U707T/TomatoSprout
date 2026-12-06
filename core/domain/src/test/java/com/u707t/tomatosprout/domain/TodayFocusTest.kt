package com.u707t.tomatosprout.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

/** 专注页「今日已专注」口径：分钟数 = 已完成记录，番茄数只数倒计时完成。 */
class TodayFocusTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.parse("2026-12-06")

    private fun session(
        id: String,
        date: LocalDate,
        mode: String = "pomodoro",
        seconds: Int = 1500,
        outcome: String? = "completed",
        taskId: String? = "t1",
    ) = FocusSession(
        id = id,
        taskId = taskId,
        mode = mode,
        plannedSeconds = 1500,
        actualSeconds = seconds,
        startedAt = 0L,
        endedAt = 1L,
        outcome = outcome,
        attributedDate = date,
    )

    private fun data(sessions: List<FocusSession>) = StatsData(
        today = today,
        habits = emptyList(),
        days = emptyMap(),
        currentStreak = 0,
        longestStreak = 0,
        totalCheckIns = 0,
        checkInDays = 0,
        totalFocusSeconds = 0,
        totalPomos = 0,
        perfectDays = 0,
        badges = emptyList(),
        sessions = sessions,
    )

    @Test
    fun `only today's sessions count`() {
        val summary = TodayFocus.of(
            data(
                listOf(
                    session("a", today, seconds = 1500),
                    session("b", today, mode = "countup", seconds = 600),
                    session("c", today.minusDays(1), seconds = 3000),
                ),
            ),
            zone,
        )
        assertEquals(35, summary.minutes)
        assertEquals(1, summary.pomos)
        assertEquals(2, summary.sessions)
    }

    @Test
    fun `interrupted sessions add minutes but not pomodoros`() {
        val summary = TodayFocus.of(
            data(listOf(session("a", today, seconds = 300, outcome = "interrupted"))),
            zone,
        )
        assertEquals(5, summary.minutes)
        assertEquals(0, summary.pomos)
    }

    @Test
    fun `empty day is all zero`() {
        val summary = TodayFocus.of(data(emptyList()), zone)
        assertEquals(TodayFocusSummary(0, 0, 0), summary)
    }
}
