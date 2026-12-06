package com.u707t.tomatosprout.data.repo

import kotlin.math.max

/**
 * 打卡记录合并的纯函数部分（便于单测）。
 *
 * 两台设备各自给同一习惯的同一天打卡会得到不同 id，合并时按逻辑键
 * `(taskId, checkDate, isMakeup)` 落到本地行；行内容若直接取「updatedAt 较新者」，
 * 较新的远端行会把本机写的心得/心情整行覆盖掉（v1.15.3 的问题）。
 *
 * 约定：
 * - 心得/心情只在本地为空时采用远端的（本地手写内容永远不因远端旧数据被清空）；
 * - 两端都未删除时次数取较大值，避免各设备各 +1 丢掉一次；
 * - 已删除行按 updatedAt 较新者为准，不做「复活旧记录」。
 */
object CheckInMergePolicy {

    /** 保留本机手写的心得；本地为空才用远端的。 */
    fun note(local: String?, remote: String?): String? =
        local?.takeIf { it.isNotBlank() } ?: remote?.takeIf { it.isNotBlank() }

    /** 心情同理：本地有值就不被远端覆盖。 */
    fun mood(local: Int?, remote: Int?): Int? = local ?: remote

    /** 两端都未删除时取较大次数；否则跟随较新行（已删除行不累加）。 */
    fun count(
        localCount: Int,
        remoteCount: Int,
        bothActive: Boolean,
        newerCount: Int,
    ): Int = if (bothActive) max(localCount, remoteCount) else newerCount
}
