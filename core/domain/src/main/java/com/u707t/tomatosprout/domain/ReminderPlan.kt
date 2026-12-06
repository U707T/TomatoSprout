package com.u707t.tomatosprout.domain

import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * 提醒排期的纯计算。
 *
 * 调度器（AlarmManager）与设置页 / 快捷面板的「下次提醒」文案共用同一份规则，
 * 避免 UI 显示的时间与真正会响的时间不一致。
 */
object ReminderSchedule {
    /**
     * 下一次会响的时刻；null = 时间格式非法或当前排期不会再提醒。
     *
     * 语义与旧 `ReminderScheduler.nextTrigger` 保持一致：最多向后看 8 天，
     * `weekdaysMask == 0` 视为每天，距现在 5 秒以内视为已过（不会排一个马上触发的）。
     */
    fun next(timeOfDay: String, weekdaysMask: Int, now: ZonedDateTime): ZonedDateTime? {
        val time = runCatching { LocalTime.parse(timeOfDay) }.getOrNull() ?: return null
        for (offset in 0..7) {
            val date = now.toLocalDate().plusDays(offset.toLong())
            if (((weekdaysMask shr (date.dayOfWeek.value - 1)) and 1) != 1 && weekdaysMask != 0) continue
            val candidate = ZonedDateTime.of(date, time, now.zone)
            if (candidate.toInstant().toEpochMilli() > now.toInstant().toEpochMilli() + 5_000) return candidate
        }
        return null
    }

    /** 设置页 / 快捷面板的「下次提醒」文案；与 [next] 同源，排期一变文案就跟着变。 */
    fun nextLabel(timeOfDay: String, weekdaysMask: Int, now: ZonedDateTime): String {
        val next = next(timeOfDay, weekdaysMask, now) ?: return "当前排期不会再提醒"
        val days = ChronoUnit.DAYS.between(now.toLocalDate(), next.toLocalDate())
        val day = when (days) {
            0L -> "今天"
            1L -> "明天"
            else -> "${next.monthValue} 月 ${next.dayOfMonth} 日"
        }
        return "下次：$day ${next.toLocalTime().withSecond(0).withNano(0)} · ${weekdayLabel(next)}"
    }

    private fun weekdayLabel(at: ZonedDateTime): String = "周" + WEEKDAYS[at.dayOfWeek.value - 1]

    private val WEEKDAYS = listOf("一", "二", "三", "四", "五", "六", "日")
}
