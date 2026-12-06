package com.u707t.tomatosprout.domain

import java.time.LocalDate

/**
 * 历史页首次打开时的日期选择。
 *
 * 今天没有记录时直接展示空日历 + 空时间轴，用户还得翻日历找出「最近一次」；
 * 这里在没有显式日期（从设置页 / 通知进入）时回退到最近有记录的一天，
 * 但用户手动点过日期后不再改跳（由调用方的 userPicked 标记保证）。
 */
object HistoryDateSelection {
    /**
     * @param today 今天（设备时区）
     * @param recordDates 有打卡或专注记录的日期集合
     * @param explicit 路由显式指定的日期；非 null 时原样返回
     */
    fun initial(today: LocalDate, recordDates: Set<LocalDate>, explicit: LocalDate?): LocalDate {
        if (explicit != null) return explicit
        if (today in recordDates) return today
        return recordDates.filter { !it.isAfter(today) }.maxOrNull() ?: today
    }
}
