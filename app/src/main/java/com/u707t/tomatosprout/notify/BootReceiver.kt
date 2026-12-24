package com.u707t.tomatosprout.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import com.u707t.tomatosprout.data.focus.FocusTimerStore
import com.u707t.tomatosprout.domain.AppClock
import com.u707t.tomatosprout.domain.AppSettings
import com.u707t.tomatosprout.domain.FocusEndReason
import com.u707t.tomatosprout.domain.FocusSessionUseCase
import com.u707t.tomatosprout.domain.FocusSettlementInput
import com.u707t.tomatosprout.domain.SettingsRepository
import com.u707t.tomatosprout.domain.Task
import com.u707t.tomatosprout.domain.TaskRepository
import com.u707t.tomatosprout.domain.TimerMode
import com.u707t.tomatosprout.domain.TimerPhase
import com.u707t.tomatosprout.domain.TimerRecovery
import com.u707t.tomatosprout.domain.TimerState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.max

/**
 * 开机 / 应用更新 / 时区时间变化后重排提醒，并恢复上一次的专注计时。
 *
 * v1.15.4：
 * - 只对 `BOOT_COMPLETED` 撤掉实时活动通知。以前时区/时间/日期变化也会撤，
 *   每天午夜 `DATE_CHANGED` 一来，后台专注的通知就从通知栏消失（计时还在走）。
 * - 重启不再静默丢弃计时快照：已经到点的倒计时按完成结算（否则这次番茄永久消失），
 *   没到点的重新落盘并重发通知 / 重排兜底闹钟。
 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {
    @Inject lateinit var scheduler: ReminderScheduler
    @Inject lateinit var channels: NotificationChannels
    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var tasks: TaskRepository
    @Inject lateinit var focusUseCase: FocusSessionUseCase
    @Inject lateinit var fallback: FocusFallbackScheduler
    @Inject lateinit var live: FocusLiveController
    @Inject lateinit var clock: AppClock

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        // 时区/系统时间/日期变了也要重排：提醒按「本地墙钟」计算，
        // 只监听 BOOT_COMPLETED 的话，跨时区或手动改时间后仍按旧绝对时刻响。
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_TIMEZONE_CHANGED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_DATE_CHANGED
        ) return
        val boot = action == Intent.ACTION_BOOT_COMPLETED
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                channels.ensureCreated()
                if (boot) {
                    // 重启后单调时钟归零，上一轮实时活动通知已失效 —— 只有重启才需要撤
                    NotificationManagerCompat.from(context).cancel(NotificationIds.FOCUS_LIVE)
                    runCatching { recoverFocus(context) }
                }
                scheduler.rescheduleAll()
            } finally {
                pending.finish()
            }
        }
    }

    /**
     * 重启后的专注恢复。
     *
     * - 通知里按过「结束」但没回 App：保留待结算标记，换一条静态提示，回到 App 时结算；
     * - 倒计时在重启期间已经到点：直接按完成结算（复用 FocusSessionUseCase，endedAt 取计划结束时刻）；
     * - 其余情况：重新落盘、重发实时活动、重排兜底闹钟，用户一打开就能继续看到进度。
     */
    private suspend fun recoverFocus(context: Context) {
        val stored = FocusTimerStore.load(context) ?: return
        val state = stored.state
        val config = runCatching { settings.current() }.getOrDefault(AppSettings())
        val task = stored.taskId?.let { id -> runCatching { tasks.task(id) }.getOrNull() }
        val title = when {
            state.isBreak -> "休息一下"
            task != null && task.deletedAt == null -> task.title
            else -> "自由专注"
        }
        if (stored.pendingStop != null) {
            // 不吞掉这次专注：只把快照标记刷新到本次开机，等 App 打开时按命令时刻结算
            FocusTimerStore.refreshRecoveryStamp(context)
            fallback.cancel()
            live.notifyStopped(title = title, isBreak = state.isBreak)
            return
        }
        // 「这次专注是否真的跑满」只看**已流逝**（暂停时长不算），不能看
        // plannedEndEpoch（= 开始 + 计划时长，忽略中途暂停）。否则中途暂停过、
        // 还剩几分钟的专注会在重启后被误判成完成，凭空写一条完成记录并自动打卡。
        // 另外只有倒计时有终点：正计时跑过计划时长也不算完成，见 TimerRecovery.plannedReached。
        val reachedPlanned = TimerRecovery.plannedReached(state)
        if (stored.rebooted && reachedPlanned) {
            // 实际跑满的时刻可能早于现在（让过一段没人处理的空窗）：
            // 用「超出计划多少」倒推真实结束时刻，暂停过的专注也不会算成「刚结束」。
            val plannedMillis = state.plannedSeconds * 1000L
            val overshoot = (state.accumulatedMillis - plannedMillis).coerceAtLeast(0L)
            val endedAt = (clock.nowMillis() - overshoot)
                .coerceAtLeast(state.startedAtEpoch)
            // 休息不写 FocusSession（否则会凭空多出一条「番茄」记录），只清快照并提示。
            if (state.isBreak) {
                FocusTimerStore.clear(context, durable = true)
                if (config.notificationsEnabled && config.liveActivityEnabled) {
                    live.notifyCompleted(
                        title = "休息一下",
                        minutes = max(1, state.plannedSeconds / 60),
                        isBreak = true,
                    )
                }
            } else {
                settleCompletedAtBoot(context, state, task, config, endedAt)
            }
            return
        }
        // durable=true：开机恢复后进程随时可能被系统回收，必须同步落盘再 finish()
        FocusTimerStore.save(context, state, stored.taskId, durable = true)
        if (state.phase == TimerPhase.RUNNING && state.mode == TimerMode.COUNTDOWN) {
            fallback.schedule(
                taskTitle = title,
                triggerAtMillis = System.currentTimeMillis() + state.remainingMillis(SystemClock.elapsedRealtime()) + 60_000L,
                isBreak = state.isBreak,
            )
        } else {
            fallback.cancel()
        }
        if (config.notificationsEnabled) {
            live.update(
                state = state,
                nowMono = SystemClock.elapsedRealtime(),
                title = title,
                richSurface = config.liveActivityEnabled,
                forceFocus = config.forceFocusNotification,
                firstFrame = true,
            )
        }
    }

    private suspend fun settleCompletedAtBoot(
        context: Context,
        state: TimerState,
        task: Task?,
        config: AppSettings,
        endedAt: Long,
    ) {
        runCatching {
            focusUseCase.settle(
                FocusSettlementInput(
                    task = task?.takeIf { it.deletedAt == null },
                    mode = "pomodoro",
                    plannedSeconds = state.plannedSeconds,
                    actualSeconds = state.plannedSeconds,
                    startedAt = state.startedAtEpoch,
                    endedAt = endedAt,
                    interruptionCount = state.interruptionCount,
                    strict = state.strict,
                    midnightMode = config.midnightShift,
                    ignoreShortFocus = config.ignoreShortFocus,
                    reason = FocusEndReason.COUNTDOWN_FINISHED,
                ),
            )
        }
        FocusTimerStore.clear(context, durable = true)
        if (config.notificationsEnabled && config.liveActivityEnabled) {
            val title = task?.takeIf { it.deletedAt == null }?.title ?: "自由专注"
            live.notifyCompleted(
                title = title,
                minutes = max(1, state.plannedSeconds / 60),
                isBreak = state.isBreak,
            )
        }
    }
}
