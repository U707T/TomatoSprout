package com.u707t.tomatosprout.ui.tasks

/**
 * 任务卡片上唯一的主操作。
 *
 * 番茄ToDo 的卡片习惯把「开始 / 打卡 / 完成」直接写在按钮上；这里也把状态到动作的
 * 映射收敛成一个纯函数，卡片、右滑和长按面板都调用它，避免出现
 * 「已经完成但按一下只清掉状态，要按两下才撤销打卡」这种两套语义。
 */
enum class TaskPrimaryAction(val label: String) {
    START("开始"),
    CHECK_IN("打卡"),
    UNDO_CHECK_IN("已完成"),
    REOPEN("重开"),
    REST_DAY("休息日"),
}

/** 一个任务是否已经完成「今天这一轮」。 */
fun isTaskCompleteToday(card: TodoCardUi): Boolean =
    card.isDone || (card.isCountBased && card.checkedToday)

fun primaryTaskAction(card: TodoCardUi): TaskPrimaryAction = when {
    // 计时任务的今日打卡只是进度：还可以继续开启下一轮专注，不能被当作不可操作。
    !card.isCountBased -> if (card.isDone) TaskPrimaryAction.REOPEN else TaskPrimaryAction.START

    // 打卡是完成状态的事实来源。先撤销打卡，不能只把 status 改回去却把今日打卡留在原位。
    card.checkedToday -> TaskPrimaryAction.UNDO_CHECK_IN
    card.isDone -> TaskPrimaryAction.REOPEN
    !card.scheduledToday -> TaskPrimaryAction.REST_DAY
    else -> TaskPrimaryAction.CHECK_IN
}

/** 计时任务右滑不能触发「开始」；重开是安全的，可以被右滑复用。 */
fun taskActionSupportsCheckSwipe(action: TaskPrimaryAction): Boolean =
    action == TaskPrimaryAction.CHECK_IN ||
        action == TaskPrimaryAction.UNDO_CHECK_IN ||
        action == TaskPrimaryAction.REOPEN

/** 首页列表的两个分区；输入顺序不变，排序与筛选仍由调用方决定。 */
data class TaskSections(
    val active: List<TodoCardUi>,
    val completed: List<TodoCardUi>,
)

fun splitTaskSections(cards: List<TodoCardUi>): TaskSections =
    TaskSections(
        active = cards.filterNot(::isTaskCompleteToday),
        completed = cards.filter(::isTaskCompleteToday),
    )
