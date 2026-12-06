package com.u707t.tomatosprout.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 通知 / 岛按钮命令：进程被杀后命令仍要按「按下时刻」生效。
 *
 * 这些用例锁定 v1.15.4 修复的三类错误：
 * 1. 暂停命令挂到下次打开才执行 → 暂停前的时长把后台时间也算进去；
 * 2. 结束命令只撤通知不改状态 → 回来补成一次完整番茄 + 自动打卡；
 * 3. +5 分钟只改计划时长，结束时刻没变。
 */
class TimerCommandTest {
    private val t0 = 1_000_000L
    private val wall = 1_700_000_000_000L

    @Test
    fun `pause command applies at press time not at consumption time`() {
        val state = TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall)
        // 命令在开始 10 分钟后按下，App 又过了 30 分钟才回来
        val outcome = TimerEngine.applyCommand(state, TimerCommand.TOGGLE_PAUSE, t0 + 10 * 60_000)
        assertEquals(CommandEffect.PAUSED, outcome.effect)
        assertEquals(TimerPhase.PAUSED, outcome.state.phase)
        // 回来时按真实单调时钟算，暂停后的 30 分钟不计入
        assertEquals(10 * 60_000L, outcome.state.elapsedMillis(t0 + 40 * 60_000))
        assertEquals(1, outcome.state.interruptionCount)
    }

    @Test
    fun `resume command fixes the pause boundary at press time`() {
        val running = TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall)
        val paused = TimerEngine.applyCommand(running, TimerCommand.TOGGLE_PAUSE, t0 + 60_000).state
        val resumed = TimerEngine.applyCommand(paused, TimerCommand.TOGGLE_PAUSE, t0 + 120_000)
        assertEquals(CommandEffect.RESUMED, resumed.effect)
        assertEquals(TimerPhase.RUNNING, resumed.state.phase)
        // 暂停的 1 分钟不计入，已在跑的是 1 分钟
        assertEquals(60_000L, resumed.state.elapsedMillis(t0 + 120_000))
    }

    @Test
    fun `early stop keeps the duration at the press moment and is not a finish`() {
        val state = TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall)
        val outcome = TimerEngine.applyCommand(state, TimerCommand.STOP, t0 + 10 * 60_000)
        assertEquals(CommandEffect.STOPPED, outcome.effect)
        assertFalse(outcome.reachedEnd)
        assertEquals(TimerPhase.FINISHED, outcome.state.phase)
        // 10 分钟时按的「结束」，回来时不能把后台 30 分钟也算成专注
        assertEquals(10 * 60, outcome.state.elapsedSeconds(t0 + 40 * 60_000))
    }

    @Test
    fun `stop after the countdown already reached zero settles as finished`() {
        val state = TimerEngine.start(TimerMode.COUNTDOWN, 60, t0, wall)
        val outcome = TimerEngine.applyCommand(state, TimerCommand.STOP, t0 + 90_000)
        assertEquals(CommandEffect.STOPPED, outcome.effect)
        assertTrue(outcome.reachedEnd)
        // 夹到计划时长，不会写出超过计划的记录
        assertEquals(60, outcome.state.elapsedSeconds(t0 + 90_000))
    }

    @Test
    fun `extend pushes the deadline at the press moment`() {
        val state = TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall)
        val outcome = TimerEngine.applyCommand(state, TimerCommand.EXTEND, t0 + 5 * 60_000, 300)
        assertEquals(CommandEffect.EXTENDED, outcome.effect)
        assertEquals(30 * 60, outcome.state.plannedSeconds)
        assertEquals(25 * 60_000L, outcome.state.remainingMillis(t0 + 5 * 60_000))
        assertEquals(
            wall + 30 * 60_000L,
            TimerEngine.plannedEndEpoch(outcome.state),
        )
    }

    @Test
    fun `extend after zero settles instead of silently swallowing the finish`() {
        val state = TimerEngine.start(TimerMode.COUNTDOWN, 60, t0, wall)
        val outcome = TimerEngine.applyCommand(state, TimerCommand.EXTEND, t0 + 61_000, 300)
        assertEquals(CommandEffect.STOPPED, outcome.effect)
        assertTrue(outcome.reachedEnd)
        assertEquals(60, outcome.state.elapsedSeconds(t0 + 61_000))
    }

    @Test
    fun `toggle on an already finished countdown is reported as stop`() {
        val state = TimerEngine.start(TimerMode.COUNTDOWN, 60, t0, wall)
        val outcome = TimerEngine.applyCommand(state, TimerCommand.TOGGLE_PAUSE, t0 + 61_000)
        assertEquals(CommandEffect.STOPPED, outcome.effect)
        assertTrue(outcome.reachedEnd)
    }

    @Test
    fun `a second stop on an early-finished snapshot must not become a finish`() {
        // 首页专注条的「结束」按钮在 1 Hz 轮询刷新前双击：第一下是提前结束，
        // 第二下落在已经是 FINISHED 的待结算快照上。第二下绝不能再报 reachedEnd，
        // 否则这次「提前中断」会被结算成「完成番茄 + 自动打卡」。
        val running = TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall)
        val first = TimerEngine.applyCommand(running, TimerCommand.STOP, t0 + 10 * 60_000)
        assertFalse(first.reachedEnd)
        assertEquals(TimerPhase.FINISHED, first.state.phase)

        val second = TimerEngine.applyCommand(first.state, TimerCommand.STOP, t0 + 10 * 60_000 + 500)
        assertEquals(CommandEffect.STOPPED, second.effect)
        assertFalse(second.reachedEnd)
        // 时长也不能被第二次命令改写
        assertEquals(first.state.accumulatedMillis, second.state.accumulatedMillis)
    }

    @Test
    fun `toggle and extend on an early-finished snapshot are ignored`() {
        val running = TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall)
        val stopped = TimerEngine.applyCommand(running, TimerCommand.STOP, t0 + 10 * 60_000)
        val toggle = TimerEngine.applyCommand(stopped.state, TimerCommand.TOGGLE_PAUSE, t0 + 10 * 60_000 + 500)
        assertEquals(CommandEffect.IGNORED, toggle.effect)
        assertFalse(toggle.reachedEnd)
        val extend = TimerEngine.applyCommand(stopped.state, TimerCommand.EXTEND, t0 + 10 * 60_000 + 500)
        assertEquals(CommandEffect.IGNORED, extend.effect)
        assertFalse(extend.reachedEnd)
        // 已结束的番茄不能被 +5 复活
        assertEquals(25 * 60, extend.state.plannedSeconds)
        assertEquals(TimerPhase.FINISHED, extend.state.phase)
    }

    @Test
    fun `strict mode refuses the pause command without changing state`() {
        val state = TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall, strict = true)
        val outcome = TimerEngine.applyCommand(state, TimerCommand.TOGGLE_PAUSE, t0 + 10_000)
        assertEquals(CommandEffect.IGNORED, outcome.effect)
        assertEquals(TimerPhase.RUNNING, outcome.state.phase)
    }

    @Test
    fun `extend is ignored for countup timers`() {
        val state = TimerEngine.start(TimerMode.COUNTUP, 60, t0, wall)
        val outcome = TimerEngine.applyCommand(state, TimerCommand.EXTEND, t0 + 10_000, 300)
        assertEquals(CommandEffect.IGNORED, outcome.effect)
        assertEquals(60, outcome.state.plannedSeconds)
    }

    @Test
    fun `planned end epoch only exists for countdown`() {
        val countdown = TimerEngine.start(TimerMode.COUNTDOWN, 60, t0, wall)
        val countup = TimerEngine.start(TimerMode.COUNTUP, 60, t0, wall)
        assertEquals(wall + 60_000L, TimerEngine.plannedEndEpoch(countdown))
        assertNull(TimerEngine.plannedEndEpoch(countup))
    }

    @Test
    fun `reboot recovery extrapolates running time from the saved wall clock`() {
        val running = TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall)
        // 落盘时会把已流逝时长折叠进 accumulated（见 FocusTimerStore.save）：
        // 5 分钟时落盘 = 已跑 5 分钟 + runningSince 前移到落盘时刻
        val savedState = running.copy(accumulatedMillis = 5 * 60_000L, runningSince = t0 + 5 * 60_000L)
        val savedAt = wall + 5 * 60_000L
        // 之后设备重启；重启后墙钟又过了 3 分钟
        val nowEpoch = savedAt + 3 * 60_000L
        val newMono = 20_000L
        val recovered = TimerRecovery.afterReboot(savedState, savedAt, nowEpoch, newMono)
        assertEquals(8 * 60_000L, recovered.elapsedMillis)
        assertEquals(TimerPhase.RUNNING, recovered.state.phase)
        assertEquals(newMono, recovered.state.runningSince)
        // 恢复后继续按单调时钟走：到点仍然会自然结算
        assertEquals(8 * 60, recovered.state.elapsedSeconds(newMono))
    }

    @Test
    fun `reboot keeps paused timers frozen`() {
        val paused = TimerEngine.applyCommand(
            TimerEngine.start(TimerMode.COUNTDOWN, 25 * 60, t0, wall),
            TimerCommand.TOGGLE_PAUSE,
            t0 + 2 * 60_000,
        ).state
        val recovered = TimerRecovery.afterReboot(paused, wall + 2 * 60_000, wall + 60 * 60_000, 0L)
        assertEquals(2 * 60_000L, recovered.elapsedMillis)
        assertEquals(TimerPhase.PAUSED, recovered.state.phase)
        assertNull(recovered.state.runningSince)
    }
}
