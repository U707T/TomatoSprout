package com.u707t.tomatosprout.ui.tasks

import com.u707t.tomatosprout.domain.TaskType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/** 首页分类筛选。 */
enum class TaskFilter(val label: String) {
    ALL("全部"),
    HABIT("习惯"),
    TODO("待办"),
    GOAL("目标"),
    /** 不是第四种任务类型：跨类型展示所有倒计时 / 正计时任务。 */
    TIMED("计时"),
}

/**
 * 截止时间的展示文案。
 *
 * 截止时间由编辑页统一写成「当天 23:59」，所以这里只显示日期粒度：
 * 逾期说天数、今明说今明、一周内说星期，更远才写月日。
 */
data class DueInfo(val text: String, val overdue: Boolean)

fun dueInfo(
    dueAt: Long?,
    today: LocalDate,
    zone: ZoneId = ZoneId.systemDefault(),
): DueInfo? {
    if (dueAt == null) return null
    val date = Instant.ofEpochMilli(dueAt).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(today, date)
    return when {
        days < 0 -> DueInfo("逾期 ${-days} 天", overdue = true)
        days == 0L -> DueInfo("今天到期", overdue = false)
        days == 1L -> DueInfo("明天到期", overdue = false)
        days < 7 -> DueInfo("${date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.CHINA)}到期", overdue = false)
        else -> DueInfo("${date.monthValue} 月 ${date.dayOfMonth} 日", overdue = false)
    }
}

fun matchesTaskFilter(card: TodoCardUi, filter: TaskFilter): Boolean = when (filter) {
    TaskFilter.ALL -> true
    TaskFilter.HABIT -> card.task.type == TaskType.HABIT
    TaskFilter.TODO -> card.task.type == TaskType.TODO
    TaskFilter.GOAL -> card.task.type == TaskType.GOAL
    // 新建时番茄钟已改成待办的一种计时方式，旧 TaskType.POMODORO 数据也仍然算计时任务。
    TaskFilter.TIMED -> card.isTimed
}

/** 分类 + 「隐藏已完成」的纯函数筛选，方便单测。 */
fun filterCards(
    cards: List<TodoCardUi>,
    filter: TaskFilter,
    hideDone: Boolean,
): List<TodoCardUi> {
    val typed = cards.filter { matchesTaskFilter(it, filter) }
    // 「已完成」不只有手动标记：按次习惯达到目标、TODO 打卡后也属于这一组。
    return if (hideDone) typed.filterNot(::isTaskCompleteToday) else typed
}
