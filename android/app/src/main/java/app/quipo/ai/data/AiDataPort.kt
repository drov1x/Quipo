package app.quipo.ai.data

import app.quipo.domain.TimetableSettings

/**
 * 工具层依赖的只读数据端口。
 *
 * 实现由 Android 数据层提供（Room 查询 + 同步状态），工具层只依赖本接口，
 * 因此可以在纯 JVM 单测里用内存假实现验证工具行为。
 *
 * 实体 id 约定：跨端稳定 id（Android 上为各行的 `uuid`；habit_log 为
 * `habitUuid@epochDay`），与 PC 的 canonical id 语义一致。
 */
interface AiDataPort {
    fun tasks(): List<AiEntity>
    /**
     * 重复日程的 occurrence 行。
     *
     * 每行 type=`task_occurrence`、id=`{taskUuid}@{epochDay}`，data 含
     * taskUuid/epochDay/scheduledAt/status（PENDING/DONE/SKIPPED）/doneAt/skippedAt。
     * 普通任务没有对应行；工具层据此派生 repeatPendingCount/repeatOverdueCount 与统计口径。
     */
    fun taskOccurrences(): List<AiEntity>
    fun lists(): List<AiEntity>
    fun memos(): List<AiEntity>
    fun habits(): List<AiEntity>
    fun habitLogs(): List<AiEntity>
    /** 课表课程（id 为课程 uuid；字段名与 entity_get 的 course 一致）。 */
    fun courses(): List<AiEntity>
    /** 历史课表归档（id 为归档数字 id 的字符串；data 含 name/payload/courseCount/createdAt）。 */
    fun timetableArchives(): List<AiEntity>
    /** 课表设置（节次时间、学期开始、总周数等）。 */
    fun timetable(): TimetableSettings
    /** 番茄钟完成记录（只读；用于统计）。 */
    fun pomodoroSessions(): List<AiPomodoroSession>
    fun entity(type: String, id: String): AiEntity?
    fun tombstone(type: String, id: String): AiEntity?
    fun subtasksOf(taskId: String): List<AiEntity>

    /** 某一天被手动拉进「我的一天」的任务 id；day 为 `yyyy-MM-dd`。 */
    fun promotions(day: String): Set<String>

    /** 被持久移出「我的一天」的任务 id。 */
    fun dismissed(): Set<String>
    fun counts(): AiCounts

    /** 脱敏后的同步状态；地址/配对码/密钥/设备 id/原始错误不经过此端口。 */
    fun syncStatus(): AiSyncStatus
}

data class AiCounts(
    val ops: Int,
    val entities: Int,
    val tombstones: Int,
    val pending: Int
)

/** 一条番茄钟完成记录（只读）。 */
data class AiPomodoroSession(
    val startedAt: Long,
    val minutes: Int,
    /** 来源本地日；旧调用没有时按查看端时区回退。 */
    val epochDay: Long? = null,
    val minuteOfDay: Int? = null,
    val tzOffsetMinutes: Int? = null,
    /** 关联任务 uuid；自由专注为 null。 */
    val taskUuid: String? = null
)

/**
 * 同步状态白名单（与 PC 同名同义）。
 *
 * Android 映射见 [app.quipo.ai.data] 的实现：
 * `instantSync` 复用自动同步（Android 没有单独的即时同步开关）、
 * `serverRunning`/`mdnsRunning` 来自局域网服务状态、`lastSyncOk` 由最近一次同步结果推导。
 */
data class AiSyncStatus(
    val enabled: Boolean,
    val autoSync: Boolean,
    val instantSync: Boolean,
    val lanEnabled: Boolean,
    val scopes: Set<String>,
    val serverRunning: Boolean,
    val mdnsRunning: Boolean,
    val syncing: Boolean,
    val peerCount: Int,
    val lastSyncAt: Long,
    val lastSyncOk: Boolean
)
