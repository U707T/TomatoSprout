package com.u707t.tomatosprout.domain

import java.time.ZoneId

/** 今日专注汇总：专注页空闲态与每日目标共用同一口径（番茄只数倒计时完成）。 */
data class TodayFocusSummary(
    val minutes: Int,
    val pomos: Int,
    val sessions: Int,
)

object TodayFocus {
    fun of(data: StatsData, zone: ZoneId): TodayFocusSummary {
        val todaySessions = data.sessions.filter { it.attributedLocalDate(zone) == data.today }
        return TodayFocusSummary(
            minutes = (todaySessions.sumOf { it.actualSeconds.toLong() } / 60L).toInt(),
            pomos = todaySessions.count { it.mode == "pomodoro" && it.completed },
            sessions = todaySessions.size,
        )
    }
}
