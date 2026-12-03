package com.u707t.tomatosprout.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 开机 / 应用更新 / 时区时间变化后重排提醒；不使用任何后台常驻服务。 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {
    @Inject lateinit var scheduler: ReminderScheduler
    @Inject lateinit var channels: NotificationChannels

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
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                channels.ensureCreated()
                // 重启后单调时钟归零，上一轮实时活动通知已失效
                NotificationManagerCompat.from(context).cancel(NotificationIds.FOCUS_LIVE)
                scheduler.rescheduleAll()
            } finally {
                pending.finish()
            }
        }
    }
}
