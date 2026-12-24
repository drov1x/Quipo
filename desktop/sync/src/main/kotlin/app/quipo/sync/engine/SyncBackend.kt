package app.quipo.sync.engine

import app.quipo.sync.SyncOp
import app.quipo.sync.SyncStore

/**
 * Windows 端的同步后端：在协议层的 [SyncStore] 之上，补上同步引擎需要的
 * 本机能力（HLC 时钟、原始 op 日志、状态 KV、事务、维护统计）。
 *
 * 业务 Store 只实现这个接口；`SyncEngine` / `SyncManager` / 局域网 / 共享目录
 * 都只依赖它，彼此不直接碰数据库。这样同步可以单独测试、单独启停。
 */
interface SyncBackend : SyncStore {

    val deviceId: String
    val deviceName: String

    /**
     * 进程级串行化点：HLC、单 JDBC 连接上的事务与所有同步存储读写都要在同一把锁下。
     * Store / SyncEngine / 本接口实现共享同一个对象（Windows 端是 Store 实例），
     * 保证锁顺序一致、可重入，不会出现「引擎锁 → Store 锁」与反向加锁的死锁。
     */
    val lock: Any get() = this

    /** 修改本机展示名（写入设备配置）。 */
    fun setDeviceName(name: String) {}

    /** 取下一个本机 HLC 并落盘。 */
    fun nextHlc(): String

    /** 收到远端合法 HLC 后推进本机时钟并落盘。 */
    fun receiveHlc(hlc: String)

    fun <T> transaction(block: () -> T): T

    /** 全部已存 op（按 origin, hlc 升序），用于导出 bundle / 转发。 */
    fun rawOps(): List<RawOp>

    /** 原始 op 行（出站与转发都逐行输出，不重新序列化）。 */
    data class RawOp(
        val origin: String,
        val hlc: String,
        val type: String,
        val raw: String,
        val applied: Int
    )

    /** 存一条 op 的原文；同 (origin, hlc) 已存在则返回 false。 */
    fun rememberRawOp(op: SyncOp, raw: String, applied: Boolean = false): Boolean

    fun getState(key: String): String?

    fun setState(key: String, value: String?)

    /** 记录刚从 bundle 见到的设备（CLI `devices`/诊断用）。 */
    fun touchDevice(deviceId: String, name: String, platform: String, maxHlc: String) {}

    // ---- 维护/诊断 ----
    fun opCount(): Int

    fun entityCount(): Int

    fun tombstoneCount(): Int

    fun pendingCount(): Int

    /** 还没有任何 op 历史的业务行（首次接入同步时生成基线用）。 */
    fun rowsWithoutOps(type: String): List<RowForBaseline>

    data class RowForBaseline(
        val type: String,
        val id: String,
        val hlc: String,
        val data: Map<String, Any?>,
        val fieldHlc: Map<String, String>
    )

    /** 把一条基线 op 连同行时间戳一起写入（只给首次基线用）。 */
    fun commitBaseline(op: SyncOp, raw: String, fieldHlc: Map<String, String>?)

    /** 丢弃投影，按 op 日志重放（诊断/修复用）。 */
    fun rebuildProjection()

    /**
     * 旧版升级迁移：把旧版本保留的 `task_occurrence` 原始 op（`applied=1` 却从未落 entity 行）
     * 重置为待重放，返回回收条数。必须在首次日快照/同步之前调用（`Store` 初始化）：
     * 快照会把这些 op 当已应用历史压掉，历史 occurrence 就永久丢失。
     *
     * 幂等：只扫描一次（实现用状态标记），重复调用返回 0。调用后应执行 `retryUnapplied()` 重放。
     * 默认实现 0（内存/测试后端无历史日志）。
     */
    fun prepareForTaskOccurrenceUpgrade(): Int = 0

    /**
     * 日快照压缩结果。
     * @property before / after `sync_op` 条数；`reason` 非空表示跳过原因（无收益/数据异常等）。
     */
    data class SnapshotResult(val before: Int, val after: Int, val reason: String = "")

    /**
     * 每天首次检查：把 `sync_op` 历史重写为「每行当前状态一条 upsert + 每墓碑一条 delete」，
     * 未应用/未知 op 原样保留（与 Android `SnapshotIfNeeded` 同规则）。
     *
     * 只有 Windows 的 SQLite 实现会重写日志；内存/测试实现默认 no-op（返回 null）。
     * @param force 当天已检查过时，仍允许按「历史 ≥ 2 倍当前状态」的强阈值压缩一次；
     *   用于收到远端快照/全量包前先压实，避免 PC 旧日志回包把对端快照灌回去。
     * @return null 表示未检查/无需压缩。
     */
    fun snapshotOpLogIfNeeded(todayEpochDay: Long, force: Boolean = false): SnapshotResult? = null
}

/** 同步范围：只影响本机打包发出哪些实体；收到的 op 无论范围都应用。 */
object SyncScopes {
    const val TASKS = "tasks"
    const val HABITS = "habits"
    const val MEMOS = "memos"
    const val COURSES = "courses"
    /** 内部范围：全局外观（当前只有主题色）。UI 不再暴露独立开关，默认开启。 */
    const val SETTINGS = "settings"

    val ALL: Set<String> = setOf(TASKS, HABITS, MEMOS, COURSES, SETTINGS)

    /** 任务主题的实体类型（含重复日程期次与番茄统计贡献，随 tasks 范围导出/基线）。 */
    val TASK_TYPES: List<String> = listOf(
        "task", "list", "subtask", "task_occurrence", "pomodoro_contribution"
    )

    fun scopeOf(type: String): String? = when (type) {
        "task", "list", "subtask", "task_occurrence", "pomodoro_contribution" -> TASKS
        "habit", "habit_log" -> HABITS
        "memo" -> MEMOS
        "course", "timetable" -> COURSES
        "appearance" -> SETTINGS
        else -> null
    }

    fun typesFor(scopes: Set<String>): Set<String> =
        ALL.filter { it in scopes }.flatMap { scope ->
            when (scope) {
                TASKS -> TASK_TYPES
                HABITS -> listOf("habit", "habit_log")
                MEMOS -> listOf("memo")
                COURSES -> listOf("course", "timetable")
                SETTINGS -> listOf("appearance")
                else -> emptyList()
            }
        }.toSet()
}
