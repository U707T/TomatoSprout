package com.u707t.tomatosprout.data.focus

import android.content.Context
import android.os.SystemClock
import com.u707t.tomatosprout.domain.TimerMode
import com.u707t.tomatosprout.domain.TimerPhase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 首页「进行中专注」条的**只读**数据源。
 *
 * 约定（与审计 §6 A1 的风险项一致）：这里只读 [FocusTimerStore] 的快照，
 * 不提供任何写方法；暂停 / 结束走 [com.u707t.tomatosprout.notify.FocusActionReceiver.dispatch]
 * 的同一条命令链路，避免首页与专注页形成两个各自改计时的展示源。
 */
@Singleton
class FocusSnapshotRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    data class Snapshot(
        val taskId: String?,
        val phase: TimerPhase,
        val isBreak: Boolean,
        val isCountdown: Boolean,
        val remainingSeconds: Long,
        val elapsedSeconds: Long,
        val plannedSeconds: Int,
        /** 广播侧已经结束、等回专注页结算；此时只提示，不再提供暂停/结束。 */
        val awaitingSettle: Boolean,
    ) {
        val active: Boolean get() = phase == TimerPhase.RUNNING || phase == TimerPhase.PAUSED
    }

    /**
     * 每秒重读一次快照：前台首页订阅期间才运行（ViewModel 的 WhileSubscribed），
     * 读 SharedPreferences 的成本可忽略；暂停 / 结束态用 distinctUntilChanged 去重。
     */
    fun observe(): Flow<Snapshot?> = flow {
        while (true) {
            emit(read())
            delay(1_000)
        }
    }.flowOn(Dispatchers.IO).distinctUntilChanged()

    private fun read(): Snapshot? {
        // 快照损坏 / 已清空时 load 返回 null，首页不显示条。
        // purgeInvalid=false：这里是**只读**轮询（每秒一次），不能因为一次异常读数就写盘清快照，
        // 否则「首页开着」本身就会变成有副作用的操作。
        val stored = runCatching { FocusTimerStore.load(context, purgeInvalid = false) }
            .getOrNull() ?: return null
        val nowMono = SystemClock.elapsedRealtime()
        val state = stored.state
        return Snapshot(
            taskId = stored.taskId,
            phase = state.phase,
            isBreak = state.isBreak,
            isCountdown = state.mode == TimerMode.COUNTDOWN,
            remainingSeconds = state.remainingMillis(nowMono) / 1000L,
            elapsedSeconds = state.elapsedMillis(nowMono) / 1000L,
            plannedSeconds = state.plannedSeconds,
            awaitingSettle = stored.pendingStop != null || state.phase == TimerPhase.FINISHED,
        )
    }
}
