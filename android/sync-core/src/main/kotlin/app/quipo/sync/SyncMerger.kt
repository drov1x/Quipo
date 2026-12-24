package app.quipo.sync

/**
 * 同步引擎需要的存储能力。
 *
 * 抽出接口的目的：**合并算法只有一份**，Android 用 SQLite 实现，
 * 测试用内存实现，PC 端用别的实现 —— 三者跑同一套决策逻辑。
 *
 * 实现方要保证：
 * - `saveRow` 是"整行写入"，而不是部分更新（合并结果已经是完整的）
 * - `deleteRow` 对不存在的行返回 false，不抛异常
 * - `applied` 字段语义：0 = 待应用；1 = 已应用/无需应用；负数 = 已失败次数（-k 表示失败 k 次，
 *   达到 `-[MAX_OP_ATTEMPTS]` 后视为隔离，不再进入重试队列）
 */
interface SyncStore {

    /** 已存在行的时间戳；不存在返回 null。 */
    fun rowHlc(type: String, id: String): String?

    /** 读整行（不含本地自增 id 与同步元数据）。不存在返回 null。 */
    fun readRow(type: String, id: String): Map<String, Any?>?

    /** 写入一整行；`hlc`/`origin` 由调用方给出。返回是否真的变了。 */
    fun saveRow(type: String, id: String, data: Map<String, Any?>, hlc: String, origin: String): Boolean

    fun deleteRow(type: String, id: String): Boolean

    fun tombstoneHlc(type: String, id: String): String?

    fun putTombstone(op: SyncOp)

    fun clearTombstone(type: String, id: String)

    /** 这条 op 是否已经处理过（按 origin + hlc 去重）。 */
    fun knowsOp(op: SyncOp): Boolean

    fun rememberOp(op: SyncOp, applied: Boolean = false)

    /** 这条 op 是否已经被成功处理过。 */
    fun wasApplied(op: SyncOp): Boolean

    /** 标记这条 op 已经处理完（应用成功，或确认无需应用）。 */
    fun markOpApplied(op: SyncOp)

    /** 还没处理完的 op（例如父任务当时还没到），下次同步再试。按 (hlc, origin) 升序。 */
    fun unappliedOps(limit: Int): List<SyncOp>

    /**
     * 同 [unappliedOps]，但只返回排在游标 `(afterHlc, afterOrigin)` **之后**的 op（keyset 分页）。
     *
     * 引擎用持久游标轮转重试队列：队列再大也会逐页推进，不会永远只重试最前面的一批，
     * 正常 op 不会因为前面堆了大量挂起/坏 op 而长期得不到重试。`afterHlc == null` 表示从队头开始。
     */
    fun unappliedOpsAfter(afterHlc: String?, afterOrigin: String?, limit: Int): List<SyncOp>

    /**
     * 记录一次 op 应用失败（通常是异常）。
     *
     * 连续失败达到 [SyncStore.MAX_OP_ATTEMPTS] 次后，这条 op 被隔离：不再进入重试队列、
     * 不再自动重试（仍保留在仓库里可转发），避免一条坏 op 卡死整个同步。
     */
    fun noteOpFailure(op: SyncOp)

    /** 该 op 是否已因连续失败被隔离（不再自动重试，但仓库里仍保留、可转发）。 */
    fun isQuarantined(op: SyncOp): Boolean

    /** 未知类型：不应用，但必须存下来以便转发。 */
    fun isKnownType(type: String): Boolean

    /**
     * 清掉某行本地保留的「未知字段」旁路存储（行被物理删除时调用）。
     *
     * 默认空实现：内存/文档型实现天然把未知字段存在行里，不需要旁路表。
     */
    fun clearRowExtras(type: String, id: String) {}

    companion object {
        /** 单条 op 连续失败多少次后隔离（不再重试），避免坏 op 无限重试卡死同步。 */
        const val MAX_OP_ATTEMPTS = 3

        /** 仍可重试的 `applied` 下界（含）：0 与 -1..-(MAX_OP_ATTEMPTS-1)；更小表示已隔离。 */
        const val RETRYABLE_APPLIED_MIN = -(MAX_OP_ATTEMPTS - 1)
    }
}

/**
 * 合并决策：给定一条 op，决定该不该应用、应用成什么。
 *
 * 不碰 SQL、不碰文件，所有副作用都通过 [SyncStore] 发生。
 */
class SyncMerger(private val store: SyncStore) {

    /**
     * 处理一条 op。
     *
     * @param force 跳过"是否见过"的判断，用于重试 [SyncStore.unappliedOps]
     * @return true 表示数据真的变了（用于统计"应用了几条"）
     */
    fun ingest(op: SyncOp, force: Boolean = false): Boolean {
        /*
         * P1-1 协议校验：不支持的 op 版本 / 未知操作类型 / 畸形 HLC 一律不解释、不应用。
         * 但和「未知实体类型」同一策略：原样记进仓库（可转发），标成已处理，避免反复重试。
         */
        if (!op.isSupportedVersion || !op.isKnownKind || !op.hasValidHlc) {
            if (!force) store.rememberOp(op)
            store.markOpApplied(op)
            return false
        }

        if (!force && store.knowsOp(op)) {
            // 连续失败达到上限的坏 op：不再重试（仍留在仓库里可转发）
            if (store.isQuarantined(op)) return false
            if (store.wasApplied(op)) {
                /*
                 * 还要再看一眼本地行：如果行没了，或者行的时间戳比这条 op 还旧，
                 * 说明"应用过"的结论已经不成立（典型情况：同名唯一键冲突把行顶掉、
                 * 或早期版本算错），这时按 LWW 重新应用一次，让两端自愈。
                 */
                if (op.isDelete) return false
                val current = store.rowHlc(op.type, op.id)
                if (current == null || Hlc.compare(current, op.hlc) >= 0) return false
            }
        }
        if (!force) store.rememberOp(op)

        /*
         * 未知类型只保存不应用：旧版本 App 不能因为不认识就丢数据。
         *
         * 但仍标成"已处理"：op 已完整存进 sync_op，打包转发不受影响；
         * 不标的话它会永远留在 unappliedOps 里，和真正等父项的 op 抢重试名额。
         */
        if (!store.isKnownType(op.type)) {
            store.markOpApplied(op)
            return false
        }

        val tombstone = store.tombstoneHlc(op.type, op.id)

        if (op.isDelete) {
            /*
             * delete 要和"当前行"以及"已有墓碑"都按 HLC 比较：
             * - 旧 delete 迟到：不能删掉本地更新的行；
             * - 新 delete：删行并落墓碑，防迟到的旧 upsert 复活；
             * - 行早就不在了：墓碑仍按 LWW 写（旧 delete 不覆盖更新的墓碑）。
             */
            val currentHlc = store.rowHlc(op.type, op.id)
            val newerThanRow = currentHlc == null || Hlc.compare(op.hlc, currentHlc) > 0
            val newerThanTombstone = tombstone == null || Hlc.compare(op.hlc, tombstone) > 0
            if (newerThanRow && newerThanTombstone) {
                store.putTombstone(op)
                if (currentHlc != null) store.deleteRow(op.type, op.id)
                store.clearRowExtras(op.type, op.id)
            }
            store.markOpApplied(op)
            return newerThanRow && newerThanTombstone
        }

        // 已删除且墓碑更新 → 拒绝复活，但这条 op 也算处理过了
        if (tombstone != null && Hlc.compare(tombstone, op.hlc) >= 0) {
            store.markOpApplied(op)
            return false
        }
        if (tombstone != null) store.clearTombstone(op.type, op.id)

        val existing = store.readRow(op.type, op.id)
        if (existing == null) {
            val ok = store.saveRow(op.type, op.id, op.data, op.hlc, op.origin)
            if (ok) store.markOpApplied(op)
            return ok
        }

        val existingHlc = store.rowHlc(op.type, op.id) ?: op.hlc

        // 逐字段合并只对 task 生效
        if (op.type in Merger.FIELD_LEVEL_TYPES && op.data.containsKey(Merger.FIELD_HLC)) {
            val merged = mergeFields(existing, op)
            if (merged == null) {
                store.markOpApplied(op)
                return false
            }
            val winnerHlc = if (Hlc.compare(op.hlc, existingHlc) > 0) op.hlc else existingHlc
            val ok = store.saveRow(op.type, op.id, merged, winnerHlc, op.origin)
            if (ok) store.markOpApplied(op)
            return ok
        }

        // 整行 LWW：更旧的直接忽略（也算处理完）
        if (Hlc.compare(op.hlc, existingHlc) <= 0) {
            store.markOpApplied(op)
            return false
        }
        val ok = store.saveRow(op.type, op.id, op.data, op.hlc, op.origin)
        if (ok) store.markOpApplied(op)
        return ok
    }

    /**
     * 逐字段合并。返回 null 表示"没有任何字段值或字段时间戳更新"，调用方据此跳过写库。
     *
     * 注意：字段值没变、但字段时间戳变新时也必须返回合并结果，
     * 否则新的 stamp 不会落库，后续更旧的 op 仍会按旧 stamp 把字段改回去。
     */
    private fun mergeFields(existing: Map<String, Any?>, op: SyncOp): Map<String, Any?>? {
        val incoming = Merger.fieldHlcOf(op)
        @Suppress("UNCHECKED_CAST")
        val rawExisting = existing[Merger.FIELD_HLC] as? Map<String, Any?>
        val existingFieldHlc = LinkedHashMap<String, String>()
        rawExisting?.forEach { (k, v) ->
            // 旧数据里清单归属的 stamp 可能记在 listUuid 上；本地统一归到 listId
            val raw = v as? String
            val stamp = if (raw != null) Hlc.normalize(raw) else null
            if (stamp != null) {
                val mapped = if (k == "listUuid") "listId" else k
                // 同时存在 listId / listUuid 两种戳键时取较新（P1-1 写端兼容 PC 时两者同戳）
                val prev = existingFieldHlc[mapped]
                if (prev == null || Hlc.compare(stamp, prev) > 0) existingFieldHlc[mapped] = stamp
            }
        }

        val merged = LinkedHashMap(existing)
        val mergedFieldHlc = LinkedHashMap(existingFieldHlc)
        var valueChanged = false

        /*
         * task 的清单归属跨端用 listUuid 传，本地列是 listId，字段时间戳记在 "listId" 上。
         * 单独处理：
         * - 旧 op 的 listUuid 不能因为本地已有更新的 listId 而被重新应用；
         * - 对端把任务移出清单时 op.data 里没有 listUuid、只有 fieldHlc["listId"] 变新，
         *   这时要把 listId 置空；
         * - 旧 op 不带清单归属字段且没有更新的 listId stamp 时，保留本地 listId。
         */
        val hasIncomingListUuid = op.data.containsKey("listUuid")
        val incomingListUuid = op.data["listUuid"] as? String
        val hasIncomingListId = op.data.containsKey("listId")
        // 清单归属戳键：Android 归一为 listId；PC 用 listUuid；写端兼容 PC 时会同时带两者（同值）。
        // 两者都在时取较新，避免旧键盖住新移动。
        val incomingListStamp = Hlc.max(incoming["listId"], incoming["listUuid"])
        if (hasIncomingListUuid || hasIncomingListId || incomingListStamp != null) {
            val currentListStamp = mergedFieldHlc["listId"] ?: mergedFieldHlc["listUuid"]
            val stamp = incomingListStamp ?: op.hlc
            if (currentListStamp == null || Hlc.compare(stamp, currentListStamp) > 0) {
                when {
                    hasIncomingListUuid -> {
                        if (incomingListUuid.isNullOrBlank()) {
                            if (merged["listId"] != null || merged.containsKey("listUuid")) {
                                merged["listId"] = null
                                valueChanged = true
                            }
                            merged.remove("listUuid")
                        } else {
                            if (merged["listUuid"] != incomingListUuid) {
                                merged["listUuid"] = incomingListUuid
                                valueChanged = true
                            }
                            merged.remove("listId")
                        }
                    }
                    hasIncomingListId -> {
                        val value = op.data["listId"]
                        if (merged["listId"] != value) {
                            merged["listId"] = value
                            valueChanged = true
                        }
                        merged.remove("listUuid")
                    }
                    else -> {
                        // 只有 listId 的 stamp 变新：对端把这条任务移出了清单
                        if (merged["listId"] != null) {
                            merged["listId"] = null
                            valueChanged = true
                        }
                        merged.remove("listUuid")
                    }
                }
                mergedFieldHlc["listId"] = stamp
                mergedFieldHlc.remove("listUuid")
            }
        }

        op.data.forEach { (field, value) ->
            if (field == Merger.FIELD_HLC || field == "listUuid" || field == "listId") return@forEach
            val stamp = incoming[field] ?: op.hlc
            val current = mergedFieldHlc[field]
            if (current == null || Hlc.compare(stamp, current) > 0) {
                if (merged[field] != value) {
                    merged[field] = value
                    valueChanged = true
                }
                mergedFieldHlc[field] = stamp
            }
        }
        val stampChanged = mergedFieldHlc != existingFieldHlc
        if (!valueChanged && !stampChanged) return null
        merged[Merger.FIELD_HLC] = mergedFieldHlc
        return merged
    }
}
