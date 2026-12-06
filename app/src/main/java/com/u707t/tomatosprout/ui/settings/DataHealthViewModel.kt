package com.u707t.tomatosprout.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.u707t.tomatosprout.domain.AppClock
import com.u707t.tomatosprout.domain.BadgeRefresher
import com.u707t.tomatosprout.domain.CheckInRepository
import com.u707t.tomatosprout.domain.DataHealthReport
import com.u707t.tomatosprout.domain.DataHealthScanner
import com.u707t.tomatosprout.domain.FocusRepository
import com.u707t.tomatosprout.domain.HealthIssue
import com.u707t.tomatosprout.domain.HealthRecordSource
import com.u707t.tomatosprout.domain.TaskRepository
import com.u707t.tomatosprout.domain.today
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class DataHealthUiState(
    val loading: Boolean = true,
    val report: DataHealthReport = DataHealthReport(emptyList()),
    val error: String? = null,
)

/**
 * 「我的 → 数据 → 数据体检」：只读扫描 + 逐项清理。
 *
 * 清理是破坏性操作，因此这里不提供一键全清：每次删除都由界面二次确认，
 * 删除走软删除（可跨设备传播），专注记录删除后重算番茄数并刷新徽章，与历史页删除同一套语义。
 */
@HiltViewModel
class DataHealthViewModel @Inject constructor(
    private val tasks: TaskRepository,
    private val checkIns: CheckInRepository,
    private val focus: FocusRepository,
    private val badgeRefresher: BadgeRefresher,
    private val clock: AppClock,
) : ViewModel() {
    private val _ui = MutableStateFlow(DataHealthUiState())
    val ui: StateFlow<DataHealthUiState> = _ui.asStateFlow()
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 4)

    init {
        rescan()
    }

    fun rescan() {
        viewModelScope.launch {
            _ui.value = _ui.value.copy(loading = true, error = null)
            runCatching {
                withContext(Dispatchers.IO) {
                    val bundle = tasks.captureAll()
                    DataHealthScanner.scan(
                        today = clock.today(),
                        tasks = bundle.tasks,
                        checkIns = checkIns.all(),
                        sessions = focus.all(),
                        zone = clock.zone(),
                    )
                }
            }.onSuccess { report ->
                _ui.value = DataHealthUiState(loading = false, report = report)
            }.onFailure {
                _ui.value = DataHealthUiState(loading = false, error = it.message ?: "数据体检失败")
            }
        }
    }

    /** 删除一条问题记录：软删除 + 专注记录重算番茄数 + 刷新徽章，然后重新体检。 */
    fun delete(issue: HealthIssue) {
        if (!issue.deletable) return
        viewModelScope.launch {
            runCatching {
                val now = clock.nowMillis()
                when (issue.source) {
                    HealthRecordSource.FOCUS -> {
                        focus.softDelete(issue.id, now)
                        tasks.recountCompletedPomos()
                    }
                    HealthRecordSource.CHECK_IN -> checkIns.softDelete(issue.id, now)
                    HealthRecordSource.TASK -> tasks.softDelete(issue.id, now)
                }
                runCatching { badgeRefresher.refresh() }
            }.onSuccess {
                messages.emit("已清理：${issue.title}")
                rescan()
            }.onFailure {
                messages.emit("清理失败：${it.message ?: "请稍后重试"}")
            }
        }
    }

    /** 导出纯文本报告（通过系统分享面板），便于先备份再清理。 */
    fun reportText(): String {
        val report = _ui.value.report
        if (report.clean) return "番茄芽数据体检：未发现异常记录"
        return buildString {
            appendLine("番茄芽数据体检报告")
            report.grouped().forEach { (kind, issues) ->
                appendLine()
                appendLine("${kind.label}（${issues.size}）")
                issues.forEach { issue ->
                    appendLine("- ${issue.title}：${issue.detail}")
                }
            }
        }.trimEnd()
    }
}
