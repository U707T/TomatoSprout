package com.u707t.tomatosprout

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.u707t.tomatosprout.notify.FocusActionReceiver
import com.u707t.tomatosprout.ui.nav.TomatoApp
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private var navRequest by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 进程被系统回收后重建时，导航栈由 SavedState 恢复；此时再消费一次启动 extra
        // 会把用户重新送回专注页，所以只有「全新启动」才处理导航。
        handleIntent(intent, restoring = savedInstanceState != null)
        setContent {
            TomatoApp(
                initialNav = navRequest,
                onNavConsumed = { navRequest = null },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent, restoring = false)
    }

    private fun handleIntent(intent: Intent?, restoring: Boolean) {
        if (intent == null) return
        intent.getStringExtra(EXTRA_FOCUS_ACTION)?.let { raw ->
            // 与通知/岛按钮走同一条链路：记下按下时刻，再由 FocusCommandProcessor
            // 按那一刻改持久化快照。旧实现只存命令字符串、不存时刻也不处理。
            focusActionOf(raw)?.let { action -> FocusActionReceiver.dispatch(this, action) }
            intent.removeExtra(EXTRA_FOCUS_ACTION)
        }
        // 取出后立刻清掉：否则 Activity 重建（旋转/深色模式切换）时 onCreate
        // 会再读一次同一个 extra，又跳一次专注页。
        if (!restoring) navRequest = intent.getStringExtra(EXTRA_NAVIGATE)
        intent.removeExtra(EXTRA_NAVIGATE)
    }

    companion object {
        const val EXTRA_NAVIGATE = "navigate"
        const val EXTRA_FOCUS_ACTION = "focus_action"
        const val NAV_FOCUS = "focus"

        /** 通知里带的按钮动作 → 与广播接收器同名 action，共用一套处理逻辑。 */
        fun focusActionOf(raw: String?): String? = when (raw) {
            ACTION_PAUSE, ACTION_RESUME, ACTION_TOGGLE,
            FocusActionReceiver.ACTION_TOGGLE -> FocusActionReceiver.ACTION_TOGGLE
            ACTION_STOP, FocusActionReceiver.ACTION_STOP -> FocusActionReceiver.ACTION_STOP
            ACTION_EXTEND, FocusActionReceiver.ACTION_EXTEND -> FocusActionReceiver.ACTION_EXTEND
            else -> null
        }

        private const val ACTION_PAUSE = "pause"
        private const val ACTION_RESUME = "resume"
        private const val ACTION_TOGGLE = "toggle"
        private const val ACTION_STOP = "stop"
        private const val ACTION_EXTEND = "extend"
    }
}
