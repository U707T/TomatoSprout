package com.u707t.tomatosprout.ui.tasks

import com.u707t.tomatosprout.domain.TaskType

enum class QuickTaskType(val label: String, val taskType: TaskType) {
    TODO("待办", TaskType.TODO),
    HABIT("习惯", TaskType.HABIT),
    GOAL("目标", TaskType.GOAL),
}

enum class QuickTimerMode(val label: String, val storage: String) {
    COUNTDOWN("倒计时", "countdown"),
    COUNTUP("正计时", "countup"),
    NONE("不计时", "none"),
}

data class QuickAddUiState(
    val title: String = "",
    // 番茄ToDo 的「+」默认先建一条普通待办；时长只是待办的属性，不再单列「番茄」类型。
    val type: QuickTaskType = QuickTaskType.TODO,
    val timer: QuickTimerMode = QuickTimerMode.COUNTDOWN,
    val durationMinutes: Int = 25,
    val saving: Boolean = false,
    val error: String? = null,
)
