package com.u707t.tomatosprout.sync

import com.u707t.tomatosprout.domain.Task

/**
 * 同步合并策略（纯函数，便于单测）。
 *
 * 设备时钟可能有几分钟偏差：用 `lastSync - 5min` 作为「变化窗口」。
 * 代价是极端情况下多生成一个冲突副本，但不会因为时钟慢几秒就静默丢掉一端的修改。
 */
object MergePolicy {
    const val CLOCK_SKEW_MS = 5 * 60_000L

    fun changedSince(lastSync: Long): Long =
        if (lastSync <= 0L) 0L else (lastSync - CLOCK_SKEW_MS).coerceAtLeast(0L)

    fun changed(updatedAt: Long, lastSync: Long): Boolean =
        lastSync <= 0L || updatedAt > changedSince(lastSync)

    /** 首次同步（没有共同基线）时单条任务的选择。 */
    enum class FirstSyncChoice { TAKE_REMOTE, KEEP_LOCAL, CONFLICT }

    /**
     * 首次同步没有「上次同步时刻」可比较，`changed()` 会把两端所有差异都当成
     * 「双方都改过」，于是同一批任务被批量复制成「（冲突副本）」。
     *
     * 改为按 `updatedAt` 取较新者：只有时间戳完全相同、内容却不同时才建冲突副本
     * （无法判断谁更新，宁可多留一份也不静默丢改动）。
     */
    fun firstSyncChoice(localUpdatedAt: Long, remoteUpdatedAt: Long): FirstSyncChoice = when {
        remoteUpdatedAt > localUpdatedAt -> FirstSyncChoice.TAKE_REMOTE
        localUpdatedAt > remoteUpdatedAt -> FirstSyncChoice.KEEP_LOCAL
        else -> FirstSyncChoice.CONFLICT
    }

    /**
     * 设置是否应该被远端覆盖。
     *
     * 旧版本快照没有时间戳（0）：不覆盖本机，避免升级后第一次同步把用户刚改的设置回滚。
     */
    fun settingsNewer(remoteUpdatedAt: Long, localUpdatedAt: Long): Boolean =
        remoteUpdatedAt > 0L && remoteUpdatedAt > localUpdatedAt

    /**
     * 规则保护名单：只包含「合并前就存在、且本地改过」的任务。
     *
     * 关键点：必须在插入远端新任务之前计算。否则远端新建的任务因为
     * `updatedAt > lastSync` 会被误判成「本地改过」，它的习惯 / 目标规则会被跳过，
     * 变成一条没有排期、没有连续天数的裸任务。
     */
    fun protectedTaskIds(localTasksBeforeMerge: Collection<Task>, lastSync: Long): Set<String> =
        if (lastSync <= 0L) {
            emptySet()
        } else {
            localTasksBeforeMerge.filter { it.updatedAt > changedSince(lastSync) }.map { it.id }.toSet()
        }

    /**
     * 首次同步的规则保护名单：本地任务比远端同名任务新（或同时间戳、随后按冲突处理）
     * 时保留本地规则，避免旧远端的排期 / 目标覆盖刚在本机改过的规则。
     */
    fun firstSyncProtectedTaskIds(
        localTasksBeforeMerge: Collection<Task>,
        remoteTasks: Collection<Task>,
    ): Set<String> {
        val remoteById = remoteTasks.associateBy { it.id }
        return localTasksBeforeMerge
            .filter { local ->
                val remote = remoteById[local.id]
                remote != null && local.updatedAt >= remote.updatedAt
            }
            .map { it.id }
            .toSet()
    }
}
