package app.quipo.sync

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import app.quipo.data.TaskOccurrence

/**
 * SQLite 版的 [SyncStore]：把合并决策落成真正的行。
 *
 * 跨端引用在这里翻译：`listUuid / taskUuid / habitUuid` → 本地自增 id。
 * 换不到时：这条 op 不落库并保持未应用（applied=0），由引擎重试；子项同时记进
 * `sync_pending`，绝不写 0（会把数据挂错父行）。
 *
 * 清单额外处理同名归并：`lists.name` 有唯一索引，而老设备各自生成的「默认」uuid 不同。
 * 这里用 `sync_alias` 把被并行的 uuid 持久映射到保留行，数据仍按 HLC LWW 落到保留行；
 * 更新/插入一律走普通 UPDATE/INSERT，不再用 CONFLICT_REPLACE 顶掉另一行（任务没有外键，
 * 被顶掉的行会留下孤儿 listId）。
 *
 * P1-1 未知字段保留：整行 LWW 实体应用远端新字段时，本地 SQLite 表没有对应列。
 * 这里把「本地 schema 不认识的键」按 `(type, id)` 存进 `sync_extra`（懒建表，不改 Room schema/迁移），
 * `readRow` 时并回整行，本地再生成 op 时就会带上这些字段（见 [SyncEngine.drainOutbox]），
 * 达到「老客户端不认识的字段原样保留并转发」的协议承诺。
 *
 * P1-1 重试公平与坏 op 隔离：`sync_op.applied` 的取值语义见 [SyncStore]（0 待应用 / 1 已应用 / 负数=失败次数）；
 * `unappliedOps()` / `unappliedOpsAfter()` 只返回仍可重试的 op，失败的坏 op 达到上限后不再占队列。
 */
class SqliteSyncStore(
    private val db: SupportSQLiteDatabase,
    private val knownTypes: Map<String, String> // entity -> table
) : SyncStore {

    /** 表列名缓存（PRAGMA table_info），用于区分「本地已知列」与「未知字段」。 */
    private val columnCache = HashMap<String, Set<String>>()

    init {
        // 老库（v12 及以前）没有这两张表；懒建一次，避免升级路径漏掉导致同步崩。
        // 它们都是同步层私有表，不是 Room 实体，因此不需要 Room schema 迁移。
        runCatching {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sync_alias` (" +
                    "`type` TEXT NOT NULL, `uuid` TEXT NOT NULL, `target` TEXT NOT NULL, " +
                    "PRIMARY KEY(`type`, `uuid`))"
            )
        }
        runCatching {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sync_extra` (" +
                    "`type` TEXT NOT NULL, `id` TEXT NOT NULL, `extra` TEXT NOT NULL, " +
                    "PRIMARY KEY(`type`, `id`))"
            )
        }
    }

    override fun rowHlc(type: String, id: String): String? {
        val table = knownTypes[type] ?: return null
        val key = keyWhere(type, id) ?: return null
        db.query("SELECT `hlc` FROM `$table` WHERE ${key.first} LIMIT 1", key.second).use {
            return if (it.moveToFirst()) it.getString(0) else null
        }
    }

    override fun readRow(type: String, id: String): Map<String, Any?>? {
        val table = knownTypes[type] ?: return null
        val key = keyWhere(type, id) ?: return null
        val map = LinkedHashMap<String, Any?>()
        var found = false
        db.query("SELECT * FROM `$table` WHERE ${key.first} LIMIT 1", key.second).use { c ->
            if (!c.moveToFirst()) return null
            found = true
            for (i in 0 until c.columnCount) {
                val name = c.getColumnName(i)
                if (name == "fieldHlc") {
                    /*
                     * P0-1：tasks 的 fieldHlc 是逐字段时间戳 JSON，字段级合并依赖它做比较。
                     * 不能当普通同步元数据跳过，否则 existingFieldHlc 恒为空、task 退化成整行覆盖。
                     */
                    val raw = c.getString(i)
                    if (!raw.isNullOrBlank()) {
                        runCatching { Json.parseObject(raw) }.getOrNull()?.let { map[Merger.FIELD_HLC] = it }
                    }
                    continue
                }
                if (name in SKIP_COLUMNS) continue
                map[name] = readValue(c, i)
            }
        }
        if (!found) return null
        // P1-1：把本地 schema 不认识的字段并回整行（字段级合并 / 本地再生成 op 都需要看到它们）
        map.putAll(rowExtras(type, id))
        return map
    }

    override fun saveRow(
        type: String,
        id: String,
        data: Map<String, Any?>,
        hlc: String,
        origin: String
    ): Boolean {
        val table = knownTypes[type] ?: return false
        /*
         * 父墓碑护栏（ToA §2.3）：父任务已不存在且已有 task 墓碑时，迟到的 occurrence upsert
         * 直接判为已处理/废弃：不落库、不挂 sync_pending、不重试、不再转发。
         * 父任务只是尚未到达（没有墓碑）时仍走 resolveReferences 的挂起重试。
         */
        if (type == "task_occurrence") {
            val taskUuid = data["taskUuid"] as? String
            if (!taskUuid.isNullOrBlank() &&
                localIdByUuid("tasks", taskUuid) == null &&
                tombstoneHlc("task", taskUuid) != null
            ) {
                return true
            }
        }
        val resolved = resolveReferences(type, data) ?: return false
        if (type == "list") return saveListRow(id, resolved, hlc, origin)

        val extras = extrasOf(type, resolved)
        val key = keyWhere(type, id) ?: return false
        val exists = db.query(
            "SELECT 1 FROM `$table` WHERE ${key.first} LIMIT 1", key.second
        ).use { it.moveToFirst() }

        val values = rowValues(type, resolved, hlc, origin)
        val saved = if (exists) {
            // 普通 UPDATE：唯一索引冲突靠预检查/合并解决，不用 REPLACE 顶掉别的行
            db.update(table, SQLiteDatabase.CONFLICT_ABORT, values, key.first, key.second) > 0
        } else {
            when (type) {
                "habit_log" -> {
                    val parts = id.split("@")
                    values.put("habitUuid", parts.getOrNull(0) ?: "")
                    values.put("epochDay", parts.getOrNull(1)?.toLongOrNull() ?: 0L)
                }
                "task_occurrence" -> {
                    // 与 habit_log 同一套合成 id：{taskUuid}@{epochDay}；主键列靠 id 定位，不写 uuid。
                    val parts = id.split("@")
                    values.put("taskUuid", parts.getOrNull(0) ?: "")
                    values.put("epochDay", parts.getOrNull(1)?.toLongOrNull() ?: 0L)
                    if ((resolved["status"] as? String).isNullOrBlank()) {
                        values.put("status", TaskOccurrence.STATUS_PENDING)
                    }
                }
                else -> values.put("uuid", id)
            }
            // F06/F08 单例行（课表设置、主题色）：主键列在 SKIP_COLUMNS 里不会由 wire 写入，
            // 不显式补 id 的话 SQLite 自增 rowid 不保证是 1，门面按 id=1 读就会读不到。
            if (type in SINGLETON_TYPES) values.put("id", 1L)
            fillRequiredDefaults(table, values)
            db.insert(table, SQLiteDatabase.CONFLICT_ABORT, values) != -1L
        }
        // 行的未知字段快照与数据一起更新（新 op 没带的未知字段视为被覆盖，删掉旧旁路记录）
        if (saved) writeExtras(type, id, extras)
        return saved
    }

    override fun deleteRow(type: String, id: String): Boolean {
        val table = knownTypes[type] ?: return false
        val key = keyWhere(type, id) ?: return false
        val extraId = if (type == "list") canonical("list", id) else id
        if (type == "list") {
            /*
             * 任务没有指向 lists 的外键；删除清单时要把仍挂在它下面的任务摘到「收件箱」，
             * 否则本机会留下指向不存在清单的孤儿 listId（与本地 deleteList 的语义一致）。
             * 被并行的任务在 mergeListInto 里已改挂，不会走到这里。
             */
            db.execSQL(
                "UPDATE `tasks` SET `listId` = NULL, `listName` = '收件箱' " +
                    "WHERE `listId` IN (SELECT `id` FROM `lists` WHERE ${key.first})",
                key.second
            )
        }
        val deleted = db.delete(table, key.first, key.second) > 0
        rawDeleteExtras(type, extraId)
        return deleted
    }

    override fun clearRowExtras(type: String, id: String) {
        val extraId = if (type == "list") canonical("list", id) else id
        rawDeleteExtras(type, extraId)
    }

    override fun tombstoneHlc(type: String, id: String): String? {
        // 清单通过别名归并后墓碑记在 canonical uuid 上；同时看原 id 与 canonical，兼容历史数据
        val ids = if (type == "list") {
            val canonicalId = canonical("list", id)
            if (canonicalId == id) listOf(id) else listOf(id, canonicalId)
        } else {
            listOf(id)
        }
        var newest: String? = null
        ids.forEach { key ->
            db.query(
                "SELECT `hlc` FROM `sync_tombstone` WHERE `type` = ? AND `id` = ?",
                arrayOf(type, key)
            ).use {
                if (it.moveToFirst()) {
                    val hlc = it.getString(0)
                    if (newest == null || Hlc.compare(hlc, newest!!) > 0) newest = hlc
                }
            }
        }
        return newest
    }

    override fun putTombstone(op: SyncOp) {
        // 清单墓碑落在 canonical uuid 上：alias 旧 uuid 的删除才能拦住指向 canonical 的旧 upsert
        val id = if (op.type == "list") canonical("list", op.id) else op.id
        db.execSQL(
            "INSERT OR REPLACE INTO `sync_tombstone` (`type`,`id`,`hlc`,`origin`,`deletedAt`,`payload`) " +
                "VALUES (?,?,?,?,?,?)",
            arrayOf(op.type, id, op.hlc, op.origin, System.currentTimeMillis(), Json.write(op.data))
        )
    }

    override fun clearTombstone(type: String, id: String) {
        if (type == "list") {
            val canonicalId = canonical("list", id)
            db.execSQL(
                "DELETE FROM `sync_tombstone` WHERE `type` = ? AND `id` IN (?,?)",
                arrayOf(type, id, canonicalId)
            )
        } else {
            db.execSQL("DELETE FROM `sync_tombstone` WHERE `type` = ? AND `id` = ?", arrayOf(type, id))
        }
    }

    override fun knowsOp(op: SyncOp): Boolean =
        db.query(
            "SELECT 1 FROM `sync_op` WHERE `origin` = ? AND `hlc` = ? LIMIT 1",
            arrayOf(op.origin, op.hlc)
        ).use { it.moveToFirst() }

    override fun rememberOp(op: SyncOp, applied: Boolean) {
        db.execSQL(
            "INSERT OR IGNORE INTO `sync_op` (`origin`,`hlc`,`json`,`receivedAt`,`applied`) VALUES (?,?,?,?,?)",
            arrayOf(op.origin, op.hlc, op.toJson(), System.currentTimeMillis(), if (applied) 1 else 0)
        )
    }

    override fun wasApplied(op: SyncOp): Boolean =
        db.query(
            "SELECT `applied` FROM `sync_op` WHERE `origin` = ? AND `hlc` = ? LIMIT 1",
            arrayOf(op.origin, op.hlc)
        ).use { it.moveToFirst() && it.getLong(0) == 1L }

    override fun markOpApplied(op: SyncOp) {
        db.execSQL(
            "UPDATE `sync_op` SET `applied` = 1 WHERE `origin` = ? AND `hlc` = ?",
            arrayOf(op.origin, op.hlc)
        )
    }

    override fun unappliedOps(limit: Int): List<SyncOp> = queryUnapplied(limit, null, null)

    override fun unappliedOpsAfter(afterHlc: String?, afterOrigin: String?, limit: Int): List<SyncOp> =
        queryUnapplied(limit, afterHlc, afterOrigin)

    override fun noteOpFailure(op: SyncOp) {
        // 极端情况下 rememberOp 本身没落盘；先补一条，保证失败计数有处可记
        db.execSQL(
            "INSERT OR IGNORE INTO `sync_op` (`origin`,`hlc`,`json`,`receivedAt`,`applied`) VALUES (?,?,?,?,0)",
            arrayOf(op.origin, op.hlc, op.toJson(), System.currentTimeMillis())
        )
        val current = db.query(
            "SELECT `applied` FROM `sync_op` WHERE `origin` = ? AND `hlc` = ?",
            arrayOf(op.origin, op.hlc)
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val next = when {
            current > 0 -> current // 已成功应用的不降级
            current == 0 -> -1
            else -> maxOf(current - 1, -SyncStore.MAX_OP_ATTEMPTS)
        }
        db.execSQL(
            "UPDATE `sync_op` SET `applied` = ? WHERE `origin` = ? AND `hlc` = ?",
            arrayOf(next, op.origin, op.hlc)
        )
    }

    override fun isQuarantined(op: SyncOp): Boolean =
        db.query(
            "SELECT `applied` FROM `sync_op` WHERE `origin` = ? AND `hlc` = ?",
            arrayOf(op.origin, op.hlc)
        ).use { it.moveToFirst() && it.getInt(0) <= -SyncStore.MAX_OP_ATTEMPTS }

    override fun isKnownType(type: String): Boolean = type in knownTypes

    // ---------------- 内部：重试队列 ----------------

    /**
     * 未应用完、仍可重试的 op：`applied` 落在 `[RETRYABLE_APPLIED_MIN, 0]`。
     * 连续失败到 `-MAX_OP_ATTEMPTS` 的坏 op 被排除（隔离），不会占满重试名额。
     */
    private fun queryUnapplied(limit: Int, afterHlc: String?, afterOrigin: String?): List<SyncOp> {
        val list = ArrayList<SyncOp>()
        val min = SyncStore.RETRYABLE_APPLIED_MIN
        if (afterHlc == null) {
            db.query(
                "SELECT `json` FROM `sync_op` WHERE `applied` BETWEEN ? AND 0 " +
                    "ORDER BY `hlc`, `origin` LIMIT ?",
                arrayOf<Any>(min, limit)
            ).use { c ->
                while (c.moveToNext()) runCatching { list += SyncOp.fromJson(c.getString(0)) }
            }
        } else {
            db.query(
                "SELECT `json` FROM `sync_op` WHERE `applied` BETWEEN ? AND 0 " +
                    "AND (`hlc` > ? OR (`hlc` = ? AND `origin` > ?)) " +
                    "ORDER BY `hlc`, `origin` LIMIT ?",
                arrayOf<Any>(min, afterHlc, afterHlc, afterOrigin ?: "", limit)
            ).use { c ->
                while (c.moveToNext()) runCatching { list += SyncOp.fromJson(c.getString(0)) }
            }
        }
        return list
    }

    // ---------------- 内部：清单别名与同名归并 ----------------

    private data class ListRef(val localId: Long, val uuid: String, val hlc: String, val name: String)

    /**
     * 应用一条清单 upsert。
     *
     * 规则：
     * 1. 先按别名链找到本机保留行（canonical uuid）；
     * 2. 保留行不存在但存在同名行 → 建立 alias 并把它当作保留行（首次遇见同名清单）；
     * 3. 数据按 HLC LWW 写回保留行：`op.hlc` 更新才写，旧的不写但仍算已应用；
     * 4. 改名撞到本机另一条同名清单 → 同名的两条视为同一清单，alias 记到保留行、任务改挂、
     *    删掉被并的那行；两边谁更新保留谁；
     * 5. 只走普通 INSERT/UPDATE，不用 CONFLICT_REPLACE。
     */
    private fun saveListRow(
        id: String,
        resolved: Map<String, Any?>,
        hlc: String,
        origin: String
    ): Boolean {
        val incomingName = (resolved["name"] as? String)?.takeIf { it.isNotBlank() }
        val canonicalUuid = canonical("list", id)
        val extras = extrasOf("list", resolved)

        var target = findListByUuid(canonicalUuid)
        var rowUuid = canonicalUuid

        if (target == null && incomingName != null) {
            val byName = findListByName(incomingName)
            if (byName != null) {
                // 别名只是持久映射；数据继续按 LWW 写回本机保留行，不能把这条 op 的数据直接吞掉
                putAlias("list", canonicalUuid, byName.uuid)
                target = byName
                rowUuid = byName.uuid
            }
        }

        if (target == null) {
            val values = rowValues("list", resolved, hlc, origin).apply { put("uuid", rowUuid) }
            fillRequiredDefaults("lists", values)
            val inserted = db.insert("lists", SQLiteDatabase.CONFLICT_ABORT, values) != -1L
            if (inserted) writeExtras("list", rowUuid, extras)
            return inserted
        }

        // 本 op 不比 canonical 行新：数据不写，但别名已经生效，算已应用
        if (Hlc.compare(hlc, target.hlc) <= 0) return true

        if (incomingName != null && incomingName != target.name) {
            val conflict = findListByName(incomingName)
                ?.takeIf { it.uuid != target.uuid && it.localId != target.localId }
            if (conflict != null) {
                if (Hlc.compare(conflict.hlc, hlc) > 0) {
                    // 本机这条同名清单更新：保留它，把 target 并进去；本 op 不再覆盖数据
                    mergeListInto(survivor = conflict, victim = target, survivingName = incomingName)
                    return true
                } else {
                    // 本 op 更新：保留 target，把本机那条同名清单并进来
                    mergeListInto(survivor = target, victim = conflict, survivingName = incomingName)
                }
            }
        }

        val values = rowValues("list", resolved, hlc, origin).apply { put("uuid", target.uuid) }
        val updated = db.update(
            "lists", SQLiteDatabase.CONFLICT_ABORT, values, "`uuid` = ?", arrayOf(target.uuid)
        ) > 0
        if (updated) {
            writeExtras("list", target.uuid, extras)
            if (incomingName != null && target.name != incomingName) {
                // listName 是 tasks 上的展示冗余；改名后同步一下，避免列表页与任务行显示两个名字
                db.execSQL(
                    "UPDATE `tasks` SET `listName` = ? WHERE `listId` = ?",
                    arrayOf(incomingName, target.localId)
                )
            }
        }
        return updated
    }

    /**
     * 把 [victim] 并入 [survivor]：记 alias、任务改挂、删掉被并的行。
     *
     * 删除按本地自增 id 定位，不能走 [keyWhere]（alias 写完后会把 victim 解析回 survivor）。
     */
    private fun mergeListInto(survivor: ListRef, victim: ListRef, survivingName: String?) {
        if (survivor.uuid == victim.uuid || survivor.localId == victim.localId) return
        putAlias("list", victim.uuid, survivor.uuid)
        // 把指向 victim 的历史别名平铺到 survivor，避免多次归并后别名链越拉越长
        db.execSQL(
            "UPDATE `sync_alias` SET `target` = ? WHERE `type` = 'list' AND `target` = ?",
            arrayOf(survivor.uuid, victim.uuid)
        )
        db.execSQL(
            "UPDATE `tasks` SET `listId` = ? WHERE `listId` = ?",
            arrayOf(survivor.localId, victim.localId)
        )
        db.delete("lists", "`id` = ?", arrayOf(victim.localId))
        // 被并行的未知字段旁路记录跟着删（victim 已不再存在）
        rawDeleteExtras("list", victim.uuid)
        if (!survivingName.isNullOrBlank()) {
            // 被并行的任务改挂后展示名也跟上（listName 是冗余列）
            db.execSQL(
                "UPDATE `tasks` SET `listName` = ? WHERE `listId` = ?",
                arrayOf(survivingName, survivor.localId)
            )
        }
    }

    private fun findListByUuid(uuid: String): ListRef? =
        db.query(
            "SELECT `id`,`uuid`,`hlc`,`name` FROM `lists` WHERE `uuid` = ? LIMIT 1",
            arrayOf(uuid)
        ).use {
            if (it.moveToFirst()) ListRef(it.getLong(0), it.getString(1), it.getString(2), it.getString(3))
            else null
        }

    private fun findListByName(name: String): ListRef? =
        db.query(
            "SELECT `id`,`uuid`,`hlc`,`name` FROM `lists` WHERE `name` = ? LIMIT 1",
            arrayOf(name)
        ).use {
            if (it.moveToFirst()) ListRef(it.getLong(0), it.getString(1), it.getString(2), it.getString(3))
            else null
        }

    // ---------------- 内部：跨端引用解析 ----------------

    /**
     * 把跨端引用翻译成本地 id。
     *
     * task 的 `listUuid` 非空但解析不到（含 alias 也解析不到）时返回 null（不落库、保持
     * applied=0），并记 `sync_pending`；等清单 op 到达后由引擎重试回填 listId。
     */
    private fun resolveReferences(type: String, data: Map<String, Any?>): Map<String, Any?>? {
        val out = LinkedHashMap(data)
        when (type) {
            "task" -> {
                val hasListUuid = out.containsKey("listUuid")
                val listUuid = out.remove("listUuid") as? String
                when {
                    hasListUuid && listUuid.isNullOrBlank() -> out["listId"] = null
                    hasListUuid -> {
                        val local = localIdByUuid("lists", listUuid!!)
                        if (local == null) {
                            enqueuePending(type, data, "清单未到达：$listUuid")
                            return null
                        }
                        out["listId"] = local
                    }
                    // 合并已有行时可能没带 listUuid：保留 out 里已有的 listId，不能无条件置空
                    else -> if (!out.containsKey("listId")) out["listId"] = null
                }
                // D1：同步入站也不允许产生无时间日程；旧端发来的 null 按创建时间 +1h 整点补齐。
                if (out["dueAt"] == null) {
                    out["dueAt"] = app.quipo.data.TaskSchedule.normalizedDue(
                        dueAt = null,
                        createdAt = (out["createdAt"] as? Number)?.toLong()
                    )
                }
            }
            "subtask" -> {
                val taskUuid = out["taskUuid"] as? String
                val local = taskUuid?.let { localIdByUuid("tasks", it) }
                if (local == null) {
                    enqueuePending(type, data, "父任务未到达：$taskUuid")
                    return null
                }
                out["taskId"] = local
            }
            "habit_log" -> {
                val habitUuid = (out["habitUuid"] as? String) ?: return null
                val local = localIdByUuid("habits", habitUuid)
                if (local == null) {
                    enqueuePending(type, data, "习惯未到达：$habitUuid")
                    return null
                }
                out["habitId"] = local
            }
            "task_occurrence" -> {
                val taskUuid = (out["taskUuid"] as? String) ?: return null
                val local = localIdByUuid("tasks", taskUuid)
                if (local == null) {
                    enqueuePending(type, data, "任务未到达：$taskUuid")
                    return null
                }
                out["taskId"] = local
            }
        }
        return out
    }

    private fun localIdByUuid(table: String, uuid: String): Long? {
        val target = if (table == "lists") canonical("list", uuid) else uuid
        return db.query("SELECT `id` FROM `$table` WHERE `uuid` = ? LIMIT 1", arrayOf(target)).use {
            if (it.moveToFirst()) it.getLong(0) else null
        }
    }

    /** 清单别名：把某个 uuid 归并到本机保留的那一行（最多跟 8 跳，防环）。 */
    private fun canonical(type: String, id: String): String {
        if (type != "list") return id
        var cur = id
        repeat(8) {
            val next = db.query(
                "SELECT `target` FROM `sync_alias` WHERE `type` = 'list' AND `uuid` = ? LIMIT 1",
                arrayOf(cur)
            ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return cur
            if (next == cur) return cur
            cur = next
        }
        return cur
    }

    private fun putAlias(type: String, from: String, to: String) {
        if (from == to || from.isBlank() || to.isBlank()) return
        db.execSQL(
            "INSERT OR REPLACE INTO `sync_alias` (`type`, `uuid`, `target`) VALUES (?,?,?)",
            arrayOf(type, from, to)
        )
    }

    private fun enqueuePending(type: String, data: Map<String, Any?>, reason: String) {
        // 重试会反复走到这里；同一份挂起内容只留一条，避免每次同步都堆一行
        val json = Json.write(mapOf("type" to type, "data" to data))
        val exists = db.query(
            "SELECT 1 FROM `sync_pending` WHERE `json` = ? LIMIT 1", arrayOf(json)
        ).use { it.moveToFirst() }
        if (exists) return
        db.execSQL(
            "INSERT INTO `sync_pending` (`json`,`reason`,`createdAt`) VALUES (?,?,?)",
            arrayOf(json, reason, System.currentTimeMillis())
        )
        // P1-1：挂起队列只作诊断/去重，不设上限会随长期未到的引用无限增长；保留最近 PENDING_KEEP 条
        db.execSQL(
            "DELETE FROM `sync_pending` WHERE `seq` NOT IN " +
                "(SELECT `seq` FROM `sync_pending` ORDER BY `seq` DESC LIMIT $PENDING_KEEP)"
        )
    }

    private fun keyWhere(type: String, id: String): Pair<String, Array<String>>? = when (type) {
        "habit_log" -> {
            val parts = id.split("@")
            if (parts.size != 2) null else "`habitUuid` = ? AND `epochDay` = ?" to arrayOf(parts[0], parts[1])
        }
        "task_occurrence" -> {
            val parts = id.split("@")
            if (parts.size != 2) null else "`taskUuid` = ? AND `epochDay` = ?" to arrayOf(parts[0], parts[1])
        }
        "list" -> "`uuid` = ?" to arrayOf(canonical("list", id))
        else -> "`uuid` = ?" to arrayOf(id)
    }

    // ---------------- 内部：字段读写与未知字段旁路 ----------------

    private fun tableColumns(table: String): Set<String> = columnCache.getOrPut(table) {
        val cols = LinkedHashSet<String>()
        db.query("PRAGMA table_info(`$table`)").use { c ->
            while (c.moveToNext()) cols += c.getString(1)
        }
        cols
    }

    /**
     * 本地表不认识的字段（未知字段保留用）。
     * 已知列、`id/uuid/hlc/...` 同步元数据与 `fieldHlc` 都不算未知字段。
     */
    private fun extrasOf(type: String, data: Map<String, Any?>): Map<String, Any?> {
        val table = knownTypes[type] ?: return emptyMap()
        val columns = tableColumns(table)
        val extras = LinkedHashMap<String, Any?>()
        data.forEach { (field, value) ->
            if (field == Merger.FIELD_HLC || field in SKIP_COLUMNS || field in columns) return@forEach
            extras[field] = value
        }
        return extras
    }

    private fun extraKeyId(type: String, id: String): String =
        if (type == "list") canonical("list", id) else id

    private fun rowExtras(type: String, id: String): Map<String, Any?> {
        val extraId = extraKeyId(type, id)
        return db.query(
            "SELECT `extra` FROM `sync_extra` WHERE `type` = ? AND `id` = ?",
            arrayOf(type, extraId)
        ).use { c ->
            if (!c.moveToFirst()) return emptyMap()
            runCatching { Json.parseObject(c.getString(0)) }.getOrDefault(emptyMap())
        }
    }

    private fun writeExtras(type: String, id: String, extras: Map<String, Any?>) {
        val extraId = extraKeyId(type, id)
        if (extras.isEmpty()) {
            rawDeleteExtras(type, extraId)
        } else {
            db.execSQL(
                "INSERT OR REPLACE INTO `sync_extra` (`type`,`id`,`extra`) VALUES (?,?,?)",
                arrayOf(type, extraId, Json.write(extras))
            )
        }
    }

    private fun rawDeleteExtras(type: String, id: String) {
        db.execSQL("DELETE FROM `sync_extra` WHERE `type` = ? AND `id` = ?", arrayOf(type, id))
    }

    private fun rowValues(
        type: String,
        resolved: Map<String, Any?>,
        hlc: String,
        origin: String
    ): ContentValues {
        val values = ContentValues()
        val columns = knownTypes[type]?.let { tableColumns(it) } ?: emptySet()
        resolved.forEach { (field, value) ->
            if (field == Merger.FIELD_HLC) return@forEach
            if (field in SKIP_COLUMNS) return@forEach
            // 未知字段不能塞进 ContentValues：SQLite 会报 no such column。它们走 sync_extra。
            if (field !in columns) return@forEach
            putTyped(values, field, value)
        }
        values.put("hlc", hlc)
        values.put("origin", origin)
        if (type in Merger.FIELD_LEVEL_TYPES) {
            val incoming = resolved[Merger.FIELD_HLC] as? Map<*, *>
            if (incoming != null) {
                // 行内只落规范戳键：listUuid 统一成 listId（PC 的 task op 用 listUuid 戳键；
                // Android 写端为兼容 PC 在 wire 上会同时带两者同值，落库前去掉别名）
                values.put("fieldHlc", Json.write(canonicalStoredFieldHlc(incoming)))
            } else {
                /*
                 * 不带 fieldHlc 的整行 task op（老端/异常数据）：等价于该行所有字段在 `hlc` 时刻被整体写入。
                 * 不补的话行内 fieldHlc 会停在旧值，下一轮本地编辑会误判「远端改过的字段是本地改的」而重盖新戳。
                 */
                val stamps = LinkedHashMap<String, String>()
                resolved.forEach { (field, _) ->
                    if (field != Merger.FIELD_HLC && field !in SKIP_COLUMNS) stamps[field] = hlc
                }
                if (stamps.isNotEmpty()) values.put("fieldHlc", Json.write(stamps))
            }
        }
        return values
    }

    /**
     * 行内 `fieldHlc` 归一化：`listUuid` → `listId`（两者都有时取较新），其余键原样保留。
     * 只做键归一（不动值），畸形值留给合并层/写端按无效戳忽略。
     */
    private fun canonicalStoredFieldHlc(raw: Map<*, *>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        raw.forEach { (k, v) ->
            val key = k as? String ?: return@forEach
            val value = v as? String ?: return@forEach
            val mapped = if (key == "listUuid") "listId" else key
            val current = out[mapped]
            if (current == null || Hlc.compare(value, current) > 0) out[mapped] = value
        }
        return out
    }

    private fun readValue(c: Cursor, index: Int): Any? = when (c.getType(index)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> c.getLong(index)
        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(index)
        else -> c.getString(index)
    }

    private fun putTyped(values: ContentValues, column: String, value: Any?) {
        when (value) {
            null -> values.putNull(column)
            is Boolean -> values.put(column, if (value) 1L else 0L)
            is Long -> values.put(column, value)
            is Int -> values.put(column, value.toLong())
            is Double -> values.put(column, value)
            is Map<*, *>, is List<*> -> values.put(column, Json.write(value))
            else -> values.put(column, value.toString())
        }
    }

    /** 缺列时按类型补空值，避免 NOT NULL 约束让整条 op 丢掉。外键列不补（见 resolveReferences）。 */
    private fun fillRequiredDefaults(table: String, values: ContentValues) {
        db.query("PRAGMA table_info(`$table`)").use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1)
                val type = c.getString(2) ?: ""
                val notNull = c.getInt(3) != 0
                val hasDefault = !c.isNull(4)
                val isPk = c.getInt(5) != 0
                if (!notNull || hasDefault || isPk || values.containsKey(name)) continue
                if (name in FK_COLUMNS) continue
                when {
                    type.contains("INT", true) -> values.put(name, 0L)
                    type.contains("REAL", true) || type.contains("FLOA", true) -> values.put(name, 0.0)
                    else -> values.put(name, "")
                }
            }
        }
    }

    companion object {
        /** 这些列不参与同步：本地自增 id 与同步元数据。 */
        val SKIP_COLUMNS = setOf("id", "uuid", "hlc", "origin", "fieldHlc", "seq", "k", "v")

        /** 同步层里的单例行类型：本地主键固定为 1，wire 只用 `uuid = "main"`。 */
        val SINGLETON_TYPES = setOf("timetable", "appearance")
        /** 跨端引用列：不能靠"补默认值"糊过去。 */
        val FK_COLUMNS = setOf("taskId", "habitId", "listId")
        /** `sync_pending` 只作诊断/去重，最多保留最近这么多条，防止长期堆积。 */
        const val PENDING_KEEP = 200
    }
}
