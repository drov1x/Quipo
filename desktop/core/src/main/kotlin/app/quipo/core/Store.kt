package app.quipo.core

import app.quipo.sync.Json
import app.quipo.sync.Hlc
import app.quipo.sync.SyncOp
import app.quipo.sync.engine.SyncEngine
import app.quipo.sync.engine.SyncBackend
import app.quipo.sync.engine.SyncScopes
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * PC 端的同步仓库。
 *
 * 同步相关的东西（协议、合并、op 日志、别名、pending、bundle、局域网）都在 `:sync` 模块；
 * 这里只保留业务读写和本地表（番茄 / 我的一天 / 归档），同步表的读写委托给 [WindowsSyncStore]。
 */
class Store(val dbFile: File) : AutoCloseable {

    companion object {
        const val LOCAL_SCHEMA_VERSION = 11
        const val KIND_TASK = "task"

        /** MCP 写工具的字段上限（工具层会先校验一遍，Store 锁内再兜底）。 */
        const val TASK_TITLE_MAX = 500
        const val TEXT_MAX = 20000
        const val REMINDER_MINUTES_MIN = -1
        const val REMINDER_MINUTES_MAX = 10080
        const val LIST_NAME_MAX = 100
        const val LIST_NOTE_MAX = 500
        const val LIST_COLOR_INDEX_MAX = 18

        /** 重复相关的 6 个任务字段（顺序稳定）。 */
        private val REPEAT_KEYS = listOf(
            "repeatMode",
            "repeatWeekdays",
            "repeatIntervalDays",
            "repeatEndEpochDay",
            "repeatEffectiveEpochDay",
            "repeatAutoSkipOverdue"
        )

        /** 影响“改期 / 停止后编辑”的日程时间字段。 */
        private val SCHEDULE_KEYS = listOf("dueAt", "startAt", "endAt")

        /** 改重复定义（模式/周几/间隔/截止日）会重置生效日的字段。 */
        private val REPEAT_RULE_KEYS = listOf("repeatMode", "repeatWeekdays", "repeatIntervalDays", "repeatEndEpochDay")

        /** 目标日已有 DONE/SKIPPED 记录时拒绝改期（整次不写入）。 */
        private const val MOVE_CONFLICT_MESSAGE =
            "目标日期已有已完成/已跳过的重复记录，请先撤销该次或选择其它日期"

        /** 日程必须有日期与具体时刻：不接受的空到期时间提示（UI / Store / MCP 共用口径）。 */
        const val DUE_REQUIRED_MESSAGE = "日程必须包含日期与具体时刻（dueAt 不能为空）"

        /** 本机回收站默认保留天数（D4 方案 B）。 */
        const val TRASH_RETENTION_DAYS = 30L

        /** 旧番茄会话→贡献迁移的一次性标记（F04 设计 §3.3）。 */
        const val POMO_CONTRIB_MIGRATED = "pomo_contrib_migrated_v1"

        private fun longOf(v: Any?): Long? = TaskRepeatRules.wholeNumber(v)

        private fun boolOf(v: Any?): Boolean = TaskFields.flag(v)

        /** 一条记录里字段的“逻辑相等”：Number 按整数值比，其余按 ==。 */
        private fun sameValue(a: Any?, b: Any?): Boolean {
            if (a == b) return true
            val la = TaskRepeatRules.wholeNumber(a)
            val lb = TaskRepeatRules.wholeNumber(b)
            return la != null && lb != null && la == lb
        }
    }

    data class ImportResult(
        val ops: Int,
        val recorded: Int,
        val applied: Int,
        val skippedDuplicate: Int,
        val checksumVerified: Boolean,
        val schemaVersion: Int
    )

    // ---------------- 撤销栈（内存态，上限 50） ----------------

    data class UndoSnapshot(
        val type: String,
        val id: String,
        val data: Map<String, Any?>,
        val fieldHlc: Map<String, String>
    )

    /**
     * 一条撤销记录：[createdOccurrenceIds] 是本次操作**新建**的 occurrence 行 id（写前不存在；例如预测期物化、
     * 改期换 id 的新 id、停止+改期等）。撤销时先按快照恢复原行，再对这些新行发 delete op（新 HLC，胜过写时 HLC）。
     */
    private data class UndoEntry(
        val label: String,
        val snapshots: List<UndoSnapshot>,
        val createdOccurrenceIds: List<String> = emptyList(),
        /** 本次操作新建的普通行（type to id）：撤销时发 delete op（快照里没有的才删）。 */
        val createdRowIds: List<Pair<String, String>> = emptyList()
    )

    private val undoStack = ArrayDeque<UndoEntry>()
    private var undoBatchCollector: MutableList<UndoSnapshot>? = null

    @Synchronized
    private fun snapshotOf(entity: Merger.Entity): UndoSnapshot =
        UndoSnapshot(entity.type, entity.id, LinkedHashMap(entity.data), LinkedHashMap(entity.fieldHlc))

    /**
     * 写端要发出的字段时间戳：以当前行的 fieldHlc 为准（不依赖可能过期的出站快照），
     * 清单归属同时带上 `listId` 与 `listUuid` 两个别名戳（toPC §8）。
     */
    @Synchronized
    private fun taskStampsForOp(entity: Merger.Entity): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        entity.fieldHlc.forEach { (key, value) ->
            val norm = Hlc.normalize(value) ?: return@forEach
            val mapped = if (key == "listUuid") "listId" else key
            val prev = out[mapped]
            if (prev == null || Hlc.compare(norm, prev) > 0) out[mapped] = norm
        }
        val listStamp = out["listId"]
        if (listStamp != null) {
            out["listId"] = listStamp
            out["listUuid"] = listStamp
        }
        return out
    }

    @Synchronized
    private fun pushUndo(
        label: String,
        snapshots: List<UndoSnapshot>,
        createdOccurrenceIds: List<String> = emptyList(),
        createdRowIds: List<Pair<String, String>> = emptyList(),
    ) {
        if (snapshots.isEmpty() && createdOccurrenceIds.isEmpty() && createdRowIds.isEmpty()) return
        val collector = undoBatchCollector
        if (collector != null) {
            collector.addAll(snapshots)
            undoBatchCreatedOccurrences?.addAll(createdOccurrenceIds)
            undoBatchCreatedRows?.addAll(createdRowIds)
            return
        }
        undoStack.addLast(UndoEntry(label, snapshots, createdOccurrenceIds.distinct(), createdRowIds.distinct()))
        while (undoStack.size > 50) undoStack.removeFirst()
    }

    /**
     * 把一组写操作合并成一条撤销记录（例如批量完成 / 批量移清单）。
     * 内部调用 [pushUndo] 的 Store 方法会被自动收集。
     */
    @Synchronized
    fun <T> batchUndo(label: String, block: () -> T): T {
        if (undoBatchCollector != null) return block()
        val snapshots = mutableListOf<UndoSnapshot>()
        val created = mutableListOf<String>()
        val createdRows = mutableListOf<Pair<String, String>>()
        undoBatchCollector = snapshots
        undoBatchCreatedOccurrences = created
        undoBatchCreatedRows = createdRows
        try {
            return block()
        } finally {
            undoBatchCollector = null
            undoBatchCreatedOccurrences = null
            undoBatchCreatedRows = null
            pushUndo(label, snapshots, created, createdRows)
        }
    }

    /** 批量块中每条子操作的 pushUndo 收集到的“新建 occurrence id”也并入同一条撤销记录。 */
    private var undoBatchCreatedOccurrences: MutableList<String>? = null

    /** 批量块中新建的普通行（type to id），撤销时统一删除。 */
    private var undoBatchCreatedRows: MutableList<Pair<String, String>>? = null

    /** 记录本次操作新建的行（只在 batch/捕获中生效；单独操作直接进撤销栈）。 */
    private fun recordCreatedRow(type: String, id: String) {
        val collector = undoBatchCreatedRows
        if (collector != null) {
            collector += type to id
        } else {
            pushUndo("新建", emptyList(), createdRowIds = listOf(type to id))
        }
    }

    /**
     * 一次用户写操作（非自动对账）中新建的 occurrence id：撤销时它们不在写前快照里，必须显式删除（否则撤销后残留）。
     * 用 [captureCreatedOccurrences] 包裹操作体：内部发生的新建（换 id 新行/预测期物化/兜底锚点）会被记录并随 pushUndo 保存。
     * 自动对账不捕获、也不 pushUndo；批量块内再次嵌套时沿用外层收集器。
     */
    private var undoCreatedOccurrenceIdsForCurrentOp: MutableList<String>? = null

    /** 当前捕获内已“见过”的 occurrence id（写前已存在的集合 + 本次已新建的）；首次写入时若不在其中即为新建。 */
    private val activeOccurrenceIds: MutableSet<String> = HashSet()

    private inline fun <T> captureCreatedOccurrences(block: (List<String>) -> T): T {
        val outer = undoCreatedOccurrenceIdsForCurrentOp
        if (outer != null) return block(emptyList()) // 已在收集（批量块/外层写操作）→ 共享同一列表，由外层推送
        val collector = ArrayList<String>()
        undoCreatedOccurrenceIdsForCurrentOp = collector
        // 先记下写前所有有效 occurrence id（新行判定用）；写操作内新增的 id 会加入 activeOccurrenceIds。
        primeActiveOccurrenceIds()
        try {
            return block(collector)
        } finally {
            undoCreatedOccurrenceIdsForCurrentOp = outer
        }
    }

    /**
     * 在写 helper 层记录“新建 occurrence”：调用方在 [captureCreatedOccurrences] 块内，且该 id 写前不存在（或已删除）。
     * 只用于用户写操作的 undo（决定撤销时是否要 delete 新行）；自动对账/创建任务不在捕获块内，记录为空。
     */
    private fun recordIfNewlyCreatedOccurrence(id: String) {
        val collector = undoCreatedOccurrenceIdsForCurrentOp ?: return
        // 写前有效、且本操作里尚未被删/换走的 id 才视为“更新已有行”；其余（写前不存在）都是新建 → 撤销时删除。
        // 注意：不得用实时投影判断存在性（写 helper 在建新行前调用时投影尚无该行；换 id 换日新 id 也尚无行）。
        if (id !in activeOccurrenceIds) collector += id
        activeOccurrenceIds += id
    }

    /** 把写前数据库中有效 occurrence id 预置进 [activeOccurrenceIds]（捕获入口调用；之后新写出的 id 不在其中 → 记为新建）。 */
    private fun primeActiveOccurrenceIds() {
        activeOccurrenceIds.clear()
        activeOccurrenceIds += sync.entities(RepeatRule.ENTITY_TYPE).filter { !it.deleted }.map { it.id }
    }

    /** 当前捕获中若传入了 created 列表（批量块内子操作共享外层收集器时为空），用它推动新 id 记录。 */
    private fun markCreatedOccurrences(created: List<String>) {
        val collector = undoCreatedOccurrenceIdsForCurrentOp ?: return
        for (id in created) if (id !in activeOccurrenceIds) collector += id
    }

    /** 当前捕获中的新建列表（写 helper 记录用）；不在捕获中返回 null。 */
    private fun createdOccurrenceCapture(): MutableList<String>? = undoCreatedOccurrenceIdsForCurrentOp

    @Synchronized
    fun canUndo(): Boolean = undoStack.isNotEmpty()

    @Synchronized
    fun undoLabel(): String? = undoStack.lastOrNull()?.label

    /**
     * 撤销最近一条操作：为每个快照写一条「新 hlc 的整行 upsert」。
     * 这样删除后的撤销在两端都是「更新的 upsert 胜过 delete」，不是本机假撤销。
     * 同一条记录里若操作新建了 occurrence（快照里没有的 id，如预测期物化/改期换 id），先恢复快照行，再对这些新建 id 发
     * delete op（新 HLC，胜过写时 upsert），避免撤销后残留孤立行。task 快照先于 occurrence 恢复（父行先落地）。
     */
    @Synchronized
    fun undo(): Boolean {
        val entry = undoStack.removeLastOrNull() ?: return false
        // 同一条撤销记录里的 task / occurrence 一起在一个事务里写回（任何一步失败整体回滚）。
        transaction {
            // 先恢复 task 行，再恢复 occurrence（父墓碑护栏/引用解析要求父 task 先落地）；组内保持原倒序，其它实体不受影响。
            val ordered = entry.snapshots.asReversed().sortedBy { if (it.type == KIND_TASK) 0 else 1 }
            ordered.forEach { snap ->
                val hlc = nextHlc()
                val data = LinkedHashMap<String, Any?>(snap.data)
                if (snap.type in Merger.FIELD_LEVEL_TYPES) {
                    val stamps = LinkedHashMap<String, String>()
                    snap.data.keys.forEach { stamps[it] = hlc }
                    // 清单归属同时带 listId / listUuid 两个别名戳（兼容 Android 与 PC 旧数据）
                    stamps["listId"] = hlc
                    stamps["listUuid"] = hlc
                    data[Merger.FIELD_HLC] = stamps
                } else {
                    // 整行 LWW（含 task_occurrence / habit_log 等）：业务字段原样写回，不带字段戳。
                    data.remove(Merger.FIELD_HLC)
                }
                val op = SyncOp(
                    op = SyncOp.OP_UPSERT,
                    type = snap.type,
                    id = snap.id,
                    hlc = hlc,
                    origin = deviceId(),
                    data = data
                )
                syncEngine.applyLocalOp(op)
            }
            // 删除本次操作新建、写前快照里不存在的 occurrence 行（显式 delete op，独立新 HLC）。
            val snapshotIds = entry.snapshots.filter { it.type == RepeatRule.ENTITY_TYPE }.mapTo(HashSet()) { it.id }
            entry.createdOccurrenceIds.filter { it !in snapshotIds }.distinct().forEach { id ->
                val hlc = nextHlc()
                syncEngine.applyLocalOp(
                    SyncOp(
                        op = SyncOp.OP_DELETE,
                        type = RepeatRule.ENTITY_TYPE,
                        id = id,
                        hlc = hlc,
                        origin = deviceId()
                    )
                )
            }
            // 本次操作新建的普通行（如打卡记录）：撤销时发 delete op 收回。
            entry.createdRowIds.distinct().forEach { (type, id) ->
                if (entry.snapshots.any { it.type == type && it.id == id }) return@forEach
                syncEngine.applyLocalOp(
                    SyncOp(
                        op = SyncOp.OP_DELETE,
                        type = type,
                        id = id,
                        hlc = nextHlc(),
                        origin = deviceId()
                    )
                )
            }
            // 撤销删除 = 任务已复活：清掉它在回收站里的条目，避免“已恢复但仍显示在回收站”。
            entry.snapshots.filter { it.type == KIND_TASK }.forEach { deleteTrashByTaskIdLocked(it.id) }
        }
        return true
    }

    /** 清空撤销栈（数据迁移后调用，避免 Ctrl+Z 回退迁移）。 */
    @Synchronized
    fun clearUndo() {
        undoStack.clear()
    }

    data class Counts(
        val ops: Int,
        val entities: Int,
        val tombstones: Int,
        val pending: Int
    )

    private val conn: Connection
    private val sync: WindowsSyncStore
    val syncEngine: SyncEngine
    val syncBackend: SyncBackend get() = sync

    init {
        dbFile.parentFile?.mkdirs()
        conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}")
        conn.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA synchronous=NORMAL")
            st.execute("PRAGMA foreign_keys=OFF")
        }
        createSchema()
        sync = WindowsSyncStore(
            conn = conn,
            deviceIdProvider = { deviceId() },
            deviceNameProvider = { deviceName() },
            deviceNameSetter = { setMeta("device_name", it) },
            legacyHlcProvider = { getMeta("hlc") },
            lockObj = this
        )
        syncEngine = SyncEngine(sync, File(dbFile.parentFile ?: File("."), "sync-work"))
        // 旧 PC 升级：先回收「applied=1 但无行」的保留 occurrence op 并重放，必须在首次日快照之前（幂等）。
        syncEngine.prepareForTaskOccurrenceUpgrade()
        // F04：旧番茄会话确定性迁移到贡献表（幂等，一次性标记）。
        migratePomodoroContributions()
        // F08：用户确实保存过的旧主题色迁成 appearance/main（幂等；从未保存不播种）。
        migrateAppearanceBaseColor()
    }

    @Synchronized
    private fun createSchema() {
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS meta(
                  k TEXT PRIMARY KEY, v TEXT NOT NULL
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS entity(
                  type TEXT NOT NULL, id TEXT NOT NULL,
                  hlc TEXT NOT NULL, origin TEXT NOT NULL,
                  deleted INTEGER NOT NULL DEFAULT 0,
                  data TEXT NOT NULL, field_hlc TEXT NOT NULL DEFAULT '{}',
                  updated_at INTEGER NOT NULL,
                  PRIMARY KEY(type, id)
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS tombstone(
                  type TEXT NOT NULL, id TEXT NOT NULL,
                  hlc TEXT NOT NULL, origin TEXT NOT NULL,
                  deleted_at INTEGER NOT NULL, payload TEXT NOT NULL DEFAULT '{}',
                  PRIMARY KEY(type, id)
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS device(
                  id TEXT PRIMARY KEY, name TEXT NOT NULL DEFAULT '',
                  platform TEXT NOT NULL DEFAULT '', last_seen INTEGER NOT NULL DEFAULT 0,
                  max_hlc TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent()
            )
            st.execute("CREATE INDEX IF NOT EXISTS idx_entity_type ON entity(type)")
            // 本地番茄记录：不进 op log、不参与同步（Android 的会话表也不在同步表里）。
            // 只加表、不动 LOCAL_SCHEMA_VERSION，避免影响 bundle 的 schemaVersion 校验。
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS pomodoro_session(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  task_uuid TEXT,
                  started_at INTEGER NOT NULL,
                  minutes INTEGER NOT NULL
                )
                """.trimIndent()
            )
            st.execute("CREATE INDEX IF NOT EXISTS idx_pomo_started ON pomodoro_session(started_at)")
            // F04：原始会话仍只在本地，但需要 origin/work_uid/contribution_id 做幂等结算与备份。
            // 幂等加列（不动 LOCAL_SCHEMA_VERSION）。
            run {
                val columns = HashSet<String>()
                st.executeQuery("PRAGMA table_info(pomodoro_session)").use { rs ->
                    while (rs.next()) columns += rs.getString("name")
                }
                if ("origin" !in columns) {
                    st.execute("ALTER TABLE pomodoro_session ADD COLUMN origin TEXT NOT NULL DEFAULT ''")
                }
                if ("work_uid" !in columns) {
                    st.execute("ALTER TABLE pomodoro_session ADD COLUMN work_uid TEXT")
                }
                if ("contribution_id" !in columns) {
                    st.execute("ALTER TABLE pomodoro_session ADD COLUMN contribution_id TEXT")
                }
            }
            st.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_pomo_work_uid ON pomodoro_session(work_uid) " +
                    "WHERE work_uid IS NOT NULL"
            )
            // 本地「拉进我的一天」与历史课表归档：和 Android 一样只在本地，不进 op log。
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS promotion(
                  task_uuid TEXT NOT NULL,
                  day TEXT NOT NULL,
                  PRIMARY KEY(task_uuid, day)
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS timetable_archive(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  name TEXT NOT NULL,
                  payload TEXT NOT NULL,
                  course_count INTEGER NOT NULL,
                  created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            // 本地「移出我的一天」标记：和 Android myday_dismissed 对应，不进 op log。
            // 移出后即使第二天更逾期也不自动回到我的一天，直到重新拉进 / 改期到今天以后 / 完成。
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS dismissed(
                  task_uuid TEXT PRIMARY KEY,
                  created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            // 本机持久回收站（D4 方案 B）：只存删除前的完整快照，不参与同步、不改墓碑载荷。
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS trash(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  task_id TEXT NOT NULL,
                  deleted_hlc TEXT NOT NULL,
                  deleted_at INTEGER NOT NULL,
                  expires_at INTEGER NOT NULL,
                  payload TEXT NOT NULL
                )
                """.trimIndent()
            )
            st.execute("CREATE INDEX IF NOT EXISTS idx_trash_expires ON trash(expires_at)")
        }
    }

    // ---------------- 身份 ----------------

    @Synchronized
    fun deviceId(): String = getMeta("device_id") ?: run {
        val id = UUID.randomUUID().toString().replace("-", "").take(8)
        setMeta("device_id", id)
        id
    }

    @Synchronized
    fun deviceName(): String = getMeta("device_name") ?: "PC"

    @Synchronized
    fun setDeviceName(name: String) = setMeta("device_name", name.take(20))

    @Synchronized
    fun getMeta(key: String): String? =
        conn.prepareStatement("SELECT v FROM meta WHERE k = ?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    @Synchronized
    fun setMeta(key: String, value: String) {
        conn.prepareStatement("INSERT OR REPLACE INTO meta(k, v) VALUES (?, ?)").use { ps ->
            ps.setString(1, key)
            ps.setString(2, value)
            ps.executeUpdate()
        }
    }

    /** 取下一个本地 HLC 并持久化（PC 自己的编辑用）。 */
    @Synchronized
    fun nextHlc(): String = sync.nextHlc()

    // =====================================================================
    // 重复日程与逾期体系（ToA 2026-12-20 定稿 / tmp/pc-repeat-api.md §2）
    //
    // 约定：
    // - occurrence 复用通用 entity + sync_op（type=task_occurrence，整行 LWW），
    //   id = "taskUuid@epochDay"，data 只含 6 个业务字段；
    // - 所有用户写操作都在 @Synchronized 内 + transaction { } 里完成；
    //   自动对账（reconcileRecurring / reconcileTask）不 pushUndo，其余用户操作
    //   把受影响 task + occurrence 的“写前整行快照”一起 pushUndo（创建不 push）；
    // - 旧任务缺 repeat 字段时只在读取 helper 里兜底，不给没变过的字段补戳；
    //   一旦任务写过 repeat 字段，后续任何 task upsert 都带完整 6 字段 + 各自 fieldHlc。
    // =====================================================================

    // ---------------- 读取 ----------------

    @Synchronized
    fun todayEpochDay(nowMillis: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): Long =
        TaskRepeatRules.todayEpochDay(nowMillis, zone)

    /** 某任务的全部 occurrence（按 epochDay 升序；[taskId] = taskUuid）。 */
    @Synchronized
    fun taskOccurrences(taskId: String): List<Merger.Entity> =
        sync.entities(RepeatRule.ENTITY_TYPE)
            .filter { !it.deleted && it.occurrenceTaskUuid() == taskId }
            .sortedWith(compareBy<Merger.Entity> { it.occurrenceEpochDay() }.thenBy { it.hlc })

    @Synchronized
    fun allOccurrences(): List<Merger.Entity> =
        sync.entities(RepeatRule.ENTITY_TYPE)
            .filter { !it.deleted }
            .sortedWith(compareBy<Merger.Entity> { it.occurrenceTaskUuid() }.thenBy { it.occurrenceEpochDay() })

    @Synchronized
    fun occurrence(taskId: String, epochDay: Long): Merger.Entity? =
        sync.entity(RepeatRule.ENTITY_TYPE, occurrenceId(taskId, epochDay))?.takeIf { !it.deleted }

    /** 某任务的 PENDING 总数（含未来 PENDING）。 */
    @Synchronized
    fun repeatPendingCount(taskId: String): Int =
        taskOccurrences(taskId).count { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }

    /** 某任务的逾期数：PENDING 且 epochDay < [todayEpochDay]（含当前逾期活动期）。 */
    @Synchronized
    fun repeatOverdueCount(taskId: String, todayEpochDay: Long): Int =
        taskOccurrences(taskId).count { TaskRepeatRules.isOverdue(it.occurrenceStatus(), it.occurrenceEpochDay(), todayEpochDay) }

    // ---------------- 内部：实体/ occurrence 写 helper（调用方持锁 + 事务） ----------------

    /** 写一条整行 LWW 的 occurrence upsert（新 HLC；data 只含 6 个业务字段）。 */
    private fun writeOccurrenceRow(id: String, data: Map<String, Any?>) {
        // 撤销记录：若当前处于用户写操作捕获中且该行写前不存在（或已删），记下 id 供 undo 时显式 delete。
        recordIfNewlyCreatedOccurrence(id)
        val hlc = nextHlc()
        syncEngine.applyLocalOp(
            SyncOp(
                op = SyncOp.OP_UPSERT,
                type = RepeatRule.ENTITY_TYPE,
                id = id,
                hlc = hlc,
                origin = deviceId(),
                data = LinkedHashMap(data)
            )
        )
    }

    /** occurrence 行数据：恰好 6 个跨端业务字段（不放 taskId / fieldHlc）。 */
    private fun occurrenceRow(
        taskUuid: String,
        epochDay: Long,
        scheduledAt: Long,
        status: String,
        doneAt: Long?,
        skippedAt: Long?,
    ): LinkedHashMap<String, Any?> = linkedMapOf(
        "taskUuid" to taskUuid,
        "epochDay" to epochDay,
        "scheduledAt" to scheduledAt,
        "status" to status,
        "doneAt" to doneAt,
        "skippedAt" to skippedAt
    )

    /** 新行（或把已有行改成新状态）的数据；非对应状态的时间戳强制为 null。 */
    private fun occurrenceDataAs(
        taskUuid: String,
        epochDay: Long,
        scheduledAt: Long,
        status: String,
        doneAt: Long?,
        skippedAt: Long?,
    ): LinkedHashMap<String, Any?> = occurrenceRow(
        taskUuid, epochDay, scheduledAt, status,
        doneAt = if (status == RepeatRule.STATUS_DONE) doneAt else null,
        skippedAt = if (status == RepeatRule.STATUS_SKIPPED) skippedAt else null
    )

    private fun pendingOccurrenceData(taskUuid: String, epochDay: Long, scheduledAt: Long): LinkedHashMap<String, Any?> =
        occurrenceRow(taskUuid, epochDay, scheduledAt, RepeatRule.STATUS_PENDING, null, null)

    private fun doneOccurrenceData(
        taskUuid: String,
        epochDay: Long,
        scheduledAt: Long,
        doneAt: Long,
    ): LinkedHashMap<String, Any?> =
        occurrenceRow(taskUuid, epochDay, scheduledAt, RepeatRule.STATUS_DONE, doneAt, null)

    private fun skippedOccurrenceData(
        taskUuid: String,
        epochDay: Long,
        scheduledAt: Long,
        skippedAt: Long,
    ): LinkedHashMap<String, Any?> =
        occurrenceRow(taskUuid, epochDay, scheduledAt, RepeatRule.STATUS_SKIPPED, null, skippedAt)

    /** 已有 occurrence 行转成“保持状态/时间戳，仅替换 epochDay/scheduledAt/taskUuid”的数据（改期换日）。 */
    private fun movedOccurrenceData(existing: Merger.Entity, taskUuid: String, newDay: Long, newScheduledAt: Long): LinkedHashMap<String, Any?> =
        occurrenceDataAs(
            taskUuid, newDay, newScheduledAt,
            status = existing.occurrenceStatus(),
            doneAt = existing.occurrenceDoneAt(),
            skippedAt = existing.occurrenceSkippedAt()
        )

    /** 整行 upsert（同一 id）或换 id（旧 id delete + 新 id upsert），每个 op 独立新 HLC。 */
    private fun putOccurrence(id: String, data: Map<String, Any?>) {
        writeOccurrenceRow(id, data)
    }

    private fun deleteOccurrenceRow(id: String) {
        val hlc = nextHlc()
        syncEngine.applyLocalOp(
            SyncOp(op = SyncOp.OP_DELETE, type = RepeatRule.ENTITY_TYPE, id = id, hlc = hlc, origin = deviceId())
        )
    }

    private fun moveOccurrenceRow(oldId: String, newId: String, data: Map<String, Any?>) {
        if (oldId == newId) {
            putOccurrence(newId, data)
        } else {
            deleteOccurrenceRow(oldId)
            putOccurrence(newId, data)
        }
    }

    /** task 字段工作副本：在写前整行上只改变化字段的值与 fieldHlc，最后统一写一条 op。 */
    private inner class TaskEdit(val base: Merger.Entity) {
        val data: LinkedHashMap<String, Any?> = LinkedHashMap(base.data)
        val fieldHlc: LinkedHashMap<String, String> = taskStampsForOp(base)
        val changed: MutableList<String> = ArrayList()
        private var hlc: String? = null

        fun stamp(): String = hlc ?: nextHlc().also { hlc = it }

        fun setStored(key: String, value: Any?, logicalChanged: Boolean = !sameValue(base.data[key], value)) {
            // 值没变（逻辑上）就不改值、不改戳：避免给未变字段补无意义的新 HLC。
            if (!logicalChanged) return
            data[key] = value
            fieldHlc[key] = stamp()
            if (key !in changed) changed += key
        }

        fun writeIfChanged(): Boolean {
            if (changed.isEmpty()) return false
            data[Merger.FIELD_HLC] = fieldHlc
            syncEngine.applyLocalOp(
                SyncOp(
                    op = SyncOp.OP_UPSERT,
                    type = KIND_TASK,
                    id = base.id,
                    hlc = stamp(),
                    origin = deviceId(),
                    data = data
                )
            )
            return true
        }
    }

    private fun scheduledForEntity(
        epochDay: Long,
        data: Map<String, Any?>,
        zone: ZoneId,
    ): Long = TaskRepeatRules.scheduledAt(
        epochDay,
        dueAt = longOf(data["dueAt"]),
        startAt = longOf(data["startAt"]),
        endAt = longOf(data["endAt"]),
        zone = zone
    )

    private fun anchorForEntity(data: Map<String, Any?>, zone: ZoneId, today: Long): Long =
        TaskRepeatRules.anchorEpochDay(
            dueAt = longOf(data["dueAt"]),
            startAt = longOf(data["startAt"]),
            endAt = longOf(data["endAt"]),
            zone = zone,
            todayEpochDay = today
        )

    /** 该任务是否已经写过 repeat 字段（任一 key 存在）。 */
    private fun hasWrittenRepeatFields(task: Merger.Entity): Boolean = REPEAT_KEYS.any { task.data.containsKey(it) }

    /** 由 task 当前（已归一/已解析）数据解析出规则的 6 个值（生效模式见 [repeatModeFromData]）。 */
    private data class RuleParts(
        val mode: String,
        val weekdays: Int,
        val intervalDays: Int,
        val effective: Long?,
        val end: Long?,
        val autoSkip: Boolean,
    )

    /** 写前/写后数据解析规则；生效模式与 [Merger.Entity.repeatMode] 同口径（读取容错时用）。 */
    private fun rulePartsOf(data: Map<String, Any?>): RuleParts {
        val rawMode = TaskRepeatRules.safeMode(data["repeatMode"])
        val mode = TaskRepeatRules.effectiveMode(data)
        val weekdays = when (mode) {
            RepeatRule.MODE_WEEKLY -> TaskRepeatRules.safeWeekdays(data["repeatWeekdays"])
            else -> RepeatRule.ALL_WEEKDAYS
        }
        val interval = when (mode) {
            RepeatRule.MODE_INTERVAL -> TaskRepeatRules.safeIntervalDays(data["repeatIntervalDays"])
            else -> RepeatRule.DEFAULT_INTERVAL_DAYS
        }
        // 源模式合法但生效字段非法 → 降级 NONE；此时残留的 repeat 字段不可信（不参与生成/候选判断）。
        val effective = if (mode == RepeatRule.MODE_NONE && rawMode != RepeatRule.MODE_NONE) null else longOf(data["repeatEffectiveEpochDay"])
        return RuleParts(mode, weekdays, interval, effective, longOf(data["repeatEndEpochDay"]), boolOf(data["repeatAutoSkipOverdue"]))
    }

    /**
     * 规则校验（ToA §2.1）：按**当前模式**只看生效字段 + 生效日/截止日约束；没有 dueAt 时锚点/today 不在此处判。
     * `weekdays/interval` 可传原始 Number（用于 catch 非整数/类型异常并给出中文错误）。
     */
    private fun ruleValidationError(
        mode: String,
        weekdays: Any?,
        intervalDays: Any?,
        endEpochDay: Long?,
        effectiveEpochDay: Long?,
        activeEpochDay: Long?,
        today: Long,
    ): String? {
        TaskRepeatRules.activeFieldError(mode, weekdays, intervalDays)?.let { return it }
        if (mode == RepeatRule.MODE_NONE) return null
        val effective = effectiveEpochDay ?: return "重复规则缺少生效日期"
        if (endEpochDay != null && endEpochDay < effective) return "截止日期不能早于规则生效日期"
        if (activeEpochDay != null && endEpochDay != null && endEpochDay < activeEpochDay) {
            return "截止日期不能早于当前日程日期"
        }
        return null
    }

    /**
     * 读路径归一（只作用于内存副本，永不回写；ToA §2.1 容错）：
     * - 生效字段非法/未知 mode → 生效值按 NONE（全默认、effective/end=null、autoSkip=false），原始 data 不改写；
     * - 生效模式合法：非生效字段忽略（读默认）、校验并读出生效整数；autoSkip 兼容 Boolean/Number → 0/1。
     */
    private fun normalizedRuleForRead(task: Merger.Entity): RuleParts {
        val d = task.data
        val rawMode = TaskRepeatRules.safeMode(d["repeatMode"])
        val mode = TaskRepeatRules.effectiveMode(d)
        if (rawMode != RepeatRule.MODE_NONE && mode == RepeatRule.MODE_NONE) {
            // 生效字段非法：整任务按 NONE 降级，不信任残留字段。
            return RuleParts(RepeatRule.MODE_NONE, RepeatRule.ALL_WEEKDAYS, RepeatRule.DEFAULT_INTERVAL_DAYS, null, null, false)
        }
        return RuleParts(
            mode = mode,
            weekdays = if (mode == RepeatRule.MODE_WEEKLY) TaskRepeatRules.safeWeekdays(d["repeatWeekdays"]) else RepeatRule.ALL_WEEKDAYS,
            intervalDays = if (mode == RepeatRule.MODE_INTERVAL) TaskRepeatRules.safeIntervalDays(d["repeatIntervalDays"]) else RepeatRule.DEFAULT_INTERVAL_DAYS,
            effective = if (mode == RepeatRule.MODE_NONE) null else longOf(d["repeatEffectiveEpochDay"]),
            end = if (mode == RepeatRule.MODE_NONE) null else longOf(d["repeatEndEpochDay"]),
            autoSkip = mode != RepeatRule.MODE_NONE && boolOf(d["repeatAutoSkipOverdue"]),
        )
    }

    /**
     * 某日是否仍是有效的“规则候选”（与提醒预测 [TaskReminderForecast.isEligibleDay] 同口径的资格判断，用于
     * [completeOccurrence] 物化未来预测期）：
     * 生效模式合法、该日处于 [生效日, 截止日]、不早于今天、且位于从最后一个已有记录（或锚点）向后展开的规则序列上。
     * 已有 occurrence 行的日期不走这里（行存在时由调用方按行状态处理）。
     */
    private fun isRuleCandidate(
        taskData: Map<String, Any?>,
        day: Long,
        today: Long,
        occurrences: List<Merger.Entity>,
        zone: ZoneId,
    ): Boolean {
        val rule = rulePartsOf(taskData)
        if (!TaskRepeatRules.isRepeating(rule.mode)) return false
        if (day < today) return false
        if (rule.end != null && day > rule.end) return false
        val effective = rule.effective
        if (effective != null && day < effective) return false
        // ToPC 02:12 §9.5 对齐（与 Android `ensureOccurrence`→`predictedEpochDays`、[TaskReminderForecast.isEligibleDay] 同口径）：
        // 预测/资格判定从**全部已有行（含未来 DONE/PENDING/SKIPPED）的最大 epochDay**之后按规则展开；无行时以锚点为首期。
        // 因此“提前完成未来期”会使其之前未落行的日期不再是预测候选（已知限制，两端一致）。
        // 注意：这与 [reconcileTaskLocked] 的“到日补齐”不同口径——对账生成只看 ≤ 今天 的已有行，未来行不影响补齐。
        val anchor = anchorForEntity(taskData, zone, today)
        if (occurrences.any { it.occurrenceEpochDay() == day }) return false
        val last = occurrences.maxOfOrNull { it.occurrenceEpochDay() }
        if (last == null) {
            if (day == anchor) return true
            var cursor = anchor
            var guard = 0
            while (guard <= TaskRepeatRules.MAX_GENERATED_PER_RECONCILE) {
                val next = TaskRepeatRules.nextEpochDayAfter(cursor, rule.mode, rule.weekdays, rule.intervalDays, effective, rule.end) ?: return false
                if (next == day) return true
                if (next > day) return false
                cursor = next
                guard++
            }
            return false
        }
        if (day <= last) return false
        var cursor: Long = last
        var guard = 0
        while (guard <= TaskRepeatRules.MAX_GENERATED_PER_RECONCILE) {
            val next = TaskRepeatRules.nextEpochDayAfter(cursor, rule.mode, rule.weekdays, rule.intervalDays, effective, rule.end) ?: return false
            if (next == day) return true
            if (next > day) return false
            cursor = next
            guard++
        }
        return false
    }

    /**
     * 一次全量编辑要移动的“当前活动期”的日期。ToA §2.5：修改当前活动 occurrence 的日期/时间才触发改期/撞期校验；
     * 只改时间（dueAt/startAt/endAt 变化但本地日期不变）不移动行。
     * 首个 PENDING 若是未来期（开启时的未来首期锚点/改到未来的当前期）且任务行 dueAt 指向更早日期（生效日起的常规期已生成），
     * 则该 PENDING 不是任务行当前指向的“活动期”，本次移动的是任务行 dueAt 所在日期的那一期（通常是今天起的最早期）。
     * 返回 null 表示没有可移动的活动期。
     */
    private fun adaptiveActiveDay(
        pending: List<Merger.Entity>,
        beforeData: Map<String, Any?>,
        zone: ZoneId,
    ): Long? {
        val first = pending.minByOrNull { it.occurrenceEpochDay() } ?: return null
        // ToA §2.4/§2.5：首个 PENDING（最早 PENDING）就是当前活动期；改期/合并/镜像都作用于它。
        return first.occurrenceEpochDay()
    }

    /** 生效日是否重置（ToA §2.1）：首次开启/改规则生效字段/改日程时间（dueAt/startAt/endAt）→ 今天；其它编辑保留旧生效日。 */
    private fun effectiveDayForWrite(
        before: Merger.Entity,
        prev: RuleParts,
        after: RuleParts,
        scheduleChanged: Boolean,
        today: Long,
    ): Long {
        if (!before.isRepeatingTask()) return today
        val modeChanged = after.mode != prev.mode
        val activeChanged = when (after.mode) {
            RepeatRule.MODE_WEEKLY -> after.weekdays != prev.weekdays
            RepeatRule.MODE_INTERVAL -> after.intervalDays != prev.intervalDays
            else -> false
        }
        return if (modeChanged || activeChanged || after.end != prev.end || scheduleChanged || prev.effective == null) today
        else prev.effective ?: today
    }

    /** 日程时间先后约束：有 startAt 与 endAt 时必须严格 endAt > startAt（创建/更新/字段 patch 共用）。 */
    private fun requireValidScheduleOrder(dueAt: Long?, startAt: Long?, endAt: Long?) {
        require(startAt == null || endAt == null || endAt > startAt) {
            "endAt 必须晚于 startAt（startAt=$startAt, endAt=$endAt）"
        }
    }

    private fun epochDayOfMillis(millis: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toEpochDay()

    /**
     * 改期/合并校验（写前）：返回 null 或中文错误。
     *
     * 只有在“存在可移动的最早 PENDING，且日程时间字段确实变化、新日期 ≠ 该 PENDING 当前日期”时才检查目标日；
     * 目标日已有 DONE/SKIPPED → 整次拒绝。
     */
    private fun scheduleConflictError(
        before: Map<String, Any?>,
        after: Map<String, Any?>,
        oldOccurrences: List<Merger.Entity>,
        zone: ZoneId,
    ): String? {
        val scheduleChanged = SCHEDULE_KEYS.any { !sameValue(before[it], after[it]) }
        if (!scheduleChanged) return null
        // 只有“活动期日期变化”才移动行；仅改时间不触发改期校验。
        val oldActive = adaptiveActiveDay(
            oldOccurrences.filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }, before, zone
        ) ?: return null
        val movedDay = anchorForEntity(after, zone, oldActive)
        if (movedDay == oldActive) return null
        val target = oldOccurrences.firstOrNull { it.occurrenceEpochDay() == movedDay } ?: return null
        return when (target.occurrenceStatus()) {
            RepeatRule.STATUS_DONE, RepeatRule.STATUS_SKIPPED -> MOVE_CONFLICT_MESSAGE
            else -> null
        }
    }

    /**
     * 保证“当前期”存在并对齐（旧 occurrence 列表来自写前快照）：
     * - 无历史：重复任务按锚点建一行（任务已完成 → DONE，否则 PENDING）；
     * - 有历史且 dueAt/startAt/endAt 变化：只调整最早 PENDING——同日更新时间；换日删旧建新（保留状态/时间戳）；
     *   撞已有 PENDING → 删旧活动行、目标保留 PENDING、时间不同则更新目标 scheduledAt；
     * - 不在这里做镜像（由调用方随后统一 mirror）。
     */
    private fun ensureCurrentOccurrence(
        edit: TaskEdit,
        oldOccurrences: List<Merger.Entity>,
        zone: ZoneId,
        today: Long,
        now: Long,
        allowCreate: Boolean,
    ) {
        val taskUuid = edit.base.id
        val data = edit.data
        if (oldOccurrences.isEmpty()) {
            if (!allowCreate) return
            val anchor = anchorForEntity(data, zone, today)
            val scheduled = scheduledForEntity(anchor, data, zone)
            val done = boolOf(data["done"])
            val row = if (done) {
                doneOccurrenceData(taskUuid, anchor, scheduled, longOf(data["doneAt"]) ?: now)
            } else {
                pendingOccurrenceData(taskUuid, anchor, scheduled)
            }
            putOccurrence(occurrenceId(taskUuid, anchor), row)
            return
        }
        val scheduleChanged = SCHEDULE_KEYS.any { !sameValue(edit.base.data[it], data[it]) }
        if (!scheduleChanged) return
        // 可移动的活动期：最早 PENDING（若最早 PENDING 是未来期而任务行指向更早的当前期，则是任务行指向的那一期）。
        val pending = oldOccurrences.filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
        val active = adaptiveActiveDay(pending, edit.base.data, zone)?.let { day -> pending.firstOrNull { it.occurrenceEpochDay() == day } } ?: return
        val oldDay = active.occurrenceEpochDay()
        val newDay = anchorForEntity(data, zone, oldDay)
        val scheduled = scheduledForEntity(newDay, data, zone)
        if (newDay == oldDay) {
            if (active.occurrenceScheduledAt() != scheduled) {
                putOccurrence(
                    active.id,
                    occurrenceDataAs(
                        taskUuid, newDay, scheduled,
                        active.occurrenceStatus(), active.occurrenceDoneAt(), active.occurrenceSkippedAt()
                    )
                )
            }
            return
        }
        val target = oldOccurrences.firstOrNull { it.occurrenceEpochDay() == newDay }
        if (target == null) {
            // 换日换 id：旧 id delete + 新 id upsert（保留状态/doneAt/skippedAt）。
            moveOccurrenceRow(active.id, occurrenceId(taskUuid, newDay), movedOccurrenceData(active, taskUuid, newDay, scheduled))
        } else if (target.id == active.id) {
            moveOccurrenceRow(active.id, occurrenceId(taskUuid, newDay), movedOccurrenceData(active, taskUuid, newDay, scheduled))
        } else {
            // 撞期：目标为 PENDING → 合并。删旧活动行；目标保留 PENDING，时间不同则用新 scheduledAt。
            deleteOccurrenceRow(active.id)
            if (target.occurrenceStatus() == RepeatRule.STATUS_PENDING && target.occurrenceScheduledAt() != scheduled) {
                putOccurrence(
                    target.id,
                    occurrenceDataAs(
                        taskUuid, newDay, scheduled, RepeatRule.STATUS_PENDING, null, null
                    )
                )
            }
        }
    }

    /**
     * 把 task 行镜像到最早 PENDING（done=0 / doneAt=null / dueAt=startAt=endAt 指向该期）。
     * 没有 PENDING 时不动 task。值没变的字段不写、不换戳；有变化才写一条 op。
     * @return 是否真的写了 task 行。
     */
    private fun mirrorActive(edit: TaskEdit, occurrences: List<Merger.Entity>): Boolean {
        val active = occurrences.firstOrNull { it.occurrenceStatus() == RepeatRule.STATUS_PENDING } ?: return false
        val dueAt = active.occurrenceScheduledAt()
        // 偏移基准取“任务原字段”的 dueAt ?: startAt ?: endAt（与锚点时分同一基准，ToA §2.1）：
        // 任务原本有 startAt/endAt 就按它们与基准的偏移随活动期平移；原本没有的保持 null/原值。
        val baseDue = longOf(edit.base.data["dueAt"])
        val baseStart = longOf(edit.base.data["startAt"])
        val baseEnd = longOf(edit.base.data["endAt"])
        val startAt = TaskRepeatRules.startAtFor(dueAt, baseDue, baseStart, baseEnd)
        val endAt = TaskRepeatRules.endAtFor(dueAt, baseDue, baseEnd, baseStart)
        // 原本就是 done=1 / doneAt!=null 才需要重置（兼容 JSON Boolean / 数字）。
        val oldDone = when (val raw = edit.base.data["done"]) {
            is Boolean -> raw
            else -> longOf(raw) != 0L
        }
        edit.setStored("done", 0L, logicalChanged = oldDone || edit.base.data["done"] != 0L && longOf(edit.base.data["done"]) != 0L)
        edit.setStored("doneAt", null, logicalChanged = edit.base.data.containsKey("doneAt") && edit.base.data["doneAt"] != null)
        edit.setStored("dueAt", dueAt)
        edit.setStored("startAt", startAt)
        edit.setStored("endAt", endAt)
        return edit.writeIfChanged()
    }

    /**
     * 对账生成/镜像用：把写后的 rule 值（mode/weekdays/interval/end/effective 等）合并成一个临时任务实体视图，
     * 供 [anchorForEntity]/[scheduledForEntity]/[rulePartsOf] 这些按“任务行数据”计算的纯函数使用。
     * 只影响内存，不写库（写库只走 [TaskEdit.writeIfChanged]）。
     */
    private fun withRuleView(edit: TaskEdit, data: Map<String, Any?>): Map<String, Any?> = data

    /** 显式把 task 行置为完成态（done=1 / doneAt=doneAt）。 */
    private fun markTaskDone(edit: TaskEdit, doneAt: Long): Boolean {
        val base = edit.base.data
        val oldNd = if (base.containsKey("done")) longOf(base["done"]) ?: -1L else -1L
        val oldDa = base["doneAt"]
        // done：原本缺失或不是 0 → 要写 1（缺字段也要显式写 1 + 戳）；已是 0/1 时按逻辑值比较。
        edit.setStored("done", 1L, logicalChanged = !(oldNd == 1L))
        edit.setStored(
            "doneAt", doneAt,
            logicalChanged = !(oldDa != null && sameValue(oldDa, doneAt) && oldDa::class == doneAt::class)
        )
        return edit.writeIfChanged()
    }

    /**
     * 对账核心（调用方持锁 + 事务）。见 ToA §2.4：
     * - 只对**生效模式合法且重复**的任务补生成；读端按默认值容错（非法生效字段 → NONE 降级，不改写原始行）；
     * - 无历史时先补当前锚点行（未来锚点也落一行 PENDING；已完成任务落 DONE）；**兜底锚点不计入** [RepeatReconcileResult.generated]；
     * - 其余新期 = 规则从生效日起按周期展开、≤ 今天、且当前不存在的日期（锚点/未来已落行不阻塞这些日期）；
     * - 自动跳过：仅 [allowAutoSkip]=true 且本轮确实新生成 ≥1 条 ≤ 今天的期（不含兜底锚点）时，
     *   取所有 ≤ 今天的 occurrence 的最大日期 latest，把 PENDING 且 < latest 的标 SKIPPED（未来行不参与）；保存/编辑内部传 false；
     * - 幂等：无变化不写 op、不 pushUndo；最后把任务镜像到最早 PENDING。
     */
    private fun reconcileTaskLocked(
        taskUuid: String,
        now: Long,
        zone: ZoneId,
        allowAutoSkip: Boolean,
    ): RepeatReconcileResult {
        val task = entity(KIND_TASK, taskUuid)?.takeIf { !it.deleted } ?: return RepeatReconcileResult.NONE
        val today = TaskRepeatRules.todayEpochDay(now, zone)
        val rule = normalizedRuleForRead(task)
        val mode = rule.mode
        var occurrences = taskOccurrences(taskUuid)
        if (occurrences.isEmpty() && !TaskRepeatRules.isRepeating(mode)) return RepeatReconcileResult.NONE
        val data = task.data

        var generated = 0
        var changedAny = false
        if (TaskRepeatRules.isRepeating(mode)) {
            val anchor = anchorForEntity(data, zone, today)
            if (occurrences.isEmpty()) {
                // 兜底锚点：没有历史时先补当前锚点（已完成任务落 DONE 锚点）；不参与 generated（不触发 autoSkip）。
                // 注意：这里的“无历史补锚点”是指数据库里根本没有任何 occurrence 行（旧端/预开启且从未落行），
                // 正常情况下创建/开启重复时 ensureCurrentOccurrence 已经把锚点行落库（首期锚点=当前到期日），所以不会走到此分支。
                val scheduled = scheduledForEntity(anchor, data, zone)
                val row = if (boolOf(data["done"])) doneOccurrenceData(taskUuid, anchor, scheduled, longOf(data["doneAt"]) ?: now)
                else pendingOccurrenceData(taskUuid, anchor, scheduled)
                putOccurrence(occurrenceId(taskUuid, anchor), row)
                changedAny = true
                occurrences = taskOccurrences(taskUuid)
            }
            // 到日补齐（ToPC 02:12 §9.5 / Android TaskRepository.reconcileTaskLocked 对齐）：
            //   1) 只从“已有行中 epochDay <= today 的最大期”往后按规则 nextEpochDayAfter 逐期推导（允许 effective=null 直接传）；
            //   2) 所有未来行（未来 PENDING/SKIPPED/DONE，含改到未来的当前期、未来锚点）都不作为生成起点，也不阻塞 ≤今天 的补齐；
            //   3) 没有 ≤today 的已有行时（last=null）不生成新期（仅上面无历史时的锚点兜底例外）；
            //   4) 逐期循环到 next > today / null / 超过截止日为止，缺失期依次落 PENDING。停开数天回来会补齐全部缺失期。
            //   注：预测/资格（isRuleCandidate）按 Android 不同口径——含全部未来行的 last；不要把两者混用。
            val effective = rule.effective
            val existingDays = occurrences.mapTo(HashSet()) { it.occurrenceEpochDay() }
            val nextDays = ArrayList<Long>()
            val lastExisting: Long? = occurrences.filter { it.occurrenceEpochDay() <= today }.maxOfOrNull { it.occurrenceEpochDay() }
            if (lastExisting != null) {
                var cursor: Long = lastExisting
                var guard = 0
                while (guard <= TaskRepeatRules.MAX_GENERATED_PER_RECONCILE) {
                    val next = TaskRepeatRules.nextEpochDayAfter(cursor, mode, rule.weekdays, rule.intervalDays, effective, rule.end) ?: break
                    if (next > today) break
                    if (next !in existingDays) nextDays += next
                    cursor = next
                    guard++
                }
            }
            val newDays = nextDays
            newDays.forEach { day ->
                putOccurrence(occurrenceId(taskUuid, day), pendingOccurrenceData(taskUuid, day, scheduledForEntity(day, data, zone)))
                generated++
            }
            occurrences = if (newDays.isEmpty()) occurrences else taskOccurrences(taskUuid)
        }

        var skipped = 0
        if (generated > 0 && allowAutoSkip && TaskRepeatRules.isRepeating(mode) && rule.autoSkip) {
            // latest 只取 epochDay <= today 的最大期；未来行（含未来 DONE）不参与，仅跳过更早的 PENDING。
            val all = taskOccurrences(taskUuid)
            val latest = all.filter { it.occurrenceEpochDay() <= today }.maxOfOrNull { it.occurrenceEpochDay() }
            if (latest != null) {
                all.filter {
                    it.occurrenceStatus() == RepeatRule.STATUS_PENDING && it.occurrenceEpochDay() < latest
                }.forEach { row ->
                    putOccurrence(row.id, skippedOccurrenceData(taskUuid, row.occurrenceEpochDay(), row.occurrenceScheduledAt(), now))
                    skipped++
                }
            }
        }

        val edit = TaskEdit(task)
        val mirrored = mirrorActive(edit, taskOccurrences(taskUuid))
        return RepeatReconcileResult(
            generated = generated,
            skipped = skipped,
            updatedTasks = if (changedAny || generated > 0 || skipped > 0 || mirrored) 1 else 0
        )
    }

    // ---------------- 完成 / 撤销（重复任务走 occurrence 语义） ----------------

    /** 撤销完成：只撤销最近一个 DONE（epochDay 最大，其次 doneAt 最大）→ PENDING、清 doneAt；不复活 SKIPPED。 */
    private fun undoLatestDoneLocked(task: Merger.Entity, undoLabel: String, zone: ZoneId): TaskDoneResult {
        val occurrences = taskOccurrences(task.id)
        val target = occurrences
            .filter { it.occurrenceStatus() == RepeatRule.STATUS_DONE }
            .maxWithOrNull(compareBy<Merger.Entity> { it.occurrenceEpochDay() }.thenBy { it.occurrenceDoneAt() ?: 0L })
        if (target == null) {
            return taskDoneResult(entity(KIND_TASK, task.id) ?: task, changed = false)
        }
        run {
            val edit = TaskEdit(task)
            putOccurrence(
                target.id,
                occurrenceDataAs(task.id, target.occurrenceEpochDay(), target.occurrenceScheduledAt(), RepeatRule.STATUS_PENDING, null, null)
            )
            // 任务行重新镜像：目标成为最早 PENDING 时指向它；done 不保留 true。
            val remaining = taskOccurrences(task.id)
            val nextActive = remaining.firstOrNull { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
            if (nextActive != null) {
                mirrorActive(edit, remaining)
            } else {
                // 理论上撤销后至少有一个 PENDING；兜底清完成态。
                edit.setStored("done", 0L, logicalChanged = boolOf(edit.base.data["done"]) || longOf(edit.base.data["done"]) != 0L)
                edit.setStored("doneAt", null, logicalChanged = edit.base.data.containsKey("doneAt") && edit.base.data["doneAt"] != null)
            }
            edit.writeIfChanged()
            pushUndo(undoLabel, occurrenceUndoSnapshots(task, occurrences))
            undismiss(task.id)
        }
        val after = entity(KIND_TASK, task.id) ?: task
        return taskDoneResult(after, changed = true, completedOccurrence = occurrence(task.id, target.occurrenceEpochDay()) ?: targetAfter(target))
    }

    /** 撤销后目标行的新状态（PENDING、doneAt 清空），供结果摘要用。 */
    private fun targetAfter(original: Merger.Entity): Merger.Entity = original.copy(
        data = original.data + mapOf(
            "status" to RepeatRule.STATUS_PENDING,
            "doneAt" to null,
            "skippedAt" to null
        )
    )

    /** 受影响 task + occurrence 的写前整行快照（task 在前；无重复历史的普通任务只有 task）。 */
    private fun occurrenceUndoSnapshots(task: Merger.Entity, occurrences: List<Merger.Entity>): List<UndoSnapshot> {
        val list = ArrayList<UndoSnapshot>(occurrences.size + 1)
        list += snapshotOf(task)
        occurrences.forEach { list += snapshotOf(it) }
        return list
    }

    /**
     * 任务与 occurrence 状态的完成摘要（写后回查）。
     * @param pendingCountOverride 传 null 时按当前投影统计。
     */
    private fun taskDoneResult(
        after: Merger.Entity,
        changed: Boolean,
        completedOccurrence: Merger.Entity? = null,
        overdueOthers: Int = 0,
        skippedBacklog: Int = 0,
    ): TaskDoneResult {
        val occurrences = taskOccurrences(after.id)
        return TaskDoneResult(
            entity = after,
            done = boolOf(after.data["done"]),
            doneAt = longOf(after.data["doneAt"]),
            changed = changed,
            completedOccurrence = completedOccurrence,
            overdueOthers = overdueOthers,
            skippedBacklog = skippedBacklog,
            pendingCount = occurrences.count { it.occurrenceStatus() == RepeatRule.STATUS_PENDING },
            activeOccurrence = occurrences.firstOrNull { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
        )
    }

    /** 重复任务（有 occurrence 历史）完成/撤销的核心（调用方持锁 + 事务）。 */
    private fun finishRepeatingTaskLocked(
        task: Merger.Entity,
        occurrences: List<Merger.Entity>,
        done: Boolean,
        backlogAction: RepeatBacklogAction,
        now: Long,
        zone: ZoneId,
        undoLabel: String,
    ): TaskDoneResult {
        if (!done) return undoLatestDoneLocked(task, undoLabel, zone)

        val today = TaskRepeatRules.todayEpochDay(now, zone)
        val active = occurrences.firstOrNull { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
            ?: return taskDoneResult(entity(KIND_TASK, task.id) ?: task, changed = false)
        // 除当前期外仍 PENDING 且逾期（< 今天）的条数；不含刚完成期、不含今天/未来。
        val overdue = occurrences.filter {
            it.id != active.id && TaskRepeatRules.isOverdue(it.occurrenceStatus(), it.occurrenceEpochDay(), today)
        }
        val edit = TaskEdit(task)
        putOccurrence(active.id, doneOccurrenceData(task.id, active.occurrenceEpochDay(), active.occurrenceScheduledAt(), now))
        var skipped = 0
        if (backlogAction == RepeatBacklogAction.SKIP) {
            overdue.forEach { row ->
                putOccurrence(row.id, skippedOccurrenceData(task.id, row.occurrenceEpochDay(), row.occurrenceScheduledAt(), now))
                skipped++
            }
        }
        val remaining = taskOccurrences(task.id)
        val nextActive = remaining.firstOrNull { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
        if (nextActive == null) {
            // 最后一期完成：任务显式置 done=1，直到下一期生成新 PENDING 时再镜像重置。
            markTaskDone(edit, now)
        } else {
            // 仍有 PENDING：镜像到最早 PENDING（done=0 / doneAt=null）。
            mirrorActive(edit, remaining)
            edit.writeIfChanged()
        }
        pushUndo(undoLabel, occurrenceUndoSnapshots(task, occurrences))
        undismiss(task.id)
        val after = entity(KIND_TASK, task.id) ?: task
        val completed = remaining.firstOrNull { it.id == active.id }
        return taskDoneResult(
            after = after,
            changed = true,
            completedOccurrence = completed,
            overdueOthers = overdue.size,
            skippedBacklog = skipped
        )
    }

    /**
     * 勾选/取消完成。生成一条真正的本地 op（和手机同一条协议），
     * 这样 PC 的编辑也能被同步出去。
     *
     * - 有 occurrence 历史的重复/已停止任务：按 occurrence 语义。
     *   `done=true` → 完成最早 PENDING（KEEP：只完成本次；SKIP：同时跳过其余逾期 PENDING）；
     *   `done=false` → 撤销最近一个 DONE（不复活 SKIPPED）。
     * - 其它（非 task 类型 / 无 occurrence 历史的普通任务）：保持旧的翻转 done 行为。
     *
     * 与旧签名相比只多了末尾带默认值的 [backlogAction]，返回值由 Unit 改为 [TaskDoneResult]（旧调用忽略即可）。
     */
    @Synchronized
    fun toggleDone(
        task: Merger.Entity,
        hlc: String = nextHlc(),
        doneAt: Long = System.currentTimeMillis(),
        backlogAction: RepeatBacklogAction = RepeatBacklogAction.KEEP
    ): TaskDoneResult = transaction { captureCreatedOccurrences { _ ->
        if (task.type != KIND_TASK) {
            val before = entity(task.type, task.id)?.takeIf { !it.deleted }
            val current = before ?: task
            val done = !boolOf(current.data["done"])
            val data = LinkedHashMap(current.data)
            data["done"] = if (done) 1L else 0L
            data["doneAt"] = if (done) doneAt else null
            syncEngine.applyLocalOp(
                SyncOp(
                    op = SyncOp.OP_UPSERT,
                    type = current.type,
                    id = current.id,
                    hlc = hlc,
                    origin = deviceId(),
                    data = data
                )
            )
            before?.let { pushUndo(if (done) "完成日程" else "取消完成", listOf(snapshotOf(it))) }
            val after = entity(current.type, current.id) ?: current.copy(data = data)
            return@transaction TaskDoneResult(after, done, if (done) doneAt else null, changed = true)
        }
        val before = entity(KIND_TASK, task.id)?.takeIf { !it.deleted }
        val current = before ?: task
        val occurrences = taskOccurrences(current.id)
        if (before != null && occurrences.isNotEmpty()) {
            // 翻转方向（toPC §5 勾选/取消勾选）：任务行是完成态（done=1）→ 下一次是撤销最近 DONE（done=false）；
            // 否则任务行仍是未完成态（done=0，不管是否还有 PENDING）→ 下一次是完成最早 PENDING（done=true）。
            // 注：SKIP 后 task.done 镜像为 0（还有今天/未来 PENDING）→ 第二次 toggle 会继续完成下一个 PENDING，而不是撤销——
            // 与“任务条已勾选才取消勾选”的 UI 语义一致（ToA §2.5: done=true 作用于最早 PENDING；done=false 撤销最近 DONE）。
            // toggleDone 的翻转：done=1 → 撤销；done=0 → 完成最早 PENDING。
            val done = !boolOf(before.data["done"])
            val label = if (done) "完成日程" else "取消完成"
            val result = finishRepeatingTaskLocked(before, occurrences, done, backlogAction, doneAt, ZoneId.systemDefault(), label)
            // 被移出过的任务被勾完成（或取消完成）→ 它在被主动处理，清掉移出标记（对齐 Android）
            if (result.changed) undismiss(before.id)
            return@transaction result
        }
        val done = !boolOf(current.data["done"])
        val data = LinkedHashMap(current.data)
        data["done"] = if (done) 1L else 0L
        data["doneAt"] = if (done) doneAt else null
        val fieldHlc = taskStampsForOp(current)
        fieldHlc["done"] = hlc
        fieldHlc["doneAt"] = hlc
        data[Merger.FIELD_HLC] = fieldHlc
        syncEngine.applyLocalOp(
            SyncOp(
                op = SyncOp.OP_UPSERT,
                type = current.type,
                id = current.id,
                hlc = hlc,
                origin = deviceId(),
                data = data
            )
        )
        before?.let { pushUndo(if (done) "完成日程" else "取消完成", listOf(snapshotOf(it))) }
        if (task.type == KIND_TASK) undismiss(task.id)
        val after = entity(current.type, current.id) ?: current.copy(data = data)
        TaskDoneResult(after, done, if (done) doneAt else null, changed = true)
    } }

    /**
     * “下一次 toggle 会不会完成”——普通任务看 task.done。
     * 重复/已停止（有 occurrence 历史）任务的语义：任务行当前是完成态（done=1）→ 下一次是撤销最近 DONE；
     * 否则（done=0 且仍有 PENDING）→ 下一次完成最早 PENDING。仅用于 [toggleDone] 的翻转方向。
     */
    private fun completionFlagOf(task: Merger.Entity): Boolean = !boolOf(task.data["done"])

    /** 新建一条日程（PC 本地 op）。仅供演示/CLI/UI/MCP 使用，字段与 Android 端对齐。 */
    @Synchronized
    fun createTask(
        title: String,
        dueAt: Long?,
        important: Boolean,
        urgent: Boolean,
        listName: String = "收件箱",
        notes: String = "",
        listUuid: String? = null,
        reminderMinutes: Int = 10,
        startAt: Long? = null,
        endAt: Long? = null,
        repeat: TaskRepeatDraft? = null,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): String = transaction {
        require(dueAt != null) { DUE_REQUIRED_MESSAGE }
        requireValidScheduleOrder(dueAt, startAt, endAt)
        val today = TaskRepeatRules.todayEpochDay(nowMillis, zone)
        if (repeat != null && repeat.mode !in RepeatRule.MODES) {
            throw IllegalArgumentException("重复方式无效：${repeat.mode}")
        }
        val normalizedRepeat = normalizeRepeatForWrite(
            draft = repeat ?: TaskRepeatRules.clearedDraft(),
            previousMode = null,
            today = today,
        )
        val anchor = TaskRepeatRules.anchorEpochDay(dueAt, startAt, endAt, zone, today)
        TaskRepeatRules.validationError(
            normalizedRepeat.mode, normalizedRepeat.weekdays, normalizedRepeat.intervalDays,
            normalizedRepeat.endEpochDay, normalizedRepeat.effective,
            if (normalizedRepeat.mode == RepeatRule.MODE_NONE) null else anchor, today
        )?.let { throw IllegalArgumentException(it) }
        val hlc = nextHlc()
        val id = UUID.randomUUID().toString().replace("-", "")
        val data = linkedMapOf<String, Any?>(
            "title" to title,
            "notes" to notes,
            "dueAt" to dueAt,
            "startAt" to startAt,
            "endAt" to endAt,
            "durationMinutes" to 25L,
            "important" to if (important) 1L else 0L,
            "urgent" to if (urgent) 1L else 0L,
            "listName" to listName,
            "listUuid" to listUuid,
            "done" to 0L,
            "doneAt" to null,
            "pomodoroPlanned" to 1L,
            "pomodoroDone" to 0L,
            "reminderMinutes" to reminderMinutes.toLong(),
            "createdAt" to nowMillis
        ).apply { putRepeatValues(this, normalizedRepeat) }
        val stamps = data.keys.associateWithTo(LinkedHashMap()) { hlc }
        // 清单归属：写端同时带 listId / listUuid 两个别名戳（toPC §4/§8）
        stamps["listId"] = hlc
        stamps["listUuid"] = hlc
        data["fieldHlc"] = stamps
        val op = SyncOp(
            op = SyncOp.OP_UPSERT,
            type = "task",
            id = id,
            hlc = hlc,
            origin = deviceId(),
            data = data
        )
        syncEngine.applyLocalOp(op)
        // 创建重复任务：建立锚点期（锚点在未来也落一行 PENDING；无到期日回退今天）并生成 ≤ 今天的期；
        // 内部对账不自动跳过（allowAutoSkip=false）。NONE / 非重复创建不产生任何 occurrence。
        if (normalizedRepeat.mode != RepeatRule.MODE_NONE) {
            reconcileTaskLocked(id, nowMillis, zone, allowAutoSkip = false)
        }
        id
    }

    /** 写端归一后的重复字段值（含 effective；由调用方按触发条件计算）。 */
    private data class NormalizedRepeat(
        val mode: String,
        val weekdays: Int,
        val intervalDays: Int,
        val endEpochDay: Long?,
        val effective: Long?,
        val autoSkip64: Long,
    )

    private fun putRepeatValues(data: LinkedHashMap<String, Any?>, r: NormalizedRepeat) {
        data["repeatMode"] = r.mode
        data["repeatWeekdays"] = r.weekdays.toLong()
        data["repeatIntervalDays"] = r.intervalDays.toLong()
        data["repeatEndEpochDay"] = r.endEpochDay
        data["repeatEffectiveEpochDay"] = r.effective
        data["repeatAutoSkipOverdue"] = r.autoSkip64
    }

    /**
     * 写端归一（ToA §2.1）：按当前模式复位非生效字段（WEEKLY→interval=2，INTERVAL→weekdays=127，NONE→全默认）；
     * effective = 首次开启 / 改规则字段 / 改日程时间 / 原为 null 时置今天，否则沿用旧值；NONE 时 null。
     * @param previousMode 写前任务的生效模式（新建时 null）
     * @param resetEffective 规则字段或日程时间是否变化（新建重复时视为 true）
     */
    private fun normalizeRepeatForWrite(
        draft: TaskRepeatDraft,
        previousMode: String?,
        today: Long,
        previousEffective: Long? = null,
        resetEffective: Boolean = true,
    ): NormalizedRepeat {
        val mode = draft.mode
        val norm = TaskRepeatRules.normalizeDraft(mode, draft.weekdays, draft.intervalDays, draft.endEpochDay, draft.autoSkipOverdue)
        // 非法 mode 保留原值，让 validationError 报“重复方式无效”。
        val effective = when {
            norm.mode == RepeatRule.MODE_NONE -> null
            previousMode == null || previousMode == RepeatRule.MODE_NONE || previousEffective == null -> today
            resetEffective -> today
            else -> previousEffective
        }
        val autoSkip = if (norm.mode == RepeatRule.MODE_NONE) 0L else if (norm.autoSkipOverdue) 1L else 0L
        return NormalizedRepeat(norm.mode, norm.weekdays, norm.intervalDays, norm.endEpochDay, effective, autoSkip)
    }

    /**
     * 编辑任务；只把真正变化的字段写进 fieldHlc。
     *
     * 重复日程（ToA §2.5 / pc-repeat-api §2.2）：
     * - `repeat == null`：不改重复字段；但若任务有重复历史（重复中或已停止且保留 PENDING），
     *   dueAt/startAt/endAt 变化仍会移动/更新时间最早 PENDING，并校验撞期；
     * - `repeat != null`：按草稿完整应用（写端归一；`repeatMode=NONE` = 停止语义：保留最早 PENDING 与今天/已存在的
     *   未来 PENDING、只跳过今天之前的额外积压、清规则字段、历史保留），随后仍应用本次其它字段；
     * - 生效日：首次开启 / 改模式、周几、间隔、截止日 / 改 dueAt、startAt、endAt → 置今天；其它编辑保留；
     * - 规则变更不改已有 occurrence 行；只影响生效日之后新生成的期；
     * - 撞已有 PENDING → 合并（删旧活动行、目标保留 PENDING、时间不同则更新 scheduledAt）；
     * - 撞已有 DONE/SKIPPED → 整次拒绝（[IllegalArgumentException]，中文消息；不落任何行、不改 task）；
     * - 保存内部对账 allowAutoSkip=false；改期后镜像到最早 PENDING（停止后任务不被镜像覆盖回旧时间）。
     *
     * 旧位置参数调用完全兼容（新增参数全部在末尾带默认值）。
     */
    @Synchronized
    fun updateTask(
        task: Merger.Entity,
        title: String,
        notes: String,
        dueAt: Long?,
        important: Boolean,
        urgent: Boolean,
        listUuid: String?,
        listName: String,
        reminderMinutes: Int,
        startAt: Long? = null,
        endAt: Long? = null,
        undoLabel: String = "编辑日程",
        repeat: TaskRepeatDraft? = null,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ) {
        if (task.type != KIND_TASK) return
        require(dueAt != null) { DUE_REQUIRED_MESSAGE }
        requireValidScheduleOrder(dueAt, startAt, endAt)
        transaction { captureCreatedOccurrences { createdIds ->
            val before = entity(KIND_TASK, task.id)?.takeIf { !it.deleted } ?: return@transaction
            val today = TaskRepeatRules.todayEpochDay(nowMillis, zone)
            val oldOccurrences = taskOccurrences(before.id)
            val edit = TaskEdit(before)
            val hlc = nextHlc()
            fun set(key: String, value: Any?) {
                if (before.data[key] == value) return
                edit.data[key] = value
                edit.fieldHlc[key] = hlc
                if (key !in edit.changed) edit.changed += key
            }
            set("title", title)
            set("notes", notes)
            set("dueAt", dueAt)
            set("important", if (important) 1L else 0L)
            set("urgent", if (urgent) 1L else 0L)
            if (before.data["listUuid"] != listUuid) {
                edit.data["listUuid"] = listUuid
                edit.fieldHlc["listUuid"] = hlc
                edit.fieldHlc["listId"] = hlc
                edit.changed += "listUuid"
            }
            set("listName", listName)
            set("reminderMinutes", reminderMinutes.toLong())
            set("startAt", startAt)
            set("endAt", endAt)

            val wasRepeating = before.isRepeatingTask()
            val scheduleChanged = SCHEDULE_KEYS.any { before.data[it] != edit.data[it] }
            // ToA §2.1：首次开启 / 改规则字段 / 改 dueAt/startAt/endAt（本地日期变化）/ 原生效日为空的首次开启 → 生效日重置为今天。
            // 仅覆盖时间（时/分）不改日不重置；这里先记下原始 scheduleChanged，下面重算。
            val rawScheduleChanged = scheduleChanged
            val closingRepeat = repeat != null && repeat.mode == RepeatRule.MODE_NONE && (wasRepeating || oldOccurrences.isNotEmpty())
            val applyingRepeat = repeat != null && !closingRepeat
            val freshAnchor = applyingRepeat && oldOccurrences.isEmpty()
            // 1) 先在内存里确定最终 task 数据与规则校验（此阶段不写任何行）。
            if (closingRepeat) {
                // 停止重复语义：规则字段全部复位（与 stopRepeat 相同）。
                putRepeatValues(edit.data, NormalizedRepeat(RepeatRule.MODE_NONE, RepeatRule.ALL_WEEKDAYS, RepeatRule.DEFAULT_INTERVAL_DAYS, null, null, 0L))
                REPEAT_KEYS.forEach { key ->
                    if (before.data[key] != edit.data[key] || edit.fieldHlc[key] == null) {
                        edit.fieldHlc[key] = edit.stamp()
                        if (key !in edit.changed) edit.changed += key
                    }
                }
            } else if (applyingRepeat) {

                val draftValue = repeat!!
                if (draftValue.mode !in RepeatRule.MODES) throw IllegalArgumentException("重复方式无效：${draftValue.mode}")
                // 归一后的候选草稿：规则位是否真的变化按“归一后的生效值”比较（非生效字段的抖动不算改规则）。
                val cand = TaskRepeatRules.normalizeDraft(draftValue.mode, draftValue.weekdays, draftValue.intervalDays, draftValue.endEpochDay, draftValue.autoSkipOverdue)
                // 写端校验只看生效字段（WEEKLY→weekdays，INTERVAL→interval）；非生效字段越界忽略并归一复位。
                TaskRepeatRules.activeFieldError(cand.mode, cand.weekdays, cand.intervalDays)?.let {
                    throw IllegalArgumentException(it)
                }
                val prev = normalizedRuleForRead(before)
                val candParts = RuleParts(cand.mode, cand.weekdays, cand.intervalDays, null, cand.endEpochDay, cand.autoSkipOverdue)
                // ToA §2.1 原文：“修改 dueAt/startAt/endAt → 置为本地今天”（任何时间修改都重置；含只改时分）。
                val newEffective = effectiveDayForWrite(before, prev, candParts, rawScheduleChanged, today)
                val normalized = normalizeRepeatForWrite(
                    draft = draftValue,
                    previousMode = before.repeatMode().takeIf { wasRepeating },
                    today = today,
                    previousEffective = longOf(before.data["repeatEffectiveEpochDay"]),
                    resetEffective = newEffective == today
                )
                putRepeatValues(edit.data, normalized)
                val newValues: Map<String, Any?> = mapOf(
                    "repeatMode" to normalized.mode,
                    "repeatWeekdays" to normalized.weekdays.toLong(),
                    "repeatIntervalDays" to normalized.intervalDays.toLong(),
                    "repeatEndEpochDay" to normalized.endEpochDay,
                    "repeatEffectiveEpochDay" to normalized.effective,
                    "repeatAutoSkipOverdue" to normalized.autoSkip64
                )
                // 值变化（含归一复位/清空为 null）写新戳；值没变的字段保留旧戳（只给缺戳的补戳）。
                newValues.forEach { (key, value) ->
                    val oldVal = before.data[key]
                    val valueChanged = if (key == "repeatAutoSkipOverdue") {
                        // 存储线型统一 0/1 Long：旧值为 Boolean/其它数字时也要改写成 Long 并盖戳。
                        oldVal !is Long || oldVal != value
                    } else {
                        !(oldVal == null && value == null) &&
                            !(oldVal != null && value != null && sameValue(oldVal, value) && oldVal::class == value::class)
                    }
                    if (valueChanged) {
                        edit.data[key] = value
                        edit.fieldHlc[key] = edit.stamp()
                        if (key !in edit.changed) edit.changed += key
                    } else if (edit.data[key] == null && value != null) {
                        // 旧数据非期望类型（如 Boolean/字符串）被归一覆盖：值也要写回，免得读出仍是旧值。
                        edit.data[key] = value
                        if (edit.fieldHlc[key] == null) edit.fieldHlc[key] = edit.stamp()
                    } else if (edit.fieldHlc[key] == null) {
                        edit.fieldHlc[key] = edit.stamp()
                    }
                }
                val anchor = anchorForEntity(edit.data, zone, today)
                val activeDay = oldOccurrences.filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
                    .minOfOrNull { it.occurrenceEpochDay() }
                // 截止日不得早于生效日，也不得早于当前活动 occurrence（改期到未来时不得早于新锚点）。
                val moved = activeDay != null && scheduleChanged && anchor != activeDay
                val activeForValidation = if (moved) anchor else activeDay
                ruleValidationError(
                    normalized.mode, draftValue.weekdays, draftValue.intervalDays,
                    normalized.endEpochDay, normalized.effective, activeForValidation, today
                )?.let { throw IllegalArgumentException(it) }
            } else if (hasWrittenRepeatFields(before)) {
                // 不改重复字段（repeat == null）：已写过 repeat 字段的任务保证 6 字段都有戳（旧缺戳字段兜底补戳）。
                // 重复任务通过右键/普通编辑改了 dueAt/startAt/endAt（日期/时间）→ 生效日重置为今天（ToA §2.1 / 审查 P2-11）；
                // 仅标题等普通修改不重置。
                if (wasRepeating && rawScheduleChanged) {
                    val newDate = today
                    val prevDate = longOf(before.data["repeatEffectiveEpochDay"])
                    if (prevDate != newDate) {
                        edit.data["repeatEffectiveEpochDay"] = newDate
                        edit.fieldHlc["repeatEffectiveEpochDay"] = edit.stamp()
                        if ("repeatEffectiveEpochDay" !in edit.changed) edit.changed += "repeatEffectiveEpochDay"
                    }
                }
                REPEAT_KEYS.forEach { key ->
                    if (edit.fieldHlc[key] == null) edit.fieldHlc[key] = edit.stamp()
                }
            }

            // 2) 写前校验撞期：目标日已有 DONE/SKIPPED → 整次拒绝（尚未写任何行）。
            scheduleConflictError(before.data, edit.data, oldOccurrences, zone)?.let {
                throw IllegalArgumentException(it)
            }

            // 3) 写入：task 行（若有字段变化）+ occurrence 调整。
            val editTaskChanged = edit.writeIfChanged()
            val modeNow = TaskRepeatRules.safeMode(edit.data["repeatMode"])
            if (closingRepeat) {
                // 停止 + 可能同次改期（P2-6）：先处理“保留的最早 PENDING”的改期/合并/撞 DONE|SKIPPED 校验（整次拒绝、无写入），
                // 再跳过其余 PENDING（含今天/未来）。被跳过的期间若成为新日期，已由上一步的撞期校验或 PENDING 合并消解。
                val keptId = reevaluateClosingMove(edit, oldOccurrences, zone, today, nowMillis)
                skipBacklogRowsInline(before.id, taskOccurrences(before.id), nowMillis, movedOccurrenceId = keptId, today = today)
                // 同一次保存里还改了日期/时间：把保留的当前期挪到新日期，不被后面的镜像覆盖回旧时间。
                val remaining = taskOccurrences(before.id)
                val keptActive = remaining.filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }.minByOrNull { it.occurrenceEpochDay() }
                if (keptActive != null) mirrorActive(edit, remaining)
                edit.writeIfChanged()
            } else if (TaskRepeatRules.isRepeating(modeNow) || oldOccurrences.isNotEmpty()) {
                // 有重复历史（重复中 / 已停止但保留 PENDING 或历史）→ 改期调整最早 PENDING；已停止的任务不再生成。
                if (!freshAnchor || TaskRepeatRules.isRepeating(modeNow)) {
                    ensureCurrentOccurrence(
                        edit, oldOccurrences, zone, today, nowMillis,
                        allowCreate = freshAnchor && TaskRepeatRules.isRepeating(modeNow)
                    )
                }
                if (TaskRepeatRules.isRepeating(modeNow)) {
                    // 周期对账：补齐 ≤ 今天的缺失期、不自动跳过（保存/改规则只重置生效日，不替用户清理旧积压，ToA §2.4）。
                    reconcileTaskLocked(before.id, nowMillis, zone, allowAutoSkip = false)
                } else {
                    val remaining = taskOccurrences(before.id)
                    if (remaining.any { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }) mirrorActive(edit, remaining)
                }
                edit.writeIfChanged()
            }
            if (editTaskChanged || edit.changed.isNotEmpty() || taskOccurrences(before.id) != oldOccurrences) {
                pushUndo(undoLabel, occurrenceUndoSnapshots(before, oldOccurrences), createdIds)
            }
            // 被移出过的任务改期到「今天或以后」→ 清掉移出标记，让它重新回到我的一天（对齐 Android）
            val oldDue = longOf(before.data["dueAt"])
            if (oldDue != dueAt && dueAt != null) {
                val dueDay = Instant.ofEpochMilli(dueAt).atZone(zone).toLocalDate()
                if (!dueDay.isBefore(LocalDate.ofEpochDay(today))) undismiss(task.id)
            }
        } }
    }

    /**
     * 停止重复 + 同次改期时的“保留期”改期（ToA §2.5）：在跳过其余 PENDING **之前**，把保留的最早 PENDING 按新日程
     * 移动/合并/撞期校验（撞 DONE/SKIPPED → 抛 IllegalArgumentException 整次回滚；撞 PENDING → 删旧保留行、目标保留）；
     * 随后调用方再跳过其余 PENDING。返回新的保留 occurrence id（若刚从别的 id 合并/迁移过来，用于把被合并目标从 backlog 排除）。
     */
    private fun reevaluateClosingMove(
        edit: TaskEdit,
        oldOccurrences: List<Merger.Entity>,
        zone: ZoneId,
        today: Long,
        nowMillis: Long,
    ): String? {
        val pending = oldOccurrences.filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }.sortedBy { it.occurrenceEpochDay() }
        val keep = pending.firstOrNull() ?: return null
        // 首次校验：先查撞期（可能在 ensureCurrentOccurrence 之前抛错）。这里不依赖调用方已校验过的 scheduleConflictError：
        // 注意 edit.data 已是最终值，ensureCurrentOccurrence 内用 edit.base（before）与 edit.data 比较，所以 base 需用 before。
        ensureCurrentOccurrence(edit, oldOccurrences, zone, today, nowMillis, allowCreate = false)
        // ensureCurrentOccurrence 已完成：无变化旧保留行仍在；换日 → 旧删新 upsert；同 PENDING 合并 → 旧删、目标保留（已改 scheduledAt）。
        // 返回现在“保留期”的 id：若旧保留 id 仍在则是它本身，否则新 id 或合并目标 id（由调用方从时间行里按日期找）。
        val still = taskOccurrences(edit.base.id).filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }.sortedBy { it.occurrenceEpochDay() }
        return still.firstOrNull()?.id
    }

    /**
     * 停止/关闭重复时，除保留的那一期外，其余所有 PENDING（含今天、未来）→ SKIPPED（skippedAt=now）；不动历史 DONE/SKIPPED。
     * [movedOccurrenceId] 为调用方已处理（迁移/合并）后新的保留期 id；为 null 时按最早 PENDING 保留。
     */
    private fun skipBacklogRowsInline(
        taskUuid: String,
        occurrences: List<Merger.Entity>,
        now: Long,
        movedOccurrenceId: String? = null,
        today: Long? = null,
    ) {
        val pending = occurrences.filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }.sortedBy { it.occurrenceEpochDay() }
        val keepId = movedOccurrenceId ?: pending.firstOrNull()?.id
        // 后续3：今天及已物化的未来 PENDING 保留；只跳过今天之前的额外积压（最早期一期保留）。
        val todayDay = today ?: TaskRepeatRules.epochDayOf(now, ZoneId.systemDefault())
        pending.filter { it.id != keepId && it.occurrenceEpochDay() < todayDay }.forEach { row ->
            putOccurrence(row.id, skippedOccurrenceData(taskUuid, row.occurrenceEpochDay(), row.occurrenceScheduledAt(), now))
        }
    }

    /**
     * 锁内 patch 任务字段（MCP `tasks_update` / UI 用）：在同一个 Store 锁里读当前投影、
     * 只覆盖 patch 提供的字段、只为真正变化的字段盖新 HLC，再写一条 OP_UPSERT。
     *
     * 与 [updateTask] 的区别：入参不是全量字段，未提供的字段不会被旧值覆盖，
     * 因此不会把并发修改（UI / 同步线程）回写掉。清单归属不在这里改，用 [moveTaskToSingleList]。
     *
     * 重复日程扩展（ToA §2/§4）：
     * - patch 可带 5 个 repeat 字段；最终值按模式归一（非生效字段复位）；`repeatEffectiveEpochDay` 仅在
     *   首次开启 / 改规则字段 / 改 dueAt/startAt/endAt 时重置为本地今天，其它编辑保留；
     * - 对重复任务（当前 repeatMode != NONE）传 `repeatMode=NONE` → 抛 [IllegalArgumentException]（不能靠 patch 清规则/积压，
     *   应使用 [stopRepeat]）；普通任务（含已停止）上传 `NONE` → no-op（草稿参数忽略）；
     * - 普通任务开启重复：需同时给 `repeatMode`（WEEKLY 或 INTERVAL）；只传子字段或只传 autoSkip=true 会拒绝；
     * - 重复任务的 dueAt/startAt/endAt 变化：移动/更新时间最早 PENDING、撞已有 DONE/SKIPPED 整次拒绝；停止后的保留 PENDING 同理。
     * - `changedFields` 列出实际变化的任务字段（含内部复位的非生效字段与 `repeatEffectiveEpochDay`）。
     *
     * @return 任务不存在或已删除时返回 null；否则返回写后实体与真正变化的字段。
     * @throws IllegalArgumentException 字段校验失败（消息含字段名）、撞期/重复规则非法（中文消息），此时不写库。
     */
    @Synchronized
    fun updateTaskFields(
        id: String,
        patch: TaskFieldPatch,
        undoLabel: String = "编辑日程",
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): TaskPatchResult? {
        val before = entity(KIND_TASK, id)?.takeIf { !it.deleted } ?: return null
        if (patch.isEmpty) return TaskPatchResult(before, emptyList(), false)
        // 用户写操作：捕获本次新建的 occurrence id（改期换 id / 换日）→ 撤销时删除新行；所有校验与写入在锁内。
        return captureCreatedOccurrences { createdIds -> captureTaskPatch(before, id, patch, undoLabel, nowMillis, zone, createdIds) }
    }

    private fun captureTaskPatch(
        before: Merger.Entity,
        id: String,
        patch: TaskFieldPatch,
        undoLabel: String,
        nowMillis: Long,
        zone: ZoneId,
        createdIds: List<String>,
    ): TaskPatchResult? {
        if (patch.dueAt.isPresent && patch.dueAt.valueOrThrow() == null) {
            throw IllegalArgumentException(DUE_REQUIRED_MESSAGE)
        }
        // 捕获中新建的 id 列表（createdIds 即本次捕获的 collector 引用；批量块内为空，由外层记录）。
        val newOcc = createdIds
        // 普通任务（当前不存在有效重复）上带 repeatMode=NONE 的 patch：整条 no-op（不写任何字段、不建行；ToA §4）。
        // 但若同时带了非默认值的重复子字段（如 autoSkip=true），说明是试图缺 mode 开启重复 → 交给下面拒绝。
        if (patch.repeatMode.isPresent && patch.repeatMode.valueOrThrow() == RepeatRule.MODE_NONE && !before.isRepeatingTask()) {
            val defaultLike = !patch.repeatAutoSkipOverdue.isPresent || patch.repeatAutoSkipOverdue.valueOrThrow() == false
            val wdDefault = !patch.repeatWeekdays.isPresent || patch.repeatWeekdays.valueOrThrow() == RepeatRule.ALL_WEEKDAYS
            val ivDefault = !patch.repeatIntervalDays.isPresent || patch.repeatIntervalDays.valueOrThrow() == RepeatRule.DEFAULT_INTERVAL_DAYS
            val endDefault = !patch.repeatEndEpochDay.isPresent || patch.repeatEndEpochDay.valueOrThrow() == null
            if (defaultLike && wdDefault && ivDefault && endDefault) return TaskPatchResult(before, emptyList(), false)
        }

        // 先按「最终值」校验，任何非法输入都在写库前抛异常。
        if (patch.title.isPresent) {
            val title = patch.title.valueOrThrow().trim()
            require(title.isNotEmpty()) { "title 不能为空" }
            require(title.length <= TASK_TITLE_MAX) {
                "title 长度不能超过 $TASK_TITLE_MAX（实际 ${title.length}）"
            }
        }
        if (patch.notes.isPresent) {
            val notes = patch.notes.valueOrThrow()
            val length = codePointLength(notes)
            require(length <= TEXT_MAX) { "notes 长度不能超过 $TEXT_MAX（实际 $length）" }
        }
        if (patch.reminderMinutes.isPresent) {
            val minutes = patch.reminderMinutes.valueOrThrow()
            require(minutes in REMINDER_MINUTES_MIN..REMINDER_MINUTES_MAX) {
                "reminderMinutes 必须在 $REMINDER_MINUTES_MIN..$REMINDER_MINUTES_MAX 之间（实际 $minutes）"
            }
        }
        listOf("dueAt" to patch.dueAt, "startAt" to patch.startAt, "endAt" to patch.endAt)
            .forEach { (name, p) ->
                if (p.isPresent) {
                    val value = p.valueOrThrow()
                    require(value == null || value >= 0) { "$name 必须为非负 epoch 毫秒（实际 $value）" }
                }
            }
        val finalStart = if (patch.startAt.isPresent) patch.startAt.valueOrThrow()
        else (before.data["startAt"] as? Number)?.toLong()
        val finalEnd = if (patch.endAt.isPresent) patch.endAt.valueOrThrow()
        else (before.data["endAt"] as? Number)?.toLong()
        require(finalStart == null || finalEnd == null || finalEnd > finalStart) {
            "endAt 必须晚于 startAt（startAt=$finalStart, endAt=$finalEnd）"
        }

        // ---- 重复字段：先确定请求意图并做模式相关校验（全部在写库前） ----
        val wasRepeating = before.isRepeatingTask()
        val today = TaskRepeatRules.todayEpochDay(nowMillis, zone)
        val oldMode = before.repeatMode()
        val reqMode: String? = patch.repeatMode.takeIf { it.isPresent }?.valueOrThrow()
        if (reqMode != null && reqMode !in RepeatRule.MODES) throw IllegalArgumentException("repeatMode 无效：$reqMode")
        if (reqMode == RepeatRule.MODE_NONE && wasRepeating) {
            throw IllegalArgumentException("任务正在重复，不能通过编辑把 repeatMode 置为 NONE；请使用停止重复（保留当前一期、其余待办跳过）")
        }
        val reqWeekdays = patch.repeatWeekdays.takeIf { it.isPresent }?.valueOrThrow()
        val reqInterval = patch.repeatIntervalDays.takeIf { it.isPresent }?.valueOrThrow()
        val reqEnd = if (patch.repeatEndEpochDay.isPresent) RepeatEndPatch.Set(patch.repeatEndEpochDay.valueOrThrow()) else RepeatEndPatch.Absent
        val reqAutoSkip = patch.repeatAutoSkipOverdue.takeIf { it.isPresent }?.valueOrThrow()
        // - 当前非重复：reqMode 为 WEEKLY/INTERVAL → 开启重复；NONE（无论是否带子字段/默认值）→ no-op；
        //   其它（只带子字段 / autoSkip=true / 只传默认周几）→ 拒绝（需要完整模式）。
        val repeatingEdit: Boolean
        when {
            wasRepeating -> repeatingEdit = patch.hasRepeatFields
            reqMode == RepeatRule.MODE_WEEKLY || reqMode == RepeatRule.MODE_INTERVAL -> repeatingEdit = true
            reqMode == RepeatRule.MODE_NONE -> {
                // 普通任务上原样带 NONE + 默认子字段 → 入口提前返回 no-op；走到这里说明带了非默认子字段 → 拒绝。
                throw IllegalArgumentException("普通任务开启重复需要同时指定有效的 repeatMode（WEEKLY 或 INTERVAL）")
            }
            patch.hasRepeatFields -> {
                if (reqAutoSkip == true || reqWeekdays != null || reqInterval != null || reqEnd != RepeatEndPatch.Absent) {
                    throw IllegalArgumentException("普通任务开启重复需要同时指定有效的 repeatMode（WEEKLY 或 INTERVAL）")
                }
                repeatingEdit = false
            }
            else -> repeatingEdit = false
        }

        val data = LinkedHashMap(before.data)
        val fieldHlc = taskStampsForOp(before)
        val changedFields = ArrayList<String>()
        var changeHlc: String? = null
        fun stamp(): String = changeHlc ?: nextHlc().also { changeHlc = it }
        // 注意：不能过早 stamp()——若后续校验抛错则不得消耗 HLC（否则异常后 ops 的 HLC 不连续）。因此先收集变化字段名与目标值，
        // 全部校验通过后再统一盖当前操作 HLC。
        fun <T> applyField(key: String, p: FieldPatch<T>, toStored: (T) -> Any?) {
            if (!p.isPresent) return
            val stored = toStored(p.valueOrThrow())
            // 逻辑相等（Number 按整数值比）不算变化；但类型不是期望的 Long（如 Boolean）时仍要覆盖成规范值并盖新戳。
            if (before.data[key] == stored) return
            if (key == "dueAt" || key == "startAt" || key == "endAt") {
                // 日程时间：同类型同值才算没变（Long vs null 等已由 == 处理）。
            } else if (sameValue(before.data[key], stored) && !(stored is Long && before.data[key] !is Long)) return
            data[key] = stored
            changedFields += key
        }
        applyField("title", patch.title) { it.trim() }
        applyField("notes", patch.notes) { it }
        applyField("dueAt", patch.dueAt) { it }
        applyField("startAt", patch.startAt) { it }
        applyField("endAt", patch.endAt) { it }
        applyField("important", patch.important) { if (it) 1L else 0L }
        applyField("urgent", patch.urgent) { if (it) 1L else 0L }
        applyField("reminderMinutes", patch.reminderMinutes) { it.toLong() }

        if (repeatingEdit) {
            // 最终规则：已重复任务未给的字段沿用当前“生效”值（读取降级口径）；普通任务开启时未给的字段取默认。
            val prev = normalizedRuleForRead(before)
            val finalMode = when {
                reqMode != null -> reqMode
                wasRepeating -> prev.mode
                else -> RepeatRule.MODE_NONE
            }
            // 普通任务（无重复历史）带/上传 repeatMode=NONE：整条 patch 按 no-op（不写任何字段、不建行）——在入口已提前返回。
            val suppliedWeekdays: Int = reqWeekdays ?: if (wasRepeating) prev.weekdays else RepeatRule.ALL_WEEKDAYS
            val suppliedInterval: Int = reqInterval ?: if (wasRepeating) prev.intervalDays else RepeatRule.DEFAULT_INTERVAL_DAYS
            // 截止日：未给沿用旧值（仅生效重复时信任旧值，非法类型按 null）。
            val suppliedEnd = when (reqEnd) {
                RepeatEndPatch.Absent -> if (wasRepeating) prev.end else null
                is RepeatEndPatch.Set -> reqEnd.value
            }
            val suppliedAutoSkip = reqAutoSkip ?: if (wasRepeating) prev.autoSkip else false
            // 写端校验只看生效字段（ToA §2.1）：WEEKLY→weekdays，INTERVAL→interval；非生效字段的非法输入被归一复位。
            TaskRepeatRules.activeFieldError(finalMode, suppliedWeekdays, suppliedInterval)?.let {
                throw IllegalArgumentException(it)
            }
            val normalized = TaskRepeatRules.normalizeDraft(finalMode, suppliedWeekdays, suppliedInterval, suppliedEnd, suppliedAutoSkip)
            val scheduleOrStartChanged = data["dueAt"] != before.data["dueAt"] ||
                data["startAt"] != before.data["startAt"] ||
                data["endAt"] != before.data["endAt"]
            // 生效日触发条件只看 changedFields 里的实际变化（ToA §2.1）：首次开启 / repeatMode / repeatWeekdays /
            // repeatIntervalDays / repeatEndEpochDay / dueAt / startAt / endAt 真正变化 → 今天；标题等其它编辑保留旧值。
            val effective: Long = effectiveDayForWrite(
                before, prev,
                RuleParts(normalized.mode, normalized.weekdays, normalized.intervalDays, null, normalized.endEpochDay, normalized.autoSkipOverdue),
                scheduleOrStartChanged, today
            )
            val nextRepeat = NormalizedRepeat(normalized.mode, normalized.weekdays, normalized.intervalDays, normalized.endEpochDay, effective, if (normalized.autoSkipOverdue) 1L else 0L)
            // 校验（截止日等）按最终数据 + 当前活动期（若改期则也按新锚点）。
            val anchor = anchorForEntity(data, zone, today)
            val pendingNow = taskOccurrences(id).filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
            val activeDay = adaptiveActiveDay(pendingNow, before.data, zone)
            val moved = activeDay != null && scheduleOrStartChanged && anchor != activeDay
            val activeForValidation = if (moved) anchor else activeDay
            ruleValidationError(
                nextRepeat.mode, suppliedWeekdays, suppliedInterval,
                nextRepeat.endEpochDay, nextRepeat.effective, activeForValidation, today
            )?.let { throw IllegalArgumentException(it) }
            // 逐字段写回（值变化才盖新戳；repeatAutoSkipOverdue 存 0/1 Long）。普通任务开启时 6 字段都写新值 + 新戳。
            val newValues: Map<String, Any?> = mapOf(
                "repeatMode" to nextRepeat.mode,
                "repeatWeekdays" to nextRepeat.weekdays.toLong(),
                "repeatIntervalDays" to nextRepeat.intervalDays.toLong(),
                "repeatEndEpochDay" to nextRepeat.endEpochDay,
                "repeatEffectiveEpochDay" to nextRepeat.effective,
                "repeatAutoSkipOverdue" to nextRepeat.autoSkip64
            )
            val repeatStamps = LinkedHashMap<String, String>()
            newValues.forEach { (key, value) ->
                val oldVal = before.data[key]
                val valueChanged = when (key) {
                    // 存储线型统一 0/1 Long：旧值为 Boolean/其它数字时也要改写成 Long 并盖戳。
                    "repeatAutoSkipOverdue" -> oldVal != value || oldVal !is Long
                    "repeatWeekdays", "repeatIntervalDays" -> oldVal != value || oldVal !is Long
                    else -> !(oldVal == null && value == null) &&
                        !(oldVal != null && value != null && sameValue(oldVal, value) && oldVal::class == value::class)
                }
                data[key] = value
                if (valueChanged) {
                    repeatStamps[key] = "pending"
                    if (key !in changedFields) changedFields += key
                } else if (fieldHlc[key] == null) {
                    // 老数据缺戳：值不变也补戳并发送字段，避免对端忽略该字段（仅已写过 repeat 字段的旧数据会走到）。
                    repeatStamps[key] = "pending"
                }
            }
            // 所有校验通过：统一用本次写操作的 HLC 盖戳（普通字段 + 重复字段）。
            val opHlc = stamp()
            repeatStamps.keys.forEach { key -> fieldHlc[key] = opHlc }
            changedFields.forEach { key -> fieldHlc[key] = opHlc }
        } else {
            // 非重复编辑（patch 没带 repeat 字段）：
            // - 真的变化才盖戳（不 stamp 未变字段；普通旧任务的 repeat 字段零触碰）；
            // - 重复任务若改了 dueAt/startAt/endAt（本地日期/时间变化）→ 生效日重置为今天（ToA §2.1 / 审查 P2-11 同类问题）；
            //   只改标题等普通字段不重置；普通任务（非重复）不碰 repeat 字段。
            if (wasRepeating) {
                val rawScheduleChanged = changedFields.any { it == "dueAt" || it == "startAt" || it == "endAt" }
                val prevEffective = longOf(before.data["repeatEffectiveEpochDay"])
                if (rawScheduleChanged && prevEffective != today) {
                    data["repeatEffectiveEpochDay"] = today
                    fieldHlc["repeatEffectiveEpochDay"] = stamp()
                    changedFields += "repeatEffectiveEpochDay"
                }
            }
            if (changedFields.isNotEmpty()) {
                val opHlc = stamp()
                changedFields.forEach { key -> fieldHlc[key] = opHlc }
            }
        }

        // ---- 写前撞期校验：目标日已有 DONE/SKIPPED → 整次拒绝（尚未写任何行） ----
        val oldOccurrences = taskOccurrences(id)
        scheduleConflictError(before.data, data, oldOccurrences, zone)?.let { throw IllegalArgumentException(it) }

        val edit = TaskEdit(before)
        edit.data.putAll(data)
        edit.fieldHlc.putAll(fieldHlc)
        edit.changed.addAll(changedFields)
        if (oldOccurrences.isNotEmpty() || repeatingEdit) {
            // 有 occurrence 历史的任务 / 正在开启重复：保证完整 6 字段都带戳上线（缺戳才补，值没变不换戳）。
            // 旧普通任务（从未写过 repeat 字段、无历史）不做：普通编辑不给未触碰的 repeat 字段加戳。
            ensureRepeatStamps(edit)
        }
        val taskChanged = edit.writeIfChanged()

        val effectiveRule = if (repeatingEdit || oldOccurrences.isNotEmpty()) rulePartsOf(edit.data) else RuleParts(RepeatRule.MODE_NONE, RepeatRule.ALL_WEEKDAYS, RepeatRule.DEFAULT_INTERVAL_DAYS, null, null, false)
        val modeNow = effectiveRule.mode
        if (oldOccurrences.isNotEmpty() || repeatingEdit) {
            // 无历史的普通任务开启有效重复 → allowCreate=true 建锚点行（已完成任务落 DONE 锚点）；
            // 有历史 → 按日程时间变化调整/合并最早 PENDING；非重复任务不创建。
            ensureCurrentOccurrence(edit, oldOccurrences, zone, today, nowMillis, allowCreate = repeatingEdit && oldOccurrences.isEmpty())
        }
        if (TaskRepeatRules.isRepeating(modeNow)) {
            // 保存/编辑触发的内部对账：只生成 ≤ 今天的期，不自动跳过（先落 task 行，锚点/镜像按新字段算）。
            reconcileTaskLocked(id, nowMillis, zone, allowAutoSkip = false)
        } else if (oldOccurrences.isNotEmpty() && !repeatingEdit) {
            // 已停止/非法降级的任务：不再生成、不自动跳过，只维护保留 PENDING 的镜像。
            val remaining = taskOccurrences(id)
            if (remaining.any { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }) mirrorActive(edit, remaining)
        }
        val taskChanged2 = edit.writeIfChanged()
        val occurrencesNow = taskOccurrences(id)
        val anyChange = taskChanged || taskChanged2 || changedFields.isNotEmpty() || occurrencesNow != oldOccurrences
        if (anyChange) {
            pushUndo(undoLabel, occurrenceUndoSnapshots(before, oldOccurrences), createdIds)
            // 改期到「今天或以后」→ 清掉移出标记（与 updateTask 同规则；清空 dueAt 不清标记）
            val newDue = longOf(data["dueAt"])
            val oldDue = longOf(before.data["dueAt"])
            if (oldDue != newDue && newDue != null) {
                val dueDay = Instant.ofEpochMilli(newDue).atZone(zone).toLocalDate()
                if (!dueDay.isBefore(LocalDate.ofEpochDay(today))) undismiss(id)
            }
        }
        return TaskPatchResult(entity(KIND_TASK, id) ?: before, changedFields, anyChange)
    }

    /** patch 里的截止日：区分“未提供”与“显式 null（不限）”。 */
    private sealed class RepeatEndPatch {
        data object Absent : RepeatEndPatch()
        data class Set(val value: Long?) : RepeatEndPatch()
    }

    /** 保证已写过 repeat 的实体 6 个字段都有戳（旧任务升级/迁移时兜底；值没变不换戳）。 */
    private fun ensureRepeatStamps(edit: TaskEdit) {
        REPEAT_KEYS.forEach { key ->
            if (!edit.data.containsKey(key)) edit.data[key] = when (key) {
                "repeatMode" -> TaskRepeatRules.safeMode(edit.base.data["repeatMode"])
                "repeatWeekdays" -> TaskRepeatRules.safeWeekdays(edit.base.data["repeatWeekdays"]).toLong()
                "repeatIntervalDays" -> TaskRepeatRules.safeIntervalDays(edit.base.data["repeatIntervalDays"]).toLong()
                "repeatEndEpochDay" -> longOf(edit.base.data["repeatEndEpochDay"])
                "repeatEffectiveEpochDay" -> longOf(edit.base.data["repeatEffectiveEpochDay"])
                "repeatAutoSkipOverdue" -> if (boolOf(edit.base.data["repeatAutoSkipOverdue"])) 1L else 0L
                else -> null
            }
            if (edit.fieldHlc[key] == null) edit.fieldHlc[key] = edit.stamp()
        }
    }

    /**
     * 锁内把任务设为期望的完成状态（MCP `tasks_set_done` / 批量 / UI 用）。
     *
     * 与 [toggleDone] 的「翻转」不同：先读当前状态，已经满足就直接返回 changed=false，
     * 不写 op、不 pushUndo。
     * - 有 occurrence 历史的重复/已停止任务：`done=true` 完成最早 PENDING（[backlogAction] SKIP 时同时跳过其余逾期 PENDING，
     *   不记完成；KEEP 只完成本次）；`done=false` 忽略 backlogAction，撤销最近一个 DONE（无 DONE 则幂等不改）；
     * - 其它普通任务：保持旧行为（改 done/doneAt、undismiss、撤销快照），忽略 backlogAction。
     *
     * @return 任务不存在或已删除时返回 null。
     */
    @Synchronized
    fun setTaskDone(
        id: String,
        done: Boolean,
        undoLabel: String = if (done) "完成日程" else "取消完成",
        backlogAction: RepeatBacklogAction = RepeatBacklogAction.KEEP,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): TaskDoneResult? {
        return transaction { captureCreatedOccurrences { _ ->
            val before = entity(KIND_TASK, id)?.takeIf { !it.deleted } ?: return@transaction null
            val occurrences = taskOccurrences(id)
            if (occurrences.isNotEmpty()) {
                val result = finishRepeatingTaskLocked(before, occurrences, done, backlogAction, nowMillis, zone, undoLabel)
                if (result.changed) undismiss(id)
                return@transaction result
            }
            val currentDone = boolOf(before.data["done"])
            if (currentDone == done) {
                return@transaction TaskDoneResult(before, done, longOf(before.data["doneAt"]), changed = false)
            }
            val hlc = nextHlc()
            val data = LinkedHashMap(before.data)
            data["done"] = if (done) 1L else 0L
            data["doneAt"] = if (done) nowMillis else null
            val fieldHlc = taskStampsForOp(before)
            fieldHlc["done"] = hlc
            fieldHlc["doneAt"] = hlc
            data[Merger.FIELD_HLC] = fieldHlc
            syncEngine.applyLocalOp(
                SyncOp(
                    op = SyncOp.OP_UPSERT,
                    type = KIND_TASK,
                    id = id,
                    hlc = hlc,
                    origin = deviceId(),
                    data = data
                )
            )
            pushUndo(undoLabel, listOf(snapshotOf(before)))
            // 被移出过的任务被勾完成（或取消完成）→ 清掉移出标记（对齐 toggleDone）
            undismiss(id)
            val after = entity(KIND_TASK, id) ?: before
            TaskDoneResult(after, done, longOf(after.data["doneAt"]), changed = true)
        } }
    }

    /**
     * 通知/托盘/预测期入口按「指定日期的那一期」完成（ToA §3.3）。
     *
     * - 目标 epochDay 已有行：仅 PENDING → DONE（doneAt=now）并镜像；DONE/SKIPPED/非 PENDING → 幂等无操作；
     * - 无行：仅当任务仍在重复、目标日 > 今天、且是有效的规则候选（与提醒预测同口径）→ 物化该行（PENDING→DONE，
     *   scheduledAt 按规则），不碰其它期；否则幂等无操作（changed=false，completedOccurrence=null）；
     * - 只作用于目标期：不自动跳过积压、不改其它期；有更早 PENDING 时任务行继续镜像最早 PENDING，
     *   没有其它 PENDING 时显式置 done=1/doneAt=now；
     * - 任务不存在/已删除 → null。
     */
    @Synchronized
    fun completeOccurrence(
        taskId: String,
        epochDay: Long,
        undoLabel: String = "完成重复日程",
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): TaskDoneResult? {
        return transaction { captureCreatedOccurrences { _ ->
            val task = entity(KIND_TASK, taskId)?.takeIf { !it.deleted } ?: return@transaction null
            val today = TaskRepeatRules.todayEpochDay(nowMillis, zone)
            val occurrences = taskOccurrences(taskId)
            val existing = occurrences.firstOrNull { it.occurrenceEpochDay() == epochDay }
            val targetData: LinkedHashMap<String, Any?> = if (existing != null) {
                if (existing.occurrenceStatus() != RepeatRule.STATUS_PENDING) return@transaction taskDoneResult(task, changed = false)
                doneOccurrenceData(taskId, epochDay, existing.occurrenceScheduledAt(), nowMillis)
            } else {
                // 预测未来期：仍在重复、目标日在今天之后、是有效规则候选 → 物化 DONE。
                if (epochDay <= today) return@transaction taskDoneResult(task, changed = false)
                if (!isRuleCandidate(task.data, epochDay, today, occurrences, zone)) return@transaction taskDoneResult(task, changed = false)
                doneOccurrenceData(taskId, epochDay, scheduledForEntity(epochDay, task.data, zone), nowMillis)
            }
            val edit = TaskEdit(task)
            putOccurrence(occurrenceId(taskId, epochDay), targetData)
            val remaining = taskOccurrences(taskId)
            val nextActive = remaining.firstOrNull { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
            if (nextActive == null) markTaskDone(edit, nowMillis) else {
                mirrorActive(edit, remaining)
                edit.writeIfChanged()
            }
            pushUndo(undoLabel, occurrenceUndoSnapshots(task, occurrences))
            undismiss(taskId)
            val after = entity(KIND_TASK, taskId) ?: task
            val completed = remaining.firstOrNull { it.occurrenceEpochDay() == epochDay }
            taskDoneResult(after, changed = true, completedOccurrence = completed)
        } }
    }

    /** 批量完成/取消完成的结果。 */
    data class TaskBatchDoneResult(val changed: Int, val failed: Int)

    /**
     * 批量完成 / 取消完成（D3）：整批在**一个事务**里完成，并合成**一条**撤销记录；
     * 重复任务沿用 [setTaskDone] 的“只完成当前活动期、积压 KEEP”语义。
     * 调用方在返回后刷新一次即可（提醒随之重排一次）。
     */
    @Synchronized
    fun setTasksDone(
        ids: Collection<String>,
        done: Boolean,
        undoLabel: String = if (done) "批量完成" else "批量取消完成",
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): TaskBatchDoneResult = transaction {
        var changed = 0
        var failed = 0
        // B4 最终口径：批量只处理“当前行状态确实需要翻转”的任务。
        // 尤其是批量取消完成：未完成镜像（done=0）但有历史 DONE 期的重复任务不得被撤销最近 DONE；
        // 单条 setTaskDone 的取消语义保持原样。
        val targets = ids.distinct().filter { id ->
            val row = entity(KIND_TASK, id)?.takeIf { !it.deleted } ?: return@filter false
            boolOf(row.data["done"]) != done
        }
        batchUndo(undoLabel) {
            targets.forEach { id ->
                runCatching { setTaskDone(id, done, nowMillis = nowMillis, zone = zone) }
                    .onSuccess { if (it?.changed == true) changed++ }
                    .onFailure { failed++ }
            }
        }
        TaskBatchDoneResult(changed, failed)
    }

    /** 四象限归类结果：changed = 真正改写的任务数，failed = 不存在/已删除的任务数。 */
    data class TaskQuadrantResult(val changed: Int, val failed: Int)

    /**
     * 四象限归类（拖拽 / 点格子 / 多选 / 右键改象限）的专用写入口。
     *
     * 只改 `important` / `urgent` 两个字段：其余字段（title/notes/dueAt/startAt/endAt/listUuid/
     * reminderMinutes/repeat* 等）与它们的字段 HLC 原样保留，不经默认 null 的全量 [updateTask]。
     * 整批在一个事务里，合成**一条**撤销记录；值没变的任务不写 op、不耗 HLC、不进撤销。
     * 失败（异常）时事务整体回滚、撤销记录不入栈，由调用方提示。
     */
    @Synchronized
    fun assignTasksQuadrant(
        ids: Collection<String>,
        important: Boolean,
        urgent: Boolean,
        undoLabel: String = "移到四象限"
    ): TaskQuadrantResult {
        val distinct = ids.distinct()
        if (distinct.isEmpty()) return TaskQuadrantResult(0, 0)
        val snapshots = mutableListOf<UndoSnapshot>()
        var changed = 0
        var failed = 0
        val result = transaction {
            distinct.forEach { id ->
                val before = entity(KIND_TASK, id)?.takeIf { !it.deleted }
                if (before == null) {
                    failed++
                    return@forEach
                }
                if (boolOf(before.data["important"]) == important &&
                    boolOf(before.data["urgent"]) == urgent
                ) {
                    return@forEach
                }
                val hlc = nextHlc()
                val data = LinkedHashMap(before.data)
                data["important"] = if (important) 1L else 0L
                data["urgent"] = if (urgent) 1L else 0L
                val stamps = taskStampsForOp(before)
                stamps["important"] = hlc
                stamps["urgent"] = hlc
                data[Merger.FIELD_HLC] = stamps
                syncEngine.applyLocalOp(
                    SyncOp(
                        op = SyncOp.OP_UPSERT,
                        type = KIND_TASK,
                        id = id,
                        hlc = hlc,
                        origin = deviceId(),
                        data = data
                    )
                )
                snapshots += snapshotOf(before)
                changed++
            }
            TaskQuadrantResult(changed, failed)
        }
        // 只有事务成功提交后才入撤销栈：失败回滚时不会留下“撤销一条不存在的操作”。
        if (snapshots.isNotEmpty()) pushUndo(undoLabel, snapshots)
        return result
    }

    /**
     * 把该任务所有「逾期未完成」（PENDING 且 epochDay < 今天）标 SKIPPED（skippedAt=now）（ToA §2.5 / §4）。
     * 不动今天/未来的 PENDING，不完成当前期；返回跳过的条数；有变化才镜像 + pushUndo；幂等（0 条不写 op、不 pushUndo）。
     */
    @Synchronized
    fun skipOverdueBacklog(
        taskId: String,
        undoLabel: String = "跳过逾期积压",
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Int = transaction { captureCreatedOccurrences { _ ->
        val task = entity(KIND_TASK, taskId)?.takeIf { !it.deleted } ?: return@transaction 0
        val today = TaskRepeatRules.todayEpochDay(nowMillis, zone)
        val occurrences = taskOccurrences(taskId)
        val targets = occurrences.filter { TaskRepeatRules.isOverdue(it.occurrenceStatus(), it.occurrenceEpochDay(), today) }
        if (targets.isEmpty()) return@transaction 0
        targets.forEach { row ->
            putOccurrence(row.id, skippedOccurrenceData(taskId, row.occurrenceEpochDay(), row.occurrenceScheduledAt(), nowMillis))
        }
        val edit = TaskEdit(task)
        val remaining = taskOccurrences(taskId)
        if (remaining.any { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }) mirrorActive(edit, remaining)
        edit.writeIfChanged()
        pushUndo(undoLabel, occurrenceUndoSnapshots(task, occurrences))
        targets.size
    } }

    /**
     * 停止重复（ToA §2.5 / §4）：清规则字段；保留最早 PENDING（当前活动期；未来锚点也保留）；
     * 其余所有 PENDING（含今天、以及其它未来 PENDING）→ SKIPPED（skippedAt=now）；历史 DONE/SKIPPED 保留；
     * 不再生成；镜像到保留期。
     *
     * 仅当任务当前处于有效重复状态（repeatMode != NONE）时生效；非重复/已停止/非法降级任务返回 null（幂等无写入），
     * 由调用方（MCP 适配层）返回 alreadyStopped。任务不存在/已删除也返回 null。
     */
    @Synchronized
    fun stopRepeat(
        taskId: String,
        undoLabel: String = "停止重复",
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): RepeatStopResult? = transaction { captureCreatedOccurrences { _ ->
        val task = entity(KIND_TASK, taskId)?.takeIf { !it.deleted } ?: return@transaction null
        if (!task.isRepeatingTask()) return@transaction null
        val occurrences = taskOccurrences(taskId)
        val pending = occurrences.filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }.sortedBy { it.occurrenceEpochDay() }
        val keep = pending.firstOrNull()
        // 后续3（最小改法）：保留今天及已物化的未来 PENDING；只跳过今天之前的额外逾期积压（最早期仍保留）。
        val today = TaskRepeatRules.todayEpochDay(nowMillis, zone)
        val keepIds = buildSet {
            keep?.let { add(it.id) }
            pending.filter { it.occurrenceEpochDay() >= today }.forEach { add(it.id) }
        }
        var skipped = 0
        pending.filter { it.id !in keepIds }.forEach { row ->
            putOccurrence(row.id, skippedOccurrenceData(taskId, row.occurrenceEpochDay(), row.occurrenceScheduledAt(), nowMillis))
            skipped++
        }
        val edit = TaskEdit(task)
        val cleared = TaskRepeatRules.clearedDraft()
        putRepeatValues(edit.data, NormalizedRepeat(cleared.mode, cleared.weekdays, cleared.intervalDays, null, null, 0L))
        REPEAT_KEYS.forEach { key ->
            val oldVal = edit.base.data[key]
            val newVal = edit.data[key]
            val changed = when (key) {
                "repeatAutoSkipOverdue" -> oldVal != null && oldVal != newVal
                else -> !(oldVal == null && newVal == null) &&
                    !(oldVal != null && newVal != null && sameValue(oldVal, newVal) && oldVal::class == newVal::class)
            }
            if (changed) edit.changed += key
            // 清空/改变的字段（必须显式带 null）写新戳；未变但缺戳的补戳。
            if (changed || edit.fieldHlc[key] == null) edit.fieldHlc[key] = edit.stamp()
        }
        if (keep != null) {
            val remaining = taskOccurrences(taskId)
            mirrorActive(edit, remaining)
        }
        edit.writeIfChanged()
        pushUndo(undoLabel, occurrenceUndoSnapshots(task, occurrences))
        val after = entity(KIND_TASK, taskId) ?: task
        RepeatStopResult(
            entity = after,
            skippedBacklog = skipped,
            keptOccurrence = keep?.let { occurrence(taskId, it.occurrenceEpochDay()) ?: it },
            alreadyStopped = false
        )
    } }

    /**
     * 对全部重复 / 有 occurrence 历史 / 残留 repeat 字段的任务对账（启动、回前台、跨天、开机、通知补发等调用）。
     *
     * 自动跳过（ToA §2.4）：仅 [allowAutoSkip]=true 且本轮确实新生成 ≥1 条 ≤ 今天的 occurrence 时，
     * 取该任务所有 occurrence 中 ≤ 今天的最大日期 latest，把 PENDING 且 < latest 的标 SKIPPED（skippedAt=now）；
     * 未来行不参与、不触发；保存/编辑/创建内部对账传 allowAutoSkip=false。
     * 幂等：无变化不写 op；不 pushUndo；返回本轮新生成/跳过条数与发生变化的（镜像/补生成）任务数。
     */
    @Synchronized
    fun reconcileRecurring(
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        allowAutoSkip: Boolean = true
    ): RepeatReconcileResult = transaction {
        val candidates = sync.entities(KIND_TASK)
            .filter { !it.deleted }
            .filter { task ->
                task.isRepeatingTask() || hasWrittenRepeatFields(task) || taskOccurrences(task.id).isNotEmpty()
            }
            .sortedBy { it.id }
        var generated = 0
        var skipped = 0
        var updated = 0
        candidates.forEach { task ->
            val r = reconcileTaskLocked(task.id, nowMillis, zone, allowAutoSkip)
            generated += r.generated
            skipped += r.skipped
            updated += r.updatedTasks
        }
        RepeatReconcileResult(generated, skipped, updated)
    }

    /**
     * 对单个任务对账（幂等）；[allowAutoSkip] 语义同 [reconcileRecurring]。任务不存在/已删除 → NONE。
     * 非重复任务：有 PENDING 的已停止任务仅做镜像（不改其它字段），无 occurrence 历史则完全不动。
     */
    @Synchronized
    fun reconcileTask(
        taskId: String,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        allowAutoSkip: Boolean = true
    ): RepeatReconcileResult = transaction {
        reconcileTaskLocked(taskId, nowMillis, zone, allowAutoSkip)
    }

    /** 批量把任务挪到某个清单（null = 收件箱）；只改 listUuid/listName，写字段级 op。 */
    @Synchronized
    fun moveTasksToList(ids: Collection<String>, listUuid: String?, listName: String) {
        if (ids.isEmpty()) return
        val byId = tasks().associateBy { it.id }
        val snapshots = mutableListOf<UndoSnapshot>()
        ids.forEach { id ->
            val task = byId[id] ?: return@forEach
            if (task.data["listUuid"] == listUuid && task.data["listName"] == listName) return@forEach
            snapshots += snapshotOf(task)
            val hlc = nextHlc()
            val data = LinkedHashMap(task.data)
            val fieldHlc = taskStampsForOp(task)
            if (task.data["listUuid"] != listUuid) {
                data["listUuid"] = listUuid
                fieldHlc["listUuid"] = hlc
                fieldHlc["listId"] = hlc
            }
            if (task.data["listName"] != listName) {
                data["listName"] = listName
                fieldHlc["listName"] = hlc
            }
            data[Merger.FIELD_HLC] = fieldHlc
            val op = SyncOp(
                op = SyncOp.OP_UPSERT,
                type = "task",
                id = task.id,
                hlc = hlc,
                origin = deviceId(),
                data = data
            )
            syncEngine.applyLocalOp(op)
        }
        pushUndo("移入清单", snapshots)
    }

    /**
     * 单任务的幂等移清单包装（MCP `tasks_move_to_list` 用）。
     *
     * 锁内读当前行：不存在/已删除 → null；已经在目标清单（listUuid 与 listName 都相同）→
     * changed=false 且不写 op、不 pushUndo；否则复刻 [moveTasksToList] 的单任务写入
     * （listUuid/listId 双戳、listName 戳、OP_UPSERT、撤销快照），撤销标签用 [undoLabel]。
     *
     * 清单是否存在由调用方（MCP 工具层）校验；本方法与 [moveTasksToList] 一样不做引用解析。
     */
    @Synchronized
    fun moveTaskToSingleList(
        id: String,
        listUuid: String?,
        listName: String,
        undoLabel: String = "移入清单"
    ): TaskMoveResult? {
        val before = entity(KIND_TASK, id)?.takeIf { !it.deleted } ?: return null
        if (before.data["listUuid"] == listUuid && before.data["listName"] == listName) {
            return TaskMoveResult(before, changed = false)
        }
        val hlc = nextHlc()
        val data = LinkedHashMap(before.data)
        val fieldHlc = taskStampsForOp(before)
        if (before.data["listUuid"] != listUuid) {
            data["listUuid"] = listUuid
            fieldHlc["listUuid"] = hlc
            fieldHlc["listId"] = hlc
        }
        if (before.data["listName"] != listName) {
            data["listName"] = listName
            fieldHlc["listName"] = hlc
        }
        data[Merger.FIELD_HLC] = fieldHlc
        syncEngine.applyLocalOp(
            SyncOp(
                op = SyncOp.OP_UPSERT,
                type = KIND_TASK,
                id = id,
                hlc = hlc,
                origin = deviceId(),
                data = data
            )
        )
        pushUndo(undoLabel, listOf(snapshotOf(before)))
        return TaskMoveResult(entity(KIND_TASK, id) ?: before, changed = true)
    }

    /**
     * 删除实体（本地 op：新 HLC 的 delete）。
     *
     * 删除 task = 删除整系列（ToA §2.3）：先逐条 occurrence delete op（每条独立新 HLC，按 epochDay 升序），
     * 再发 task delete op；撤销快照包含 task + 全部 occurrence 的当前整行（undo() 以新 HLC upsert 恢复整系列）；
     * 清本地 dismissed / promotion（以及保留的墓碑）。其它 type 行为不变。
     */
    @Synchronized
    fun deleteEntity(type: String, id: String) {
        transaction {
            val before = entity(type, id)?.takeIf { !it.deleted }
            if (type == KIND_TASK) {
                val occurrences = if (before != null) taskOccurrences(id) else emptyList()
                // D6：主任务删除必须级联子任务，并一起进撤销快照（撤销/回收站恢复都带回）。
                val subtasks = if (before != null) subtasksOf(id) else emptyList()
                if (before != null) {
                    pushUndo(
                        "删除",
                        listOf(snapshotOf(before)) + subtasks.map { snapshotOf(it) } + occurrences.map { snapshotOf(it) }
                    )
                }
                occurrences.forEach { row -> deleteOccurrenceRow(row.id) }
                subtasks.forEach { row -> deleteRowWithOp("subtask", row.id) }
                // D4：删除前把完整快照写入本机回收站（30 天），不动同步墓碑载荷。
                // 用与 task delete op 相同的 HLC，恢复时可据此判断“删除后是否有更新的远端改动/删除”。
                val deleteHlc = nextHlc()
                if (before != null) {
                    insertTrashLocked(before, subtasks, occurrences, System.currentTimeMillis(), deleteHlc)
                }
                syncEngine.applyLocalOp(
                    SyncOp(op = SyncOp.OP_DELETE, type = type, id = id, hlc = deleteHlc, origin = deviceId())
                )
            } else {
                before?.let { pushUndo("删除", listOf(snapshotOf(it))) }
                val hlc = nextHlc()
                val op = SyncOp(
                    op = SyncOp.OP_DELETE,
                    type = type,
                    id = id,
                    hlc = hlc,
                    origin = deviceId()
                )
                syncEngine.applyLocalOp(op)
            }
            // 本地表里的挂靠行随任务一起清掉（对应 Android myday_dismissed / promotions 的外键 CASCADE）
            if (type == KIND_TASK) {
                conn.prepareStatement("DELETE FROM dismissed WHERE task_uuid = ?").use { ps ->
                    ps.setString(1, id)
                    ps.executeUpdate()
                }
                conn.prepareStatement("DELETE FROM promotion WHERE task_uuid = ?").use { ps ->
                    ps.setString(1, id)
                    ps.executeUpdate()
                }
            }
        }
    }

    /** 对任意实体发一条新 HLC 的本地 delete op（调用方负责快照/撤销）。 */
    private fun deleteRowWithOp(type: String, id: String) {
        val hlc = nextHlc()
        syncEngine.applyLocalOp(
            SyncOp(op = SyncOp.OP_DELETE, type = type, id = id, hlc = hlc, origin = deviceId())
        )
    }

    // ---------------- 回收站（本机持久 30 天；D4 方案 B） ----------------

    /** 回收站列表项；元数据从删除前快照解析。 */
    data class TrashEntry(
        val id: Long,
        val taskId: String,
        val title: String,
        val listName: String?,
        val dueAt: Long?,
        val deletedAt: Long,
        val expiresAt: Long,
        val repeating: Boolean,
        val subtaskCount: Int,
        val occurrenceCount: Int
    ) {
        /** 剩余保留天数（向上取整，最小 0）。 */
        fun daysLeft(nowMillis: Long): Long =
            ((expiresAt - nowMillis + 86_399_999L) / 86_400_000L).coerceAtLeast(0L)
    }

    /** 从回收站恢复的结果。 */
    data class TrashRestoreResult(
        val taskId: String,
        val title: String,
        /** 原清单已被删除，任务已回退收件箱。 */
        val listFallback: Boolean,
        /** true = 删除后另一端有更新的改动/删除，未恢复；需要 force 才覆盖。 */
        val conflict: Boolean,
        /** 恢复后的清单名（回退时为收件箱）。 */
        val listName: String? = null
    )

    @Synchronized
    fun trashCount(nowMillis: Long = System.currentTimeMillis()): Int {
        purgeExpiredTrashLocked(nowMillis)
        return conn.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM trash").use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
    }

    @Synchronized
    fun trashEntries(nowMillis: Long = System.currentTimeMillis()): List<TrashEntry> {
        purgeExpiredTrashLocked(nowMillis)
        return conn.prepareStatement(
            "SELECT id, task_id, deleted_at, expires_at, payload FROM trash ORDER BY deleted_at DESC, id DESC"
        ).use { ps ->
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val payload = runCatching { Json.parseObject(rs.getString(5)) }.getOrNull() ?: continue
                        val task = payload["task"] as? Map<*, *> ?: continue
                        val data = task["data"] as? Map<*, *> ?: emptyMap<String, Any?>()
                        add(
                            TrashEntry(
                                id = rs.getLong(1),
                                taskId = rs.getString(2),
                                title = data["title"]?.toString() ?: "(无标题)",
                                listName = data["listName"]?.toString(),
                                dueAt = longOf(data["dueAt"]),
                                deletedAt = rs.getLong(3),
                                expiresAt = rs.getLong(4),
                                repeating = TaskRepeatRules.isRepeating(TaskRepeatRules.safeMode(data["repeatMode"])) ||
                                    (payload["occurrences"] as? List<*>)?.isNotEmpty() == true,
                                subtaskCount = (payload["subtasks"] as? List<*>)?.size ?: 0,
                                occurrenceCount = (payload["occurrences"] as? List<*>)?.size ?: 0
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * 从回收站恢复一条：原 UUID + 全字段新 HLC 写回 task、全部子任务与全部 occurrence，然后删掉回收站条目。
     *
     * 冲突安全：删除后若另一端又有更新的编辑（任务复活）或永久删除（墓碑更新），默认不恢复，返回
     * [TrashRestoreResult.conflict]；调用方确认后才传 [force]=true 覆盖。
     * 原清单已被删除时回退收件箱并在结果里标记 [TrashRestoreResult.listFallback]。
     */
    @Synchronized
    fun restoreTrash(
        entryId: Long,
        force: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): TrashRestoreResult? {
        purgeExpiredTrashLocked(nowMillis)
        var taskId = ""
        var deletedHlc = ""
        var payload: Map<String, Any?>? = null
        conn.prepareStatement("SELECT task_id, deleted_hlc, payload FROM trash WHERE id = ?").use { ps ->
            ps.setLong(1, entryId)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    taskId = rs.getString(1)
                    deletedHlc = rs.getString(2)
                    payload = runCatching { Json.parseObject(rs.getString(3)) }.getOrNull()
                }
            }
        }
        val snap = payload ?: return null
        val taskSnap = snap["task"] as? Map<*, *> ?: return null
        val taskData = mapOfEntityData(taskSnap) ?: return null
        val title = taskData["title"]?.toString() ?: "(无标题)"
        val current = entity(KIND_TASK, taskId)?.takeIf { !it.deleted }
        val tomb = tombstone(KIND_TASK, taskId)
        val conflicted =
            (current != null && Hlc.compare(current.hlc, deletedHlc) > 0) ||
                (tomb != null && Hlc.compare(tomb.hlc, deletedHlc) > 0)
        if (conflicted && !force) {
            return TrashRestoreResult(taskId, title, listFallback = false, conflict = true, listName = taskData["listName"]?.toString())
        }

        val listUuid = taskData["listUuid"]?.toString()
        val listExists = listUuid == null || entity("list", listUuid)?.let { !it.deleted } == true
        val finalData = LinkedHashMap(taskData)
        if (!listExists) {
            finalData["listUuid"] = null
            finalData["listName"] = "收件箱"
        }
        // D1：旧快照可能没有到期时间：恢复时当场按创建时间 +1h 取整点补齐，不再等下次启动。
        if (finalData["dueAt"] == null) {
            finalData["dueAt"] = TaskRepeatRules.defaultDueAt(
                (finalData["createdAt"] as? Number)?.toLong()?.takeIf { it > 0L } ?: nowMillis,
                targetDate = null,
                zone = ZoneId.systemDefault()
            )
        }
        transaction {
            writeSnapshotUpsert(KIND_TASK, taskId, finalData, fieldLevel = true)
            (snap["subtasks"] as? List<*>)?.forEach { raw ->
                val item = raw as? Map<*, *> ?: return@forEach
                val id = item["id"]?.toString() ?: return@forEach
                val data = mapOfEntityData(item) ?: return@forEach
                writeSnapshotUpsert("subtask", id, data, fieldLevel = false)
            }
            (snap["occurrences"] as? List<*>)?.forEach { raw ->
                val item = raw as? Map<*, *> ?: return@forEach
                val id = item["id"]?.toString() ?: return@forEach
                val data = mapOfEntityData(item) ?: return@forEach
                writeSnapshotUpsert(RepeatRule.ENTITY_TYPE, id, data, fieldLevel = false)
            }
            // 同一任务可能有多条历史回收站记录：恢复一次就全部清掉。
            deleteTrashByTaskIdLocked(taskId)
        }
        return TrashRestoreResult(
            taskId = taskId,
            title = title,
            listFallback = !listExists,
            conflict = false,
            listName = finalData["listName"]?.toString() ?: "收件箱"
        )
    }

    @Synchronized
    fun purgeTrash(entryId: Long) {
        conn.prepareStatement("DELETE FROM trash WHERE id = ?").use { ps ->
            ps.setLong(1, entryId)
            ps.executeUpdate()
        }
    }

    @Synchronized
    fun emptyTrash(): Int = conn.createStatement().use { st -> st.executeUpdate("DELETE FROM trash") }

    /** 到期清理（30 天）：由启动/回收站读取时触发；返回清除条数。 */
    @Synchronized
    fun purgeExpiredTrash(nowMillis: Long = System.currentTimeMillis()): Int = purgeExpiredTrashLocked(nowMillis)

    private fun purgeExpiredTrashLocked(nowMillis: Long): Int =
        conn.prepareStatement("DELETE FROM trash WHERE expires_at <= ?").use { ps ->
            ps.setLong(1, nowMillis)
            ps.executeUpdate()
        }

    private fun deleteTrashByTaskIdLocked(taskId: String) {
        conn.prepareStatement("DELETE FROM trash WHERE task_id = ?").use { ps ->
            ps.setString(1, taskId)
            ps.executeUpdate()
        }
    }

    private fun mapOfEntityData(snapshot: Map<*, *>): Map<String, Any?>? {
        val data = snapshot["data"] as? Map<*, *> ?: return null
        return data.entries.associate { it.key.toString() to it.value }
    }

    private fun snapshotJson(entity: Merger.Entity): Map<String, Any?> = linkedMapOf(
        "id" to entity.id,
        "data" to LinkedHashMap(entity.data),
        "fieldHlc" to LinkedHashMap(entity.fieldHlc)
    )

    private fun insertTrashLocked(
        task: Merger.Entity,
        subtasks: List<Merger.Entity>,
        occurrences: List<Merger.Entity>,
        nowMillis: Long,
        deleteHlc: String
    ) {
        val payload = Json.write(
            linkedMapOf(
                "task" to snapshotJson(task),
                "subtasks" to subtasks.map { snapshotJson(it) },
                "occurrences" to occurrences.map { snapshotJson(it) }
            )
        )
        conn.prepareStatement(
            "INSERT INTO trash(task_id, deleted_hlc, deleted_at, expires_at, payload) VALUES (?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, task.id)
            ps.setString(2, deleteHlc)
            ps.setLong(3, nowMillis)
            ps.setLong(4, nowMillis + TRASH_RETENTION_DAYS * 86_400_000L)
            ps.setString(5, payload)
            ps.executeUpdate()
        }
    }

    /** 以新 HLC 整行 upsert 一条快照（fieldLevel 时给全部字段打新戳，保证整体盖回）。 */
    private fun writeSnapshotUpsert(type: String, id: String, dataIn: Map<String, Any?>, fieldLevel: Boolean) {
        val hlc = nextHlc()
        val data = LinkedHashMap(dataIn)
        if (fieldLevel) {
            val stamps = LinkedHashMap<String, String>()
            data.keys.forEach { stamps[it] = hlc }
            stamps["listId"] = hlc
            stamps["listUuid"] = hlc
            data[Merger.FIELD_HLC] = stamps
        } else {
            data.remove(Merger.FIELD_HLC)
        }
        syncEngine.applyLocalOp(
            SyncOp(op = SyncOp.OP_UPSERT, type = type, id = id, hlc = hlc, origin = deviceId(), data = data)
        )
    }


    // ---------------- 番茄（本地） ----------------

    data class PomodoroSession(val taskUuid: String?, val startedAt: Long, val minutes: Int)

    /** 原始会话完整行（备份/恢复/迁移用；不参与跨端同步）。 */
    data class PomodoroSessionRow(
        val id: Long,
        val taskUuid: String?,
        val startedAt: Long,
        val minutes: Int,
        val origin: String,
        val workUid: String?,
        val contributionId: String?
    )

    /** 一轮自然完成的工作轮（引擎 → 单事务结算）。 */
    data class PomodoroCompletion(
        val workUid: String,
        val startedAt: Long,
        val minutes: Int,
        val taskUuid: String?,
        val epochDay: Long,
        val minuteOfDay: Int,
        val tzOffsetMinutes: Int,
        val origin: String
    )

    @Synchronized
    fun addPomodoroSession(
        taskUuid: String?,
        startedAt: Long = System.currentTimeMillis(),
        minutes: Int
    ) {
        conn.prepareStatement(
            "INSERT INTO pomodoro_session(task_uuid, started_at, minutes, origin, work_uid) VALUES (?,?,?,?,?)"
        ).use { ps ->
            if (taskUuid == null) ps.setNull(1, java.sql.Types.VARCHAR) else ps.setString(1, taskUuid)
            ps.setLong(2, startedAt)
            ps.setInt(3, minutes)
            ps.setString(4, PomodoroIds.normalizeOrigin(deviceId()) ?: "")
            ps.setString(5, PomodoroIds.newWorkUid())
            ps.executeUpdate()
        }
    }

    /**
     * 幂等结算一轮工作轮（F04 设计 §3.2）：
     * 同一事务内 `原始会话 INSERT OR IGNORE`（work_uid 唯一）→ 首次插入时兼容 `pomodoroDone+1`
     * → 贡献 upsert → 回写 `contribution_id`。任一步失败整体回滚，引擎保留快照可重试。
     *
     * @return true = 该轮已结算（首次或重复调用均可安全推进状态）。
     */
    @Synchronized
    fun recordPomodoroCompletion(c: PomodoroCompletion): Boolean = transaction {
        val uid = c.workUid.takeIf { PomodoroIds.isValidUid(it) } ?: return@transaction false
        val origin = PomodoroIds.normalizeOrigin(c.origin)
            ?: PomodoroIds.normalizeOrigin(deviceId())
            ?: return@transaction false
        val contributionId = PomodoroIds.contributionId(origin, uid)
        val inserted = conn.prepareStatement(
            "INSERT OR IGNORE INTO pomodoro_session(" +
                "task_uuid, started_at, minutes, origin, work_uid, contribution_id) VALUES (?,?,?,?,?,?)"
        ).use { ps ->
            if (c.taskUuid == null) ps.setNull(1, java.sql.Types.VARCHAR) else ps.setString(1, c.taskUuid)
            ps.setLong(2, c.startedAt)
            ps.setInt(3, c.minutes)
            ps.setString(4, origin)
            ps.setString(5, uid)
            ps.setString(6, contributionId)
            ps.executeUpdate() > 0
        }
        if (inserted && c.taskUuid != null) {
            entity(KIND_TASK, c.taskUuid)?.takeIf { !it.deleted }?.let { incrementPomodoroDone(it) }
        }
        // 已存在墓碑（统计被清空）时尊重删除，不重建；会话缺失贡献（崩溃/恢复）则补齐。
        if (entity(PomodoroContribution.TYPE, contributionId) == null &&
            tombstone(PomodoroContribution.TYPE, contributionId) == null
        ) {
            val contribution = PomodoroContribution(
                uuid = contributionId,
                origin = origin,
                startedAt = c.startedAt,
                epochDay = c.epochDay,
                minuteOfDay = c.minuteOfDay,
                tzOffsetMinutes = c.tzOffsetMinutes,
                minutes = c.minutes,
                taskUuid = c.taskUuid,
                count = 1
            )
            syncEngine.applyLocalOp(
                SyncOp(
                    op = SyncOp.OP_UPSERT,
                    type = PomodoroContribution.TYPE,
                    id = contributionId,
                    hlc = nextHlc(),
                    origin = origin,
                    data = contribution.toData()
                )
            )
        }
        conn.prepareStatement("UPDATE pomodoro_session SET contribution_id = ? WHERE work_uid = ?").use { ps ->
            ps.setString(1, contributionId)
            ps.setString(2, uid)
            ps.executeUpdate()
        }
        true
    }

    @Synchronized
    fun pomodoroSessions(fromMs: Long = 0L, toMs: Long = Long.MAX_VALUE): List<PomodoroSession> =
        conn.prepareStatement(
            "SELECT task_uuid, started_at, minutes FROM pomodoro_session " +
                "WHERE started_at >= ? AND started_at <= ? ORDER BY started_at"
        ).use { ps ->
            ps.setLong(1, fromMs)
            ps.setLong(2, toMs)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(PomodoroSession(rs.getString(1), rs.getLong(2), rs.getInt(3)))
                    }
                }
            }
        }

    @Synchronized
    fun pomodoroSessionRows(): List<PomodoroSessionRow> =
        conn.createStatement().use { st ->
            st.executeQuery(
                "SELECT id, task_uuid, started_at, minutes, origin, work_uid, contribution_id " +
                    "FROM pomodoro_session ORDER BY id"
            ).use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            PomodoroSessionRow(
                                id = rs.getLong(1),
                                taskUuid = rs.getString(2),
                                startedAt = rs.getLong(3),
                                minutes = rs.getInt(4),
                                origin = rs.getString(5) ?: "",
                                workUid = rs.getString(6),
                                contributionId = rs.getString(7)
                            )
                        )
                    }
                }
            }
        }

    /** 统计唯一来源：本地 + 同步来的全部未删除贡献。 */
    @Synchronized
    fun pomodoroContributions(): List<PomodoroContribution> =
        entities(PomodoroContribution.TYPE)
            .filter { !it.deleted }
            .mapNotNull { PomodoroContribution.fromEntity(it) }

    /** 设备号 → 名称（本机 + 已知设备），供统计页设备标签使用。 */
    @Synchronized
    fun deviceLabels(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out[deviceId().lowercase()] = "本机"
        conn.createStatement().use { st ->
            st.executeQuery("SELECT id, name FROM device").use { rs ->
                while (rs.next()) {
                    val id = rs.getString(1)?.lowercase() ?: continue
                    val name = rs.getString(2)?.trim().orEmpty()
                    if (name.isNotEmpty()) out.putIfAbsent(id, name)
                }
            }
        }
        return out
    }

    @Synchronized
    fun pomodoroSessionCount(): Int =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM pomodoro_session").use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }

    /**
     * 旧会话确定性迁移 + 对账（设计 §3.3）：为缺贡献的会话补 `origin/work_uid/贡献行`，
     * 回写 `contribution_id`。已有墓碑的 ID 只回写关联，不重建。幂等。
     */
    @Synchronized
    fun migratePomodoroContributions(): Int {
        if (getMeta(POMO_CONTRIB_MIGRATED) == "1") return 0
        val migrated = reconcilePomodoroContributions()
        setMeta(POMO_CONTRIB_MIGRATED, "1")
        return migrated
    }

    /** 不检查一次性标记的对账（备份恢复后调用）。 */
    @Synchronized
    fun reconcilePomodoroContributions(): Int = transaction {
        val localOrigin = PomodoroIds.normalizeOrigin(deviceId()) ?: return@transaction 0
        val rows = pomodoroSessionRows()
        // occurrenceIndex：只对 legacy 行（没有 workUid）计数；同一设备内前六段完全相同的多行
        // 按本地 id 升序从 1 递增（与 Android PomodoroContributionMigrator 一致）。
        val occurrences = HashMap<String, Int>()
        var created = 0
        rows.forEach { row ->
            val origin = PomodoroIds.normalizeOrigin(row.origin) ?: localOrigin
            val existingUid = row.workUid?.takeIf { PomodoroIds.isValidUid(it) }
            val uid = if (existingUid != null) {
                existingUid
            } else {
                val group = "$origin|${row.startedAt}|${row.minutes}|${row.taskUuid ?: "-"}|-"
                val occurrence = (occurrences[group] ?: 0) + 1
                occurrences[group] = occurrence
                PomodoroIds.legacyUid(origin, row.startedAt, row.minutes, row.taskUuid, null, occurrence)
            }
            val contributionId = PomodoroIds.contributionId(origin, uid)
            if (row.workUid == null || row.origin != origin) {
                conn.prepareStatement(
                    "UPDATE pomodoro_session SET origin = ?, work_uid = ? WHERE id = ?"
                ).use { ps ->
                    ps.setString(1, origin)
                    ps.setString(2, uid)
                    ps.setLong(3, row.id)
                    ps.executeUpdate()
                }
            }
            if (entity(PomodoroContribution.TYPE, contributionId) == null &&
                tombstone(PomodoroContribution.TYPE, contributionId) == null
            ) {
                val zoned = Instant.ofEpochMilli(row.startedAt).atZone(ZoneId.systemDefault())
                val contribution = PomodoroContribution(
                    uuid = contributionId,
                    origin = origin,
                    startedAt = row.startedAt,
                    epochDay = zoned.toLocalDate().toEpochDay(),
                    minuteOfDay = zoned.hour * 60 + zoned.minute,
                    tzOffsetMinutes = zoned.offset.totalSeconds / 60,
                    minutes = row.minutes,
                    taskUuid = row.taskUuid,
                    count = 1
                )
                syncEngine.applyLocalOp(
                    SyncOp(
                        op = SyncOp.OP_UPSERT,
                        type = PomodoroContribution.TYPE,
                        id = contributionId,
                        hlc = nextHlc(),
                        origin = origin,
                        data = contribution.toData()
                    )
                )
                created++
            }
            if (row.contributionId != contributionId) {
                conn.prepareStatement(
                    "UPDATE pomodoro_session SET contribution_id = ? WHERE id = ?"
                ).use { ps ->
                    ps.setString(1, contributionId)
                    ps.setLong(2, row.id)
                    ps.executeUpdate()
                }
            }
        }
        created
    }

    /** 本机原始会话段的 JSONL（bundle 本地段；只随同机备份恢复，不进跨端同步）。 */
    @Synchronized
    fun pomodoroBackupJsonl(): String = pomodoroSessionRows().joinToString("") { row ->
        Json.write(
            linkedMapOf<String, Any?>(
                "id" to row.id,
                "taskUuid" to row.taskUuid,
                "startedAt" to row.startedAt,
                "minutes" to row.minutes.toLong(),
                "origin" to row.origin,
                "workUid" to row.workUid,
                "contributionId" to row.contributionId
            )
        ) + "\n"
    }

    /** 同机备份恢复原始会话段；按 work_uid 幂等。返回实际恢复行数。 */
    @Synchronized
    fun restorePomodoroBackupJsonl(text: String): Int = transaction {
        var restored = 0
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val map = runCatching { Json.parseObject(trimmed) }.getOrNull() ?: return@forEach
            val startedAt = (map["startedAt"] as? Number)?.toLong() ?: return@forEach
            val minutes = (map["minutes"] as? Number)?.toInt() ?: return@forEach
            val inserted = conn.prepareStatement(
                "INSERT OR IGNORE INTO pomodoro_session(" +
                    "id, task_uuid, started_at, minutes, origin, work_uid, contribution_id) VALUES (?,?,?,?,?,?,?)"
            ).use { ps ->
                val id = (map["id"] as? Number)?.toLong()
                if (id == null) ps.setNull(1, java.sql.Types.INTEGER) else ps.setLong(1, id)
                ps.setString(2, map["taskUuid"] as? String)
                ps.setLong(3, startedAt)
                ps.setInt(4, minutes)
                ps.setString(5, map["origin"] as? String ?: "")
                ps.setString(6, map["workUid"] as? String)
                ps.setString(7, map["contributionId"] as? String)
                ps.executeUpdate() > 0
            }
            if (inserted) restored++
        }
        reconcilePomodoroContributions()
        restored
    }



    // ---------------- 我的一天（本地拉取） ----------------

    /** 某一天被手动拉进「我的一天」的任务 uuid 集合。key 用 yyyy-MM-dd。 */
    @Synchronized
    fun promotions(day: String): Set<String> =
        conn.prepareStatement("SELECT task_uuid FROM promotion WHERE day = ?").use { ps ->
            ps.setString(1, day)
            ps.executeQuery().use { rs ->
                buildSet { while (rs.next()) add(rs.getString(1)) }
            }
        }

    /** 切换「拉进/移出某一天」；返回切换后的状态。 */
    @Synchronized
    fun togglePromotion(taskUuid: String, day: String): Boolean {
        val exists = conn.prepareStatement(
            "SELECT 1 FROM promotion WHERE task_uuid = ? AND day = ?"
        ).use { ps ->
            ps.setString(1, taskUuid)
            ps.setString(2, day)
            ps.executeQuery().use { rs -> rs.next() }
        }
        if (exists) {
            conn.prepareStatement("DELETE FROM promotion WHERE task_uuid = ? AND day = ?").use { ps ->
                ps.setString(1, taskUuid)
                ps.setString(2, day)
                ps.executeUpdate()
            }
        } else {
            conn.prepareStatement("INSERT OR REPLACE INTO promotion(task_uuid, day) VALUES (?, ?)").use { ps ->
                ps.setString(1, taskUuid)
                ps.setString(2, day)
                ps.executeUpdate()
            }
            // 重新拉进我的一天 = 用户又想要它了，清掉“别再自动进来”的标记
            undismiss(taskUuid)
        }
        return !exists
    }

    /** 被「移出我的一天」的任务（持久标记，和 Android myday_dismissed 一致）。 */
    @Synchronized
    fun dismissed(): Set<String> =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT task_uuid FROM dismissed").use { rs ->
                buildSet { while (rs.next()) add(rs.getString(1)) }
            }
        }

    /** 移出我的一天：清掉当天的 promotion，并记住以后别再自动回到我的一天。 */
    @Synchronized
    fun dismissFromMyDay(taskUuid: String, day: String, createdAt: Long = System.currentTimeMillis()) {
        conn.prepareStatement("DELETE FROM promotion WHERE task_uuid = ? AND day = ?").use { ps ->
            ps.setString(1, taskUuid)
            ps.setString(2, day)
            ps.executeUpdate()
        }
        conn.prepareStatement("INSERT OR REPLACE INTO dismissed(task_uuid, created_at) VALUES (?, ?)").use { ps ->
            ps.setString(1, taskUuid)
            ps.setLong(2, createdAt)
            ps.executeUpdate()
        }
    }

    /** 清掉移出标记（重新拉进 / 改期到今天以后 / 完成时调用）。 */
    @Synchronized
    fun undismiss(taskUuid: String) {
        conn.prepareStatement("DELETE FROM dismissed WHERE task_uuid = ?").use { ps ->
            ps.setString(1, taskUuid)
            ps.executeUpdate()
        }
    }

    // ---------------- 历史课表归档（本地） ----------------

    data class TimetableArchiveRecord(
        val id: Long,
        val name: String,
        val payload: String,
        val courseCount: Int,
        val createdAt: Long
    )

    @Synchronized
    fun timetableArchives(): List<TimetableArchiveRecord> =
        conn.createStatement().use { st ->
            st.executeQuery(
                "SELECT id, name, payload, course_count, created_at FROM timetable_archive ORDER BY created_at DESC"
            ).use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            TimetableArchiveRecord(
                                id = rs.getLong(1),
                                name = rs.getString(2),
                                payload = rs.getString(3),
                                courseCount = rs.getInt(4),
                                createdAt = rs.getLong(5)
                            )
                        )
                    }
                }
            }
        }

    @Synchronized
    fun addTimetableArchive(name: String, payload: String, courseCount: Int): Long {
        conn.prepareStatement(
            "INSERT INTO timetable_archive(name, payload, course_count, created_at) VALUES (?, ?, ?, ?)"
        ).use { ps ->
            ps.setString(1, name)
            ps.setString(2, payload)
            ps.setInt(3, courseCount)
            ps.setLong(4, System.currentTimeMillis())
            ps.executeUpdate()
        }
        return conn.createStatement().use { st ->
            st.executeQuery("SELECT last_insert_rowid()").use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    @Synchronized
    fun deleteTimetableArchive(id: Long) {
        conn.prepareStatement("DELETE FROM timetable_archive WHERE id = ?").use { ps ->
            ps.setLong(1, id)
            ps.executeUpdate()
        }
    }

    /** 归档 + 清空课程在同一事务里：失败整体回滚，不留半归档/半清空。 */
    @Synchronized
    fun archiveAndClearCourses(name: String, payload: String, courseCount: Int): Pair<Long, Int> =
        transaction {
            val archiveId = addTimetableArchive(name, payload, courseCount)
            val current = courses()
            current.forEach { deleteCourse(it) }
            archiveId to current.size
        }

    /** 历史课表归档的 bundle 本机段（仅同 deviceId 备份恢复；归档绝不同步）。 */
    @Synchronized
    fun timetableArchiveBackupJsonl(): String = timetableArchives().joinToString("") { row ->
        Json.write(
            linkedMapOf<String, Any?>(
                "name" to row.name,
                "payload" to row.payload,
                "courseCount" to row.courseCount.toLong(),
                "createdAt" to row.createdAt
            )
        ) + "\n"
    }

    /** 同机备份恢复归档段；同 payload+createdAt 幂等，不重复插入。 */
    @Synchronized
    fun restoreTimetableArchiveBackupJsonl(text: String): Int = transaction {
        var restored = 0
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val map = runCatching { Json.parseObject(trimmed) }.getOrNull() ?: return@forEach
            val name = map["name"] as? String ?: return@forEach
            val payload = map["payload"] as? String ?: return@forEach
            val courseCount = (map["courseCount"] as? Number)?.toInt() ?: 0
            val createdAt = (map["createdAt"] as? Number)?.toLong() ?: 0L
            val exists = conn.prepareStatement(
                "SELECT 1 FROM timetable_archive WHERE payload = ? AND created_at = ?"
            ).use { ps ->
                ps.setString(1, payload)
                ps.setLong(2, createdAt)
                ps.executeQuery().use { rs -> rs.next() }
            }
            if (exists) return@forEach
            conn.prepareStatement(
                "INSERT INTO timetable_archive(name, payload, course_count, created_at) VALUES (?, ?, ?, ?)"
            ).use { ps ->
                ps.setString(1, name)
                ps.setString(2, payload)
                ps.setInt(3, courseCount)
                ps.setLong(4, createdAt)
                ps.executeUpdate()
            }
            restored++
        }
        restored
    }

    // ---------------- 清单 ----------------

    /**
     * 番茄完成时给关联任务 +1。和其它编辑一样写一条本地 op，
     * 这样安卓详情页的「累计专注 N 个番茄」能看到 PC 的这一轮。
     */
    @Synchronized
    fun incrementPomodoroDone(task: Merger.Entity) {
        val current = entity(task.type, task.id)?.takeIf { !it.deleted } ?: task
        val hlc = nextHlc()
        val done = ((current.data["pomodoroDone"] as? Number)?.toInt() ?: 0) + 1
        val data = LinkedHashMap(current.data)
        val fieldHlc = taskStampsForOp(current)
        data["pomodoroDone"] = done.toLong()
        fieldHlc["pomodoroDone"] = hlc
        data[Merger.FIELD_HLC] = fieldHlc
        val op = SyncOp(
            op = SyncOp.OP_UPSERT,
            type = current.type,
            id = current.id,
            hlc = hlc,
            origin = deviceId(),
            data = data
        )
        syncEngine.applyLocalOp(op)
    }

    /** 清单配色：取第一个没被用过的索引，跳过基础色（收件箱用它）。 */
    @Synchronized
    private fun nextFreeColorIndex(): Int {
        val used = lists().mapNotNull { (it.data["color"] as? Number)?.toInt() }.toSet()
        val base = appearanceBaseColor()
        // 全占满时回退到「第一个不是基础色的索引」（toPC 第四版 P4，与 Android 对齐）
        return (0 until 19).firstOrNull { it !in used && it != base }
            ?: (0 until 19).firstOrNull { it != base }
            ?: 0
    }

    @Synchronized
    fun lists(): List<Merger.Entity> =
        entities("list")
            .filter { !it.deleted }
            .sortedBy { (it.data["sortOrder"] as? Number)?.toInt() ?: 0 }

    @Synchronized
    fun createList(name: String, colorIndex: Int? = null, note: String = ""): String {
        val trimmed = name.trim()
        // 清单名唯一（toPC P4.2）：同名已存在时归并到已有清单，不产生第二条
        lists().firstOrNull { (it.data["name"] as? String) == trimmed }?.let { return it.id }
        val hlc = nextHlc()
        val id = UUID.randomUUID().toString().replace("-", "")
        val data = linkedMapOf<String, Any?>(
            "name" to trimmed,
            "note" to note,
            "color" to (colorIndex ?: nextFreeColorIndex()).toLong(),
            "sortOrder" to lists().size.toLong(),
            "createdAt" to System.currentTimeMillis()
        )
        val op = SyncOp(
            op = SyncOp.OP_UPSERT,
            type = "list",
            id = id,
            hlc = hlc,
            origin = deviceId(),
            data = data
        )
        syncEngine.applyLocalOp(op)
        return id
    }

    /**
     * 锁内修改清单的可编辑字段（MCP `lists_update` 用）。
     *
     * 只改 patch 提供的字段；`name` 会 trim 后保存，且必须非空、不能与另一条未删除清单重名
     * （不自动合并）。有变化时写一条带字段级 `fieldHlc` 的 list upsert op；无变化不写 op。
     *
     * @return [ListPatchStatus.NOT_FOUND]（不存在/已删除）、[ListPatchStatus.NAME_CONFLICT]
     *   或 [ListPatchStatus.UPDATED]；后者带写后实体与真正变化的字段。
     * @throws IllegalArgumentException 字段本身非法（空名、超长、颜色越界）时不写库。
     */
    @Synchronized
    fun updateListFields(id: String, patch: ListFieldPatch): ListPatchResult {
        val before = entity("list", id)?.takeIf { !it.deleted }
            ?: return ListPatchResult(ListPatchStatus.NOT_FOUND, null)
        if (patch.isEmpty) {
            return ListPatchResult(ListPatchStatus.UPDATED, before)
        }
        val finalName = patch.name.takeIf { it.isPresent }?.valueOrThrow()?.trim()
        if (finalName != null) {
            require(finalName.isNotEmpty()) { "name 不能为空" }
            require(finalName.length <= LIST_NAME_MAX) {
                "name 长度不能超过 $LIST_NAME_MAX（实际 ${finalName.length}）"
            }
            val conflict = lists().any {
                it.id != before.id && (it.data["name"] as? String) == finalName
            }
            if (conflict) return ListPatchResult(ListPatchStatus.NAME_CONFLICT, before)
        }
        patch.note.takeIf { it.isPresent }?.valueOrThrow()?.let { note ->
            require(note.length <= LIST_NOTE_MAX) {
                "note 长度不能超过 $LIST_NOTE_MAX（实际 ${note.length}）"
            }
        }
        patch.colorIndex.takeIf { it.isPresent }?.valueOrThrow()?.let { color ->
            require(color in 0..LIST_COLOR_INDEX_MAX) {
                "colorIndex 必须在 0..$LIST_COLOR_INDEX_MAX 之间（实际 $color）"
            }
        }

        val data = LinkedHashMap(before.data)
        val fieldHlc = LinkedHashMap(before.fieldHlc)
        val changed = ArrayList<String>()
        var changeHlc: String? = null
        fun stamp(): String = changeHlc ?: nextHlc().also { changeHlc = it }
        fun <T> applyField(key: String, p: FieldPatch<T>, toStored: (T) -> Any?) {
            if (!p.isPresent) return
            val stored = toStored(p.valueOrThrow())
            if (before.data[key] == stored) return
            data[key] = stored
            fieldHlc[key] = stamp()
            changed += key
        }
        applyField("name", patch.name) { it.trim() }
        applyField("note", patch.note) { it }
        applyField("color", patch.colorIndex) { it.toLong() }
        if (changed.isNotEmpty()) {
            data[Merger.FIELD_HLC] = fieldHlc
            syncEngine.applyLocalOp(
                SyncOp(
                    op = SyncOp.OP_UPSERT,
                    type = "list",
                    id = before.id,
                    hlc = stamp(),
                    origin = deviceId(),
                    data = data
                )
            )
        }
        return ListPatchResult(
            status = ListPatchStatus.UPDATED,
            entity = entity("list", before.id) ?: before,
            changedFields = changed
        )
    }

    /**
     * 锁内删除清单。`allowOnlyEmpty=true`（MCP 删除队列默认）时，只有清单下没有任何
     * 未删除任务（含已完成）才写墓碑；非空返回 [ListDeleteStatus.NOT_EMPTY] 与引用任务数。
     */
    @Synchronized
    fun deleteList(id: String, allowOnlyEmpty: Boolean = true): ListDeleteResult {
        val current = entity("list", id)
        if (current == null) {
            return if (tombstone("list", id) != null) {
                ListDeleteResult(ListDeleteStatus.ALREADY_DELETED)
            } else {
                ListDeleteResult(ListDeleteStatus.NOT_FOUND)
            }
        }
        if (allowOnlyEmpty) {
            val taskCount = tasks().count { task ->
                task.data["listUuid"]?.toString() == current.id ||
                    task.data["listId"]?.toString() == current.id
            }
            if (taskCount > 0) return ListDeleteResult(ListDeleteStatus.NOT_EMPTY, taskCount)
        }
        deleteEntity("list", current.id)
        return ListDeleteResult(ListDeleteStatus.DELETED)
    }

    // ---------------- 课表（course / timetable） ----------------

    @Synchronized
    fun courses(): List<Merger.Entity> =
        entities("course")
            .filter { !it.deleted }
            .sortedBy { (it.data["createdAt"] as? Number)?.toLong() ?: 0L }

    /** 课表渲染/归档用的课程投影（字段缺省与桌面课表页一致）。 */
    @Synchronized
    fun courseLikes(): List<CourseLike> = courses().map { it.toCourseProjection() }

    @Synchronized
    fun createCourse(
        name: String,
        room: String = "",
        teacher: String = "",
        weekday: Int = 1,
        startPeriod: Int = 1,
        endPeriod: Int = startPeriod,
        weeks: String = "",
        colorIndex: Int = 0,
        note: String = ""
    ): String {
        validateCourseInput(name, room, teacher, note, weekday, startPeriod, endPeriod, weeks, colorIndex)
        val id = UUID.randomUUID().toString().replace("-", "")
        writeUpsert(
            "course", id,
            linkedMapOf(
                "name" to name,
                "room" to room,
                "teacher" to teacher,
                "weekday" to weekday.toLong(),
                "startPeriod" to startPeriod.toLong(),
                "endPeriod" to endPeriod.toLong(),
                "weeks" to normalizeCourseWeeks(weeks),
                "color" to colorIndex.toLong(),
                "note" to note,
                "createdAt" to System.currentTimeMillis()
            )
        )
        return id
    }

    @Synchronized
    fun updateCourse(
        course: Merger.Entity,
        name: String,
        room: String,
        teacher: String,
        weekday: Int,
        startPeriod: Int,
        endPeriod: Int,
        weeks: String,
        colorIndex: Int,
        note: String
    ) {
        validateCourseInput(name, room, teacher, note, weekday, startPeriod, endPeriod, weeks, colorIndex)
        val data = LinkedHashMap(course.data)
        data["name"] = name
        data["room"] = room
        data["teacher"] = teacher
        data["weekday"] = weekday.toLong()
        data["startPeriod"] = startPeriod.toLong()
        data["endPeriod"] = endPeriod.toLong()
        data["weeks"] = normalizeCourseWeeks(weeks)
        data["color"] = colorIndex.toLong()
        data["note"] = note
        writeUpsert("course", course.id, data)
    }

    /** UI / MCP / Store 共用同一套课程校验（core.courseValidationError）。 */
    private fun validateCourseInput(
        name: String,
        room: String,
        teacher: String,
        note: String,
        weekday: Int,
        startPeriod: Int,
        endPeriod: Int,
        weeks: String,
        colorIndex: Int
    ) {
        val settings = timetableSettings()
        courseValidationError(
            name = name, room = room, teacher = teacher, note = note,
            weekday = weekday, startPeriod = startPeriod, endPeriod = endPeriod,
            periodCount = settings.periodCount, color = colorIndex,
            weeks = weeks, totalWeeks = settings.totalWeeks
        )?.let { throw IllegalArgumentException(it) }
    }

    /** 新写课程时空 weeks 规范成显式全周；旧数据读取仍把空串当每周。 */
    private fun normalizeCourseWeeks(weeks: String): String {
        if (weeks.isNotBlank()) return weeks
        return encodeWeeks((1..timetableSettings().totalWeeks).toSet())
    }

    @Synchronized
    fun deleteCourse(course: Merger.Entity) {
        deleteEntity("course", course.id)
    }

    /** 课表设置单例（固定 id = main）。 */
    @Synchronized
    fun timetableEntity(): Merger.Entity? =
        entities("timetable").firstOrNull { it.id == "main" && !it.deleted }

    /** 当前课表设置；从未保存过时返回默认设置。 */
    @Synchronized
    fun timetableSettings(): TimetableSettings = timetableEntity().toTimetableSettings()

    @Synchronized
    fun saveTimetable(settings: TimetableSettings) {
        // F06 Q3：课表设置是普通同步实体（timetable/main，整行 LWW），不再只写本地投影。
        if (settings.totalWeeks !in 1..40) {
            // 旧数据可能已合法地保守读成 >40：只要没有改动该值，就允许保存其它字段。
            val existing = (timetableEntity()?.data?.get("totalWeeks") as? Number)?.toInt()
            val unchangedLegacy = existing != null && existing > 40 && settings.totalWeeks == existing
            if (!unchangedLegacy) throw IllegalArgumentException("总周数必须在 1..40 之间")
        }
        if (listOf(settings.morningCount, settings.afternoonCount, settings.eveningCount).any { it !in 0..8 }) {
            throw IllegalArgumentException("节数必须在 0..8 之间")
        }
        val total = settings.morningCount + settings.afternoonCount + settings.eveningCount
        if (total < 1) throw IllegalArgumentException("至少保留 1 节")
        if (total > 24) throw IllegalArgumentException("总节数最多 24")
        val validPeriods = settings.periods.size == total &&
            settings.periods.all { it.startMinute in 0..1440 && it.endMinute in 0..1440 && it.startMinute < it.endMinute }
        val normalized = if (validPeriods) settings else settings.copy(
            periods = TimetableSettings.generatePeriods(
                settings.morningCount, settings.afternoonCount, settings.eveningCount,
                settings.periodMinutes, settings.breakMinutes
            )
        )
        val data = normalized.toWireData()
        // 未知字段（未来版本）整行保留，避免旧端更新时丢掉新字段。
        timetableEntity()?.data?.forEach { (key, value) -> if (!data.containsKey(key)) data[key] = value }
        writeUpsert("timetable", "main", data)
    }

    // ---------------- 外观（appearance/main，仅全局主题色） ----------------

    /** 外观单例行（`appearance/main`）；不存在返回 null。 */
    @Synchronized
    fun appearanceEntity(): Merger.Entity? =
        entities(WindowsSyncStore.TYPE_APPEARANCE)
            .firstOrNull { it.id == WindowsSyncStore.APPEARANCE_ID && !it.deleted }

    /**
     * 当前全局主题色索引：`appearance/main` 行 → 旧 `meta.base_color`（兼容/降级）→ 默认 5。
     *
     * 行值按 0..18 夹取（入站可能越界或数字字符串）；布尔值按缺失处理。
     * 旧 meta 只在 0..18 内采用，否则回默认 5（与迁移一致）。
     */
    @Synchronized
    fun appearanceBaseColor(): Int {
        // 行存在时它是权威：即使字段不可用也只回默认 5，不再回落到旧 meta（避免显示过期副本）。
        appearanceEntity()?.let { row ->
            return baseColorOf(row.data["baseColor"]) ?: ColorPalette.DEFAULT_INDEX
        }
        getMeta("base_color")?.toIntOrNull()
            ?.takeIf { it in ColorPalette.entries.indices }
            ?.let { return it }
        return ColorPalette.DEFAULT_INDEX
    }

    /**
     * 保存全局主题色（必须是 0..18 的整数）。
     *
     * 保留旧行的未知字段与 `settingsVersion`，只把 `baseColor` 写成整数；
     * 走正常本地 upsert op（同步与 bundle 自动携带）。失败会抛异常，调用方不得先更新 UI。
     */
    @Synchronized
    fun saveAppearanceBaseColor(index: Int) {
        require(index in ColorPalette.entries.indices) {
            "主题色索引必须在 0..18 之间（实际 $index）"
        }
        val existing = appearanceEntity()
        val data = LinkedHashMap<String, Any?>(existing?.data ?: emptyMap())
        data["settingsVersion"] = (existing?.data?.get("settingsVersion") as? Number)?.toLong() ?: 1L
        data["baseColor"] = index.toLong()
        writeUpsert(WindowsSyncStore.TYPE_APPEARANCE, WindowsSyncStore.APPEARANCE_ID, data)
    }

    /**
     * 旧 `meta.base_color` → `appearance/main`（幂等，只在没有行且旧键存在时播种）。
     *
     * 物理时间 0、counter 0x8000 的合法 HLC 表示“历史值”：不伪造当前时间，
     * 对端若保存过更新的真实值则自然胜出。`meta.base_color` 保留作只读降级副本。
     */
    @Synchronized
    private fun migrateAppearanceBaseColor() {
        if (appearanceEntity() != null) return
        val raw = getMeta("base_color") ?: return
        val index = raw.toIntOrNull()?.takeIf { it in ColorPalette.entries.indices }
            ?: ColorPalette.DEFAULT_INDEX
        val origin = deviceId()
        syncEngine.applyLocalOp(
            SyncOp(
                op = SyncOp.OP_UPSERT,
                type = WindowsSyncStore.TYPE_APPEARANCE,
                id = WindowsSyncStore.APPEARANCE_ID,
                hlc = Hlc.format(0L, 0x8000, origin.take(4)),
                origin = origin,
                data = linkedMapOf("settingsVersion" to 1L, "baseColor" to index.toLong())
            )
        )
    }

    /** 读端容错：Number/数字字符串 → 夹到 0..18；布尔/其它 → null（按缺失）。 */
    private fun baseColorOf(value: Any?): Int? = when (value) {
        is Boolean -> null
        is Number -> value.toInt().coerceIn(ColorPalette.entries.indices)
        is String -> value.trim().toIntOrNull()?.coerceIn(ColorPalette.entries.indices)
        else -> null
    }

    // ---------------- 备忘（memo / habit / habit_log） ----------------

    @Synchronized
    fun memos(): List<Merger.Entity> =
        entities("memo")
            .filter { !it.deleted }
            .sortedWith(
                compareByDescending<Merger.Entity> { (it.data["updatedAt"] as? Number)?.toLong() ?: 0L }
                    .thenBy { it.id }
            )

    @Synchronized
    fun habits(): List<Merger.Entity> =
        entities("habit")
            .filter { !it.deleted }
            .sortedBy { (it.data["createdAt"] as? Number)?.toLong() ?: 0L }

    @Synchronized
    fun habitLogs(): List<Merger.Entity> = entities("habit_log").filter { !it.deleted }

    @Synchronized
    fun habitLogId(habitUuid: String, epochDay: Long): String = "$habitUuid@$epochDay"

    @Synchronized
    fun isHabitDone(habitUuid: String, epochDay: Long): Boolean =
        habitLogs().any { it.id == habitLogId(habitUuid, epochDay) }

    /** 本地写一条 upsert op（非 task 实体走整行 LWW）。 */
    @Synchronized
    private fun writeUpsert(type: String, id: String, data: Map<String, Any?>) {
        val hlc = nextHlc()
        val op = SyncOp(
            op = SyncOp.OP_UPSERT,
            type = type,
            id = id,
            hlc = hlc,
            origin = deviceId(),
            data = data
        )
        syncEngine.applyLocalOp(op)
    }

    @Synchronized
    fun createMemo(text: String, remindAt: Long? = null, title: String = ""): String {
        require(text.isNotBlank()) { "text 不能为空" }
        val safeTitle = title.trim()
        memoTitleError(safeTitle)?.let { throw IllegalArgumentException(it) }
        val id = UUID.randomUUID().toString().replace("-", "")
        val now = System.currentTimeMillis()
        writeUpsert(
            "memo", id,
            linkedMapOf(
                "text" to text,
                "title" to safeTitle,
                "createdAt" to now,
                "updatedAt" to now,
                "remindAt" to remindAt
            )
        )
        return id
    }

    @Synchronized
    fun updateMemo(memo: Merger.Entity, text: String, remindAt: Long?, title: String? = null) {
        require(text.isNotBlank()) { "text 不能为空" }
        val data = LinkedHashMap(memo.data)
        data["text"] = text
        if (title != null) {
            val safeTitle = title.trim()
            memoTitleError(safeTitle)?.let { throw IllegalArgumentException(it) }
            data["title"] = safeTitle
        }
        data["updatedAt"] = System.currentTimeMillis()
        data["remindAt"] = remindAt
        writeUpsert("memo", memo.id, data)
    }

    /**
     * 锁内 patch 备忘字段（MCP `memos_update` 用）。
     *
     * 只改 patch 提供的字段；[MemoFieldPatch.remindAt] 的 `Present(null)` 清空提醒。
     * `updatedAt` 只在确有变化时更新为 now；无变化不写 op；有变化走 [writeUpsert]（保持
     * 整行 LWW 与 createdAt 不变）。与 [updateMemo] 一样不 pushUndo。`text` 会 trim 后保存。
     *
     * @return 备忘不存在或已删除时返回 null。
     * @throws IllegalArgumentException text 为空/超长、remindAt 为负，此时不写库。
     */
    @Synchronized
    fun updateMemoFields(id: String, patch: MemoFieldPatch): MemoPatchResult? {
        val before = entity("memo", id)?.takeIf { !it.deleted } ?: return null
        if (patch.isEmpty) return MemoPatchResult(before, emptyList(), false)
        if (patch.text.isPresent) {
            val text = patch.text.valueOrThrow().trim()
            require(text.isNotEmpty()) { "text 不能为空" }
            // 不在这里按长度二次拒绝：AI/MCP 单次入参上限由工具层对**原始**入参校验；
            // canonical 序列化（必要转义）可能变长，人工编辑也不设 20k 硬上限（Q3）。
        }
        if (patch.title.isPresent) {
            val title = patch.title.valueOrThrow().trim()
            memoTitleError(title)?.let { throw IllegalArgumentException(it) }
        }
        if (patch.remindAt.isPresent) {
            val remindAt = patch.remindAt.valueOrThrow()
            require(remindAt == null || remindAt >= 0) { "remindAt 必须为非负 epoch 毫秒（实际 $remindAt）" }
        }
        val data = LinkedHashMap(before.data)
        val changedFields = ArrayList<String>()
        fun <T> applyField(key: String, p: FieldPatch<T>, toStored: (T) -> Any?) {
            if (!p.isPresent) return
            val stored = toStored(p.valueOrThrow())
            if (before.data[key] == stored) return
            data[key] = stored
            changedFields += key
        }
        applyField("text", patch.text) { it.trim() }
        applyField("remindAt", patch.remindAt) { it }
        applyField("title", patch.title) { it.trim() }
        if (changedFields.isEmpty()) return MemoPatchResult(before, emptyList(), false)
        data["updatedAt"] = System.currentTimeMillis()
        writeUpsert("memo", id, data)
        return MemoPatchResult(entity("memo", id) ?: before, changedFields, true)
    }

    @Synchronized
    fun createHabit(
        name: String,
        colorIndex: Int = 0,
        remindMinute: Int? = null,
        repeatType: Int = 0,
        weekdays: Int = 0b1111111,
        intervalDays: Int = 2,
        startEpochDay: Long = java.time.LocalDate.now().toEpochDay(),
        note: String = ""
    ): String {
        require(repeatType == HABIT_REPEAT_WEEKLY || repeatType == HABIT_REPEAT_INTERVAL) {
            "repeatType 只支持 0（周几）或 1（每隔 N 天）"
        }
        require(intervalDays in HABIT_INTERVAL_MIN..HABIT_INTERVAL_MAX) {
            "intervalDays 必须在 $HABIT_INTERVAL_MIN–$HABIT_INTERVAL_MAX 之间"
        }
        val safeNote = note.trim()
        require(codePointLength(safeNote) <= HABIT_NOTE_MAX) { "备注不能超过 $HABIT_NOTE_MAX 个字符" }
        require(safeNote.none { it.isISOControl() && it != '\n' && it != '\t' }) { "备注不能包含控制字符" }
        val id = UUID.randomUUID().toString().replace("-", "")
        writeUpsert(
            "habit", id,
            linkedMapOf(
                "name" to name,
                "colorIndex" to colorIndex.toLong(),
                "remindMinute" to remindMinute?.toLong(),
                "repeatType" to repeatType.toLong(),
                "weekdays" to weekdays.toLong(),
                "intervalDays" to intervalDays.toLong(),
                "startEpochDay" to startEpochDay,
                "archived" to 0L,
                "note" to safeNote,
                "createdAt" to System.currentTimeMillis()
            )
        )
        return id
    }

    @Synchronized
    fun updateHabit(
        habit: Merger.Entity,
        name: String,
        colorIndex: Int,
        remindMinute: Int?,
        repeatType: Int,
        weekdays: Int,
        intervalDays: Int,
        archived: Boolean,
        note: String? = null
    ) {
        require(repeatType == HABIT_REPEAT_WEEKLY || repeatType == HABIT_REPEAT_INTERVAL) {
            "repeatType 只支持 0（周几）或 1（每隔 N 天）"
        }
        require(intervalDays in HABIT_INTERVAL_MIN..HABIT_INTERVAL_MAX) {
            "intervalDays 必须在 $HABIT_INTERVAL_MIN–$HABIT_INTERVAL_MAX 之间"
        }
        val data = LinkedHashMap(habit.data)
        data["name"] = name
        data["colorIndex"] = colorIndex.toLong()
        data["remindMinute"] = remindMinute?.toLong()
        data["repeatType"] = repeatType.toLong()
        data["weekdays"] = weekdays.toLong()
        data["intervalDays"] = intervalDays.toLong()
        data["archived"] = if (archived) 1L else 0L
        if (note != null) {
            val safeNote = note.trim()
            require(codePointLength(safeNote) <= HABIT_NOTE_MAX) { "备注不能超过 $HABIT_NOTE_MAX 个字符" }
            require(safeNote.none { it.isISOControl() && it != '\n' && it != '\t' }) { "备注不能包含控制字符" }
            data["note"] = safeNote
        }
        writeUpsert("habit", habit.id, data)
    }

    /**
     * 某天某个习惯打勾/取消；返回打勾后的状态。
     *
     * 兼容旧调用：内部按显式目标状态走 [setHabitDone]，同样受严格校验（非法日期抛
     * IllegalArgumentException，中文消息）；新代码应直接用 [setHabitDone]。
     */
    @Synchronized
    fun toggleHabitLog(habitUuid: String, epochDay: Long, today: LocalDate = LocalDate.now()): Boolean =
        setHabitDone(habitUuid, epochDay, !isHabitDone(habitUuid, epochDay), today)?.done ?: false

    /**
     * 锁内把某天打卡设为期望值（MCP `habits_check_in` 用），不做翻转。
     *
     * 先确认习惯存在且未删除（不存在/已删 → null），再按 [habitCheckInError] 做最终校验
     * （未停用、start<=date<=today、当天应做；非法抛中文 IllegalArgumentException），
     * 最后按 [habitLogId] 查当前状态：已经等于 [done] → changed=false，不写不删；
     * 否则新增（`writeUpsert("habit_log", ...)`）或删除（[deleteEntity]，保留其撤销行为）。
     *
     * 返回的 [HabitCheckInResult.done] 是写后重新读出的最终状态（habit_log 整行 LWW）。
     */
    @Synchronized
    fun setHabitDone(
        habitUuid: String,
        epochDay: Long,
        done: Boolean,
        today: LocalDate = LocalDate.now()
    ): HabitCheckInResult? {
        val habit = entity("habit", habitUuid)?.takeIf { !it.deleted } ?: return null
        val date = LocalDate.ofEpochDay(epochDay)
        habitCheckInError(habit, date, today)?.let { throw IllegalArgumentException(it) }
        val id = habitLogId(habitUuid, epochDay)
        val current = habitLogs().any { it.id == id }
        if (current == done) return HabitCheckInResult(id, epochDay, done, changed = false)
        if (done) {
            writeUpsert("habit_log", id, linkedMapOf("habitUuid" to habitUuid, "epochDay" to epochDay))
            recordCreatedRow("habit_log", id)
        } else {
            deleteEntity("habit_log", id)
        }
        return HabitCheckInResult(id, epochDay, isHabitDone(habitUuid, epochDay), changed = true)
    }

    /**
     * 删除习惯时连打卡记录一起删（和 Android 一致）。
     *
     * 习惯 + 全部日志作为**一个撤销动作**：一次 Ctrl+Z 整体恢复（新 HLC 写回，可同步）。
     */
    @Synchronized
    fun deleteHabit(habitUuid: String) {
        deleteHabits(listOf(habitUuid))
    }

    /** 批量删除习惯（含全部日志）；返回实际删除的习惯数，整批一个撤销点。 */
    @Synchronized
    fun deleteHabits(habitUuids: List<String>): Int {
        if (habitUuids.isEmpty()) return 0
        var deleted = 0
        transaction {
            batchUndo("批量删除习惯") {
                habitUuids.distinct().forEach { habitUuid ->
                    if (entity("habit", habitUuid)?.takeIf { !it.deleted } == null) return@forEach
                    val logs = habitLogs().filter {
                        it.data["habitUuid"]?.toString() == habitUuid || it.id.substringBefore('@') == habitUuid
                    }
                    logs.forEach { deleteEntity("habit_log", it.id) }
                    deleteEntity("habit", habitUuid)
                    deleted++
                }
            }
        }
        return deleted
    }

    /** 批量删除备忘；返回实际删除条数，整批一个撤销点。 */
    @Synchronized
    fun deleteMemos(ids: List<String>): Int {
        if (ids.isEmpty()) return 0
        var deleted = 0
        transaction {
            batchUndo("批量删除备忘") {
                ids.distinct().forEach { id ->
                    if (entity("memo", id)?.takeIf { !it.deleted } == null) return@forEach
                    deleteEntity("memo", id)
                    deleted++
                }
            }
        }
        return deleted
    }

    data class HabitBatchResult(
        val changed: List<String>,
        val skipped: Map<String, String>
    )

    /** 批量设置打卡状态：只对合法项生效，非法项返回中文原因；整批一个事务、一个撤销点。 */
    @Synchronized
    fun setHabitsDone(
        habitUuids: List<String>,
        epochDay: Long,
        done: Boolean,
        today: LocalDate = LocalDate.now()
    ): HabitBatchResult {
        val changed = ArrayList<String>()
        val skipped = LinkedHashMap<String, String>()
        if (habitUuids.isEmpty()) return HabitBatchResult(changed, skipped)
        transaction {
            batchUndo(if (done) "批量完成习惯" else "批量取消习惯") {
                habitUuids.distinct().forEach { habitUuid ->
                    try {
                        val result = setHabitDone(habitUuid, epochDay, done, today)
                        if (result == null) {
                            skipped[habitUuid] = "习惯不存在"
                        } else if (result.changed) {
                            changed += habitUuid
                        }
                    } catch (e: IllegalArgumentException) {
                        skipped[habitUuid] = e.message ?: "不能打卡"
                    }
                }
            }
        }
        return HabitBatchResult(changed, skipped)
    }

    /** 停用/启用习惯（归档保留日志；启用后恢复应做/提醒/统计）。 */
    @Synchronized
    fun setHabitArchived(habitUuid: String, archived: Boolean) {
        val habit = entity("habit", habitUuid)?.takeIf { !it.deleted } ?: return
        val data = LinkedHashMap(habit.data)
        data["archived"] = if (archived) 1L else 0L
        writeUpsert("habit", habitUuid, data)
    }

    // ---------------- 子任务 ----------------

    @Synchronized
    fun subtasksOf(taskUuid: String): List<Merger.Entity> =
        entities("subtask")
            .filter { !it.deleted && it.data["taskUuid"] == taskUuid }
            .sortedBy { (it.data["sortOrder"] as? Number)?.toInt() ?: 0 }

    @Synchronized
    fun addSubtask(taskUuid: String, title: String) {
        val hlc = nextHlc()
        val id = UUID.randomUUID().toString().replace("-", "")
        val data = linkedMapOf<String, Any?>(
            "taskUuid" to taskUuid,
            "title" to title,
            "done" to 0L,
            "sortOrder" to subtasksOf(taskUuid).size.toLong()
        )
        val op = SyncOp(
            op = SyncOp.OP_UPSERT,
            type = "subtask",
            id = id,
            hlc = hlc,
            origin = deviceId(),
            data = data
        )
        syncEngine.applyLocalOp(op)
    }

    @Synchronized
    fun toggleSubtask(subtask: Merger.Entity) {
        val hlc = nextHlc()
        val done = (subtask.data["done"] as? Number)?.toInt() != 1
        val data = LinkedHashMap(subtask.data)
        data["done"] = if (done) 1L else 0L
        val op = SyncOp(
            op = SyncOp.OP_UPSERT,
            type = "subtask",
            id = subtask.id,
            hlc = hlc,
            origin = deviceId(),
            data = data
        )
        syncEngine.applyLocalOp(op)
    }

    // ---------------- 同步：bundle 导入/导出（实现都在 :sync 模块） ----------------

    @Synchronized
    fun importBundle(file: File): ImportResult {
        val r = syncEngine.applyBundle(file)
        // 原始番茄会话只在本机局部段，且只在同一 deviceId 的备份恢复时导入（设计 §7.2）。
        if (r.manifestDeviceId.isNotEmpty() && r.manifestDeviceId == deviceId()) {
            val path = "local/pomodoro_sessions-${deviceId()}.jsonl"
            r.localSections[path]?.let { restorePomodoroBackupJsonl(it) }
            r.localSections["local/timetable_archive-${deviceId()}.jsonl"]
                ?.let { restoreTimetableArchiveBackupJsonl(it) }
        }
        return ImportResult(
            ops = r.ops,
            recorded = r.recorded,
            applied = r.applied,
            skippedDuplicate = r.duplicate,
            checksumVerified = true,
            schemaVersion = r.schemaVersion
        )
    }

    @Synchronized
    fun exportBundle(target: File) {
        val device = deviceId()
        // 导出前确保基线：旧本地行（如从未保存过的 timetable 设置）先进入 op 日志，避免备份缺数据。
        // 失败必须向上抛出，不能静默导出缺数据的备份。
        syncEngine.rebaselineMissing(SyncScopes.ALL)
        syncEngine.exportBundle(
            target,
            localSections = mapOf(
                "local/pomodoro_sessions-$device.jsonl" to pomodoroBackupJsonl(),
                "local/timetable_archive-$device.jsonl" to timetableArchiveBackupJsonl()
            )
        )
    }

    // ---------------- 投影读写（同步表由 WindowsSyncStore 维护） ----------------

    @Synchronized
    fun entity(type: String, id: String): Merger.Entity? = sync.entity(type, id)

    @Synchronized
    fun entities(type: String): List<Merger.Entity> = sync.entities(type)

    @Synchronized
    fun tasks(): List<Merger.Entity> =
        entities(KIND_TASK)
            .filter { !it.deleted }
            .sortedWith(
                compareBy(
                    { (it.data["done"] as? Number)?.toInt() == 1 },
                    { (it.data["dueAt"] as? Number)?.toLong() ?: Long.MAX_VALUE }
                )
            )

    /**
     * 旧数据迁移（D1）：历史 `dueAt=null` 的任务补一个确定的时间。
     *
     * 规则（用户确认）：`floorToHour(createdAt + 1h)`；`createdAt` 缺失/非法时用 [nowMillis]。
     * 写回走正常本地 op（新 HLC），重复任务由 [updateTaskFields] 把最早 PENDING 移到新日期。
     * 迁移后清空撤销栈，避免 Ctrl+Z 回退迁移；幂等（没有无时间任务时返回 0）。
     *
     * @return 实际迁移的任务数。
     */
    @Synchronized
    fun migrateUnscheduledTasks(
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Int {
        val unscheduled = tasks().filter { longOf(it.data["dueAt"]) == null }
        if (unscheduled.isEmpty()) return 0
        var migrated = 0
        unscheduled.forEach { task ->
            val created = longOf(task.data["createdAt"])?.takeIf { it > 0L } ?: nowMillis
            val due = TaskRepeatRules.defaultDueAt(created, targetDate = null, zone = zone)
            val result = runCatching {
                updateTaskFields(
                    task.id,
                    TaskFieldPatch(dueAt = FieldPatch.of(due)),
                    undoLabel = "迁移无时间日程",
                    nowMillis = nowMillis,
                    zone = zone
                )
            }.getOrNull()
            if (result != null) migrated++
        }
        clearUndo()
        return migrated
    }

    @Synchronized
    fun tombstone(type: String, id: String): Merger.Entity? = sync.tombstone(type, id)

    @Synchronized
    fun tombstones(): List<Merger.Entity> = sync.tombstones()

    // ---------------- 统计 / 维护 ----------------

    @Synchronized
    fun counts(): Counts = Counts(
        ops = sync.opCount(),
        entities = sync.entityCount(),
        tombstones = sync.tombstoneCount(),
        pending = sync.pendingCount()
    )

    /** 丢弃投影，按 op 日志重放（只读救援/修复用）。 */
    @Synchronized
    fun rebuild() {
        sync.rebuildProjection()
    }

    @Synchronized
    private fun <T> transaction(block: () -> T): T = sync.transaction(block)

    @Synchronized
    override fun close() {
        conn.close()
    }
}
