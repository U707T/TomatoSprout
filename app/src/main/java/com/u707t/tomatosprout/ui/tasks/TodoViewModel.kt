package com.u707t.tomatosprout.ui.tasks

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.u707t.tomatosprout.data.focus.FocusSnapshotRepository
import com.u707t.tomatosprout.domain.CheckInResult
import com.u707t.tomatosprout.domain.CheckInUseCase
import com.u707t.tomatosprout.domain.HabitSchedule
import com.u707t.tomatosprout.domain.ReminderRepository
import com.u707t.tomatosprout.domain.ReminderRule
import com.u707t.tomatosprout.domain.ReminderSchedule
import com.u707t.tomatosprout.domain.SettingsRepository
import com.u707t.tomatosprout.domain.StatsUseCase
import com.u707t.tomatosprout.domain.SubTaskRepository
import com.u707t.tomatosprout.domain.Task
import com.u707t.tomatosprout.domain.TaskStatus
import com.u707t.tomatosprout.domain.TaskType
import com.u707t.tomatosprout.domain.TaskUseCase
import com.u707t.tomatosprout.domain.TimerEngine
import com.u707t.tomatosprout.domain.TimerPhase
import com.u707t.tomatosprout.domain.attributedLocalDate
import com.u707t.tomatosprout.notify.ReminderScheduler
import com.u707t.tomatosprout.ui.focus.FocusEventBus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import javax.inject.Inject
import kotlin.math.max

/** 撤销窗口内待删除的任务；真正写库由 [TodoViewModel] 的 viewModelScope 负责。 */
data class PendingDelete(val task: Task, val at: Long)

@HiltViewModel
class TodoViewModel @Inject constructor(
    private val useCase: TaskUseCase,
    private val stats: StatsUseCase,
    private val subTasks: SubTaskRepository,
    private val checkInUseCase: CheckInUseCase,
    private val reminders: ReminderRepository,
    private val reminderScheduler: ReminderScheduler,
    private val settingsRepo: SettingsRepository,
    private val savedStateHandle: SavedStateHandle,
    private val focusSnapshots: FocusSnapshotRepository,
    focusEvents: FocusEventBus,
) : ViewModel() {
    private val quickId = MutableStateFlow<String?>(null)
    private val refreshTick = MutableStateFlow(0)
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /**
     * 待删除任务（隐藏 + 10 秒撤销窗口）。
     *
     * 状态必须活在 ViewModel 里：以前挂在 TodoScreen 的组合作用域上，切 Tab 让
     * TodoRoute 出栈、旋转屏幕销毁 Activity 都会取消 delay 协程，删除被静默丢弃；
     * 任务重新出现且用户以为已经删掉了。
     */
    private val _pendingDelete = MutableStateFlow<PendingDelete?>(null)
    val pendingDelete: StateFlow<PendingDelete?> = _pendingDelete.asStateFlow()
    private var deleteJob: Job? = null

    /** 排序偏好存在 DataStore 里：换设备不自带，重装 / 清数据回到手动。 */
    val sort: StateFlow<TaskSort> = settingsRepo.settings
        .map { TaskSort.of(it.taskSort) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TaskSort.DEFAULT)

    fun setSort(mode: TaskSort) {
        viewModelScope.launch {
            settingsRepo.update { if (it.taskSort == mode.key) it else it.copy(taskSort = mode.key) }
        }
    }

    /** 已完成的任务默认留在列表底部；打开后只看还没做完的。 */
    val hideDone: StateFlow<Boolean> = settingsRepo.settings
        .map { it.hideDone }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setHideDone(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.update { if (it.hideDone == enabled) it else it.copy(hideDone = enabled) }
        }
    }

    init {
        // 进程被回收后重建：把没跑完的撤销窗口接上，超时就立即落地
        viewModelScope.launch { restorePendingDelete() }
        // 专注页结算后主动刷新首页，并给出一次性反馈（与 Room Flow 双保险）
        viewModelScope.launch {
            focusEvents.events.collect { event ->
                refreshTick.update { it + 1 }
                val minutes = max(1, event.actualSeconds / 60)
                messages.emit(
                    when {
                        event.discarded -> "本次专注未记录：${event.discardReason ?: "已丢弃"}"
                        event.interrupted -> "已记录中断 $minutes 分钟，不计入打卡"
                        event.checkInWritten && event.streak > 0 ->
                            "专注 $minutes 分钟 · 打卡成功 · 连续 ${event.streak} 天"
                        event.checkInWritten -> "专注 $minutes 分钟 · 打卡成功"
                        else -> "专注 $minutes 分钟已记录"
                    },
                )
            }
        }
    }

    /** 首页「进行中专注」条：独立 flow，避免每秒 tick 重算整张任务列表。 */
    val focusOngoing: StateFlow<FocusOngoingUi?> = focusSnapshots.observe()
        .map { focusOngoingUi(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val ui: StateFlow<TodoUiState> = combine(
        useCase.observeAll(),
        stats.observe(),
        subTasks.observeAll(),
        quickId,
        refreshTick,
    ) { allTasks, stat, allSubTasks, selectedId, _ ->
        // 用 runCatching 而不是 .catch：catch 会让整条 flow 终止，出错后「重试」就再也不会恢复
        runCatching {
        val zone = ZoneId.systemDefault()
        val today = stat.today
        val visible = allTasks.filter { it.deletedAt == null && it.parentId == null }
        val active = visible.sortedWith(
            compareBy(
                { it.status == TaskStatus.DONE },
                { it.sortOrder },
                { it.priority },
                { it.createdAt },
            ),
        )
        // 一次性分组，避免在任务循环里反复 filter 全部专注 / 打卡 / 子任务（O(任务数 × 记录数)）
        val completedByTask = stat.sessions
            .filter { it.completed }
            .groupBy { it.taskId }
        val todayChecksByTask = stat.checks
            .filter { it.date == today }
            .groupBy { it.taskId }
        val subTasksByParent = allSubTasks.groupBy { it.parentTaskId }
        val habitsByTask = stat.habits.associateBy { it.task.id }
        val weekStart = today.minusDays((today.dayOfWeek.value - 1).toLong())
        val weekDates = (0..6).map { weekStart.plusDays(it.toLong()) }
        val cards = active.map { task ->
            val todayChecks = todayChecksByTask[task.id].orEmpty()
            // 历史专注汇总与「今日专注」都基于 completedByTask，口径只有一份
            val completedSessions = completedByTask[task.id].orEmpty()
            val todayCompleted = completedSessions.filter { it.attributedLocalDate(zone) == today }
            val weekMinutes = weekDates.map { date ->
                completedSessions.filter { it.attributedLocalDate(zone) == date }
                    .sumOf { it.actualSeconds } / 60
            }
            val children = subTasksByParent[task.id].orEmpty()
            val habit = habitsByTask[task.id]
            val checkTarget = max(1, habit?.rule?.targetCountPerPeriod ?: 1)
            val checkCount = todayChecks.sumOf { max(1, it.count) }
            val scheduledToday = if (task.type == TaskType.HABIT && habit?.rule != null) {
                HabitSchedule.isScheduled(habit.rule, today)
            } else {
                true
            }
            TodoCardUi(
                task = task,
                timerLabel = when (task.timerMode) {
                    "none" -> "按次打卡"
                    "countup" -> "正向计时"
                    else -> "倒计时 · ${task.focusMinutes} 分钟"
                },
                todayFocusCount = todayCompleted.size,
                // 「番茄」只数倒计时完成（自由专注的正计时只算专注时长），与统计页同一口径
                todayPomoCount = todayCompleted.count { it.mode == "pomodoro" },
                todayFocusMinutes = todayCompleted.sumOf { it.actualSeconds } / 60,
                totalFocusCount = completedSessions.size,
                totalFocusSeconds = completedSessions.sumOf { it.actualSeconds.toLong() },
                weekMinutes = weekMinutes,
                subtaskDone = children.count { it.done },
                subtaskTotal = children.size,
                goal = stat.goalProgress[task.id],
                checkedToday = if (task.type == TaskType.HABIT) {
                    checkCount >= checkTarget
                } else {
                    todayChecks.isNotEmpty()
                },
                todayCheckInCount = checkCount,
                habitTarget = checkTarget,
                streak = habit?.currentStreak ?: 0,
                scheduledToday = scheduledToday,
            )
        }
        val selected = cards.firstOrNull { it.task.id == selectedId }
        val selectedIndex = cards.indexOfFirst { it.task.id == selectedId }
        TodoUiState(
            loading = false,
            today = today,
            cards = cards,
            quickAction = selected?.let {
                QuickActionUiState(
                    taskId = it.task.id,
                    title = it.task.title,
                    icon = it.task.icon,
                    color = it.task.color,
                    todayFocusCount = it.todayFocusCount,
                    totalFocusCount = it.totalFocusCount,
                    totalFocusSeconds = it.totalFocusSeconds,
                    weekMinutes = it.weekMinutes,
                    canMoveUp = selectedIndex > 0,
                    canMoveDown = selectedIndex >= 0 && selectedIndex < cards.lastIndex,
                    countBased = it.isCountBased,
                    // 快捷面板的按钮文案与主操作使用同一「今天是否已完成」口径。
                    isDone = isTaskCompleteToday(it),
                    timerMode = it.task.timerMode,
                    focusMinutes = it.task.focusMinutes,
                )
            },
        )
        }.getOrElse { TodoUiState(loading = false, error = it.message ?: "任务列表加载失败") }
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TodoUiState())

    fun refresh() {
        refreshTick.update { it + 1 }
    }

    /** 把只读快照转成首页那一行的展示数据；时间为 null 时首页不显示。 */
    private fun focusOngoingUi(snapshot: FocusSnapshotRepository.Snapshot?): FocusOngoingUi? {
        if (snapshot == null) return null
        val paused = snapshot.phase == TimerPhase.PAUSED
        val phaseLabel = when {
            snapshot.awaitingSettle -> "专注已结束"
            paused && snapshot.isBreak -> "休息已暂停"
            paused -> "已暂停"
            snapshot.isBreak -> "休息中"
            else -> "专注中"
        }
        val seconds = if (snapshot.isCountdown) snapshot.remainingSeconds else snapshot.elapsedSeconds
        return FocusOngoingUi(
            taskId = snapshot.taskId,
            phaseLabel = phaseLabel,
            timeLabel = TimerEngine.formatClock(seconds),
            active = snapshot.active,
            paused = paused,
            awaitingSettle = snapshot.awaitingSettle,
            isBreak = snapshot.isBreak,
        )
    }

    /** 快捷面板改计时方式：只改任务字段，不碰正在进行的这一轮计时。 */
    fun setTimerMode(task: Task, mode: String) {
        if (mode !in setOf("countdown", "countup") || task.timerMode == mode) return
        viewModelScope.launch {
            useCase.updateTask(task.copy(timerMode = mode, updatedAt = System.currentTimeMillis()))
        }
    }

    /** 快捷面板改专注时长：与编辑页同一范围（5–180 分钟），立即写回任务。 */
    fun setFocusMinutes(task: Task, minutes: Int) {
        val target = minutes.coerceIn(5, 180)
        if (task.focusMinutes == target) return
        viewModelScope.launch {
            useCase.updateTask(task.copy(focusMinutes = target, updatedAt = System.currentTimeMillis()))
        }
    }

    fun showQuickActions(taskId: String) {
        quickId.value = taskId
    }

    fun dismissQuickActions() {
        quickId.value = null
    }

    fun toggleCheckIn(task: Task) {
        if (task.timerMode != "none") {
            viewModelScope.launch {
                messages.emit("这是计时任务，请点「开始」完成一次专注后自动打卡")
            }
            return
        }
        viewModelScope.launch {
            when (val result = checkInUseCase.toggleToday(task)) {
                is CheckInResult.Checked ->
                    messages.emit(
                        if (result.streak > 0) "已打卡 · 连续 ${result.streak} 天" else "已打卡",
                    )
                // 撤销打卡的反馈由首页的 Snackbar（带「撤销」）负责，避免两条提示互相覆盖
                is CheckInResult.Undone -> Unit
                is CheckInResult.Rejected -> messages.emit(result.reason)
            }
        }
    }

    fun markDone(task: Task, done: Boolean) {
        viewModelScope.launch { useCase.setDone(task, done, System.currentTimeMillis()) }
    }

    /** 精确撤销今天的打卡（不走 toggle），供首页撤销条使用。 */
    fun undoCheckIn(task: Task) {
        viewModelScope.launch {
            when (val result = checkInUseCase.undoToday(task)) {
                is CheckInResult.Rejected -> messages.emit(result.reason)
                else -> Unit
            }
        }
    }

    fun cycleColor(task: Task) {
        val palette = listOf<Long>(
            0xFFFF6B6BL, 0xFFF3B58AL, 0xFFE5B95CL, 0xFF8FAE83L,
            0xFF7FB5B5L, 0xFF8C9ED6L, 0xFFC59ACFL,
        )
        val index = palette.indexOf(task.color).let { if (it < 0) 0 else it }
        val next = palette[(index + 1) % palette.size]
        viewModelScope.launch {
            useCase.updateTask(task.copy(color = next, updatedAt = System.currentTimeMillis()))
        }
    }

    fun move(taskId: String, delta: Int) {
        viewModelScope.launch { useCase.moveTask(taskId, delta, System.currentTimeMillis()) }
    }

    /** 快捷面板「提醒」用：读当前任务的提醒规则，没有就返回 null。 */
    suspend fun reminderRule(taskId: String): ReminderRule? =
        reminders.forTask(taskId)?.takeIf { it.enabled && it.deletedAt == null }

    /**
     * 直接设置 / 关闭提醒，不必进编辑页。
     *
     * 复用同一条规则（含墓碑 id），因为 `taskId` 上有唯一索引；
     * 新时间排期前先取消旧 Alarm，避免两条提醒同时响。
     */
    fun setReminder(task: Task, timeOfDay: String?) {
        viewModelScope.launch {
            val existing = reminders.forTask(task.id)
            if (timeOfDay == null) {
                if (existing != null) {
                    reminders.deleteForTask(task.id, System.currentTimeMillis())
                    reminderScheduler.cancel(existing.id)
                }
                messages.emit("已关闭「${task.title}」的提醒")
                return@launch
            }
            val now = System.currentTimeMillis()
            val saved = reminders.saveForTask(
                ReminderRule(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    taskId = task.id,
                    timeOfDay = timeOfDay,
                    weekdaysMask = existing?.weekdaysMask ?: 0b1111111,
                    enabled = true,
                    updatedAt = now,
                    deletedAt = null,
                ),
            )
            reminderScheduler.cancel(saved.id)
            reminderScheduler.schedule(saved)
            // 设完直接告诉用户「会不会响、什么时候响」；与真实排期同一份规则
            val next = ReminderSchedule.nextLabel(saved.timeOfDay, saved.weekdaysMask, ZonedDateTime.now())
            messages.emit("提醒已设为 $timeOfDay；$next")
        }
    }

    /**
     * 物理删除在 v1.6 中改为软删除：任务立即从首页消失，
     * 但 CheckIn / FocusSession 保留，历史页显示「[已删除] 原任务名」。
     *
     * [announce] 为 false 时由调用方（滑动删除 + 撤销条）负责提示，
     * 避免「撤销窗口还没结束就先弹一条已删除」。
     */
    fun delete(task: Task, announce: Boolean = true) {
        viewModelScope.launch {
            // 先取提醒规则 id，删除后取消已排期的 Alarm，避免幽灵提醒
            val reminder = reminders.forTask(task.id)
            useCase.delete(task, System.currentTimeMillis())
            reminder?.let { reminderScheduler.cancel(it.id) }
            quickId.value = null
            if (announce) messages.emit("已删除「${task.title}」，历史记录已保留")
        }
    }

    /**
     * 左滑 / 长按删除：先隐藏 + 10 秒撤销窗口，窗口结束才真正写库。
     * 计时器跑在 [viewModelScope] 里，切 Tab、旋转屏幕都不会取消。
     */
    fun deleteWithUndo(task: Task) {
        // 同一时间只留一条撤销条：上一条还没落地就先落地，避免两条删除互相覆盖
        commitPendingDelete()
        val at = System.currentTimeMillis()
        _pendingDelete.value = PendingDelete(task, at)
        savedStateHandle[KEY_PENDING_DELETE] = task.id
        savedStateHandle[KEY_PENDING_DELETE_AT] = at
        scheduleDelete(deadline = at + UNDO_WINDOW_MS)
    }

    /** 点「撤销」：取消到期删除，任务回到列表。 */
    fun undoDelete() {
        deleteJob?.cancel()
        deleteJob = null
        _pendingDelete.value = null
        clearSavedPendingDelete()
    }

    private suspend fun restorePendingDelete() {
        val id = savedStateHandle.get<String>(KEY_PENDING_DELETE) ?: return
        val at = savedStateHandle.get<Long>(KEY_PENDING_DELETE_AT) ?: 0L
        val task = runCatching { useCase.observeAll().first() }
            .getOrDefault(emptyList())
            .firstOrNull { it.id == id && it.deletedAt == null }
        if (task == null) {
            clearSavedPendingDelete()
            return
        }
        _pendingDelete.value = PendingDelete(task, at)
        val deadline = at + UNDO_WINDOW_MS
        if (System.currentTimeMillis() >= deadline) {
            commitPendingDelete()
        } else {
            scheduleDelete(deadline)
        }
    }

    private fun scheduleDelete(deadline: Long) {
        deleteJob?.cancel()
        deleteJob = viewModelScope.launch {
            val wait = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
            if (wait > 0L) delay(wait)
            commitPendingDelete()
        }
    }

    /** 撤销窗口结束（或被下一条替换）：真正软删除。 */
    private fun commitPendingDelete() {
        val pending = _pendingDelete.value ?: return
        _pendingDelete.value = null
        deleteJob = null
        clearSavedPendingDelete()
        delete(pending.task, announce = false)
    }

    private fun clearSavedPendingDelete() {
        savedStateHandle.remove<String>(KEY_PENDING_DELETE)
        savedStateHandle.remove<Long>(KEY_PENDING_DELETE_AT)
    }

    private companion object {
        const val KEY_PENDING_DELETE = "pending_delete_id"
        const val KEY_PENDING_DELETE_AT = "pending_delete_at"
    }
}
