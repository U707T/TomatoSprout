package com.u707t.tomatosprout.domain

import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max

/** 数据体检发现的问题类型；[deletable] 表示 UI 是否提供逐条清理。 */
enum class HealthIssueKind(val label: String, val deletable: Boolean) {
    INVALID_FOCUS("损坏的专注记录", true),
    LONG_FOCUS("超长专注记录", true),
    ORPHAN_FOCUS("找不到任务的专注记录", true),
    ORPHAN_CHECK_IN("找不到任务的打卡记录", true),
    DUPLICATE_CHECK_IN("同一任务同一天重复打卡", true),
    FUTURE_DATE("未来日期的记录", true),
    CONFLICT_COPY("同步冲突副本", false),
}

/** 问题记录所在的表，决定清理时走哪个仓储的软删除。 */
enum class HealthRecordSource { FOCUS, CHECK_IN, TASK }

data class HealthIssue(
    val kind: HealthIssueKind,
    val source: HealthRecordSource,
    /** 记录的 id（专注 / 打卡）或任务 id（冲突副本）。 */
    val id: String,
    val taskId: String?,
    val title: String,
    val detail: String,
    val deletable: Boolean,
)

data class DataHealthReport(val issues: List<HealthIssue>) {
    val clean: Boolean get() = issues.isEmpty()

    fun of(kind: HealthIssueKind): List<HealthIssue> = issues.filter { it.kind == kind }

    /** 按类型分组，保持枚举顺序，空分组不展示。 */
    fun grouped(): List<Pair<HealthIssueKind, List<HealthIssue>>> =
        HealthIssueKind.entries.mapNotNull { kind ->
            of(kind).takeIf { it.isNotEmpty() }?.let { kind to it }
        }
}

/**
 * 「数据体检」只读扫描：识别旧备份 / 错误同步带进来的脏记录。
 *
 * 只读、无副作用；清理由调用方走软删除 + 重算番茄数 + 刷新徽章，
 * 并必须先预览、逐项确认（破坏性操作不做一键全清）。
 */
object DataHealthScanner {
    /** 单次专注超过 3 小时按异常处理（正常计划上限就是 3 小时）。 */
    const val LONG_FOCUS_SECONDS = 3 * 60 * 60

    fun scan(
        today: LocalDate,
        tasks: List<Task>,
        checkIns: List<CheckIn>,
        sessions: List<FocusSession>,
        zone: ZoneId,
    ): DataHealthReport {
        val taskById = tasks.associateBy { it.id }
        val issues = buildList {
            val activeSessions = sessions.filter { it.deletedAt == null }
            activeSessions.forEach { session ->
                val title = if (session.taskId == null) "自由专注" else TaskDisplay.title(taskById[session.taskId])
                val duration = max(0, session.actualSeconds)
                when {
                    session.actualSeconds < 0 || session.endedAt <= 0L -> add(
                        HealthIssue(
                            kind = HealthIssueKind.INVALID_FOCUS,
                            source = HealthRecordSource.FOCUS,
                            id = session.id,
                            taskId = session.taskId,
                            title = title,
                            detail = "时长 ${session.actualSeconds} 秒 / 结束时间 ${session.endedAt}",
                            deletable = true,
                        ),
                    )
                    else -> {
                        if (session.actualSeconds > LONG_FOCUS_SECONDS) {
                            add(
                                HealthIssue(
                                    kind = HealthIssueKind.LONG_FOCUS,
                                    source = HealthRecordSource.FOCUS,
                                    id = session.id,
                                    taskId = session.taskId,
                                    title = title,
                                    detail = "单次 ${duration / 3600} 小时 ${duration % 3600 / 60} 分钟",
                                    deletable = true,
                                ),
                            )
                        }
                        if (session.taskId != null && taskById[session.taskId] == null) {
                            add(
                                HealthIssue(
                                    kind = HealthIssueKind.ORPHAN_FOCUS,
                                    source = HealthRecordSource.FOCUS,
                                    id = session.id,
                                    taskId = session.taskId,
                                    title = title,
                                    detail = "任务 ${session.taskId} 已不存在",
                                    deletable = true,
                                ),
                            )
                        }
                        if (session.attributedLocalDate(zone).isAfter(today)) {
                            add(
                                HealthIssue(
                                    kind = HealthIssueKind.FUTURE_DATE,
                                    source = HealthRecordSource.FOCUS,
                                    id = session.id,
                                    taskId = session.taskId,
                                    title = title,
                                    detail = "归属日期 ${session.attributedLocalDate(zone)} 晚于今天",
                                    deletable = true,
                                ),
                            )
                        }
                    }
                }
            }

            val activeChecks = checkIns.filter { it.deletedAt == null }
            activeChecks.forEach { check ->
                val title = TaskDisplay.title(taskById[check.taskId], fallback = "习惯")
                if (taskById[check.taskId] == null) {
                    add(
                        HealthIssue(
                            kind = HealthIssueKind.ORPHAN_CHECK_IN,
                            source = HealthRecordSource.CHECK_IN,
                            id = check.id,
                            taskId = check.taskId,
                            title = title,
                            detail = "任务 ${check.taskId} 已不存在",
                            deletable = true,
                        ),
                    )
                }
                if (check.date.isAfter(today)) {
                    add(
                        HealthIssue(
                            kind = HealthIssueKind.FUTURE_DATE,
                            source = HealthRecordSource.CHECK_IN,
                            id = check.id,
                            taskId = check.taskId,
                            title = title,
                            detail = "打卡日期 ${check.date} 晚于今天",
                            deletable = true,
                        ),
                    )
                }
            }

            // 唯一索引允许同任务同一天各有一条普通打卡与一条补卡；再多就是历史脏数据。
            // 分组键必须带上 isMakeup：只按 (taskId, date) 分组会把「普通 + 补卡」这种
            // 合法组合误报成重复，而且 drop(1) 在 DAO 的 createdAt DESC 顺序下会保留
            // 较新的那条、把较早的合法记录列为可删。
            activeChecks.groupBy { Triple(it.taskId, it.date, it.isMakeup) }.forEach { (_, group) ->
                // 同键多条才是脏数据：保留创建最早的一条（最接近原始记录），其余列为可删。
                val ordered = group.sortedBy { it.createdAt }
                ordered.drop(1).forEach { extra ->
                    add(
                        HealthIssue(
                            kind = HealthIssueKind.DUPLICATE_CHECK_IN,
                            source = HealthRecordSource.CHECK_IN,
                            id = extra.id,
                            taskId = extra.taskId,
                            title = TaskDisplay.title(taskById[extra.taskId], fallback = "习惯"),
                            detail = "${extra.date} 已有多条打卡${if (extra.isMakeup) "（补卡）" else ""}",
                            deletable = true,
                        ),
                    )
                }
            }

            tasks.filter { it.deletedAt == null && it.id.startsWith("conflict-") }.forEach { copy ->
                add(
                    HealthIssue(
                        kind = HealthIssueKind.CONFLICT_COPY,
                        source = HealthRecordSource.TASK,
                        id = copy.id,
                        taskId = copy.id,
                        title = copy.title,
                        detail = "同步时生成的冲突副本，可在任务里合并或删除",
                        deletable = false,
                    ),
                )
            }
        }
        return DataHealthReport(issues)
    }
}
