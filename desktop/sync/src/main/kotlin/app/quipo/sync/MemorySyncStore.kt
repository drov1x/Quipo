package app.quipo.sync

/**
 * 内存版存储：给测试和 PC 端原型用。
 *
 * 行为要和 Android 的 SQLite 实现保持一致，差异都会在这里暴露出来。
 * （未知字段在内存实现里天然随整行保存；Android 端用 `sync_extra` 旁路表达到同样效果。）
 */
class MemorySyncStore(
    private val knownTypes: Set<String> = setOf(
        "task", "list", "course", "habit", "memo", "subtask", "habit_log", "task_occurrence"
    )
) : SyncStore {

    class Row(var data: MutableMap<String, Any?>, var hlc: String, var origin: String)

    val rows = LinkedHashMap<String, Row>()
    val tombstones = LinkedHashMap<String, String>()
    val ops = LinkedHashSet<String>()
    val appliedOps = LinkedHashSet<String>()
    /** 连续应用失败次数（key = `origin@hlc`）；达到上限后隔离。 */
    val failedAttempts = LinkedHashMap<String, Int>()
    /** 已隔离的坏 op（仍留在 [ops] 里可转发，但不再重试/应用）。 */
    val quarantinedOps = LinkedHashSet<String>()

    /** origin → hlc → op JSON，打包交换时用。 */
    val snapshotOps = LinkedHashMap<String, MutableMap<String, String>>()

    private fun key(type: String, id: String) = "$type:$id"

    private fun opKey(op: SyncOp) = "${op.origin}@${op.hlc}"

    private fun retryableKeys(): List<String> =
        ops.filter { it !in appliedOps && it !in quarantinedOps }
            .sortedWith(compareBy({ it.substringAfter('@') }, { it.substringBefore('@') }))

    private fun opByKey(key: String): SyncOp? =
        snapshotOps[key.substringBefore('@')]?.get(key.substringAfter('@'))?.let { SyncOp.fromJson(it) }

    override fun rowHlc(type: String, id: String): String? = rows[key(type, id)]?.hlc

    override fun readRow(type: String, id: String): Map<String, Any?>? =
        rows[key(type, id)]?.data?.toMap()

    override fun saveRow(
        type: String,
        id: String,
        data: Map<String, Any?>,
        hlc: String,
        origin: String
    ): Boolean {
        val k = key(type, id)
        val current = rows[k]
        val newData = LinkedHashMap(data)
        if (current == null) {
            rows[k] = Row(newData, hlc, origin)
            return true
        }
        val changed = current.data != newData || current.hlc != hlc
        current.data = newData
        current.hlc = hlc
        current.origin = origin
        return changed
    }

    override fun deleteRow(type: String, id: String): Boolean = rows.remove(key(type, id)) != null

    override fun tombstoneHlc(type: String, id: String): String? = tombstones[key(type, id)]

    override fun putTombstone(op: SyncOp) {
        tombstones[key(op.type, op.id)] = op.hlc
    }

    override fun clearTombstone(type: String, id: String) {
        tombstones.remove(key(type, id))
    }

    override fun knowsOp(op: SyncOp): Boolean = opKey(op) in ops

    override fun rememberOp(op: SyncOp, applied: Boolean) {
        val k = opKey(op)
        ops += k
        snapshotOps.getOrPut(op.origin) { LinkedHashMap() }[op.hlc] = op.toJson()
        // 与 SQLite 的 INSERT OR IGNORE 一致：已经记过的 op 不重置失败次数
        if (applied) markOpApplied(op)
    }

    override fun wasApplied(op: SyncOp): Boolean = opKey(op) in appliedOps

    override fun markOpApplied(op: SyncOp) {
        val k = opKey(op)
        appliedOps += k
        failedAttempts.remove(k)
        quarantinedOps.remove(k)
    }

    /** 父墓碑护栏等终态废弃：从仓库里彻底移除，不再转发/重试。 */
    override fun discardOp(op: SyncOp) {
        val k = opKey(op)
        ops.remove(k)
        appliedOps.remove(k)
        failedAttempts.remove(k)
        quarantinedOps.remove(k)
        snapshotOps[op.origin]?.remove(op.hlc)
    }

    override fun unappliedOps(limit: Int): List<SyncOp> =
        retryableKeys().take(limit).mapNotNull { opByKey(it) }

    override fun unappliedOpsAfter(afterHlc: String?, afterOrigin: String?, limit: Int): List<SyncOp> =
        retryableKeys()
            .filter { key ->
                val hlc = key.substringAfter('@')
                val origin = key.substringBefore('@')
                if (afterHlc == null) true
                else hlc > afterHlc || (hlc == afterHlc && origin > (afterOrigin ?: ""))
            }
            .take(limit)
            .mapNotNull { opByKey(it) }

    override fun noteOpFailure(op: SyncOp) {
        val k = opKey(op)
        if (k in appliedOps) return
        val n = (failedAttempts[k] ?: 0) + 1
        failedAttempts[k] = n
        if (n >= SyncStore.MAX_OP_ATTEMPTS) quarantinedOps += k
    }

    override fun isQuarantined(op: SyncOp): Boolean = opKey(op) in quarantinedOps

    override fun isKnownType(type: String): Boolean = type in knownTypes
}
