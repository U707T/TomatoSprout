package com.u707t.tomatosprout.ui.edit

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.u707t.tomatosprout.domain.Frequency
import com.u707t.tomatosprout.domain.GoalRule
import com.u707t.tomatosprout.domain.HabitRule
import com.u707t.tomatosprout.domain.ReminderRule
import com.u707t.tomatosprout.domain.SubTask
import com.u707t.tomatosprout.domain.Task
import com.u707t.tomatosprout.domain.TaskStatus
import com.u707t.tomatosprout.domain.TaskType
import com.u707t.tomatosprout.domain.TaskUseCase
import com.u707t.tomatosprout.notify.ReminderScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.UUID
import javax.inject.Inject

data class EditState(
    val taskId: String? = null,
    val type: TaskType = TaskType.HABIT,
    val title: String = "",
    val note: String = "",
    val icon: String = "🌱",
    val color: Long = 0xFFFF6B6B,
    val priority: Int = 1,
    val dueAt: Long? = null,
    val frequency: Frequency = Frequency.DAILY,
    val targetCount: Int = 1,
    val weekdaysMask: Int = 0b0011111,
    val intervalDays: Int = 1,
    val startDate: LocalDate = LocalDate.now(),
    val reminderEnabled: Boolean = false,
    val reminderTime: String = "20:00",
    val goalTarget: String = "",
    val goalEndDate: LocalDate = LocalDate.now().plusDays(30),
    val timerMode: String = "none",
    val focusMinutes: Int = 25,
    /** 预估番茄数；0 = 不设目标。每完成一次专注，实际番茄数 +1。 */
    val estimatedPomos: Int = 0,
    val subtasks: List<SubTask> = emptyList(),
    val loading: Boolean = true,
    val saving: Boolean = false,
    val error: String? = null,
) {
    val isNew: Boolean get() = taskId == null
}

@HiltViewModel
class HabitEditViewModel @Inject constructor(
    private val useCase: TaskUseCase,
    private val scheduler: ReminderScheduler,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val taskId: String? = savedStateHandle.get<String>("taskId")
    private val prefillTitle: String? = savedStateHandle.get<String>("prefillTitle")
    private val prefillType: String? = savedStateHandle.get<String>("prefillType")
    private val prefillTimerMode: String? = savedStateHandle.get<String>("prefillTimerMode")
    private val prefillMinutes: Int? = savedStateHandle.get<Int>("prefillMinutes")
    private val _state = MutableStateFlow(EditState(taskId = taskId))
    val state: StateFlow<EditState> = _state.asStateFlow()
    val saved = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private var createdAt: Long = System.currentTimeMillis()
    private var existingStatus: TaskStatus = TaskStatus.TODO
    private var existingSortOrder: Int = 0
    private var existingReminderId: String? = null
    private var existingCompletedPomos: Int = 0
    private var existingRepeatRule: String? = null
    private var existingDeletedAt: Long? = null

    /** 打开页面时的快照，用来判断有没有未保存的修改。 */
    private var baseline: EditState? = null

    // 子任务也属于表单草稿：顶部返回 / 系统返回的「放弃修改」必须能一起撤销。
    private fun snapshot(state: EditState) = state.copy(
        loading = false,
        saving = false,
        error = null,
    )

    /** 有未保存修改时，返回要先问一句。 */
    fun isDirty(): Boolean {
        val base = baseline ?: return false
        return snapshot(_state.value) != base
    }

    init {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        if (taskId == null) {
            _state.update {
                it.copy(
                    loading = false,
                    title = prefillTitle ?: it.title,
                    type = prefillType?.let { value -> runCatching { TaskType.valueOf(value) }.getOrNull() } ?: it.type,
                    timerMode = prefillTimerMode ?: it.timerMode,
                    focusMinutes = prefillMinutes?.coerceIn(5, 180) ?: it.focusMinutes,
                )
            }
            baseline = snapshot(_state.value)
            return
        }
        val task = useCase.task(taskId)
        if (task == null) {
            _state.update { it.copy(loading = false, error = "任务不存在") }
            return
        }
        createdAt = task.createdAt
        existingStatus = task.status
        existingSortOrder = task.sortOrder
        existingCompletedPomos = task.completedPomos
        existingRepeatRule = task.repeatRule
        existingDeletedAt = task.deletedAt
        val habit = useCase.habitRule(taskId)
        val goal = useCase.goalRule(taskId)
        val reminder = useCase.reminder(taskId)
        existingReminderId = reminder?.id
        val children = useCase.subtasks(taskId)
        _state.update {
            it.copy(
                taskId = task.id,
                type = task.type,
                title = task.title,
                note = task.note.orEmpty(),
                icon = task.icon ?: "🌱",
                color = task.color,
                priority = task.priority,
                dueAt = task.dueAt,
                frequency = habit?.frequency ?: Frequency.DAILY,
                targetCount = habit?.targetCountPerPeriod ?: 1,
                weekdaysMask = habit?.weekdaysMask ?: 0b0011111,
                intervalDays = habit?.intervalDays ?: 1,
                // 开始日期是统计区间的左端点：习惯看 habitRule，目标看 goalRule。
                // 只读 habitRule 会让已有目标在「编辑 → 保存」时被重置成今天，
                // 历史进度（GoalProgress 只统计 startDate..endDate）随之消失。
                startDate = habit?.startDate ?: goal?.startDate ?: LocalDate.now(),
                reminderEnabled = reminder?.enabled ?: false,
                reminderTime = reminder?.timeOfDay ?: "20:00",
                goalTarget = goal?.targetTotalCount?.toString().orEmpty(),
                goalEndDate = goal?.endDate ?: LocalDate.now().plusDays(30),
                timerMode = task.timerMode,
                focusMinutes = task.focusMinutes,
                estimatedPomos = task.estimatedPomos,
                subtasks = children,
                loading = false,
            )
        }
        baseline = snapshot(_state.value)
    }

    fun edit(transform: (EditState) -> EditState) = _state.update(transform)

    fun setType(type: TaskType) = edit { state ->
        val defaultTimer = when (type) {
            // 新建待办默认就是一条 25 分钟番茄钟待办；类型不再单列「番茄」。
            TaskType.TODO -> "countdown"
            TaskType.POMODORO -> "countdown"
            TaskType.HABIT, TaskType.GOAL -> "none"
        }
        state.copy(
            type = type,
            timerMode = if (state.isNew) defaultTimer else state.timerMode,
        )
    }
    fun setTitle(value: String) = edit { it.copy(title = value.take(60)) }
    fun setNote(value: String) = edit { it.copy(note = value.take(500)) }
    fun setIcon(value: String) = edit { it.copy(icon = value) }
    fun setColor(value: Long) = edit { it.copy(color = value) }
    fun setPriority(value: Int) = edit { it.copy(priority = value) }
    fun setFrequency(value: Frequency) = edit { it.copy(frequency = value) }
    fun setTargetCount(value: Int) = edit { it.copy(targetCount = value.coerceIn(1, 20)) }
    fun setWeekdaysMask(value: Int) = edit { it.copy(weekdaysMask = value) }
    fun setIntervalDays(value: Int) = edit { it.copy(intervalDays = value.coerceIn(1, 60)) }
    fun setStartDate(value: LocalDate) = edit { it.copy(startDate = value) }
    fun setReminderEnabled(value: Boolean) = edit { it.copy(reminderEnabled = value) }
    fun setReminderTime(value: String) = edit { it.copy(reminderTime = value) }
    fun setGoalTarget(value: String) = edit { it.copy(goalTarget = value.filter { c -> c.isDigit() }.take(7)) }
    fun setGoalEndDate(value: LocalDate) = edit { it.copy(goalEndDate = value) }
    fun setDueAt(value: Long?) = edit { it.copy(dueAt = value) }
    fun setTimerMode(value: String) = edit { it.copy(timerMode = value) }
    fun setFocusMinutes(value: Int) = edit { it.copy(focusMinutes = value.coerceIn(5, 180)) }
    fun setEstimatedPomos(value: Int) = edit { it.copy(estimatedPomos = value.coerceIn(0, 99)) }
    fun clearError() = edit { it.copy(error = null) }

    fun save() {
        val current = _state.value
        if (current.title.isBlank()) {
            edit { it.copy(error = "给这件事起个名字吧") }
            return
        }
        if (current.type == TaskType.HABIT && current.frequency == Frequency.WEEKLY && current.weekdaysMask == 0) {
            edit { it.copy(error = "每周模式至少选择一个星期") }
            return
        }
        if (current.type == TaskType.GOAL && current.goalEndDate.isBefore(current.startDate)) {
            edit { it.copy(error = "截止日期不能早于开始日期") }
            return
        }
        if (current.saving) return
        edit { it.copy(saving = true) }
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val id = current.taskId ?: UUID.randomUUID().toString()
            val task = Task(
                id = id,
                type = current.type,
                title = current.title.trim(),
                note = current.note.trim().takeIf { it.isNotEmpty() },
                color = current.color,
                icon = current.icon,
                priority = current.priority,
                dueAt = current.dueAt,
                repeatRule = existingRepeatRule,
                estimatedPomos = current.estimatedPomos,
                completedPomos = existingCompletedPomos,
                createdAt = createdAt,
                updatedAt = now,
                status = existingStatus,
                parentId = useCase.task(id)?.parentId,
                sortOrder = existingSortOrder,
                timerMode = current.timerMode,
                focusMinutes = current.focusMinutes,
                deletedAt = existingDeletedAt,
            )
            val habit = if (current.type == TaskType.HABIT) {
                HabitRule(
                    taskId = id,
                    frequency = current.frequency,
                    targetCountPerPeriod = current.targetCount,
                    weekdaysMask = current.weekdaysMask,
                    intervalDays = current.intervalDays,
                    startDate = current.startDate,
                )
            } else null
            val goal = if (current.type == TaskType.GOAL) {
                GoalRule(
                    taskId = id,
                    startDate = current.startDate,
                    endDate = current.goalEndDate,
                    targetTotalCount = current.goalTarget.toIntOrNull(),
                )
            } else null
            val reminder = if (current.reminderEnabled) {
                ReminderRule(
                    id = existingReminderId ?: UUID.randomUUID().toString(),
                    taskId = id,
                    timeOfDay = current.reminderTime,
                    weekdaysMask = when (current.frequency) {
                        Frequency.WEEKLY -> current.weekdaysMask
                        Frequency.WEEKDAYS -> 0b0011111
                        else -> 0b1111111
                    },
                    enabled = true,
                )
            } else null
            val savedReminder = runCatching {
                val saved = useCase.save(task, habit, goal, reminder)
                // 子任务在编辑页里只改内存草稿，点保存时再统一落库。
                // 不按当前类型过滤：用户可能先改子任务再切换类型，不能静默丢掉刚才的修改。
                val previous = baseline?.subtasks.orEmpty().associateBy { it.id }
                // 1) 删除：原来有、当前草稿里已经没有。
                previous.values
                    .filter { old -> old.parentTaskId.isNotBlank() && current.subtasks.none { it.id == old.id } }
                    .forEach { old -> useCase.deleteSubtask(old) }
                // 2) 勾选 / 取消：只写有变化的已有子任务。
                current.subtasks.filter { it.parentTaskId.isNotBlank() }.forEach { item ->
                    val old = previous[item.id]
                    if (old != null && old.done != item.done) useCase.setSubtaskDone(item, item.done)
                }
                // 3) 新增：草稿的 parentTaskId 为空，保存拿到真实 id 后再写入。
                current.subtasks.filter { it.parentTaskId.isBlank() }.forEach { draft ->
                    val created = useCase.addSubtask(id, draft.title, now)
                    if (draft.done) useCase.setSubtaskDone(created, true)
                }
                saved
            }.getOrElse { e ->
                edit { it.copy(saving = false, error = e.message ?: "保存失败") }
                return@launch
            }
            // 重新排期提醒（旧规则若存在先取消）
            existingReminderId?.let { scheduler.cancel(it) }
            savedReminder?.let { scheduler.schedule(it) }
            edit { it.copy(saving = false) }
            saved.emit(Unit)
        }
    }

    /**
     * v1.6：取消归档，直接软删除任务。
     * CheckIn / FocusSession 不级联删除，历史页会显示「[已删除] 原任务名」。
     */
    fun delete() {
        val current = _state.value
        val id = current.taskId ?: return
        viewModelScope.launch {
            useCase.task(id)?.let { useCase.delete(it, System.currentTimeMillis()) }
            existingReminderId?.let { scheduler.cancel(it) }
            saved.emit(Unit)
        }
    }

    fun addSubtask(title: String) {
        if (title.isBlank()) return
        val current = _state.value
        val draft = SubTask(
            id = UUID.randomUUID().toString(),
            parentTaskId = "",
            title = title.trim(),
            sortOrder = (current.subtasks.maxOfOrNull { it.sortOrder } ?: -1) + 1,
            createdAt = System.currentTimeMillis(),
        )
        edit { it.copy(subtasks = it.subtasks + draft) }
    }

    fun toggleSubtask(subTask: SubTask) {
        edit { state ->
            state.copy(
                subtasks = state.subtasks.map {
                    if (it.id == subTask.id) it.copy(done = !it.done) else it
                },
            )
        }
    }

    fun deleteSubtask(subTask: SubTask) {
        edit { state -> state.copy(subtasks = state.subtasks.filterNot { it.id == subTask.id }) }
    }
}
