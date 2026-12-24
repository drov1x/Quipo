package app.quipo.core

import app.quipo.sync.Hlc
import app.quipo.sync.Json
import app.quipo.sync.Merger as SyncMergerRules
import app.quipo.sync.SyncMerger
import app.quipo.sync.SyncOp
import app.quipo.sync.SyncStore
import app.quipo.sync.engine.SyncBackend
import java.sql.Connection
import java.sql.ResultSet
import java.time.ZoneId

/**
 * Windows 端的同步存储：把同步层私有表（op 日志 / 别名 / pending / 行快照 / 状态）
 * 与业务投影（entity / tombstone）放在同一个 SQLite 连接里。
 *
 * 设计取舍：
 * - 业务投影是文档型的（`entity.data` 存整行 JSON），所以这里没有 Android 的列映射，
 *   只维护「整行快照 + 字段戳」；未知字段天然随 data 保留。
 * - 合并决策全部交给 `:sync` 的 [SyncMerger]，本类只负责落库、引用解析、同名清单别名、
 *   墓碑和待重试 op。
 * - 旧版 `op` 表（PK 含 hash、没有 applied）首次启动时迁移到 `sync_op`；旧表改名留档。
 */
class WindowsSyncStore(
    private val conn: Connection,
    private val deviceIdProvider: () -> String,
    private val deviceNameProvider: () -> String,
    private val deviceNameSetter: (String) -> Unit = {},
    private val legacyHlcProvider: () -> String? = { null },
    private val lockObj: Any
) : SyncBackend {

    companion object {
        const val STATE_CLOCK = "clock.last"
        const val STATE_REBASED = "rebased"
        const val STATE_LAST_SNAPSHOT_DAY = "last_snapshot_day"
        /** 旧版 PC 残留的 `task_occurrence` 原始 op 已回收（applied=0）并待重放的标记；见 [prepareForTaskOccurrenceUpgrade]。 */
        const val STATE_OCCURRENCE_UPGRADE = "task_occurrence_upgrade"
        const val PENDING_KEEP = 200

        /** 重复日程的期次（同步实体）；与 task/list/subtask 同属 tasks 范围；id = `taskUuid@epochDay`。 */
        const val TYPE_TASK_OCCURRENCE = "task_occurrence"

        /** 全局外观单例（当前只有主题色）；归 settings 范围；id 固定 [APPEARANCE_ID]。 */
        const val TYPE_APPEARANCE = "appearance"
        const val APPEARANCE_ID = "main"

        /** `task_occurrence` 在线/落库的唯一 6 个业务字段（无本地 taskId/id/fieldHlc）。 */
        val OCCURRENCE_FIELDS: List<String> = listOf("taskUuid", "epochDay", "scheduledAt", "status", "doneAt", "skippedAt")

        val KNOWN_TYPES = setOf(
            "task", "list", "course", "timetable", "habit", "memo", "subtask", "habit_log",
            TYPE_TASK_OCCURRENCE, "pomodoro_contribution", TYPE_APPEARANCE
        )
        val SYNC_TYPES = KNOWN_TYPES
    }

    private data class Row(
        val type: String,
        val id: String,
        val hlc: String,
        val origin: String,
        val data: Map<String, Any?>,
        val fieldHlc: Map<String, String>
    )

    override val deviceId: String get() = deviceIdProvider()
    override val deviceName: String get() = deviceNameProvider()
    override val lock: Any get() = lockObj

    /** 所有公开的存储/HLC 入口都在共享锁下执行（与 Store 的 @Synchronized 同一把锁，可重入）。 */
    private inline fun <T> guard(block: () -> T): T = synchronized(lockObj) { block() }

    override fun setDeviceName(name: String) = guard { deviceNameSetter(name) }

    private var txDepth = 0
    private var clock: Hlc.Clock

    init {
        createSyncSchema()
        migrateLegacyOps()
        clock = Hlc.Clock(deviceId, seedClock())
    }

    // ---------------- 建表与迁移 ----------------

    private fun createSyncSchema() {
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS sync_op(
                  origin TEXT NOT NULL, hlc TEXT NOT NULL,
                  type TEXT NOT NULL DEFAULT '', id TEXT NOT NULL DEFAULT '',
                  json TEXT NOT NULL, received_at INTEGER NOT NULL,
                  applied INTEGER NOT NULL DEFAULT 0,
                  PRIMARY KEY(origin, hlc)
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS sync_alias(
                  type TEXT NOT NULL, uuid TEXT NOT NULL, target TEXT NOT NULL,
                  PRIMARY KEY(type, uuid)
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS sync_pending(
                  seq INTEGER PRIMARY KEY AUTOINCREMENT,
                  json TEXT NOT NULL, reason TEXT NOT NULL, created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS sync_row_state(
                  type TEXT NOT NULL, id TEXT NOT NULL,
                  data TEXT NOT NULL, field_hlc TEXT NOT NULL DEFAULT '{}',
                  PRIMARY KEY(type, id)
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS sync_state(
                  k TEXT PRIMARY KEY, v TEXT NOT NULL
                )
                """.trimIndent()
            )
        }
    }

    private fun migrateLegacyOps() {
        if (!tableExists("op")) return
        val rows = ArrayList<Triple<String, String, Pair<String, Long>>>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT origin, hlc, json, received_at FROM op ORDER BY origin, hlc").use { rs ->
                while (rs.next()) {
                    rows += Triple(rs.getString(1), rs.getString(2), rs.getString(3) to rs.getLong(4))
                }
            }
        }
        transaction {
            rows.forEach { (origin, hlc, rest) ->
                val raw = rest.first
                val op = runCatching { SyncOp.fromJson(raw) }.getOrNull()
                conn.prepareStatement(
                    "INSERT OR IGNORE INTO sync_op(origin, hlc, type, id, json, received_at, applied) VALUES (?,?,?,?,?,?,1)"
                ).use { ps ->
                    ps.setString(1, origin)
                    ps.setString(2, hlc)
                    ps.setString(3, op?.type ?: "")
                    ps.setString(4, op?.id ?: "")
                    ps.setString(5, raw)
                    ps.setLong(6, rest.second)
                    ps.executeUpdate()
                }
            }
            // 旧表改名留档，避免再次迁移；不删除用户数据
            conn.createStatement().use { st ->
                if (!tableExists("op_legacy_v1")) st.execute("ALTER TABLE op RENAME TO op_legacy_v1")
            }
        }
    }

    private fun tableExists(name: String): Boolean =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").use { ps ->
            ps.setString(1, name)
            ps.executeQuery().use { rs -> rs.next() }
        }

    private fun seedClock(): String? {
        val candidates = ArrayList<String>()
        fun consider(raw: String?) {
            if (raw.isNullOrBlank()) return
            val n = Hlc.normalize(raw) ?: return
            if (candidates.none { Hlc.compare(it, n) == 0 }) candidates += n
        }
        consider(legacyHlcProvider())
        consider(getState(STATE_CLOCK))
        runCatching {
            conn.createStatement().use { st ->
                listOf("entity", "tombstone", "sync_op").forEach { table ->
                    st.executeQuery("SELECT hlc FROM $table").use { rs ->
                        while (rs.next()) consider(rs.getString(1))
                    }
                }
            }
        }
        return candidates.maxWithOrNull { a, b -> Hlc.compare(a, b) }
    }

    // ---------------- HLC ----------------

    override fun nextHlc(): String = guard {
        val hlc = clock.next()
        setState(STATE_CLOCK, hlc)
        hlc
    }

    override fun receiveHlc(hlc: String) {
        if (!Hlc.isValid(hlc)) return
        guard {
            clock.receive(hlc)
            setState(STATE_CLOCK, clock.last)
        }
    }

    override fun <T> transaction(block: () -> T): T = guard {
        if (txDepth > 0) {
            txDepth++
            return try {
                block()
            } finally {
                txDepth--
            }
        }
        val previous = conn.autoCommit
        conn.autoCommit = false
        txDepth = 1
        return try {
            val result = block()
            conn.commit()
            result
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            txDepth = 0
            conn.autoCommit = previous
        }
    }

    // ---------------- 状态 KV ----------------

    override fun getState(key: String): String? = guard {
        conn.prepareStatement("SELECT v FROM sync_state WHERE k = ?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    override fun setState(key: String, value: String?): Unit = guard {
        if (value == null) {
            conn.prepareStatement("DELETE FROM sync_state WHERE k = ?").use { ps ->
                ps.setString(1, key)
                ps.executeUpdate()
            }
            return@guard
        }
        conn.prepareStatement("INSERT OR REPLACE INTO sync_state(k, v) VALUES (?, ?)").use { ps ->
            ps.setString(1, key)
            ps.setString(2, value)
            ps.executeUpdate()
        }
    }

    // ---------------- SyncStore：合并决策落库 ----------------

    override fun rowHlc(type: String, id: String): String? = guard {
        loadRow(type, canonical(type, id))?.hlc
    }

    override fun readRow(type: String, id: String): Map<String, Any?>? = guard {
        val row = loadRow(type, canonical(type, id)) ?: return null
        val out = LinkedHashMap<String, Any?>(row.data)
        if (type in SyncMergerRules.FIELD_LEVEL_TYPES) out[SyncMergerRules.FIELD_HLC] = row.fieldHlc
        out
    }

    override fun saveRow(
        type: String,
        id: String,
        data: Map<String, Any?>,
        hlc: String,
        origin: String
    ): Boolean = guard {
        if (!isKnownType(type)) return false
        return when (type) {
            "list" -> saveListRow(id, data, hlc, origin)
            else -> {
                val resolved = resolveReferences(type, data, id) ?: return false
                val (clean, stamps) = normalizeRowData(type, resolved)
                val rowId = canonical(type, id)
                val full = fillDefaults(type, clean)
                writeRow(Row(type, rowId, hlc, origin, full, stamps))
                true
            }
        }
    }

    /**
     * 入站合并前的业务拒绝裁决（同步层 [SyncMerger] 在落库/记待重试前调用；只对 upsert 调用）。
     *
     * 目前唯一规则（ToA §2.3 父墓碑护栏）：`task_occurrence` 的父任务 `taskUuid` 已有 task 墓碑 →
     * 该期次属于已删除的整系列，判为**已处理/废弃**：不落 entity、不入 `sync_pending`、不挂重试；
     * [SyncMerger] 会原样留 op 日志并标 applied，返回 false（数据未变）。
     *
     * 父任务只是还没到达（无墓碑）不在这里拒绝：交给 [resolveReferences]/[saveRow] 入 pending、
     * 保持未 applied，等父任务到达后由 `retryUnapplied()` 重放。
     */
    override fun isRejectedIncoming(op: SyncOp): Boolean = guard {
        if (op.type != TYPE_TASK_OCCURRENCE) return@guard false
        val taskUuid = occurrenceTaskUuidOf(op.data, op.id) ?: return@guard false
        hasTaskTombstone(taskUuid)
    }

    /** 父 task 是否已有墓碑（含被别名/空串兜底的 taskUuid 对应行）；taskUuid 为空返回 false。 */
    private fun hasTaskTombstone(taskUuid: String): Boolean {
        if (taskUuid.isBlank()) return false
        return tombstoneHlc("task", taskUuid) != null
    }

    private fun occurrenceTaskUuidOf(data: Map<String, Any?>, fallbackId: String = ""): String? =
        (data["taskUuid"] as? String)?.takeIf { it.isNotBlank() }
            ?: fallbackId.substringBefore('@', "").takeIf { it.isNotBlank() }

    override fun deleteRow(type: String, id: String): Boolean = guard {
        if (!isKnownType(type)) return false
        val keyId = canonical(type, id)
        var deleted = false
        when (type) {
            "task" -> {
                deleted = deleteRowSql("task", keyId)
                // 级联删子任务（Android 由 FK CASCADE 完成；PC 显式做）
                subtaskIdsOf(keyId).forEach { subId -> deleteRowSql("subtask", subId) }
                // 级联删该任务的全部重复期次（接收端应用 task delete / 直接 deleteRow 都会收敛；
                // 不写 occurrence 墓碑——发送端逐条 delete op + 父墓碑护栏负责，见 ToA §2.3）
                occurrenceIdsOf(keyId).forEach { occId ->
                    deleteRowSql(TYPE_TASK_OCCURRENCE, occId)
                    clearRowExtras(TYPE_TASK_OCCURRENCE, occId)
                    clearRowState(TYPE_TASK_OCCURRENCE, occId)
                }
                conn.prepareStatement("DELETE FROM promotion WHERE task_uuid = ?").use { ps ->
                    ps.setString(1, keyId)
                    ps.executeUpdate()
                }
                conn.prepareStatement("DELETE FROM dismissed WHERE task_uuid = ?").use { ps ->
                    ps.setString(1, keyId)
                    ps.executeUpdate()
                }
            }
            "list" -> {
                val victimIds = (listOf(keyId) + aliasesTargeting(keyId)).distinct()
                // 清单删除：把挂在上面的任务摘到「收件箱」，不留孤儿 listUuid
                tasksWithList(victimIds).forEach { row ->
                    val data = LinkedHashMap(row.data)
                    data["listUuid"] = null
                    data["listName"] = "收件箱"
                    updateTaskDataDirect(row.id, data, row.hlc, row.origin, row.fieldHlc)
                }
                deleted = deleteRowSql("list", keyId)
            }
            "habit" -> {
                deleted = deleteRowSql("habit", keyId)
                habitLogIdsOf(keyId).forEach { logId -> deleteRowSql("habit_log", logId) }
            }
            else -> deleted = deleteRowSql(type, keyId)
        }
        clearRowState(type, keyId)
        deleted
    }

    override fun tombstoneHlc(type: String, id: String): String? = guard {
        val ids = if (type == "list") (listOf(id, canonical("list", id))).distinct() else listOf(id)
        var newest: String? = null
        ids.forEach { key ->
            conn.prepareStatement("SELECT hlc FROM tombstone WHERE type = ? AND id = ?").use { ps ->
                ps.setString(1, type)
                ps.setString(2, key)
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        val h = rs.getString(1)
                        newest = if (newest == null) h else Hlc.max(newest, h)
                    }
                }
            }
        }
        newest
    }

    override fun putTombstone(op: SyncOp): Unit = guard {
        val id = if (op.type == "list") canonical("list", op.id) else op.id
        conn.prepareStatement(
            "INSERT OR REPLACE INTO tombstone(type, id, hlc, origin, deleted_at, payload) VALUES (?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, op.type)
            ps.setString(2, id)
            ps.setString(3, op.hlc)
            ps.setString(4, op.origin)
            ps.setLong(5, System.currentTimeMillis())
            ps.setString(6, Json.write(op.data))
            ps.executeUpdate()
        }
    }

    override fun clearTombstone(type: String, id: String) = guard {
        val ids = if (type == "list") (listOf(id, canonical("list", id))).distinct() else listOf(id)
        ids.forEach { key ->
            conn.prepareStatement("DELETE FROM tombstone WHERE type = ? AND id = ?").use { ps ->
                ps.setString(1, type)
                ps.setString(2, key)
                ps.executeUpdate()
            }
        }
    }

    override fun knowsOp(op: SyncOp): Boolean = guard {
        conn.prepareStatement("SELECT 1 FROM sync_op WHERE origin = ? AND hlc = ?").use { ps ->
            ps.setString(1, op.origin)
            ps.setString(2, op.hlc)
            ps.executeQuery().use { rs -> rs.next() }
        }
    }

    override fun rememberOp(op: SyncOp, applied: Boolean): Unit = guard {
        rememberRawOp(op, op.toJson(), applied)
    }

    override fun rememberRawOp(op: SyncOp, raw: String, applied: Boolean): Boolean = guard {
        // occurrence 只允许 6 个跨端业务字段：旧 Android 日志里的 taskId/fieldHlc/未知字段在入库时就剔除，
        // 保证日志本身、转发、导出和重放都是干净 wire（协议字段 v/op/type/id/hlc/origin 不动）。
        val storedRaw = if (op.type == TYPE_TASK_OCCURRENCE) occurrenceWireRaw(raw) else raw
        conn.prepareStatement(
            "INSERT OR IGNORE INTO sync_op(origin, hlc, type, id, json, received_at, applied) VALUES (?,?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, op.origin)
            ps.setString(2, op.hlc)
            ps.setString(3, op.type)
            ps.setString(4, op.id)
            ps.setString(5, storedRaw)
            ps.setLong(6, System.currentTimeMillis())
            ps.setInt(7, if (applied) 1 else 0)
            return ps.executeUpdate() > 0
        }
    }

    override fun wasApplied(op: SyncOp): Boolean = guard {
        conn.prepareStatement("SELECT applied FROM sync_op WHERE origin = ? AND hlc = ?").use { ps ->
            ps.setString(1, op.origin)
            ps.setString(2, op.hlc)
            ps.executeQuery().use { rs -> rs.next() && rs.getInt(1) == 1 }
        }
    }

    override fun markOpApplied(op: SyncOp): Unit = guard {
        conn.prepareStatement("UPDATE sync_op SET applied = 1 WHERE origin = ? AND hlc = ?").use { ps ->
            ps.setString(1, op.origin)
            ps.setString(2, op.hlc)
            ps.executeUpdate()
        }
    }

    /**
     * 终态废弃的 op（父墓碑护栏）：从日志里删除，不再转发/重试/进快照。
     * 重复收到同一条 op 时会再次走拒绝分支，幂等。
     */
    override fun discardOp(op: SyncOp): Unit = guard {
        conn.prepareStatement("DELETE FROM sync_op WHERE origin = ? AND hlc = ?").use { ps ->
            ps.setString(1, op.origin)
            ps.setString(2, op.hlc)
            ps.executeUpdate()
        }
    }

    override fun unappliedOps(limit: Int): List<SyncOp> = guard { queryUnapplied(limit, null, null) }

    override fun unappliedOpsAfter(afterHlc: String?, afterOrigin: String?, limit: Int): List<SyncOp> = guard {
        queryUnapplied(limit, afterHlc, afterOrigin)
    }

    private fun queryUnapplied(limit: Int, afterHlc: String?, afterOrigin: String?): List<SyncOp> {
        val sql = buildString {
            append("SELECT json FROM sync_op WHERE applied BETWEEN ? AND 0 ")
            if (afterHlc != null && afterOrigin != null) {
                append("AND (hlc > ? OR (hlc = ? AND origin > ?)) ")
            }
            append("ORDER BY hlc ASC, origin ASC LIMIT ?")
        }
        return conn.prepareStatement(sql).use { ps ->
            var i = 1
            ps.setInt(i++, SyncStore.RETRYABLE_APPLIED_MIN)
            if (afterHlc != null && afterOrigin != null) {
                ps.setString(i++, afterHlc)
                ps.setString(i++, afterHlc)
                ps.setString(i++, afterOrigin)
            }
            ps.setInt(i, limit)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        runCatching { SyncOp.fromJson(rs.getString(1)) }.getOrNull()?.let { add(it) }
                    }
                }
            }
        }
    }

    override fun noteOpFailure(op: SyncOp): Unit = guard {
        conn.prepareStatement(
            "UPDATE sync_op SET applied = CASE WHEN applied <= 0 THEN applied - 1 ELSE -1 END WHERE origin = ? AND hlc = ?"
        ).use { ps ->
            ps.setString(1, op.origin)
            ps.setString(2, op.hlc)
            ps.executeUpdate()
        }
    }

    override fun isQuarantined(op: SyncOp): Boolean = guard {
        conn.prepareStatement("SELECT applied FROM sync_op WHERE origin = ? AND hlc = ?").use { ps ->
            ps.setString(1, op.origin)
            ps.setString(2, op.hlc)
            ps.executeQuery().use { rs -> rs.next() && rs.getInt(1) <= -SyncStore.MAX_OP_ATTEMPTS }
        }
    }

    override fun isKnownType(type: String): Boolean = guard { type in KNOWN_TYPES }

    override fun clearRowExtras(type: String, id: String) = guard {
        // 文档型存储把未知字段直接放在 data 里，不需要旁路表
    }

    // ---------------- SyncBackend：日志 / 状态 / 维护 ----------------

    override fun rawOps(): List<SyncBackend.RawOp> = guard {
        val list = ArrayList<SyncBackend.RawOp>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT origin, hlc, type, json, applied FROM sync_op ORDER BY origin ASC, hlc ASC").use { rs ->
                while (rs.next()) {
                    val type = rs.getString(3)
                    val raw = rs.getString(4)
                    list += SyncBackend.RawOp(
                        origin = rs.getString(1),
                        hlc = rs.getString(2),
                        type = type,
                        // 兜底：历史行可能是旧版本原样存下的脏 occurrence op，导出/转发前再白名单一次。
                        raw = if (type == TYPE_TASK_OCCURRENCE) occurrenceWireRaw(raw) else raw,
                        applied = rs.getInt(5)
                    )
                }
            }
        }
        list
    }

    /** occurrence 的 6 字段白名单（delete 的 data 同规则：可空，但绝不带本地字段）。 */
    private fun occurrenceWireData(data: Map<String, Any?>): Map<String, Any?> {
        val clean = LinkedHashMap<String, Any?>()
        OCCURRENCE_FIELDS.forEach { key -> if (data.containsKey(key)) clean[key] = data[key] }
        return clean
    }

    /**
     * occurrence op 原文规范化（入库/出站共用）：只保留 6 个跨端业务字段。
     * 解析失败或不是 occurrence 时原样返回（不丢数据、不崩）。
     */
    private fun occurrenceWireRaw(raw: String): String {
        val op = runCatching { SyncOp.fromJson(raw) }.getOrNull() ?: return raw
        if (op.type != TYPE_TASK_OCCURRENCE) return raw
        val clean = occurrenceWireData(op.data)
        if (clean == op.data) return raw
        return op.copy(data = clean).toJson()
    }

    /**
     * 旧版升级迁移（ToA §2.6）：旧 PC 不认识 `task_occurrence`，收到后原样记进日志、标 `applied=1`，
     * 但从不落 entity 行。新 PC 首次启动必须把这些「已应用但无行」的 op 重置为待重放，
     * 否则日快照会把它们当作已应用历史压掉，历史 occurrence 永久丢失。
     *
     * 只回收同时满足以下条件的 op（其余一律不动）：
     * - type 列与 JSON 都是 `task_occurrence`、是 upsert、JSON 可解析、协议合法（版本/操作类型/HLC）；
     * - 没有 entity 行、没有 occurrence 墓碑（已有行的真已应用 op 不重放）；
     * - 父 task 没有墓碑（父已删除的迟到 op 由入站护栏终态废弃，无需重放）。
     *
     * 幂等：首次扫描后写 [STATE_OCCURRENCE_UPGRADE]，重复调用直接返回 0。返回本次回收条数。
     * 调用方应在首次日快照/同步之前调用，随后用 `retryUnapplied()` 重放（见 [SyncBackend] 文档）。
     */
    override fun prepareForTaskOccurrenceUpgrade(): Int = guard {
        if (getState(STATE_OCCURRENCE_UPGRADE) == "1") return@guard 0
        transaction {
            val candidates = ArrayList<Triple<String, String, String>>()
            conn.prepareStatement(
                "SELECT origin, hlc, json FROM sync_op WHERE type = ? AND applied = 1"
            ).use { ps ->
                ps.setString(1, TYPE_TASK_OCCURRENCE)
                ps.executeQuery().use { rs ->
                    while (rs.next()) candidates += Triple(rs.getString(1), rs.getString(2), rs.getString(3))
                }
            }
            var reset = 0
            candidates.forEach { (origin, hlc, raw) ->
                val op = runCatching { SyncOp.fromJson(raw) }.getOrNull() ?: return@forEach
                if (op.type != TYPE_TASK_OCCURRENCE || op.isDelete) return@forEach
                if (!op.isSupportedVersion || !op.isKnownKind || !op.hasValidHlc) return@forEach
                if (loadRow(TYPE_TASK_OCCURRENCE, op.id) != null) return@forEach
                if (tombstoneHlc(TYPE_TASK_OCCURRENCE, op.id) != null) return@forEach
                val parent = occurrenceTaskUuidOf(op.data, op.id)
                if (parent != null && hasTaskTombstone(parent)) {
                    // 父任务已删除：该 op 永远不会应用，也不应再转发（ToA §2.3）→ 丢弃日志行。
                    conn.prepareStatement("DELETE FROM sync_op WHERE origin = ? AND hlc = ?").use { ps ->
                        ps.setString(1, origin)
                        ps.setString(2, hlc)
                        ps.executeUpdate()
                    }
                    return@forEach
                }
                conn.prepareStatement("UPDATE sync_op SET applied = 0 WHERE origin = ? AND hlc = ?").use { ps ->
                    ps.setString(1, origin)
                    ps.setString(2, hlc)
                    if (ps.executeUpdate() > 0) reset++
                }
            }
            setState(STATE_OCCURRENCE_UPGRADE, "1")
            reset
        }
    }

    // ---------------- 日快照：把历史 op 压实成当前行 + 墓碑 ----------------

    private data class RawOpRow(
        val origin: String,
        val hlc: String,
        val type: String,
        val id: String,
        val json: String,
        val receivedAt: Long,
        val applied: Int
    )

    /**
     * 与 Android `SyncEngine.snapshotIfNeeded` 同规则：
     * - 每行当前状态一条 upsert（task 保留 `fieldHlc`，外层用新 HLC；非字段实体保留行 `hlc/origin`）；
     * - 每墓碑一条 delete（保留原 `hlc/origin`）；
     * - 未应用/失败隔离/未知类型/未知版本/未知操作类型的 op 原样保留（不能丢，仍可重试/转发）；
     * - 每天首次检查：有压缩收益（built + preserved < before）就重写；
     * - `force` 且当天已检查过：只有历史 ≥ 2 倍当前状态（行+墓碑）时才重写（强阈值），
     *   用于收到远端包/发送全量包前先压实，避免 PC 旧历史回包把对端快照灌回去；不会每天反复生成新 key。
     *
     * 行/墓碑状态来自 `entity`/`tombstone` 投影；`sync_op` 是历史日志，二者的不一致由本方法在事务内兜底。
     */
    override fun snapshotOpLogIfNeeded(todayEpochDay: Long, force: Boolean): SyncBackend.SnapshotResult? = guard {
        val dayKey = todayEpochDay.toString()
        val dailyDue = getState(STATE_LAST_SNAPSHOT_DAY) != dayKey
        if (!dailyDue && !force) return@guard null
        if (getState(STATE_REBASED) != "1") {
            return@guard SyncBackend.SnapshotResult(opCount(), opCount(), "首次基线未建立")
        }
        // 当天已检查过：先用廉价计数判断是否值得进入强阈值压缩，避免每次同步都全量读日志
        if (!dailyDue) {
            val beforeCount = count("sync_op")
            val stateCount = syncedEntityCount() + count("tombstone")
            if (beforeCount < 2 * stateCount) return@guard null
        }
        return@guard transaction {
            val beforeRows = loadAllOpRows()
            val before = beforeRows.size
            if (before == 0) {
                if (dailyDue) setState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                return@transaction SyncBackend.SnapshotResult(0, 0)
            }
            val preserved = beforeRows.filter { shouldPreserveOpRow(it) }
            val built = buildSnapshotOps()
            if (built == null) {
                if (dailyDue) setState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                return@transaction SyncBackend.SnapshotResult(before, before, "快照数据异常，跳过")
            }
            val preservedKeys = preserved.map { it.origin + "|" + it.hlc }.toSet()
            if (built.any { (it.origin + "|" + it.hlc) in preservedKeys }) {
                if (dailyDue) setState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                return@transaction SyncBackend.SnapshotResult(before, before, "快照与未应用/未知 op 身份冲突，跳过")
            }
            if (built.size + preserved.size >= before) {
                if (dailyDue) setState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                return@transaction SyncBackend.SnapshotResult(before, before, "无压缩收益")
            }
            if (!dailyDue && before < 2 * (built.size + preserved.size)) {
                // 当天已检查过，只有明显膨胀（≥2 倍）才中途重写；不消耗「今天已检查」标记
                return@transaction SyncBackend.SnapshotResult(before, before, "历史未到 2 倍，暂不压缩")
            }
            conn.createStatement().use { it.executeUpdate("DELETE FROM sync_op") }
            val now = System.currentTimeMillis()
            built.forEach { op ->
                insertOpRow(op.origin, op.hlc, op.type, op.id, op.toJson(), now, applied = 1)
            }
            preserved.forEach { row ->
                insertOpRow(row.origin, row.hlc, row.type, row.id, row.json, row.receivedAt, row.applied)
            }
            setState(STATE_LAST_SNAPSHOT_DAY, dayKey)
            SyncBackend.SnapshotResult(before, built.size + preserved.size)
        }
    }

    private fun syncedEntityCount(): Int = guard {
        val types = SYNC_TYPES.toList()
        val placeholders = types.joinToString(",") { "?" }
        conn.prepareStatement("SELECT COUNT(*) FROM entity WHERE type IN ($placeholders)").use { ps ->
            types.forEachIndexed { i, t -> ps.setString(i + 1, t) }
            ps.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
        }
    }

    private fun loadAllOpRows(): List<RawOpRow> {
        val out = ArrayList<RawOpRow>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT origin, hlc, type, id, json, received_at, applied FROM sync_op").use { rs ->
                while (rs.next()) {
                    out += RawOpRow(
                        origin = rs.getString(1),
                        hlc = rs.getString(2),
                        type = rs.getString(3),
                        id = rs.getString(4),
                        json = rs.getString(5),
                        receivedAt = rs.getLong(6),
                        applied = rs.getInt(7)
                    )
                }
            }
        }
        return out
    }

    private fun shouldPreserveOpRow(row: RawOpRow): Boolean {
        if (row.applied != 1) return true
        val op = runCatching { SyncOp.fromJson(row.json) }.getOrNull() ?: return true
        if (!op.isSupportedVersion || !op.isKnownKind || !op.hasValidHlc) return true
        if (!isKnownType(op.type)) return true
        // 升级迁移之前：旧版保留的 occurrence op 可能 applied=1 却从未落行。此时压缩会吞掉历史，
        // 先原样保留；迁移（prepareForTaskOccurrenceUpgrade）重置 applied=0 后仍会保留并重放。
        if (op.type == TYPE_TASK_OCCURRENCE && !op.isDelete) {
            val hasRow = loadRow(TYPE_TASK_OCCURRENCE, op.id) != null
            val hasTombstone = tombstoneHlc(TYPE_TASK_OCCURRENCE, op.id) != null
            val parent = occurrenceTaskUuidOf(op.data, op.id)
            val parentDeleted = parent != null && hasTaskTombstone(parent)
            if (!hasRow && !hasTombstone && !parentDeleted) return true
        }
        return false
    }

    private fun insertOpRow(
        origin: String,
        hlc: String,
        type: String,
        id: String,
        json: String,
        receivedAt: Long,
        applied: Int
    ) {
        conn.prepareStatement(
            "INSERT OR REPLACE INTO sync_op(origin, hlc, type, id, json, received_at, applied) VALUES (?,?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, origin)
            ps.setString(2, hlc)
            ps.setString(3, type)
            ps.setString(4, id)
            ps.setString(5, json)
            ps.setLong(6, receivedAt)
            ps.setInt(7, applied)
            ps.executeUpdate()
        }
    }

    /**
     * 生成快照 op 列表；返回 null 表示数据异常（畸形 HLC、键冲突、空 id），调用方不压缩。
     * 行数据已按 PC 文档格式存（task 带 listUuid），这里只补 `fieldHlc` 与缺失字段的保守回退戳。
     */
    private fun buildSnapshotOps(): List<SyncOp>? {
        val byIdentity = LinkedHashMap<String, SyncOp>()
        fun add(op: SyncOp): Boolean {
            val identity = op.origin + "|" + op.hlc
            if (byIdentity.containsKey(identity)) return false
            byIdentity[identity] = op
            return true
        }

        val rows = ArrayList<Row>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT type, id, hlc, origin, data, field_hlc FROM entity").use { rs ->
                while (rs.next()) {
                    rows += Row(
                        type = rs.getString(1),
                        id = rs.getString(2),
                        hlc = rs.getString(3),
                        origin = rs.getString(4),
                        data = parseObject(rs.getString(5)),
                        fieldHlc = parseStamps(rs.getString(6))
                    )
                }
            }
        }
        rows.filter { it.type in SYNC_TYPES && it.id.isNotBlank() }.forEach { row ->
            val op = buildSnapshotRowOp(row) ?: return null
            if (!add(op)) return null
        }

        conn.createStatement().use { st ->
            st.executeQuery("SELECT type, id, hlc, origin FROM tombstone").use { rs ->
                while (rs.next()) {
                    val type = rs.getString(1)
                    val id = rs.getString(2)
                    val rawHlc = rs.getString(3)
                    val hlc = Hlc.normalize(rawHlc)
                    if (type.isNullOrBlank() || id.isNullOrBlank() || hlc == null) return null
                    val origin = rs.getString(4)?.takeIf { it.isNotBlank() } ?: hlc.substringAfterLast('-')
                    val op = SyncOp(
                        op = SyncOp.OP_DELETE,
                        type = type,
                        id = id,
                        hlc = hlc,
                        origin = origin
                    )
                    if (!add(op)) return null
                }
            }
        }
        return byIdentity.values.toList()
    }

    private fun buildSnapshotRowOp(row: Row): SyncOp? {
        val rowHlc = Hlc.normalize(row.hlc) ?: return null
        if (row.type in SyncMergerRules.FIELD_LEVEL_TYPES) {
            // 字段级实体：外层用当前时钟新值（避免与旧 op 去重键冲突），所有字段保留各自 fieldHlc；
            // 缺失字段戳的保守沿用行 HLC（不用新外层 HLC 抢对端更新）。
            val outerHlc = nextHlc()
            val stamps = LinkedHashMap<String, String>()
            row.data.keys.forEach { field ->
                stamps[field] = row.fieldHlc[field]?.let { Hlc.normalize(it) } ?: rowHlc
            }
            row.fieldHlc.forEach { (field, raw) ->
                if (field !in stamps) Hlc.normalize(raw)?.let { stamps[field] = it }
            }
            val listStamp = stamps["listId"] ?: stamps["listUuid"]
            if (listStamp != null) {
                stamps.putIfAbsent("listId", listStamp)
                stamps.putIfAbsent("listUuid", listStamp)
            }
            val payload = LinkedHashMap<String, Any?>(row.data)
            payload.remove("listId") // PC 行数据以 listUuid 表达清单归属（与 Android wire 一致）
            payload[SyncMergerRules.FIELD_HLC] = stamps
            return SyncOp(
                op = SyncOp.OP_UPSERT,
                type = row.type,
                id = row.id,
                hlc = outerHlc,
                origin = deviceId,
                data = payload
            )
        }
        val origin = row.origin.takeIf { it.isNotBlank() } ?: rowHlc.substringAfterLast('-')
        if (row.type == TYPE_TASK_OCCURRENCE) {
            // 出站快照/压缩只带 6 个跨端业务字段；即便历史行里意外混入本地字段（旧数据），也绝不发出。
            val clean = LinkedHashMap<String, Any?>()
            OCCURRENCE_FIELDS.forEach { key -> if (row.data.containsKey(key)) clean[key] = row.data[key] }
            return SyncOp(
                op = SyncOp.OP_UPSERT,
                type = row.type,
                id = row.id,
                hlc = rowHlc,
                origin = origin,
                data = clean
            )
        }
        return SyncOp(
            op = SyncOp.OP_UPSERT,
            type = row.type,
            id = row.id,
            hlc = rowHlc,
            origin = origin,
            data = LinkedHashMap(row.data)
        )
    }

    override fun opCount(): Int = guard { count("sync_op") }

    override fun entityCount(): Int = guard { count("entity") }

    override fun tombstoneCount(): Int = guard { count("tombstone") }

    override fun pendingCount(): Int = guard { count("sync_pending") }

    override fun rowsWithoutOps(type: String): List<SyncBackend.RowForBaseline> = guard {
        val result = ArrayList<SyncBackend.RowForBaseline>()
        conn.prepareStatement("SELECT id, hlc, data, field_hlc FROM entity WHERE type = ? ORDER BY id ASC").use { ps ->
            ps.setString(1, type)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getString(1)
                    val hasOp = conn.prepareStatement(
                        "SELECT 1 FROM sync_op WHERE type = ? AND id = ? LIMIT 1"
                    ).use { p2 ->
                        p2.setString(1, type)
                        p2.setString(2, id)
                        p2.executeQuery().use { r2 -> r2.next() }
                    }
                    if (!hasOp) {
                        result += SyncBackend.RowForBaseline(
                            type = type,
                            id = id,
                            hlc = rs.getString(2),
                            data = parseObject(rs.getString(3)),
                            fieldHlc = parseStamps(rs.getString(4))
                        )
                    }
                }
            }
        }
        result
    }

    override fun commitBaseline(op: SyncOp, raw: String, fieldHlc: Map<String, String>?): Unit = guard {
        transaction {
            conn.prepareStatement(
                "INSERT OR IGNORE INTO sync_op(origin, hlc, type, id, json, received_at, applied) VALUES (?,?,?,?,?,?,1)"
            ).use { ps ->
                ps.setString(1, op.origin)
                ps.setString(2, op.hlc)
                ps.setString(3, op.type)
                ps.setString(4, op.id)
                ps.setString(5, raw)
                ps.setLong(6, System.currentTimeMillis())
                ps.executeUpdate()
            }
            val row = loadRow(op.type, op.id)
            if (row != null) {
                val data = if (fieldHlc != null) {
                    row.data.filterKeys { it != SyncMergerRules.FIELD_HLC }
                } else row.data
                writeRow(Row(op.type, op.id, op.hlc, op.origin, data, fieldHlc ?: row.fieldHlc))
            }
            setState(STATE_REBASED, "1")
        }
    }

    override fun rebuildProjection() = guard {
        val merger = SyncMerger(this)
        transaction {
            // 本地专用实体（如 timetable 设置）不在 op 日志里，重建投影前先留一份，重放后放回
            val localRows = ArrayList<Row>()
            conn.createStatement().use { st ->
                st.executeQuery("SELECT type, id, hlc, origin, data, field_hlc FROM entity").use { rs ->
                    while (rs.next()) {
                        val type = rs.getString(1)
                        if (type in KNOWN_TYPES) continue
                        localRows += Row(
                            type = type,
                            id = rs.getString(2),
                            hlc = rs.getString(3),
                            origin = rs.getString(4),
                            data = parseObject(rs.getString(5)),
                            fieldHlc = parseStamps(rs.getString(6))
                        )
                    }
                }
            }
            // 重放前的 op 日志快照：按 (hlc, origin) 升序逐条 force 重放（跳过「是否见过」判断与已应用状态）。
            val replayOps = loadAllOpRows()
            conn.createStatement().use { st ->
                st.executeUpdate("DELETE FROM entity")
                st.executeUpdate("DELETE FROM tombstone")
                st.executeUpdate("DELETE FROM sync_alias")
                st.executeUpdate("DELETE FROM sync_row_state")
            }
            replayOps.sortedWith(compareBy({ it.hlc }, { it.origin }, { it.type }, { it.id })).forEach { row ->
                runCatching { SyncOp.fromJson(row.json) }.getOrNull()?.let { op ->
                    runCatching { merger.ingest(op, force = true) }
                }
            }
            // 重放后再补几轮：父项 op 的 hlc 可能比子 op 更晚（多设备时钟交错），第一遍会因父项缺失失败。
            // 每轮对仍未应用的 op 重试，直到没有进展（坏 op/等父项不会无限循环）。
            var passes = 0
            while (passes < 10) {
                val pending = queryUnapplied(500, null, null)
                if (pending.isEmpty()) break
                var progress = false
                pending.forEach { op ->
                    if (runCatching { merger.ingest(op, force = true) }.getOrDefault(false)) progress = true
                }
                if (!progress) break
                passes++
            }
            localRows.forEach { row -> writeRow(row) }
        }
    }

    // ---------------- 投影读写（Store / CLI 用） ----------------

    fun entity(type: String, id: String): Merger.Entity? = guard {
        val row = loadRow(type, canonical(type, id)) ?: return null
        Merger.Entity(
            type = row.type,
            id = row.id,
            hlc = row.hlc,
            origin = row.origin,
            deleted = false,
            data = row.data,
            fieldHlc = row.fieldHlc
        )
    }

    fun entities(type: String): List<Merger.Entity> = guard {
        val out = ArrayList<Merger.Entity>()
        conn.prepareStatement("SELECT id, hlc, origin, data, field_hlc FROM entity WHERE type = ?").use { ps ->
            ps.setString(1, type)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out += Merger.Entity(
                        type = type,
                        id = rs.getString(1),
                        hlc = rs.getString(2),
                        origin = rs.getString(3),
                        deleted = false,
                        data = parseObject(rs.getString(4)),
                        fieldHlc = parseStamps(rs.getString(5))
                    )
                }
            }
        }
        out
    }

    fun tombstone(type: String, id: String): Merger.Entity? = guard {
        val key = canonical(type, id)
        conn.prepareStatement("SELECT hlc, origin, payload FROM tombstone WHERE type = ? AND id = ?").use { ps ->
            ps.setString(1, type)
            ps.setString(2, key)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                return Merger.Entity(
                    type = type,
                    id = key,
                    hlc = rs.getString(1),
                    origin = rs.getString(2),
                    deleted = true,
                    data = parseObject(rs.getString(3)),
                    fieldHlc = emptyMap()
                )
            }
        }
    }

    fun tombstones(): List<Merger.Entity> = guard {
        val out = ArrayList<Merger.Entity>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT type, id, hlc, origin, payload FROM tombstone").use { rs ->
                while (rs.next()) {
                    out += Merger.Entity(
                        type = rs.getString(1),
                        id = rs.getString(2),
                        hlc = rs.getString(3),
                        origin = rs.getString(4),
                        deleted = true,
                        data = parseObject(rs.getString(5)),
                        fieldHlc = emptyMap()
                    )
                }
            }
        }
        out
    }

    /** 只写本地、不参与同步的实体（如 timetable 设置）。 */
    fun upsertLocalOnly(type: String, id: String, data: Map<String, Any?>, hlc: String, origin: String) = guard {
        val prev = loadRow(type, id)
        writeRow(Row(type, id, hlc, origin, data, prev?.fieldHlc ?: emptyMap()))
    }

    override fun touchDevice(deviceId: String, name: String, platform: String, maxHlc: String): Unit = guard {
        if (deviceId.isBlank()) return
        conn.prepareStatement(
            "INSERT OR REPLACE INTO device(id, name, platform, last_seen, max_hlc) VALUES (?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, deviceId)
            ps.setString(2, name)
            ps.setString(3, platform)
            ps.setLong(4, System.currentTimeMillis())
            ps.setString(5, maxHlc)
            ps.executeUpdate()
        }
    }

    // ---------------- 内部：清单别名与同名归并 ----------------

    private fun saveListRow(id: String, data: Map<String, Any?>, hlc: String, origin: String): Boolean {
        val canonicalId = canonical("list", id)
        val incomingName = (data["name"] as? String)?.takeIf { it.isNotBlank() }
        val clean = data.filterKeys { it != SyncMergerRules.FIELD_HLC }
        var target = loadRow("list", canonicalId)
        var rowUuid = canonicalId

        if (target == null && incomingName != null) {
            val byName = findListByName(incomingName)
            if (byName != null) {
                putAlias("list", canonicalId, byName.id)
                if (id != canonicalId) putAlias("list", id, byName.id)
                target = byName
                rowUuid = byName.id
            }
        }

        if (target == null) {
            writeRow(Row("list", rowUuid, hlc, origin, fillDefaults("list", clean), emptyMap()))
            return true
        }

        // 本 op 不比保留行新：数据不写，但别名已生效，算处理完成
        if (Hlc.compare(hlc, target.hlc) <= 0) return true

        if (incomingName != null && incomingName != target.data["name"]) {
            val conflict = findListByName(incomingName)?.takeIf { it.id != target.id }
            if (conflict != null) {
                if (Hlc.compare(conflict.hlc, hlc) > 0) {
                    // 本机另一条同名清单更新：保留它，把 target 并进去
                    mergeListInto(survivor = conflict, victim = target, survivingName = incomingName)
                    return true
                } else {
                    // 本 op 更新：保留 target，把本机那条同名清单并进来
                    mergeListInto(survivor = target, victim = conflict, survivingName = incomingName)
                }
            }
        }

        val oldName = target.data["name"] as? String
        writeRow(Row("list", target.id, hlc, origin, fillDefaults("list", clean), emptyMap()))
        if (incomingName != null && incomingName != oldName) {
            renameTasksList(target.id, incomingName)
        }
        return true
    }

    private fun mergeListInto(survivor: Row, victim: Row, survivingName: String?) {
        if (survivor.id == victim.id) return
        putAlias("list", victim.id, survivor.id)
        val victimAliases = aliasesTargeting(victim.id)
        conn.prepareStatement("UPDATE sync_alias SET target = ? WHERE type = 'list' AND target = ?").use { ps ->
            ps.setString(1, survivor.id)
            ps.setString(2, victim.id)
            ps.executeUpdate()
        }
        val victimUuids = (listOf(victim.id) + victimAliases).distinct()
        tasksWithList(victimUuids).forEach { row ->
            val data = LinkedHashMap(row.data)
            data["listUuid"] = survivor.id
            if (!survivingName.isNullOrBlank()) data["listName"] = survivingName
            updateTaskDataDirect(row.id, data, row.hlc, row.origin, row.fieldHlc)
        }
        deleteRowSql("list", victim.id)
        clearRowState("list", victim.id)
        if (!survivingName.isNullOrBlank()) renameTasksList(survivor.id, survivingName)
    }

    private fun putAlias(type: String, from: String, to: String) {
        if (from == to || from.isBlank() || to.isBlank()) return
        conn.prepareStatement("INSERT OR REPLACE INTO sync_alias(type, uuid, target) VALUES (?,?,?)").use { ps ->
            ps.setString(1, type)
            ps.setString(2, from)
            ps.setString(3, to)
            ps.executeUpdate()
        }
    }

    private fun aliasesTargeting(target: String): List<String> {
        val out = ArrayList<String>()
        conn.prepareStatement("SELECT uuid FROM sync_alias WHERE type = 'list' AND target = ?").use { ps ->
            ps.setString(1, target)
            ps.executeQuery().use { rs -> while (rs.next()) out += rs.getString(1) }
        }
        return out
    }

    private fun canonical(type: String, id: String): String {
        if (type != "list") return id
        var cur = id
        repeat(8) {
            val target = conn.prepareStatement(
                "SELECT target FROM sync_alias WHERE type = 'list' AND uuid = ? LIMIT 1"
            ).use { ps ->
                ps.setString(1, cur)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            } ?: return cur
            if (target == cur) return cur
            cur = target
        }
        return cur
    }

    private fun findListByName(name: String): Row? {
        conn.createStatement().use { st ->
            st.executeQuery("SELECT id, hlc, origin, data, field_hlc FROM entity WHERE type = 'list'").use { rs ->
                while (rs.next()) {
                    val data = parseObject(rs.getString(4))
                    if (data["name"] == name) {
                        return Row("list", rs.getString(1), rs.getString(2), rs.getString(3), data, parseStamps(rs.getString(5)))
                    }
                }
            }
        }
        return null
    }

    private fun tasksWithList(listIds: List<String>): List<Row> {
        if (listIds.isEmpty()) return emptyList()
        val out = ArrayList<Row>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT id, hlc, origin, data, field_hlc FROM entity WHERE type = 'task'").use { rs ->
                while (rs.next()) {
                    val data = parseObject(rs.getString(4))
                    if ((data["listUuid"] as? String) in listIds) {
                        out += Row("task", rs.getString(1), rs.getString(2), rs.getString(3), data, parseStamps(rs.getString(5)))
                    }
                }
            }
        }
        return out
    }

    private fun renameTasksList(listUuid: String, name: String) {
        tasksWithList(listOf(listUuid)).forEach { row ->
            val data = LinkedHashMap(row.data)
            data["listName"] = name
            updateTaskDataDirect(row.id, data, row.hlc, row.origin, row.fieldHlc)
        }
    }

    private fun updateTaskDataDirect(
        id: String,
        data: Map<String, Any?>,
        hlc: String,
        origin: String,
        fieldHlc: Map<String, String>
    ) {
        conn.prepareStatement(
            "UPDATE entity SET data = ?, hlc = ?, origin = ?, field_hlc = ?, updated_at = ? WHERE type = 'task' AND id = ?"
        ).use { ps ->
            ps.setString(1, Json.write(data))
            ps.setString(2, hlc)
            ps.setString(3, origin)
            ps.setString(4, Json.write(fieldHlc))
            ps.setLong(5, System.currentTimeMillis())
            ps.setString(6, id)
            ps.executeUpdate()
        }
        saveRowState(id, data, fieldHlc)
    }

    // ---------------- 内部：引用解析与行数据整理 ----------------

    private fun resolveReferences(type: String, data: Map<String, Any?>, id: String = ""): Map<String, Any?>? {
        val out = LinkedHashMap(data)
        when (type) {
            "task" -> {
                val rawStamps = out[SyncMergerRules.FIELD_HLC]
                out.remove(SyncMergerRules.FIELD_HLC)
                val uuid = (out["listUuid"] as? String)?.takeIf { it.isNotBlank() }
                    ?: (out["listId"] as? String)?.takeIf { it.isNotBlank() }
                if (uuid != null) {
                    val canonicalUuid = canonical("list", uuid)
                    val list = loadRow("list", canonicalUuid)
                    if (list == null) {
                        enqueuePending(type, data, "清单未到达：$uuid")
                        return null
                    }
                    out["listUuid"] = canonicalUuid
                    if ((out["listName"] as? String).isNullOrBlank()) {
                        out["listName"] = list.data["name"] ?: "收件箱"
                    }
                } else {
                    out["listUuid"] = null
                    if (!out.containsKey("listName")) out["listName"] = "收件箱"
                }
                out.remove("listId")
                if (rawStamps != null) out[SyncMergerRules.FIELD_HLC] = rawStamps
            }
            "subtask" -> {
                val taskUuid = out["taskUuid"] as? String
                if (taskUuid.isNullOrBlank() || loadRow("task", taskUuid) == null) {
                    enqueuePending(type, data, "父任务未到达：$taskUuid")
                    return null
                }
            }
            "habit_log" -> {
                val habitUuid = (out["habitUuid"] as? String)
                    ?: out["id"] as? String
                    ?: ""
                if (habitUuid.isBlank() || loadRow("habit", habitUuid) == null) {
                    enqueuePending(type, data, "习惯未到达：$habitUuid")
                    return null
                }
                out["habitUuid"] = habitUuid
                if (out["epochDay"] == null) {
                    val day = ((out["id"] as? String) ?: "").substringAfterLast('@', "").toLongOrNull()
                    if (day != null) out["epochDay"] = day
                }
            }
            TYPE_TASK_OCCURRENCE -> {
                // 父任务引用解析（PC 无本地 taskId；只认 taskUuid，缺省从合成 id 解析）：与 subtask 同语义——
                // 父项还没到（无墓碑）→ 挂 sync_pending（去重）+ saveRow 返回 false 保持未 applied，等重试。
                // 父任务已有墓碑的终态废弃由 SyncMerger.isRejectedIncoming 在落库前处理，正常不会走到这里；
                // 这里再兜一层：真到这一步也不落成孤儿行（不重复入 pending，因为早已判废弃）。
                val taskUuid = occurrenceTaskUuidOf(out, id) ?: ""
                if (taskUuid.isBlank() || loadRow("task", taskUuid) == null) {
                    if (!hasTaskTombstone(taskUuid)) enqueuePending(type, data, "父任务未到达：$taskUuid")
                    return null
                }
                out["taskUuid"] = taskUuid
                // data 里没有本地 id；缺 epochDay 时从合成 id（taskUuid@epochDay）解析，避免落成 0。
                if (out["epochDay"] !is Number) {
                    id.substringAfterLast('@', "").toLongOrNull()?.let { out["epochDay"] = it }
                }
                // 不保留任何未知/本地字段（taskId/id/fieldHlc/...）；规范化前只带 6 个业务字段的候选，
                // 缺的由 normalizeRowData + fillDefaults 兜底。
                val only = LinkedHashMap<String, Any?>()
                OCCURRENCE_FIELDS.forEach { key -> if (out.containsKey(key)) only[key] = out[key] }
                out.clear()
                out.putAll(only)
            }
        }
        return out
    }

    private fun normalizeRowData(type: String, resolved: Map<String, Any?>): Pair<Map<String, Any?>, Map<String, String>> {
        val out = LinkedHashMap(resolved)
        var stamps = emptyMap<String, String>()
        val raw = out.remove(SyncMergerRules.FIELD_HLC)
        if (type in SyncMergerRules.FIELD_LEVEL_TYPES && raw is Map<*, *>) {
            val m = LinkedHashMap<String, String>()
            raw.forEach { (k, v) ->
                val key = k as? String ?: return@forEach
                val norm = (v as? String)?.let { Hlc.normalize(it) } ?: return@forEach
                val mapped = if (key == "listUuid") "listId" else key
                val prev = m[mapped]
                if (prev == null || Hlc.compare(norm, prev) > 0) m[mapped] = norm
            }
            val listStamp = m["listId"]
            if (listStamp != null) {
                m["listId"] = listStamp
                m["listUuid"] = listStamp
            }
            stamps = m
        }
        if (type == TYPE_TASK_OCCURRENCE) {
            // 非 task 的整行 LWW 实体不处理 fieldHlc（上面只有 task 分支会取 raw）；
            // 这里额外把 data 规整成恰好 6 个跨端字段：入站若带本地 taskId/id/未知字段，一律忽略不落库不污染。
            val only = LinkedHashMap<String, Any?>()
            OCCURRENCE_FIELDS.forEach { key -> if (out.containsKey(key)) only[key] = out[key] }
            out.clear()
            out.putAll(only)
            stamps = emptyMap()
        }
        return out to stamps
    }

    private fun fillDefaults(type: String, data: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap(data)
        fun putIfAbsent(key: String, value: Any?) {
            if (!out.containsKey(key)) out[key] = value
        }
        val now = System.currentTimeMillis()
        when (type) {
            "task" -> {
                putIfAbsent("title", "")
                putIfAbsent("notes", "")
                putIfAbsent("dueAt", null)
                putIfAbsent("startAt", null)
                putIfAbsent("endAt", null)
                putIfAbsent("durationMinutes", 25L)
                putIfAbsent("important", 0L)
                putIfAbsent("urgent", 0L)
                putIfAbsent("listName", "收件箱")
                putIfAbsent("listUuid", null)
                putIfAbsent("done", 0L)
                putIfAbsent("doneAt", null)
                putIfAbsent("pomodoroPlanned", 1L)
                putIfAbsent("pomodoroDone", 0L)
                putIfAbsent("reminderMinutes", 10L)
                putIfAbsent("createdAt", now)
                // D1：同步入站/导入的旧任务也不允许无时间：按创建时间 +1h 取整点当场补齐
                // （与 Android SqliteSyncStore 的入站策略一致）。
                if (out["dueAt"] == null) {
                    out["dueAt"] = TaskRepeatRules.defaultDueAt(
                        (out["createdAt"] as? Number)?.toLong()?.takeIf { it > 0L } ?: now,
                        targetDate = null,
                        zone = ZoneId.systemDefault()
                    )
                }
            }
            "list" -> {
                putIfAbsent("name", "")
                putIfAbsent("note", "")
                putIfAbsent("color", 0L)
                putIfAbsent("sortOrder", 0L)
                putIfAbsent("createdAt", now)
            }
            "course" -> {
                putIfAbsent("name", "")
                putIfAbsent("room", "")
                putIfAbsent("teacher", "")
                putIfAbsent("weekday", 1L)
                putIfAbsent("startPeriod", 1L)
                putIfAbsent("endPeriod", 1L)
                putIfAbsent("weeks", "")
                putIfAbsent("color", 0L)
                putIfAbsent("note", "")
                putIfAbsent("createdAt", now)
            }
            "timetable" -> {
                putIfAbsent("settingsVersion", 1L)
                putIfAbsent("semesterMonday", TimetableSettings.defaultSemesterMonday().toEpochDay())
                putIfAbsent("totalWeeks", 20L)
                putIfAbsent("showWeekends", 0L)
                putIfAbsent("showInactiveCourses", 1L)
                putIfAbsent("morning", 4L)
                putIfAbsent("afternoon", 4L)
                putIfAbsent("evening", 3L)
                putIfAbsent("periodMinutes", 45L)
                putIfAbsent("breakMinutes", 5L)
                putIfAbsent("periods", "")
            }
            TYPE_APPEARANCE -> {
                putIfAbsent("settingsVersion", 1L)
                putIfAbsent("baseColor", ColorPalette.DEFAULT_INDEX.toLong())
            }
            "habit" -> {
                putIfAbsent("name", "")
                putIfAbsent("colorIndex", 0L)
                putIfAbsent("remindMinute", null)
                putIfAbsent("repeatType", 0L)
                putIfAbsent("weekdays", 127L)
                putIfAbsent("intervalDays", 2L)
                putIfAbsent("startEpochDay", 0L)
                putIfAbsent("archived", 0L)
                putIfAbsent("note", "")
                putIfAbsent("createdAt", now)
            }
            "memo" -> {
                putIfAbsent("text", "")
                putIfAbsent("title", "")
                putIfAbsent("createdAt", now)
                putIfAbsent("updatedAt", now)
                putIfAbsent("remindAt", null)
            }
            "subtask" -> {
                putIfAbsent("taskUuid", "")
                putIfAbsent("title", "")
                putIfAbsent("done", 0L)
                putIfAbsent("sortOrder", 0L)
            }
            "habit_log" -> {
                val habitUuid = out["habitUuid"] as? String
                putIfAbsent("habitUuid", habitUuid ?: "")
                if (out["epochDay"] == null) {
                    val id = out["id"] as? String ?: ""
                    val day = id.substringAfterLast('@', "").toLongOrNull()
                    if (day != null) out["epochDay"] = day
                }
            }
            TYPE_TASK_OCCURRENCE -> {
                // 只补缺省业务字段（安全兜底）；不改 task 的默认值（task 的 repeat* 默认只在读投影补，不在这里加）。
                val idStr = out["id"] as? String ?: ""
                if ((out["taskUuid"] as? String).isNullOrBlank()) {
                    out["taskUuid"] = idStr.substringBefore('@', "").takeIf { it.isNotBlank() } ?: ""
                }
                if (out["epochDay"] !is Number) {
                    out["epochDay"] = idStr.substringAfterLast('@', "").toLongOrNull() ?: 0L
                }
                if (out["scheduledAt"] !is Number) out["scheduledAt"] = 0L
                if ((out["status"] as? String).isNullOrBlank()) out["status"] = "PENDING"
                if (!out.containsKey("doneAt")) out["doneAt"] = null
                if (!out.containsKey("skippedAt")) out["skippedAt"] = null
                // 最后再收敛一次 key 集合：6 个业务字段，其它（taskId/id/fieldHlc/未知）全部丢弃。
                val only = LinkedHashMap<String, Any?>()
                OCCURRENCE_FIELDS.forEach { key -> if (out.containsKey(key)) only[key] = out[key] }
                out.clear()
                out.putAll(only)
            }
        }
        out.remove("id")
        return out
    }

    private fun enqueuePending(type: String, data: Map<String, Any?>, reason: String) {
        val json = Json.write(data)
        val exists = conn.prepareStatement("SELECT 1 FROM sync_pending WHERE json = ? LIMIT 1").use { ps ->
            ps.setString(1, json)
            ps.executeQuery().use { rs -> rs.next() }
        }
        if (exists) return
        conn.prepareStatement("INSERT INTO sync_pending(json, reason, created_at) VALUES (?,?,?)").use { ps ->
            ps.setString(1, json)
            ps.setString(2, reason)
            ps.setLong(3, System.currentTimeMillis())
            ps.executeUpdate()
        }
        conn.createStatement().use { st ->
            st.executeUpdate(
                "DELETE FROM sync_pending WHERE seq NOT IN (SELECT seq FROM sync_pending ORDER BY seq DESC LIMIT $PENDING_KEEP)"
            )
        }
    }

    // ---------------- 内部：实体读写 ----------------

    private fun loadRow(type: String, id: String): Row? =
        conn.prepareStatement("SELECT id, hlc, origin, data, field_hlc FROM entity WHERE type = ? AND id = ?").use { ps ->
            ps.setString(1, type)
            ps.setString(2, id)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                Row(type, rs.getString(1), rs.getString(2), rs.getString(3), parseObject(rs.getString(4)), parseStamps(rs.getString(5)))
            }
        }

    private fun writeRow(row: Row) {
        conn.prepareStatement(
            "INSERT OR REPLACE INTO entity(type, id, hlc, origin, deleted, data, field_hlc, updated_at) VALUES (?,?,?,?,0,?,?,?)"
        ).use { ps ->
            ps.setString(1, row.type)
            ps.setString(2, row.id)
            ps.setString(3, row.hlc)
            ps.setString(4, row.origin)
            ps.setString(5, Json.write(row.data))
            ps.setString(6, Json.write(row.fieldHlc))
            ps.setLong(7, System.currentTimeMillis())
            ps.executeUpdate()
        }
        if (row.type in SyncMergerRules.FIELD_LEVEL_TYPES) saveRowState(row.id, row.data, row.fieldHlc)
    }

    private fun saveRowState(id: String, data: Map<String, Any?>, fieldHlc: Map<String, String>) {
        conn.prepareStatement(
            "INSERT OR REPLACE INTO sync_row_state(type, id, data, field_hlc) VALUES ('task', ?, ?, ?)"
        ).use { ps ->
            ps.setString(1, id)
            ps.setString(2, Json.write(data))
            ps.setString(3, Json.write(fieldHlc))
            ps.executeUpdate()
        }
    }

    private fun clearRowState(type: String, id: String) {
        conn.prepareStatement("DELETE FROM sync_row_state WHERE type = ? AND id = ?").use { ps ->
            ps.setString(1, type)
            ps.setString(2, id)
            ps.executeUpdate()
        }
    }

    private fun deleteRowSql(type: String, id: String): Boolean =
        conn.prepareStatement("DELETE FROM entity WHERE type = ? AND id = ?").use { ps ->
            ps.setString(1, type)
            ps.setString(2, id)
            ps.executeUpdate() > 0
        }

    private fun subtaskIdsOf(taskUuid: String): List<String> {
        val out = ArrayList<String>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT id, data FROM entity WHERE type = 'subtask'").use { rs ->
                while (rs.next()) {
                    if (parseObject(rs.getString(2))["taskUuid"] == taskUuid) out += rs.getString(1)
                }
            }
        }
        return out
    }

    /** 该任务的全部重复期次 entity 行 id（data.taskUuid 或合成 id 前缀匹配）；用于 task delete 级联。 */
    private fun occurrenceIdsOf(taskUuid: String): List<String> {
        if (taskUuid.isBlank()) return emptyList()
        val out = ArrayList<String>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT id, data FROM entity WHERE type = 'task_occurrence'").use { rs ->
                while (rs.next()) {
                    val rowId = rs.getString(1)
                    val owner = (parseObject(rs.getString(2))["taskUuid"] as? String)?.takeIf { it.isNotBlank() }
                        ?: rowId.substringBefore('@', "")
                    if (owner == taskUuid) out += rowId
                }
            }
        }
        return out
    }

    private fun habitLogIdsOf(habitUuid: String): List<String> {
        val out = ArrayList<String>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT id, data FROM entity WHERE type = 'habit_log'").use { rs ->
                while (rs.next()) {
                    if (parseObject(rs.getString(2))["habitUuid"] == habitUuid) out += rs.getString(1)
                }
            }
        }
        return out
    }

    private fun count(table: String): Int =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    private fun parseObject(raw: String?): Map<String, Any?> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            Json.parseObject(raw) as Map<String, Any?>
        }.getOrDefault(emptyMap())
    }

    private fun parseStamps(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            Json.parseObject(raw).mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
        }.getOrDefault(emptyMap())
    }
}
