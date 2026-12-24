package app.quipo.mcp.data

import app.quipo.core.Merger
import app.quipo.core.TimetableSettings

/**
 * 桌面主进程实现的只读数据端口（P0）。
 *
 * 所有方法在桌面端都走 [app.quipo.core.Store] 的公共查询，不直接读 SQLite：
 * 清单别名归一、缺省字段、墓碑与投影一致性都由 Store 层负责。
 *
 * 实体类型使用 `:core` 的业务投影 [Merger.Entity]（即 `Store.tasks()` 等方法的返回类型）；
 * `:sync` 模块的 `Merger` 只包含合并算法，没有 `Entity` 类型。
 *
 * 本端口只读；P1 的写入能力后续再扩展，P0 不添加写方法。
 */
interface McpDataPort {
    fun tasks(): List<Merger.Entity>
    fun lists(): List<Merger.Entity>
    fun memos(): List<Merger.Entity>
    fun habits(): List<Merger.Entity>
    fun courses(): List<Merger.Entity>
    fun habitLogs(): List<Merger.Entity>
    fun entity(type: String, id: String): Merger.Entity?
    fun tombstone(type: String, id: String): Merger.Entity?
    fun subtasksOf(taskUuid: String): List<Merger.Entity>

    /**
     * 全部未删除的 occurrence（`task_occurrence`，id = `taskUuid@epochDay`，整行 LWW）。
     *
     * 读取投影的重复计数、`tasks_set_done` 的积压判断和统计口径都基于它；普通任务没有对应行。
     * 默认空实现兼容不关心重复的旧 fake；桌面适配器必须实现为 `Store.allOccurrences()`。
     */
    fun allOccurrences(): List<Merger.Entity> = emptyList()

    /** 某一天被手动拉进「我的一天」的任务 id；day 为 `yyyy-MM-dd`。 */
    fun promotions(day: String): Set<String>

    /** 被持久移出「我的一天」的任务 id。 */
    fun dismissed(): Set<String>

    /** 番茄统计贡献投影（不含原始会话内部字段）；只读白名单数据。 */
    fun pomodoroSessions(): List<McpPomodoroSession>

    /** 当前课表设置（本机单例；从未保存过时返回默认设置）。 */
    fun timetable(): TimetableSettings

    /**
     * 本机历史课表归档（按创建时间倒序）。
     *
     * [McpTimetableArchive.payload] 只在工具内部用于详情解码，不直接输出给模型。
     */
    fun timetableArchives(): List<McpTimetableArchive>

    fun counts(): McpCounts

    /** 脱敏后的同步状态；地址/配对码/共享目录/token/deviceId/原始错误不经过此端口。 */
    fun syncStatus(): McpSyncStatus
}

/**
 * 番茄统计贡献的只读投影；taskId 可为 null（自由专注）。
 *
 * [epochDay]/[minuteOfDay]/[tzOffsetMinutes] 是来源本地归属（统计口径），不是原始会话内部字段；
 * [origin] 是贡献来源设备号（只用于去重/标签，不在工具输出里展开）。
 */
data class McpPomodoroSession(
    val taskId: String?,
    val startedAt: Long,
    val minutes: Int,
    val epochDay: Long? = null,
    val minuteOfDay: Int? = null,
    val tzOffsetMinutes: Int? = null,
    val origin: String = "",
    val id: String = ""
)

/** 历史课表归档的内部投影；payload 为 [app.quipo.core.TimetableCodec] 的 JSON。 */
data class McpTimetableArchive(
    val id: Long,
    val name: String,
    val payload: String,
    val courseCount: Int,
    val createdAt: Long
)

data class McpCounts(
    val ops: Int,
    val entities: Int,
    val tombstones: Int,
    val pending: Int
)

/**
 * 同步状态白名单。
 *
 * [lastSyncOk] 由桌面适配器按「有 lastSyncAt 且无错误」推导；MCP 工具只输出本结构，
 * 不输出地址、配对码、共享目录、lastError 原文、deviceId 或 token。
 */
data class McpSyncStatus(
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
