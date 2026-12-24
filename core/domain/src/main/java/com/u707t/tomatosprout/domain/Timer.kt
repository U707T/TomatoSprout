package com.u707t.tomatosprout.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max

enum class TimerPhase { IDLE, RUNNING, PAUSED, FINISHED }
enum class TimerMode { COUNTDOWN, COUNTUP }

/**
 * 不可变计时状态。所有时间计算只基于单调时钟（elapsedRealtime），
 * 因此修改系统时间不会影响已流逝时长。
 */
data class TimerState(
    val mode: TimerMode,
    val phase: TimerPhase,
    val plannedSeconds: Int,
    val accumulatedMillis: Long = 0L,
    val runningSince: Long? = null,
    val startedAtEpoch: Long = 0L,
    val strict: Boolean = false,
    val interruptionCount: Int = 0,
    val isBreak: Boolean = false,
) {
    fun elapsedMillis(nowMono: Long): Long =
        accumulatedMillis + if (phase == TimerPhase.RUNNING && runningSince != null) {
            max(0L, nowMono - runningSince)
        } else 0L

    fun elapsedSeconds(nowMono: Long): Int = (elapsedMillis(nowMono) / 1000L).toInt()

    fun remainingMillis(nowMono: Long): Long =
        max(0L, plannedSeconds * 1000L - elapsedMillis(nowMono))

    val isActive: Boolean get() = phase == TimerPhase.RUNNING || phase == TimerPhase.PAUSED
}

sealed interface PauseResult {
    data class Ok(val state: TimerState) : PauseResult
    data object StrictBlocked : PauseResult
    data object NotRunning : PauseResult
}

object TimerEngine {

    /** 计划时长上限：3 小时，与设置里的范围一致。 */
    const val MAX_PLANNED_SECONDS = 10_800

    fun start(
        mode: TimerMode,
        plannedSeconds: Int,
        nowMono: Long,
        nowEpoch: Long,
        strict: Boolean = false,
        isBreak: Boolean = false,
    ): TimerState = TimerState(
        mode = mode,
        phase = TimerPhase.RUNNING,
        plannedSeconds = plannedSeconds.coerceIn(60, MAX_PLANNED_SECONDS),
        accumulatedMillis = 0L,
        runningSince = nowMono,
        startedAtEpoch = nowEpoch,
        strict = strict,
        isBreak = isBreak,
    )

    /** 暂停/继续共用一个入口；严格模式禁止暂停。 */
    fun togglePause(state: TimerState, nowMono: Long): PauseResult {
        if (!state.isActive) return PauseResult.NotRunning
        return when (state.phase) {
            TimerPhase.RUNNING -> {
                if (state.strict) return PauseResult.StrictBlocked
                PauseResult.Ok(
                    state.copy(
                        phase = TimerPhase.PAUSED,
                        accumulatedMillis = state.elapsedMillis(nowMono),
                        runningSince = null,
                        interruptionCount = state.interruptionCount + 1,
                    ),
                )
            }
            TimerPhase.PAUSED -> PauseResult.Ok(
                state.copy(phase = TimerPhase.RUNNING, runningSince = nowMono),
            )
            else -> PauseResult.NotRunning
        }
    }

    /**
     * 延长倒计时（通知上的「+5 分钟」）。
     *
     * 只对进行中的倒计时有效：正计时没有终点，暂停/已结束的计时延长了也不会继续走。
     * 上限与 [start] 一致（3 小时），避免误触连点把计划时长顶到离谱的值。
     */
    fun extend(state: TimerState, additionalSeconds: Int): TimerState {
        if (state.mode != TimerMode.COUNTDOWN || !state.isActive) return state
        if (additionalSeconds <= 0) return state
        val planned = (state.plannedSeconds + additionalSeconds).coerceAtMost(MAX_PLANNED_SECONDS)
        if (planned == state.plannedSeconds) return state
        return state.copy(plannedSeconds = planned)
    }

    /** 结算当前计时；返回的状态为 FINISHED，保留真实流逝时长。 */
    fun stop(state: TimerState, nowMono: Long): TimerState =
        if (state.phase == TimerPhase.FINISHED) state
        else state.copy(
            phase = TimerPhase.FINISHED,
            accumulatedMillis = state.elapsedMillis(nowMono),
            runningSince = null,
        )

    /** 每秒/回到前台时调用：倒计时归零自动进入 FINISHED，正计时不自动结束。 */
    fun tick(state: TimerState, nowMono: Long): TimerState {
        if (state.phase != TimerPhase.RUNNING) return state
        if (state.mode == TimerMode.COUNTDOWN && state.remainingMillis(nowMono) <= 0L) {
            return state.copy(
                phase = TimerPhase.FINISHED,
                accumulatedMillis = max(state.accumulatedMillis, state.plannedSeconds * 1000L),
                runningSince = null,
            )
        }
        return state
    }

    fun formatClock(totalSeconds: Long): String {
        val safe = max(0L, totalSeconds)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    /** 倒计时的计划结束墙钟时刻；正计时没有终点，返回 null。 */
    fun plannedEndEpoch(state: TimerState): Long? =
        if (state.mode == TimerMode.COUNTDOWN) state.startedAtEpoch + state.plannedSeconds * 1000L else null

    /**
     * 通知 / 岛上的按钮命令，按「按下时刻」应用到持久化快照。
     *
     * 进程被杀后按钮广播仍然会到达，此时没有 ViewModel：
     * 广播侧用这个纯函数直接把命令落到快照上，App 恢复时就按命令时刻的状态结算，
     * 不会出现「以为暂停了，回来却把后台时间也算进专注」「以为结束了，回来却补成完成」。
     */
    fun applyCommand(
        state: TimerState,
        command: TimerCommand,
        nowMono: Long,
        extendSeconds: Int = DEFAULT_EXTEND_SECONDS,
    ): CommandOutcome {
        // 先补一次 tick：倒计时可能在命令到达前已经归零，此时任何命令都要先结算而不是改计划时长
        val ticked = tick(state, nowMono)
        // 只有「本次命令让倒计时从未完成变成完成」才算 reachedEnd。
        //
        // 已经是 FINISHED 的快照（用户提前按了结束、留下待结算标记）再收一次命令时，
        // 不能翻成 reachedEnd=true：否则首页专注条在 1 Hz 轮询刷新前的窗口里双击
        // 「结束」，就会把一次「提前中断」记成「完成番茄 + 自动打卡」。
        val reachedEndNow =
            state.phase != TimerPhase.FINISHED && ticked.phase == TimerPhase.FINISHED
        val alreadyFinished = state.phase == TimerPhase.FINISHED
        return when (command) {
            TimerCommand.STOP -> CommandOutcome(
                state = stop(ticked, nowMono),
                effect = CommandEffect.STOPPED,
                reachedEnd = reachedEndNow,
            )
            TimerCommand.TOGGLE_PAUSE -> when {
                reachedEndNow -> CommandOutcome(ticked, CommandEffect.STOPPED, reachedEnd = true)
                alreadyFinished -> CommandOutcome(ticked, CommandEffect.IGNORED)
                else -> when (val result = togglePause(ticked, nowMono)) {
                    is PauseResult.Ok -> CommandOutcome(
                        state = result.state,
                        effect = if (result.state.phase == TimerPhase.PAUSED) {
                            CommandEffect.PAUSED
                        } else {
                            CommandEffect.RESUMED
                        },
                    )
                    else -> CommandOutcome(state, CommandEffect.IGNORED)
                }
            }
            TimerCommand.EXTEND -> when {
                reachedEndNow -> CommandOutcome(ticked, CommandEffect.STOPPED, reachedEnd = true)
                alreadyFinished -> CommandOutcome(state, CommandEffect.IGNORED)
                else -> {
                    val extended = extend(ticked, extendSeconds)
                    if (extended == ticked) {
                        CommandOutcome(state, CommandEffect.IGNORED)
                    } else {
                        CommandOutcome(extended, CommandEffect.EXTENDED)
                    }
                }
            }
        }
    }

    /** 通知栏「+5 分钟」的步长。 */
    const val DEFAULT_EXTEND_SECONDS = 300
}

/** 通知 / 岛上的按钮命令。 */
enum class TimerCommand { TOGGLE_PAUSE, STOP, EXTEND }

/** 命令落到计时状态后的效果；广播侧据此决定发什么通知，ViewModel 据此决定要不要结算。 */
enum class CommandEffect { IGNORED, PAUSED, RESUMED, EXTENDED, STOPPED }

data class CommandOutcome(
    val state: TimerState,
    val effect: CommandEffect,
    /** STOP 时：命令到达前倒计时是否已经到点（决定恢复时按完成还是中断结算）。 */
    val reachedEnd: Boolean = false,
)

/**
 * 设备重启后的快照恢复。
 *
 * `runningSince` 用的是 `elapsedRealtime`，重启后归零不可用；但墙钟时刻（`savedAtEpoch`）
 * 还能用外推法还原「这段时间计时一直在走」的已流逝时长。暂停态不累计停机时间。
 */
object TimerRecovery {
    data class Recovered(val state: TimerState, val elapsedMillis: Long)

    fun afterReboot(
        state: TimerState,
        savedAtEpoch: Long,
        nowEpoch: Long,
        nowMono: Long,
    ): Recovered {
        val downtime = (nowEpoch - savedAtEpoch).coerceAtLeast(0L)
        return when (state.phase) {
            TimerPhase.RUNNING -> {
                val elapsed = state.accumulatedMillis + downtime
                Recovered(state.copy(accumulatedMillis = elapsed, runningSince = nowMono), elapsed)
            }
            TimerPhase.PAUSED -> Recovered(state.copy(runningSince = null), state.accumulatedMillis)
            else -> Recovered(state.copy(runningSince = null), state.elapsedMillis(nowMono))
        }
    }

    /**
     * 重启恢复时，这份快照是否「已经跑满计划」，需要直接按完成结算。
     *
     * 只有倒计时有终点：正计时是开放时长，plannedSeconds 只是开始时的参考值，
     * 跑过它并不代表这次专注已经完成——正计时结束必须由用户确认「记录」。
     * 漏掉 mode 判断会把跑了一半多的正计时在重启后补成一条完成番茄 + 自动打卡。
     *
     * 只看累计流逝（暂停时长不算），不看「开始 + 计划时长」：中途暂停过、
     * 还剩几分钟的专注不能被误判成完成。
     */
    fun plannedReached(state: TimerState): Boolean =
        state.mode == TimerMode.COUNTDOWN &&
            state.phase == TimerPhase.RUNNING &&
            state.accumulatedMillis >= state.plannedSeconds * 1000L
}

/**
 * 专注节奏：番茄工作法的「每 4 个番茄一次长休息」。
 * 放在 Domain，纯函数，可单测；UI 只负责读取今天的完成数。
 */
object BreakCycle {
    const val POMODOROS_PER_LONG_BREAK = 4

    fun isLongBreakDue(completedPomodoros: Int): Boolean =
        completedPomodoros > 0 && completedPomodoros % POMODOROS_PER_LONG_BREAK == 0
}

/**
 * 专注归属日期（v1.6）：
 * - 默认按「结束时刻」所在的本地日期归属，跨午夜时自然落到第二天；
 * - 开启 midnightMode（界面上的「午夜模式」）后，强制按「开始时刻」所在日期归属，
 *   这样 23:50 开始、次日 00:20 结束的专注仍然记在开始那天。
 *
 * 注意：只比较日期，不再使用「凌晨 0–4 点」的旧规则。
 */
object SessionAttribution {
    fun startDate(startedAtEpoch: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(startedAtEpoch).atZone(zone).toLocalDate()

    fun endDate(endedAtEpoch: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(endedAtEpoch).atZone(zone).toLocalDate()

    fun dateOf(
        startedAtEpoch: Long,
        endedAtEpoch: Long,
        midnightMode: Boolean,
        zone: ZoneId,
    ): LocalDate = if (midnightMode) startDate(startedAtEpoch, zone) else endDate(endedAtEpoch, zone)

    /** 是否真的跨了午夜（与设置无关），用于历史记录上的「跨天」标记。 */
    fun isShifted(startedAtEpoch: Long, endedAtEpoch: Long, zone: ZoneId): Boolean =
        startDate(startedAtEpoch, zone) != endDate(endedAtEpoch, zone)
}
