package com.u707t.tomatosprout.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** 提醒排期与「下次提醒」文案：UI 显示的时间必须与真正会响的时间同源。 */
class ReminderPlanTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun at(date: String, time: String): ZonedDateTime =
        ZonedDateTime.of(LocalDate.parse(date), LocalTime.parse(time), zone)

    @Test
    fun `next trigger later today when time has not passed`() {
        val next = ReminderSchedule.next("20:00", 0b1111111, at("2026-12-06", "18:30"))
        assertEquals(at("2026-12-06", "20:00"), next)
    }

    @Test
    fun `next trigger is tomorrow when today's time already passed`() {
        val next = ReminderSchedule.next("08:00", 0b1111111, at("2026-12-06", "18:30"))
        assertEquals(at("2026-12-07", "08:00"), next)
    }

    @Test
    fun `weekday mask skips days that are not scheduled`() {
        // 2026-12-06 是周日；只排周一 → 下一次是 12-07 周一
        val next = ReminderSchedule.next("20:00", 0b0000001, at("2026-12-06", "18:30"))
        assertEquals(at("2026-12-07", "20:00"), next)
    }

    @Test
    fun `invalid time string has no next trigger`() {
        assertNull(ReminderSchedule.next("not-a-time", 0b1111111, at("2026-12-06", "18:30")))
    }

    @Test
    fun `label says today or tomorrow and keeps weekday`() {
        assertEquals(
            "下次：今天 20:00 · 周日",
            ReminderSchedule.nextLabel("20:00", 0b1111111, at("2026-12-06", "18:30")),
        )
        assertEquals(
            "下次：明天 08:00 · 周一",
            ReminderSchedule.nextLabel("08:00", 0b1111111, at("2026-12-06", "18:30")),
        )
    }

    @Test
    fun `label falls back to a date beyond tomorrow`() {
        // 只排周一：周日 12-06 18:30 之后的下一次是 12-07，仍是明天；
        // 用 12-08 周二来看则要等 6 天，走「月日」分支
        val label = ReminderSchedule.nextLabel("20:00", 0b0000001, at("2026-12-08", "18:30"))
        assertTrue(label.startsWith("下次：12 月 14 日 20:00 · 周一"), label)
    }
}
