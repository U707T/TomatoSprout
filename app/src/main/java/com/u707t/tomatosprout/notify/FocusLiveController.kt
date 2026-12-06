package com.u707t.tomatosprout.notify

import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import com.u707t.tomatosprout.MainActivity
import com.u707t.tomatosprout.R
import com.u707t.tomatosprout.domain.TimerState
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 专注「实时活动」的唯一出口。
 *
 * 具体用澎湃 OS 超级岛、Android 16 进度型通知，还是自定义 RemoteViews 卡片，
 * 由 [LiveSurfacePolicy] / [FocusLiveNotification] 按机型能力决定；这里只负责
 * 首帧判定、节流与真正发通知。
 *
 * 节流的意义：系统实时活动/超级岛自己会走秒，不需要每秒重发；
 * 只有普通卡片必须逐秒刷新文字。
 */
@Singleton
class FocusLiveController @Inject constructor(@ApplicationContext private val context: Context) {

    private val builder = FocusLiveNotification(context)
    private var lastKey: String? = null
    private var lastPostedAtMono = 0L

    /**
     * @param firstFrame 本次专注的第一帧。系统首次加入岛读 `islandFirstFloat`，后续更新读
     *   `enableFloat`；只有真正开始一轮时才让岛浮现，暂停/继续/结算都不再重复弹出。
     */
    @SuppressLint("MissingPermission") // 已通过 NotificationPermission.canPost 显式校验
    fun update(
        state: TimerState,
        nowMono: Long,
        title: String,
        richSurface: Boolean = true,
        forceFocus: Boolean = false,
        firstFrame: Boolean = lastKey == null,
    ) {
        if (!NotificationPermission.canPost(context)) return
        val built = runCatching {
            builder.build(state, nowMono, title, richSurface, forceFocus, firstFrame)
        }.getOrNull() ?: return
        val now = SystemClock.elapsedRealtime()
        if (built.key == lastKey && now - lastPostedAtMono < built.minIntervalMillis) return
        val posted = runCatching {
            if (firstFrame) {
                // 新的一轮开始：上一轮的完成提示不该继续挂在通知栏
                NotificationManagerCompat.from(context).cancel(NotificationIds.FOCUS_DONE)
            }
            NotificationManagerCompat.from(context).notify(NotificationIds.FOCUS_LIVE, built.notification)
        }.isSuccess
        if (posted) {
            lastKey = built.key
            lastPostedAtMono = now
            LiveActivityDiagnostics.recordPosted(built.surface.name, built.reason, built.key)
        }
    }

    /**
     * 设置页的自检按钮：发一条独立 id 的假专注，60 秒后自己撤掉。
     * 用独立 id 是为了不打断正在进行的真实专注。
     *
     * 走**和真实专注完全一样**的档位（只跟用户的「强制焦点通知」开关走），
     * 否则自检通过、真实专注不上岛，等于白测。
     */
    @SuppressLint("MissingPermission")
    fun postTest(
        state: TimerState,
        nowMono: Long,
        title: String,
        forceFocus: Boolean = false,
    ): Boolean {
        if (!NotificationPermission.canPost(context)) return false
        val built = runCatching {
            builder.build(
                state = state,
                nowMono = nowMono,
                title = title,
                richSurface = true,
                forceFocus = forceFocus,
                firstFrame = true,
            )
        }.getOrNull() ?: return false
        val posted = runCatching {
            NotificationManagerCompat.from(context).notify(NotificationIds.FOCUS_TEST, built.notification)
        }.isSuccess
        if (posted) {
            LiveActivityDiagnostics.recordPosted("TEST/${built.surface.name}", built.reason, built.key)
        }
        return posted
    }

    fun cancelTest() {
        runCatching { NotificationManagerCompat.from(context).cancel(NotificationIds.FOCUS_TEST) }
    }

    /**
     * 专注完成 / 休息结束的一次性提示。没有权限时静默跳过，不影响结算。
     */
    @SuppressLint("MissingPermission")
    fun notifyCompleted(title: String, minutes: Int, isBreak: Boolean) {
        if (!NotificationPermission.canPost(context)) return
        runCatching {
            NotificationManagerCompat.from(context).notify(
                NotificationIds.FOCUS_DONE,
                builder.buildFinished(title, isBreak, minutes),
            )
        }
    }

    fun cancelCompleted() {
        runCatching { NotificationManagerCompat.from(context).cancel(NotificationIds.FOCUS_DONE) }
    }

    /**
     * 通知 / 岛上的「结束」被按下、但进程里没有专注页时：把实时活动换成一条静态提示，
     * 而不是立刻撤掉。用户能看到「已结束」，回到 App 时按命令时刻结算。
     */
    @SuppressLint("MissingPermission") // 已通过 NotificationPermission.canPost 显式校验
    fun notifyStopped(title: String, isBreak: Boolean) {
        if (!NotificationPermission.canPost(context)) return
        runCatching {
            val notification = Notification.Builder(context, NotificationChannels.CHANNEL_FOCUS)
                .setSmallIcon(R.drawable.ic_notification)
                .setLargeIcon(builder.islandBitmap)
                .setColor(Color.parseColor(FocusIslandPayload.accentFor(isBreak, finished = true)))
                .setContentTitle(if (isBreak) "休息已结束" else "本次专注已结束")
                .setContentText(if (title.isBlank()) "点这里按结束时刻结算" else "$title · 点这里按结束时刻结算")
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(ContentIntents.openApp(context, MainActivity.NAV_FOCUS))
                .build()
            NotificationManagerCompat.from(context).notify(NotificationIds.FOCUS_LIVE, notification)
        }
        lastKey = null
        lastPostedAtMono = 0L
    }

    fun cancel() {
        runCatching {
            val manager = NotificationManagerCompat.from(context)
            manager.cancel(NotificationIds.FOCUS_LIVE)
            manager.cancel(NotificationIds.FOCUS_DONE)
        }
        lastKey = null
        lastPostedAtMono = 0L
    }
}

