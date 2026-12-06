package com.u707t.tomatosprout.sync

import com.u707t.tomatosprout.domain.Task
import com.u707t.tomatosprout.domain.TaskType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MergePolicyTest {
    private fun task(id: String, updatedAt: Long) = Task(
        id = id,
        type = TaskType.HABIT,
        title = id,
        createdAt = 0L,
        updatedAt = updatedAt,
    )

    @Test
    fun `changed without baseline is true but first sync uses updatedAt instead`() {
        assertTrue(MergePolicy.changed(1L, lastSync = 0L))
        assertTrue(MergePolicy.changed(0L, lastSync = 0L))
        assertEquals(emptySet<String>(), MergePolicy.protectedTaskIds(listOf(task("a", 1L)), 0L))
    }

    @Test
    fun `first sync takes the newer side instead of creating conflict copies`() {
        assertEquals(
            MergePolicy.FirstSyncChoice.TAKE_REMOTE,
            MergePolicy.firstSyncChoice(localUpdatedAt = 1_000L, remoteUpdatedAt = 2_000L),
        )
        assertEquals(
            MergePolicy.FirstSyncChoice.KEEP_LOCAL,
            MergePolicy.firstSyncChoice(localUpdatedAt = 2_000L, remoteUpdatedAt = 1_000L),
        )
        // 时间戳完全相同、内容却不同：无法判断谁更新，保留一份冲突副本
        assertEquals(
            MergePolicy.FirstSyncChoice.CONFLICT,
            MergePolicy.firstSyncChoice(localUpdatedAt = 2_000L, remoteUpdatedAt = 2_000L),
        )
    }

    @Test
    fun `first sync protects locally newer rules but not remote-newer ones`() {
        val local = listOf(task("local-newer", 2_000L), task("remote-newer", 1_000L), task("local-only", 3_000L))
        val remote = listOf(task("local-newer", 1_000L), task("remote-newer", 2_000L))
        val protected = MergePolicy.firstSyncProtectedTaskIds(local, remote)

        assertEquals(setOf("local-newer"), protected)
    }

    @Test
    fun `remote settings override only when genuinely newer`() {
        assertTrue(MergePolicy.settingsNewer(remoteUpdatedAt = 2_000L, localUpdatedAt = 1_000L))
        assertFalse(MergePolicy.settingsNewer(remoteUpdatedAt = 1_000L, localUpdatedAt = 2_000L))
        // 旧快照没有时间戳：不覆盖本机
        assertFalse(MergePolicy.settingsNewer(remoteUpdatedAt = 0L, localUpdatedAt = 1_000L))
        assertFalse(MergePolicy.settingsNewer(remoteUpdatedAt = 0L, localUpdatedAt = 0L))
    }

    @Test
    fun `clock skew window keeps edits near the sync boundary`() {
        val lastSync = 10_000_000L
        val justBefore = lastSync - MergePolicy.CLOCK_SKEW_MS + 1_000L
        val longBefore = lastSync - MergePolicy.CLOCK_SKEW_MS - 1_000L

        assertTrue(MergePolicy.changed(justBefore, lastSync))
        assertFalse(MergePolicy.changed(longBefore, lastSync))
    }

    @Test
    fun `only locally changed pre-merge tasks are protected`() {
        val lastSync = 10_000_000L
        val local = listOf(
            task("changed", lastSync + 1_000L),
            task("unchanged", lastSync - MergePolicy.CLOCK_SKEW_MS - 1_000L),
        )

        assertEquals(setOf("changed"), MergePolicy.protectedTaskIds(local, lastSync))
    }

    @Test
    fun `new remote task is not in the pre-merge local set and cannot be protected`() {
        val lastSync = 10_000_000L
        val localBefore = listOf(task("existing", lastSync - 1_000_000L))
        val protected = MergePolicy.protectedTaskIds(localBefore, lastSync)

        // 远端新任务（id 不在 localBefore）不会进入保护名单，它的规则会被正常应用
        assertFalse("remote-new" in protected)
        assertTrue(protected.isEmpty())
    }
}
