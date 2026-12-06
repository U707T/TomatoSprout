package com.u707t.tomatosprout.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.u707t.tomatosprout.data.focus.FocusTimerStore
import com.u707t.tomatosprout.domain.AppSettings
import com.u707t.tomatosprout.domain.CommandEffect
import com.u707t.tomatosprout.domain.SettingsRepository
import com.u707t.tomatosprout.domain.TaskRepository
import com.u707t.tomatosprout.domain.TimerCommand
import com.u707t.tomatosprout.domain.TimerEngine
import com.u707t.tomatosprout.domain.TimerMode
import com.u707t.tomatosprout.domain.TimerPhase
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 通知 / 岛上的按钮 → 广播 → **直接改持久化计时快照**。
 *
 * 为什么不是只记命令、等专注页消费：进程被杀时没有任何消费者，用户看到按钮却什么也没发生，
 * 回到 App 还会把后台时间一起算进专注、甚至补成一次完整番茄 + 自动打卡。
 *
 * 现在广播侧按「按下时刻」把命令落到快照上（与 App 内操作共用 [TimerEngine.applyCommand]），
 * 专注页通过 [FocusTimerStore.revision] 发现快照变化后接管；进程不在时快照本身就是对的。
 *
 * 这里**不**拉起 Activity：Android 12 起禁止「通知/广播里启动 Activity」的 trampoline，
 * 真拉也只会被系统静默拦掉；而且暂停一下番茄就跳回 App 本身也很突兀。
 */
@AndroidEntryPoint
class FocusActionReceiver : BroadcastReceiver() {
    @Inject lateinit var processor: FocusCommandProcessor

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        // 命令按下时刻先落盘（commit），处理器随后按这个时刻改写快照
        val atMono = SystemClock.elapsedRealtime()
        val atEpoch = System.currentTimeMillis()
        FocusCommandStore.put(context, action, atMono, atEpoch)
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                processor.handle(action, atMono, atEpoch)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE = "com.u707t.tomatosprout.focus.TOGGLE"
        const val ACTION_STOP = "com.u707t.tomatosprout.focus.STOP"
        /** 延长 5 分钟：只动状态，不重建计时。 */
        const val ACTION_EXTEND = "com.u707t.tomatosprout.focus.EXTEND"

        /**
         * 从**非广播**入口（Activity 收到的 Intent extra）执行一条命令。
         *
         * 与 [onReceive] 走同一套语义：先记按下时刻、再由 [FocusCommandProcessor]
         * 按那一刻改写持久化快照。以前 extra 入口只写命令字符串、不记时刻也不处理，
         * 于是「通知里点了按钮，回到 App 什么也没发生」。
         *
         * 用 EntryPoint 取处理器：Activity 不是 Hilt 的注入目标（只标了
         * `@AndroidEntryPoint`，字段注入要额外声明），这里只需要一个单例。
         */
        fun dispatch(context: Context, action: String) {
            val atMono = SystemClock.elapsedRealtime()
            val atEpoch = System.currentTimeMillis()
            FocusCommandStore.put(context, action, atMono, atEpoch)
            val processor = EntryPointAccessors.fromApplication(
                context.applicationContext,
                FocusCommandEntryPoint::class.java,
            ).focusCommandProcessor()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { processor.handle(action, atMono, atEpoch) }
            }
        }
    }
}

/** 给非广播入口取 [FocusCommandProcessor]（Activity 的 Intent extra 路径）。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface FocusCommandEntryPoint {
    fun focusCommandProcessor(): FocusCommandProcessor
}

/**
 * 待处理命令（含按下时刻）。
 *
 * 正常情况下广播侧处理完就清掉；只有在「命令写下后进程/处理流程中断」时才会留存，
 * 由专注页按命令时刻补应用一次。
 */
object FocusCommandStore {
    private const val PREFS = "focus_commands"
    private const val KEY_ACTION = "pending_action"
    private const val KEY_AT_MONO = "pending_at_mono"
    private const val KEY_AT_EPOCH = "pending_at_epoch"

    data class PendingCommand(val action: String, val atMono: Long, val atEpoch: Long)

    fun put(context: Context, action: String, atMono: Long, atEpoch: Long) {
        // commit 而不是 apply：命令要在随后启动的 IO 协程里稳定可见
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACTION, action)
            .putLong(KEY_AT_MONO, atMono)
            .putLong(KEY_AT_EPOCH, atEpoch)
            .commit()
    }

    fun consume(context: Context): PendingCommand? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val action = prefs.getString(KEY_ACTION, null) ?: return null
        val atMono = prefs.getLong(KEY_AT_MONO, SystemClock.elapsedRealtime())
        val atEpoch = prefs.getLong(KEY_AT_EPOCH, System.currentTimeMillis())
        prefs.edit().clear().commit()
        return PendingCommand(action = action, atMono = atMono, atEpoch = atEpoch)
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

/** 把通知命令真正落到持久化快照上，并同步通知栏 / 兜底闹钟。 */
@Singleton
class FocusCommandProcessor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val live: FocusLiveController,
    private val fallback: FocusFallbackScheduler,
    private val settings: SettingsRepository,
    private val tasks: TaskRepository,
) {
    suspend fun handle(action: String, atMono: Long, atEpoch: Long) {
        val command = when (action) {
            FocusActionReceiver.ACTION_TOGGLE -> TimerCommand.TOGGLE_PAUSE
            FocusActionReceiver.ACTION_STOP -> TimerCommand.STOP
            FocusActionReceiver.ACTION_EXTEND -> TimerCommand.EXTEND
            else -> {
                FocusCommandStore.clear(context)
                return
            }
        }
        // 快照可能已经在读之前被结算/清空：此时命令没有作用对象，直接丢弃
        val stored = FocusTimerStore.load(context)
        if (stored == null) {
            FocusCommandStore.clear(context)
            return
        }
        val outcome = TimerEngine.applyCommand(stored.state, command, atMono)
        if (outcome.effect == CommandEffect.IGNORED) {
            FocusCommandStore.clear(context)
            return
        }
        val config = runCatching { settings.current() }.getOrDefault(AppSettings())
        val title = taskTitle(stored.taskId, outcome.state.isBreak)
        if (outcome.effect == CommandEffect.STOPPED) {
            // 不立即撤通知：换成静态「已结束」，用户回 App 时按命令时刻结算
            FocusTimerStore.saveStopped(
                context = context,
                state = outcome.state,
                taskId = stored.taskId,
                pendingStop = FocusTimerStore.PendingStop(
                    atEpoch = atEpoch,
                    reachedEnd = outcome.reachedEnd,
                ),
            )
            fallback.cancel()
            live.notifyStopped(title = title, isBreak = outcome.state.isBreak)
            FocusCommandStore.clear(context)
            return
        }
        FocusTimerStore.save(context, outcome.state, stored.taskId, durable = true)
        // 重发一次通知：用户要立刻看到「已暂停 / 继续 / 已延长」与新的结束时刻
        if (config.notificationsEnabled) {
            live.update(
                state = outcome.state,
                nowMono = atMono,
                title = title,
                richSurface = config.liveActivityEnabled,
                forceFocus = config.forceFocusNotification,
            )
        } else {
            live.cancel()
        }
        if (outcome.state.phase == TimerPhase.RUNNING && outcome.state.mode == TimerMode.COUNTDOWN) {
            fallback.schedule(
                taskTitle = title,
                triggerAtMillis = atEpoch + outcome.state.remainingMillis(atMono) + 60_000L,
                isBreak = outcome.state.isBreak,
            )
        } else {
            fallback.cancel()
        }
        FocusCommandStore.clear(context)
    }

    private suspend fun taskTitle(taskId: String?, isBreak: Boolean): String {
        if (isBreak) return "休息一下"
        if (taskId.isNullOrBlank()) return "自由专注"
        return runCatching { tasks.task(taskId)?.title }.getOrNull() ?: "自由专注"
    }
}
