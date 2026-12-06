package com.u707t.tomatosprout.data.focus

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.u707t.tomatosprout.domain.TimerMode
import com.u707t.tomatosprout.domain.TimerPhase
import com.u707t.tomatosprout.domain.TimerRecovery
import com.u707t.tomatosprout.domain.TimerState

/**
 * 计时快照：进程被杀 / 设备重启后恢复计时。
 *
 * 两个额外职责（v1.15.4）：
 * - `revision`：每次落盘 +1，ViewModel 靠它发现「通知按钮在广播侧改过快照」；
 * - `pendingStop`：通知/岛上的「结束」在进程不在时也要真正结束，命令时刻与
 *   「是否已到计划终点」一并存下来，下次打开专注页只做结算落地。
 *
 * `runningSince` 用 `elapsedRealtime`，重启后归零；恢复时用墙钟 `savedAtEpoch` 外推。
 */
object FocusTimerStore {
    private const val PREFS = "focus_timer"
    private const val KEY_PHASE = "phase"
    private const val KEY_MODE = "mode"
    private const val KEY_PLANNED = "planned"
    private const val KEY_ACCUM = "accum"
    private const val KEY_RUNNING_SINCE = "running_since"
    private const val KEY_STARTED = "started_epoch"
    private const val KEY_STRICT = "strict"
    private const val KEY_INTERRUPTIONS = "interruptions"
    private const val KEY_BREAK = "is_break"
    private const val KEY_TASK = "task_id"
    private const val KEY_BOOT = "boot_count"
    /** 最近一次落盘的墙钟时刻；重启恢复用它外推停机期间流逝的时长。 */
    private const val KEY_SAVED_EPOCH = "saved_epoch"
    private const val KEY_REVISION = "revision"
    /** 通知里的「结束」命令留下的待结算标记。 */
    private const val KEY_PENDING_STOP = "pending_stop"
    private const val KEY_PENDING_STOP_EPOCH = "pending_stop_epoch"
    private const val KEY_PENDING_STOP_REACHED_END = "pending_stop_reached_end"

    /** 广播侧已经结束计时、但还没回到 App 结算。 */
    data class PendingStop(
        /** 命令按下的墙钟时刻，结算时作为 endedAt，跨午夜归属才不会算错。 */
        val atEpoch: Long,
        /** 命令到达前倒计时是否已经到点：true = 按完成结算。 */
        val reachedEnd: Boolean,
    )

    data class Stored(
        val state: TimerState,
        val taskId: String?,
        /** true = 这份快照是跨设备重启恢复出来的，调用方需要重新落盘刷新开机代数。 */
        val rebooted: Boolean = false,
        val pendingStop: PendingStop? = null,
    )

    /** @return 本次写入后的 revision，调用方记下来用于识别「别人改过快照」。 */
    fun save(context: Context, state: TimerState, taskId: String?, durable: Boolean = false): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val revision = revision(context) + 1
        // 运行态把已流逝时长折叠进 accumulated：重启后 monotonic 归零，
        // 只靠 runningSince 无法还原「落盘前已经跑了多久」。
        val nowMono = SystemClock.elapsedRealtime()
        val snapshot = if (state.phase == TimerPhase.RUNNING) {
            state.copy(accumulatedMillis = state.elapsedMillis(nowMono), runningSince = nowMono)
        } else {
            state
        }
        val editor = prefs.edit().apply {
            putString(KEY_PHASE, snapshot.phase.name)
            putString(KEY_MODE, snapshot.mode.name)
            putInt(KEY_PLANNED, snapshot.plannedSeconds)
            putLong(KEY_ACCUM, snapshot.accumulatedMillis)
            putLong(KEY_RUNNING_SINCE, snapshot.runningSince ?: -1L)
            putLong(KEY_STARTED, snapshot.startedAtEpoch)
            putBoolean(KEY_STRICT, snapshot.strict)
            putInt(KEY_INTERRUPTIONS, snapshot.interruptionCount)
            putBoolean(KEY_BREAK, snapshot.isBreak)
            putString(KEY_TASK, taskId)
            putInt(KEY_BOOT, bootCount(context))
            putLong(KEY_SAVED_EPOCH, System.currentTimeMillis())
            putInt(KEY_REVISION, revision)
            // 正常保存一律清掉待结算标记：新的计时状态不该继承上一次的结束命令
            remove(KEY_PENDING_STOP)
            remove(KEY_PENDING_STOP_EPOCH)
            remove(KEY_PENDING_STOP_REACHED_END)
        }
        if (durable) editor.commit() else editor.apply()
        return revision
    }

    /** 广播侧处理「结束」：把状态写成 FINISHED 并留下待结算标记。 */
    fun saveStopped(
        context: Context,
        state: TimerState,
        taskId: String?,
        pendingStop: PendingStop,
    ): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val revision = revision(context) + 1
        prefs.edit().apply {
            putString(KEY_PHASE, TimerPhase.FINISHED.name)
            putString(KEY_MODE, state.mode.name)
            putInt(KEY_PLANNED, state.plannedSeconds)
            putLong(KEY_ACCUM, state.accumulatedMillis)
            putLong(KEY_RUNNING_SINCE, -1L)
            putLong(KEY_STARTED, state.startedAtEpoch)
            putBoolean(KEY_STRICT, state.strict)
            putInt(KEY_INTERRUPTIONS, state.interruptionCount)
            putBoolean(KEY_BREAK, state.isBreak)
            putString(KEY_TASK, taskId)
            putInt(KEY_BOOT, bootCount(context))
            putLong(KEY_SAVED_EPOCH, System.currentTimeMillis())
            putInt(KEY_REVISION, revision)
            putBoolean(KEY_PENDING_STOP, true)
            putLong(KEY_PENDING_STOP_EPOCH, pendingStop.atEpoch)
            putBoolean(KEY_PENDING_STOP_REACHED_END, pendingStop.reachedEnd)
        }.commit()
        return revision
    }

    /**
     * 保留当前状态与待结算标记，只把「开机代数 / 落盘时刻」刷新到本次开机。
     * 用于开机恢复：跨重启的快照已经用墙钟还原，必须尽快让下一次 `load` 走正常路径。
     */
    fun refreshRecoveryStamp(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_BOOT, bootCount(context))
            .putLong(KEY_SAVED_EPOCH, System.currentTimeMillis())
            .apply()
    }

    /**
     * @param purgeInvalid 发现「单调时钟比快照还小」这类不可信状态时是否顺手清掉快照。
     *   首页的只读轮询（[FocusSnapshotRepository]）传 false：那条路径按约定不许写盘，
     *   而且每秒重读一次，没必要每次都可能触发清理。真正会写盘的调用方保持默认 true。
     */
    fun load(context: Context, purgeInvalid: Boolean = true): Stored? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val nowMono = SystemClock.elapsedRealtime()
        val nowEpoch = System.currentTimeMillis()
        val rebooted = p.getInt(KEY_BOOT, -1) != bootCount(context)
        val phase = p.getString(KEY_PHASE, null)?.let { runCatching { TimerPhase.valueOf(it) }.getOrNull() }
            ?: return null
        if (phase == TimerPhase.IDLE) return null
        val mode = p.getString(KEY_MODE, null)?.let { runCatching { TimerMode.valueOf(it) }.getOrNull() }
            ?: TimerMode.COUNTDOWN
        val pendingStop = if (p.getBoolean(KEY_PENDING_STOP, false)) {
            PendingStop(
                atEpoch = p.getLong(KEY_PENDING_STOP_EPOCH, p.getLong(KEY_STARTED, nowEpoch)),
                reachedEnd = p.getBoolean(KEY_PENDING_STOP_REACHED_END, false),
            )
        } else {
            null
        }
        var state = TimerState(
            mode = mode,
            phase = phase,
            plannedSeconds = p.getInt(KEY_PLANNED, 1500),
            accumulatedMillis = p.getLong(KEY_ACCUM, 0L),
            runningSince = p.getLong(KEY_RUNNING_SINCE, -1L).takeIf { it >= 0 },
            startedAtEpoch = p.getLong(KEY_STARTED, nowEpoch),
            strict = p.getBoolean(KEY_STRICT, false),
            interruptionCount = p.getInt(KEY_INTERRUPTIONS, 0),
            isBreak = p.getBoolean(KEY_BREAK, false),
        )
        if (phase == TimerPhase.FINISHED) {
            // 只有「广播侧结束、等待结算」的快照值得恢复；其它 FINISHED 快照直接丢掉
            return pendingStop?.let {
                Stored(state.copy(runningSince = null), p.getString(KEY_TASK, null), rebooted, it)
            }
        }
        if (!rebooted && state.phase == TimerPhase.RUNNING && state.runningSince == null) return null
        // 单调时钟比快照还小且不是跨重启（例如用户改过时间/异常状态），旧计时不可信
        if (!rebooted) {
            val running = state.runningSince
            if (running != null && running > nowMono + 5_000) {
                if (purgeInvalid) clear(context)
                return null
            }
        }
        if (rebooted) {
            val savedEpoch = p.getLong(KEY_SAVED_EPOCH, 0L)
            state = if (savedEpoch > 0L) {
                TimerRecovery.afterReboot(state, savedEpoch, nowEpoch, nowMono).state
            } else {
                // 旧版本快照没有落盘时刻：不猜测停机时长，只从当前时刻继续跑
                state.copy(runningSince = if (state.phase == TimerPhase.RUNNING) nowMono else null)
            }
        }
        return Stored(state, p.getString(KEY_TASK, null), rebooted)
    }

    /** 最近一次写入的序号；ViewModel 用它发现广播侧改过快照。 */
    fun revision(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_REVISION, 0)

    /** @param durable 开机结算后使用：进程随时可能被回收，必须同步落盘避免重复结算。 */
    fun clear(context: Context, durable: Boolean = false) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear()
        if (durable) editor.commit() else editor.apply()
    }

    private fun bootCount(context: Context): Int =
        runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
}
