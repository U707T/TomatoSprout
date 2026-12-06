package com.u707t.tomatosprout.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.room.withTransaction
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.hilt.work.HiltWorker
import com.u707t.tomatosprout.data.db.AppDatabase
import com.u707t.tomatosprout.data.db.SyncLogEntity
import com.u707t.tomatosprout.data.db.SyncManifestEntity
import com.u707t.tomatosprout.data.db.SyncDao
import com.u707t.tomatosprout.data.db.TaskEntity
import com.u707t.tomatosprout.data.db.toDomain
import com.u707t.tomatosprout.data.db.toEntity
import com.u707t.tomatosprout.domain.AppClock
import com.u707t.tomatosprout.domain.AppSettings
import com.u707t.tomatosprout.domain.BadgeRefresher
import com.u707t.tomatosprout.domain.BadgeRepository
import com.u707t.tomatosprout.domain.CheckInRepository
import com.u707t.tomatosprout.domain.FocusRepository
import com.u707t.tomatosprout.domain.MergeReport
import com.u707t.tomatosprout.domain.ReminderRepository
import com.u707t.tomatosprout.domain.SettingsRepository
import com.u707t.tomatosprout.domain.SubTaskRepository
import com.u707t.tomatosprout.domain.TaskBundle
import com.u707t.tomatosprout.domain.TaskRepository
import com.u707t.tomatosprout.domain.TaskType
import com.u707t.tomatosprout.domain.WishRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SnapshotFactory @Inject constructor(
    private val tasks: TaskRepository,
    private val checkIns: CheckInRepository,
    private val focus: FocusRepository,
    private val badges: BadgeRepository,
    private val reminders: ReminderRepository,
    private val wishes: WishRepository,
    private val settings: SettingsRepository,
    private val clock: AppClock,
) {
    suspend fun create(): SyncSnapshot {
        val config = settings.current()
        val bundle = tasks.captureAll()
        return SyncSnapshot(
            schemaVersion = 6,
            deviceId = config.deviceId,
            exportedAt = clock.nowMillis(),
            tasks = bundle.tasks.map { it.toEntity() },
            subTasks = bundle.subTasks.map { it.toEntity() },
            habitRules = bundle.habitRules.map { it.toEntity() },
            goalRules = bundle.goalRules.map { it.toEntity() },
            checkIns = checkIns.all().map { it.toEntity() },
            focusSessions = focus.all().map { it.toEntity() },
            reminders = reminders.all().map { it.toEntity() },
            badges = badges.all().map { it.toEntity() },
            wishes = wishes.all().map { it.toEntity() },
            settings = config.toDto(),
        )
    }
}

fun AppSettings.toDto() = SettingsDto(
    themeMode = themeMode.name,
    simpleMode = simpleMode,
    notificationsEnabled = notificationsEnabled,
    dndEnabled = dndEnabled,
    dndStart = dndStart,
    dndEnd = dndEnd,
    defaultFocusMinutes = defaultFocusMinutes,
    defaultBreakMinutes = defaultBreakMinutes,
    longBreakMinutes = longBreakMinutes,
    ignoreShortFocus = ignoreShortFocus,
    strictMode = strictMode,
    countUpMode = countUpMode,
    midnightShift = midnightShift,
    updatedAt = settingsUpdatedAt,
)

@Singleton
class SyncEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: WebDavClient,
    private val tasks: TaskRepository,
    private val subTasks: SubTaskRepository,
    private val checkIns: CheckInRepository,
    private val focus: FocusRepository,
    private val badges: BadgeRepository,
    private val badgeRefresher: BadgeRefresher,
    private val reminders: ReminderRepository,
    private val wishes: WishRepository,
    private val settings: SettingsRepository,
    private val syncDao: SyncDao,
    private val snapshots: SnapshotFactory,
    private val db: AppDatabase,
    private val clock: AppClock,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val syncMutex = Mutex()

    private suspend fun config(): WebDavConfig? {
        val s = settings.current()
        if (s.webDavServer.isBlank()) return null
        val password = settings.webDavPassword().orEmpty()
        return WebDavConfig(s.webDavServer, s.webDavUsername, password, s.webDavPath)
    }

    suspend fun testConnection(): Result<Unit> = withContext(Dispatchers.IO) {
        // 手动同步入口由 ViewModel 在 viewModelScope（Main.immediate）里调用，
        // 这里必须自己切到 IO：否则第一次真网络 I/O 会跑在主线程，
        // 平台会抛 NetworkOnMainThreadException，被上层吞成「同步失败」，
        // 而工作线程里的 SyncRetryWorker 又成功 —— 用户看到「失败」但数据其实动了。
        val config = config() ?: return@withContext Result.failure(
            IllegalStateException("请先填写服务器地址")
        )
        client.testConnection(config)
    }

    suspend fun sync(): SyncResult = withContext(Dispatchers.IO) {
        syncMutex.withLock { syncLocked() }
    }

    private suspend fun syncLocked(): SyncResult {
        val local = settings.current()
        val config = config() ?: return SyncResult(false, "尚未配置 WebDAV")
        if (local.wifiOnly && !onWifi()) {
            return SyncResult(false, "已开启仅 Wi-Fi 同步，请连接 Wi-Fi 后重试")
        }
        val started = clock.nowMillis()
        val lastSync = local.lastSyncedAt ?: 0L
        var totalItems = 0
        var totalConflicts = 0
        return try {
            client.ensureDirectory(config)
            val root = client.rootUrl(config)
            val files = client.list(config, root)
                .filter { !it.isDirectory && it.name.endsWith(".json") && it.name.startsWith("tomatosprout-") }
            val manifests = syncDao.manifests().associateBy { it.fileName }
            // 设置不按「文件导出的时刻」选，而是按设置自身最后被改动的时刻选：
            // 否则一份刚导出、但设置很旧的文件会覆盖本机刚改过的设置。
            var latestSettings: SettingsDto? = null

            files.filter { it.name != ownFileName(local.deviceId) }.forEach { file ->
                val previous = manifests[file.name]
                // ETag 没变说明远端文件没动过：连下载都省掉（大文件同步的主要耗时在这里）
                if (previous?.remoteEtag != null && file.etag != null && previous.remoteEtag == file.etag) {
                    return@forEach
                }
                val bytes = client.get(config, client.fileUrl(config, file.name))
                val snapshot = runCatching {
                    json.decodeFromString<SyncSnapshot>(bytes.toString(Charsets.UTF_8))
                }.getOrElse { throw IllegalStateException("远端文件 ${file.name} 格式不正确，已停止以避免数据丢失") }
                if (snapshot.schemaVersion > 6) throw IllegalStateException("远端备份版本过新，请升级 App")
                // 语义哈希：忽略每次都会变化的 exportedAt，数据没变就不重复合并
                val hash = semanticHash(snapshot)
                if (previous?.contentHash == hash) return@forEach
                snapshot.settings?.let { remoteSettings ->
                    if (remoteSettings.updatedAt > (latestSettings?.updatedAt ?: 0L)) {
                        latestSettings = remoteSettings
                    }
                }
                // 合并 + manifest 写入放在同一个 Room 事务里：
                // 中途异常会整体回滚，重试不会留下半合并数据。
                val report = db.withTransaction {
                    val merged = merge(snapshot, lastSync, started)
                    syncDao.upsertManifest(
                        SyncManifestEntity(
                            deviceId = local.deviceId,
                            fileName = file.name,
                            contentHash = hash,
                            remoteEtag = file.etag,
                            lastSyncedAt = started,
                        ),
                    )
                    merged
                }
                totalItems += report.inserted + report.updated
                totalConflicts += report.conflicts
            }

            // 设置也参与同步：只有远端设置「确实比本机的新」才应用，凭据类字段始终留在本机。
            // 旧版本快照没有 updatedAt（=0），因此不会覆盖本机设置。
            val localSettingsNow = runCatching { settings.current() }.getOrDefault(local)
            latestSettings?.let { remoteSettings ->
                if (MergePolicy.settingsNewer(remoteSettings.updatedAt, localSettingsNow.settingsUpdatedAt)) {
                    applySettings(remoteSettings)
                }
            }

            // 合并后按专注记录重算番茄账本，避免各设备 +1 后互相覆盖造成漂移
            tasks.recountCompletedPomos()
            // 远端数据也会解锁徽章；同步完成后主动评估一次
            runCatching { badgeRefresher.refresh() }

            // 合并后把本地快照推回自己的文件
            val snapshot = snapshots.create()
            val ownName = ownFileName(local.deviceId)
            val ownHash = semanticHash(snapshot)
            val previousOwn = syncDao.manifest(local.deviceId, ownName)
            val etag = if (previousOwn?.contentHash == ownHash && previousOwn.remoteEtag != null) {
                previousOwn.remoteEtag
            } else {
                val bytes = json.encodeToString(SyncSnapshot.serializer(), snapshot).toByteArray(Charsets.UTF_8)
                client.put(config, client.fileUrl(config, ownName), bytes)
            }
            syncDao.upsertManifest(
                SyncManifestEntity(
                    deviceId = local.deviceId,
                    fileName = ownName,
                    contentHash = ownHash,
                    remoteEtag = etag,
                    lastSyncedAt = started,
                ),
            )
            settings.update { it.copy(lastSyncedAt = started) }
            syncDao.log(
                SyncLogEntity(
                    id = UUID.randomUUID().toString(),
                    at = started,
                    direction = "sync",
                    items = totalItems,
                    conflicts = totalConflicts,
                    error = false,
                    message = "同步完成：合并 $totalItems 条，冲突 $totalConflicts 条",
                ),
            )
            SyncResult(true, "同步完成：合并 $totalItems 条，冲突 $totalConflicts 条", totalItems, totalConflicts)
        } catch (e: WebDavException) {
            val message = e.message
            syncDao.log(errorLog(started, message))
            SyncResult(false, message, retryable = e.code == 0 || e.code >= 500)
        } catch (e: Exception) {
            val message = e.message ?: "同步失败"
            syncDao.log(errorLog(started, message))
            SyncResult(false, message, retryable = true)
        }
    }

    private suspend fun merge(remote: SyncSnapshot, lastSync: Long, now: Long): MergeReport {
        var report = MergeReport()
        val localTasks = tasks.captureAll().tasks.associateBy { it.id }

        remote.tasks.forEach { r ->
            val localTask = localTasks[r.id]
            if (localTask == null) {
                tasks.restoreAll(TaskBundle(tasks = listOf(r.toDomain())), overwrite = false)
                report += MergeReport(inserted = 1)
                return@forEach
            }
            if (localTask.toEntity() == r) return@forEach
            if (lastSync <= 0L) {
                // 首次同步没有共同基线：按 updatedAt 取较新者，只有时间戳相同才建冲突副本。
                // 以前 changed() 对 lastSync=0 恒为 true，两端所有差异都会被复制成「（冲突副本）」。
                when (MergePolicy.firstSyncChoice(localTask.updatedAt, r.updatedAt)) {
                    MergePolicy.FirstSyncChoice.TAKE_REMOTE -> {
                        tasks.upsert(r.toDomain())
                        report += MergeReport(updated = 1)
                    }
                    MergePolicy.FirstSyncChoice.KEEP_LOCAL -> report += MergeReport(skipped = 1)
                    MergePolicy.FirstSyncChoice.CONFLICT -> {
                        saveRemoteAsConflict(r, remote, now)
                        report += MergeReport(conflicts = 1)
                    }
                }
                return@forEach
            }
            val remoteChanged = MergePolicy.changed(r.updatedAt, lastSync)
            val localChanged = MergePolicy.changed(localTask.updatedAt, lastSync)
            when {
                remoteChanged && !localChanged -> {
                    // 本地自上次同步后没动过 → 接受远端
                    tasks.upsert(r.toDomain())
                    report += MergeReport(updated = 1)
                }
                remoteChanged && localChanged -> {
                    // 双方都改过：保留本地版本，远端版本另存为冲突副本
                    saveRemoteAsConflict(r, remote, now)
                    report += MergeReport(conflicts = 1)
                }
                else -> report += MergeReport(skipped = 1)
            }
        }

        // 规则跟随任务。保护名单必须在插入远端新任务之前算：
        // 远端新建任务同样有 updatedAt > lastSync，但它不是「本地改过」，
        // 否则它的习惯 / 目标规则会被跳过，变成没有排期的裸任务。
        val protectedIds = if (lastSync <= 0L) {
            MergePolicy.firstSyncProtectedTaskIds(
                localTasksBeforeMerge = localTasks.values,
                remoteTasks = remote.tasks.map { it.toDomain() },
            )
        } else {
            MergePolicy.protectedTaskIds(localTasks.values, lastSync)
        }
        val localAfter = tasks.captureAll().tasks.associateBy { it.id }
        val validTaskIds = localAfter.keys
        // 规则只合并到「未删除且类型匹配」的任务：
        // 任务从习惯改成待办、或已删除时，远端旧规则不应该被复活。
        val habitTaskIds = localAfter.values
            .filter { it.deletedAt == null && it.type == TaskType.HABIT }
            .map { it.id }
            .toSet()
        val goalTaskIds = localAfter.values
            .filter { it.deletedAt == null && it.type == TaskType.GOAL }
            .map { it.id }
            .toSet()
        report += subTasks.mergeAll(
            remote.subTasks.filter { it.parentTaskId in validTaskIds }.map { it.toDomain() },
        )
        report += tasks.mergeHabitRules(
            remote.habitRules
                .filter { it.taskId in habitTaskIds && it.taskId !in protectedIds }
                .map { it.toDomain() },
        )
        report += tasks.mergeGoalRules(
            remote.goalRules
                .filter { it.taskId in goalTaskIds && it.taskId !in protectedIds }
                .map { it.toDomain() },
        )
        report += checkIns.mergeAll(remote.checkIns.map { it.toDomain() })
        report += focus.mergeAll(remote.focusSessions.map { it.toDomain() })
        report += reminders.mergeAll(remote.reminders.map { it.toDomain() })
        report += wishes.mergeAll(remote.wishes.map { it.toDomain() })
        report += badges.restoreAll(remote.badges.map { it.toDomain() })
        remote.badges.filter { it.unlockedAt != null }.forEach { badge ->
            badges.unlock(setOf(badge.badgeKey), badge.unlockedAt ?: now)
        }
        return report
    }

    /**
     * 保留本地版本，把远端版本另存为确定性 id 的「冲突副本」。
     * 副本必须带上自己的规则（习惯 / 目标 / 提醒 / 子任务），否则会变成裸任务。
     */
    private suspend fun saveRemoteAsConflict(r: TaskEntity, remote: SyncSnapshot, now: Long) {
        if (r.deletedAt != null) return
        // 确定性 id：同一远端版本重试时不会生成第二份副本
        val copyId = "conflict-${r.id}-${r.updatedAt}"
        val copy = r.copy(
            id = copyId,
            title = r.title + "（冲突副本）",
            parentId = null,
            createdAt = now,
            updatedAt = now,
        )
        // insertIgnore：副本已存在时保持原样，重试幂等
        tasks.restoreAll(TaskBundle(tasks = listOf(copy.toDomain())), overwrite = false)
        remote.habitRules.firstOrNull { it.taskId == r.id }?.let {
            tasks.upsertHabitRule(it.copy(taskId = copyId).toDomain())
        }
        remote.goalRules.firstOrNull { it.taskId == r.id }?.let {
            tasks.upsertGoalRule(it.copy(taskId = copyId).toDomain())
        }
        remote.reminders.firstOrNull { it.taskId == r.id }?.let {
            reminders.upsert(
                it.copy(
                    id = "conflict-rem-${it.id}-${r.updatedAt}",
                    taskId = copyId,
                ).toDomain(),
            )
        }
        val childCopies = remote.subTasks
            .filter { it.parentTaskId == r.id }
            .map {
                it.copy(
                    id = "conflict-sub-${it.id}-${r.updatedAt}",
                    parentTaskId = copyId,
                    updatedAt = now,
                )
            }
        if (childCopies.isNotEmpty()) {
            subTasks.mergeAll(childCopies.map { it.toDomain() })
        }
    }

    private suspend fun applySettings(dto: SettingsDto) {
        settings.update { current ->
            current.copy(
                themeMode = runCatching { com.u707t.tomatosprout.domain.ThemeMode.valueOf(dto.themeMode) }
                    .getOrDefault(current.themeMode),
                simpleMode = dto.simpleMode,
                notificationsEnabled = dto.notificationsEnabled,
                dndEnabled = dto.dndEnabled,
                dndStart = dto.dndStart,
                dndEnd = dto.dndEnd,
                defaultFocusMinutes = dto.defaultFocusMinutes.coerceIn(5, 180),
                defaultBreakMinutes = dto.defaultBreakMinutes.coerceIn(5, 30),
                longBreakMinutes = dto.longBreakMinutes.coerceIn(10, 60),
                ignoreShortFocus = dto.ignoreShortFocus,
                strictMode = dto.strictMode,
                countUpMode = dto.countUpMode,
                midnightShift = dto.midnightShift,
            )
        }
    }

    private fun semanticHash(snapshot: SyncSnapshot): String {
        val canonical = json.encodeToString(SyncSnapshot.serializer(), snapshot.copy(exportedAt = 0L))
        return Hashing.sha256(canonical.toByteArray(Charsets.UTF_8))
    }

    private fun ownFileName(deviceId: String) = "tomatosprout-${deviceId.take(24)}.json"

    private fun onWifi(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun errorLog(at: Long, message: String) = SyncLogEntity(
        id = UUID.randomUUID().toString(),
        at = at,
        direction = "error",
        error = true,
        message = message.take(300),
    )
}

@HiltWorker
class SyncRetryWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val engine: SyncEngine,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (runAttemptCount >= 3) return Result.failure()
        val result = engine.sync()
        return when {
            result.success -> Result.success()
            result.retryable -> Result.retry()
            else -> Result.failure()
        }
    }

    companion object {
        const val NAME = "webdav-sync-retry"

        fun enqueue(context: Context, wifiOnly: Boolean) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<SyncRetryWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
