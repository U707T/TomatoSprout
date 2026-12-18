package com.u707t.tomatosprout

import com.u707t.tomatosprout.domain.GoalProgress
import com.u707t.tomatosprout.domain.Task
import com.u707t.tomatosprout.domain.TaskStatus
import com.u707t.tomatosprout.domain.TaskType
import com.u707t.tomatosprout.ui.tasks.QuickAddUiState
import com.u707t.tomatosprout.ui.tasks.QuickTaskType
import com.u707t.tomatosprout.ui.tasks.QuickTimerMode
import com.u707t.tomatosprout.ui.tasks.TaskFilter
import com.u707t.tomatosprout.ui.tasks.TaskPrimaryAction
import com.u707t.tomatosprout.ui.tasks.TodoCardUi
import com.u707t.tomatosprout.ui.tasks.filterCards
import com.u707t.tomatosprout.ui.tasks.isTaskCompleteToday
import com.u707t.tomatosprout.ui.tasks.matchesTaskFilter
import com.u707t.tomatosprout.ui.tasks.primaryTaskAction
import com.u707t.tomatosprout.ui.tasks.splitTaskSections
import com.u707t.tomatosprout.ui.tasks.taskActionSupportsCheckSwipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskPrimaryActionTest {

    private fun card(
        id: String,
        type: TaskType = TaskType.TODO,
        timerMode: String = "none",
        done: Boolean = false,
        checkedToday: Boolean = false,
        scheduledToday: Boolean = true,
        target: Int = 1,
    ) = TodoCardUi(
        task = Task(
            id = id,
            type = type,
            title = id,
            status = if (done) TaskStatus.DONE else TaskStatus.TODO,
            createdAt = 0L,
            updatedAt = 0L,
            timerMode = timerMode,
        ),
        timerLabel = "测试",
        todayFocusCount = 0,
        todayFocusMinutes = 0,
        totalFocusCount = 0,
        totalFocusSeconds = 0L,
        weekMinutes = List(7) { 0 },
        subtaskDone = 0,
        subtaskTotal = 0,
        goal = null as GoalProgress?,
        checkedToday = checkedToday,
        habitTarget = target,
        scheduledToday = scheduledToday,
    )

    @Test
    fun `checked todo uses undo instead of needing two taps through reopen`() {
        // 真实数据：TODO 打卡后同时 status=DONE 和 checkedToday=true。
        val checked = card("todo", done = true, checkedToday = true)
        assertEquals(TaskPrimaryAction.UNDO_CHECK_IN, primaryTaskAction(checked))
        assertTrue(isTaskCompleteToday(checked))
        assertTrue(taskActionSupportsCheckSwipe(primaryTaskAction(checked)))
    }

    @Test
    fun `manual completion without a checkin is reopened`() {
        val manualDone = card("done", done = true)
        assertEquals(TaskPrimaryAction.REOPEN, primaryTaskAction(manualDone))
        assertTrue(taskActionSupportsCheckSwipe(primaryTaskAction(manualDone)))
    }

    @Test
    fun `timed task with a checkin today stays active and can start another round`() {
        val focused = card("pomo", timerMode = "countdown", checkedToday = true)
        assertEquals(TaskPrimaryAction.START, primaryTaskAction(focused))
        assertFalse(isTaskCompleteToday(focused))
        assertFalse(taskActionSupportsCheckSwipe(primaryTaskAction(focused)))
    }

    @Test
    fun `completed timed task is reopened rather than starting focus`() {
        val doneTimed = card("pomo-done", timerMode = "countdown", done = true)
        assertEquals(TaskPrimaryAction.REOPEN, primaryTaskAction(doneTimed))
        assertTrue(isTaskCompleteToday(doneTimed))
    }

    @Test
    fun `habit outside today's schedule shows rest instead of a failing checkin`() {
        val rest = card(
            "habit-rest",
            type = TaskType.HABIT,
            scheduledToday = false,
            target = 3,
        )
        assertEquals(TaskPrimaryAction.REST_DAY, primaryTaskAction(rest))
        assertFalse(taskActionSupportsCheckSwipe(primaryTaskAction(rest)))

        // 已经打满的仍然可以撤销，不能被「休息日」文案吞掉。
        val alreadyChecked = rest.copy(checkedToday = true)
        assertEquals(TaskPrimaryAction.UNDO_CHECK_IN, primaryTaskAction(alreadyChecked))
    }

    @Test
    fun `partial multi count habit remains active while reached target moves to completed`() {
        val partial = card("target", type = TaskType.HABIT, target = 3)
        val reached = partial.copy(checkedToday = true)
        assertEquals(TaskPrimaryAction.CHECK_IN, primaryTaskAction(partial))
        assertFalse(isTaskCompleteToday(partial))
        assertTrue(isTaskCompleteToday(reached))
    }

    @Test
    fun `sections separate checkin completed habits without hiding timed progress`() {
        val cards = listOf(
            card("do", checkedToday = true),
            card("habit", type = TaskType.HABIT, checkedToday = true),
            card("partial-habit", type = TaskType.HABIT, target = 3),
            card("focused", timerMode = "countdown", checkedToday = true),
            card("manual-done", timerMode = "countup", done = true),
        )
        val sections = splitTaskSections(cards)
        assertEquals(listOf("partial-habit", "focused"), sections.active.map { it.task.id })
        assertEquals(listOf("do", "habit", "manual-done"), sections.completed.map { it.task.id })
    }

    @Test
    fun `hide completed also hides count based tasks completed by today's checkin`() {
        val cards = listOf(
            card("open"),
            card("checked", type = TaskType.HABIT, checkedToday = true),
            card("focused", timerMode = "countdown", checkedToday = true),
        )
        assertEquals(
            listOf("open", "focused"),
            filterCards(cards, TaskFilter.ALL, hideDone = true).map { it.task.id },
        )
    }

    @Test
    fun `new task defaults to a normal todo with a 25 minute countdown`() {
        val state = QuickAddUiState()
        assertEquals(QuickTaskType.TODO, state.type)
        assertEquals(QuickTimerMode.COUNTDOWN, state.timer)
        assertEquals(25, state.durationMinutes)
        assertEquals(listOf(QuickTaskType.TODO, QuickTaskType.HABIT, QuickTaskType.GOAL), QuickTaskType.entries)
    }

    @Test
    fun `timed filter follows timer mode instead of the legacy pomodoro task type`() {
        val timedTodo = card("timed-todo", timerMode = "countdown")
        val checkInTodo = card("checkin-todo")
        val legacyPomodoro = card("legacy-pomodoro", type = TaskType.POMODORO, timerMode = "countdown")

        assertEquals(listOf("全部", "习惯", "待办", "目标", "计时"), TaskFilter.entries.map { it.label })
        assertEquals(listOf("timed-todo", "checkin-todo"), filterCards(listOf(timedTodo, checkInTodo), TaskFilter.TODO, false).map { it.task.id })
        assertEquals(
            listOf("timed-todo", "legacy-pomodoro"),
            filterCards(listOf(timedTodo, checkInTodo, legacyPomodoro), TaskFilter.TIMED, false).map { it.task.id },
        )
        assertTrue(matchesTaskFilter(timedTodo, TaskFilter.TIMED))
        assertFalse(matchesTaskFilter(checkInTodo, TaskFilter.TIMED))
    }
}
