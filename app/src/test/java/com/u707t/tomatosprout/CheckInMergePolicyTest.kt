package com.u707t.tomatosprout

import com.u707t.tomatosprout.data.repo.CheckInMergePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CheckInMergePolicyTest {

    @Test
    fun `local note is never cleared by a newer remote row without note`() {
        assertEquals("跑了 3 公里", CheckInMergePolicy.note("跑了 3 公里", null))
        assertEquals("跑了 3 公里", CheckInMergePolicy.note("跑了 3 公里", "  "))
    }

    @Test
    fun `remote note is used only when local is blank`() {
        assertEquals("远端的备注", CheckInMergePolicy.note(null, "远端的备注"))
        assertEquals("远端的备注", CheckInMergePolicy.note("   ", "远端的备注"))
        assertNull(CheckInMergePolicy.note(null, null))
    }

    @Test
    fun `local mood is kept unless absent`() {
        assertEquals(2, CheckInMergePolicy.mood(2, 5))
        assertEquals(5, CheckInMergePolicy.mood(null, 5))
        assertNull(CheckInMergePolicy.mood(null, null))
    }

    @Test
    fun `same-day checkins on two devices merge to the larger count`() {
        // 两台设备各打卡一次：A count=1、B count=2（目标次数 2 的习惯）
        assertEquals(2, CheckInMergePolicy.count(localCount = 1, remoteCount = 2, bothActive = true, newerCount = 1))
        // 任一端删除后不再累加，跟随较新行的删除状态
        assertEquals(0, CheckInMergePolicy.count(localCount = 2, remoteCount = 0, bothActive = false, newerCount = 0))
    }
}
