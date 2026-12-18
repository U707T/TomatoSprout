package com.u707t.tomatosprout.ui.tasks

import com.u707t.tomatosprout.domain.GoalProgress
import com.u707t.tomatosprout.domain.Task
import com.u707t.tomatosprout.domain.TaskStatus
import com.u707t.tomatosprout.domain.TaskType
import java.time.LocalDate

data class TodoCardUi(
    val task: Task,
    val timerLabel: String,
    /** 今日完成的专注次数（含正计时；用于快捷面板「今日 N 次」）。 */
    val todayFocusCount: Int,
    /** 今日完成的番茄数：只数倒计时番茄，与 Stats.kt 的 totalPomos / 徽章口径一致。 */
    val todayPomoCount: Int = 0,
    val todayFocusMinutes: Int,
    val totalFocusCount: Int,
    val totalFocusSeconds: Long,
    val weekMinutes: List<Int>,
    val subtaskDone: Int,
    val subtaskTotal: Int,
    val goal: GoalProgress?,
    val checkedToday: Boolean = false,
    val todayCheckInCount: Int = 0,
    val habitTarget: Int = 1,
    val streak: Int = 0,
    /** 习惯今天是否在排期内；不在排期时首页应显示「休息日」而不是可点的打卡。 */
    val scheduledToday: Boolean = true,
) {
    val isHabit: Boolean get() = task.type == TaskType.HABIT
    val isDone: Boolean get() = task.status == TaskStatus.DONE
    /** 不计时 = 按次，直接在首页打卡；倒计时/正向计时 = 计时任务，只显示「开始」。 */
    val isCountBased: Boolean get() = task.timerMode == "none"
    val isTimed: Boolean get() = !isCountBased
}

data class QuickActionUiState(
    val taskId: String,
    val title: String,
    val icon: String?,
    val color: Long,
    val todayFocusCount: Int,
    val totalFocusCount: Int,
    val totalFocusSeconds: Long,
    val weekMinutes: List<Int>,
    val canMoveUp: Boolean,
    val canMoveDown: Boolean,
    val countBased: Boolean = false,
    val isDone: Boolean = false,
    /** 快捷面板里的「计时方式 / 专注时长」，与编辑页写的是同一组 Task 字段。 */
    val timerMode: String = "countdown",
    val focusMinutes: Int = 25,
)

/** 首页「进行中专注」条：只读快照，操作转发给 FocusActionReceiver。 */
data class FocusOngoingUi(
    val taskId: String?,
    val phaseLabel: String,
    val timeLabel: String,
    val active: Boolean,
    val paused: Boolean,
    val awaitingSettle: Boolean,
    val isBreak: Boolean,
)

data class TodoUiState(
    val loading: Boolean = true,
    val today: LocalDate = LocalDate.now(),
    val cards: List<TodoCardUi> = emptyList(),
    val quickAction: QuickActionUiState? = null,
    val error: String? = null,
)
