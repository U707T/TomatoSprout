package com.u707t.tomatosprout.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

/** 数据体检只读扫描：只报告真正能清掉的脏数据，正常历史（含已删除任务）不算问题。 */
class DataHealthTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.parse("2026-12-06")

    private fun task(id: String, title: String = id, deletedAt: Long? = null) = Task(
        id = id,
        type = TaskType.HABIT,
        title = title,
        createdAt = 0L,
        updatedAt = 0L,
        deletedAt = deletedAt,
    )

    private fun check(
        id: String,
        taskId: String,
        date: LocalDate,
        isMakeup: Boolean = false,
        deletedAt: Long? = null,
        createdAt: Long = 0L,
    ) = CheckIn(
        id = id,
        taskId = taskId,
        date = date,
        isMakeup = isMakeup,
        createdAt = createdAt,
        deletedAt = deletedAt,
    )

    private fun session(
        id: String,
        taskId: String?,
        seconds: Int = 1500,
        endedAt: Long = 1_700_000_000_000L,
        date: LocalDate = today,
        deletedAt: Long? = null,
    ) = FocusSession(
        id = id,
        taskId = taskId,
        plannedSeconds = 1500,
        actualSeconds = seconds,
        startedAt = 0L,
        endedAt = endedAt,
        attributedDate = date,
        deletedAt = deletedAt,
    )

    @Test
    fun `deleted tasks are intentional history not orphans`() {
        val report = DataHealthScanner.scan(
            today = today,
            tasks = listOf(task("t1", deletedAt = 1L)),
            checkIns = listOf(check("c1", "t1", today)),
            sessions = listOf(session("s1", "t1")),
            zone = zone,
        )
        assertTrue(report.clean, report.issues.toString())
    }

    @Test
    fun `flags hard orphan records and abnormal durations`() {
        val report = DataHealthScanner.scan(
            today = today,
            tasks = listOf(task("t1")),
            checkIns = listOf(check("c1", "gone", today)),
            sessions = listOf(
                session("s1", "gone"),
                session("s2", "t1", seconds = 4 * 3600),
                session("s3", "t1", seconds = 60, endedAt = 0L),
            ),
            zone = zone,
        )
        assertEquals(1, report.of(HealthIssueKind.ORPHAN_CHECK_IN).size)
        assertEquals(1, report.of(HealthIssueKind.ORPHAN_FOCUS).size)
        assertEquals(1, report.of(HealthIssueKind.LONG_FOCUS).size)
        assertEquals(1, report.of(HealthIssueKind.INVALID_FOCUS).size)
    }

    @Test
    fun `duplicate check-ins keep the first record and flag extras`() {
        val report = DataHealthScanner.scan(
            today = today,
            tasks = listOf(task("t1")),
            checkIns = listOf(
                check("c1", "t1", today, createdAt = 100L),
                check("c3", "t1", today, createdAt = 300L),
            ),
            sessions = emptyList(),
            zone = zone,
        )
        val duplicates = report.of(HealthIssueKind.DUPLICATE_CHECK_IN)
        assertEquals(1, duplicates.size)
        // 保留创建最早的那条（最接近原始记录），把后来的重复项列出来
        assertTrue(duplicates.none { it.id == "c1" })
        assertEquals("c3", duplicates.single().id)
    }

    @Test
    fun `normal and makeup check-in on the same day is a legal pair`() {
        // 唯一索引是 (taskId, checkDate, isMakeup)：同一天「普通 + 补卡」各一条完全合法，
        // 不能报成重复（否则用户会照提示删掉一条真实记录）。
        val report = DataHealthScanner.scan(
            today = today,
            tasks = listOf(task("t1")),
            checkIns = listOf(
                check("c1", "t1", today),
                check("c2", "t1", today, isMakeup = true),
            ),
            sessions = emptyList(),
            zone = zone,
        )
        assertTrue(
            report.of(HealthIssueKind.DUPLICATE_CHECK_IN).isEmpty(),
            report.issues.toString(),
        )
    }

    @Test
    fun `duplicate rank follows createdAt not input order`() {
        // DAO 按 createdAt DESC 返回：输入顺序是「新 → 旧」，保留的仍必须是最早那条。
        val report = DataHealthScanner.scan(
            today = today,
            tasks = listOf(task("t1")),
            checkIns = listOf(
                check("newer", "t1", today, createdAt = 900L),
                check("oldest", "t1", today, createdAt = 100L),
                check("middle", "t1", today, createdAt = 500L),
            ),
            sessions = emptyList(),
            zone = zone,
        )
        val duplicates = report.of(HealthIssueKind.DUPLICATE_CHECK_IN).map { it.id }.toSet()
        assertEquals(setOf("newer", "middle"), duplicates)
    }

    @Test
    fun `deleted records are ignored`() {
        val report = DataHealthScanner.scan(
            today = today,
            tasks = listOf(task("t1")),
            checkIns = listOf(check("c1", "gone", today, deletedAt = 1L)),
            sessions = listOf(session("s1", "gone", seconds = 4 * 3600, deletedAt = 1L)),
            zone = zone,
        )
        assertTrue(report.clean, report.issues.toString())
    }

    @Test
    fun `future dates and conflict copies are reported`() {
        val report = DataHealthScanner.scan(
            today = today,
            tasks = listOf(task("t1"), task("conflict-abc", title = "读书（冲突副本）")),
            checkIns = listOf(check("c1", "t1", today.plusDays(1))),
            sessions = listOf(session("s1", "t1", date = today.plusDays(2))),
            zone = zone,
        )
        assertEquals(2, report.of(HealthIssueKind.FUTURE_DATE).size)
        val copies = report.of(HealthIssueKind.CONFLICT_COPY)
        assertEquals(1, copies.size)
        assertFalse(copies.first().deletable)
    }

    @Test
    fun `grouped report follows enum order and skips empty groups`() {
        val report = DataHealthScanner.scan(
            today = today,
            tasks = listOf(task("t1")),
            checkIns = emptyList(),
            sessions = listOf(session("s1", "t1", seconds = 4 * 3600)),
            zone = zone,
        )
        val groups = report.grouped()
        assertEquals(1, groups.size)
        assertEquals(HealthIssueKind.LONG_FOCUS, groups.first().first)
    }
}
