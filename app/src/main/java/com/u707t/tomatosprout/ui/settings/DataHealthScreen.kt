package com.u707t.tomatosprout.ui.settings

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.u707t.tomatosprout.domain.HealthIssue
import com.u707t.tomatosprout.domain.HealthIssueKind
import com.u707t.tomatosprout.ui.components.BackBar
import com.u707t.tomatosprout.ui.components.ConfirmDialog
import com.u707t.tomatosprout.ui.components.SoftCard
import com.u707t.tomatosprout.ui.feedback.LocalFeedback
import com.u707t.tomatosprout.ui.theme.Space

/**
 * 数据体检：只读扫描出旧备份 / 错误同步带进来的脏记录，先预览再逐项清理。
 *
 * 不做一键全清（破坏性操作），冲突副本本轮只提示数量（管理入口属 A4，本轮不做）。
 */
@Composable
fun DataHealthScreen(
    onBack: () -> Unit,
    viewModel: DataHealthViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val feedback = LocalFeedback.current
    val context = LocalContext.current
    var pendingDelete by remember { mutableStateOf<HealthIssue?>(null) }

    LaunchedEffect(Unit) { viewModel.messages.collect { snackbar.showSnackbar(it) } }

    fun shareReport() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, viewModel.reportText())
        }
        context.startActivity(Intent.createChooser(send, "导出数据体检报告"))
    }

    Scaffold(
        topBar = {
            BackBar("数据体检", onBack, actions = {
                TextButton(onClick = {
                    feedback?.tap()
                    viewModel.rescan()
                }) { Text("重新扫描") }
            })
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        when {
            ui.loading -> Box(
                Modifier.fillMaxSize().padding(padding),
                Alignment.Center,
            ) { CircularProgressIndicator(color = MaterialTheme.colorScheme.primary) }

            ui.error != null -> Box(
                Modifier.fillMaxSize().padding(padding),
                Alignment.Center,
            ) { Text(ui.error.orEmpty(), color = MaterialTheme.colorScheme.error) }

            else -> LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(start = Space.lg, end = Space.lg, top = Space.sm, bottom = Space.xxl),
                verticalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                item(key = "intro") {
                    Text(
                        "扫描异常时长（超过 3 小时）、找不到任务的孤儿记录、同一任务同一天重复打卡、" +
                            "未来日期与同步冲突副本。已删除任务的历史记录属于正常保留，不会报为问题。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item(key = "actions") {
                    Row(
                        Modifier.fillMaxWidth().padding(top = Space.xs),
                        horizontalArrangement = Arrangement.spacedBy(Space.md),
                    ) {
                        TextButton(onClick = {
                            feedback?.tap()
                            shareReport()
                        }) { Text("导出报告") }
                        TextButton(onClick = {
                            feedback?.tap()
                            viewModel.rescan()
                        }) { Text("重新扫描") }
                    }
                }

                if (ui.report.clean) {
                    item(key = "clean") {
                        SoftCard {
                            Text("没有发现异常记录", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(Space.xxs))
                            Text(
                                "记录看起来是干净的。体检只读，不会改动任何数据。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                ui.report.grouped().forEach { (kind, issues) ->
                    item(key = "group-${kind.name}") {
                        Column(Modifier.padding(top = Space.md)) {
                            Text(
                                "${kind.label}（${issues.size}）",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (kind == HealthIssueKind.CONFLICT_COPY) {
                                Text(
                                    "同步时自动生成的副本，暂不在此清理；可在任务列表里合并或删除。",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    items(issues, key = { "${it.kind.name}-${it.id}" }) { issue ->
                        SoftCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(issue.title, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        issue.detail,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (issue.deletable) {
                                    TextButton(onClick = {
                                        feedback?.reject()
                                        pendingDelete = issue
                                    }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { issue ->
        ConfirmDialog(
            title = "删除这条记录？",
            message = "「${issue.title}」：${issue.detail}\n\n" +
                "删除后统计与徽章会随之回退，操作不可撤销；如需留档请先导出报告。",
            confirmLabel = "删除",
            destructive = true,
            onConfirm = {
                feedback?.confirm()
                viewModel.delete(issue)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null },
        )
    }
}
