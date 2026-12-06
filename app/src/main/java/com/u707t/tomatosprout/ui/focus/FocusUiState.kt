package com.u707t.tomatosprout.ui.focus

import com.u707t.tomatosprout.domain.AppSettings
import com.u707t.tomatosprout.domain.Badge
import com.u707t.tomatosprout.domain.InterruptReason
import com.u707t.tomatosprout.domain.Task
import com.u707t.tomatosprout.domain.TimerState
import com.u707t.tomatosprout.domain.TodayFocusSummary
import java.time.LocalDate

data class SessionSummary(
    val minutes: Int,
    val taskTitle: String?,
    val newBadges: List<Badge>,
    val actualSeconds: Int = 0,
    val discarded: Boolean = false,
    val discardReason: String? = null,
    val checkInWritten: Boolean = false,
    val streak: Int = 0,
    val interrupted: Boolean = false,
    val isBreak: Boolean = false,
    val attributedDate: LocalDate? = null,
    val crossDay: Boolean = false,
    /** 中断原因展示文案；完成/丢弃时为空。 */
    val interruptReason: String? = null,
    /** 今天刚好完成第 4/8/12… 个番茄，摘要里建议长休息。 */
    val longBreakDue: Boolean = false,
)

/** 正向计时结束后询问「是否记录」；倒计时自然结束不会出现。 */
data class RecordPrompt(
    val taskId: String?,
    val taskTitle: String?,
    val mode: String,
    val plannedSeconds: Int,
    val actualSeconds: Int,
    val startedAt: Long,
    val endedAt: Long,
    val interruptionCount: Int,
)

/** 手动停止倒计时前的拦截确认。 */
data class StopConfirm(
    val actualSeconds: Int,
    val plannedSeconds: Int,
    val strict: Boolean,
    val reason: InterruptReason = InterruptReason.DISTRACTED,
) {
    val remainingSeconds: Int get() = (plannedSeconds - actualSeconds).coerceAtLeast(0)
}

/** 未完成的专注结算完成后，计时页需要带着一句反馈直接退出。 */
data class FocusExit(val message: String, val rejected: Boolean = false)

data class FocusUiState(
    val loading: Boolean = true,
    val timer: TimerState? = null,
    val nowMono: Long = 0L,
    val tasks: List<Task> = emptyList(),
    val selectedTaskId: String? = null,
    val focusMinutes: Int = 25,
    val breakMinutes: Int = 5,
    val settings: AppSettings = AppSettings(),
    val summary: SessionSummary? = null,
    val recordPrompt: RecordPrompt? = null,
    val stopConfirm: StopConfirm? = null,
    val error: String? = null,
    val keepScreenOn: Boolean = false,
    val brightness: Float = -1f,
    val immersive: Boolean = false,
    val audioTrack: FocusAudioOption = FocusAudioOption.NONE,
    val audioPlaying: Boolean = false,
    /** 今日已专注：空闲态给「选多久」一个参考，口径与首页/统计一致。 */
    val todayFocus: TodayFocusSummary = TodayFocusSummary(0, 0, 0),
) {
    val isRunning: Boolean get() = timer?.isActive == true
    val selectedTask: Task? get() = tasks.firstOrNull { it.id == selectedTaskId }
}
