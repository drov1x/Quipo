package app.quipo.sync

/**
 * 合并引擎：把操作流折叠成"每个 id 的胜出状态"。
 *
 * 规则（与 docs/SYNC.md §3.3 对应）：
 * - **集合型实体**（[UNION_TYPES]）：只做并集，永远不删（当前没有实体用这条）。
 * - **逐字段实体**（[FIELD_LEVEL_TYPES]，如日程）：两边带的 `fieldHlc` 逐字段比较，
 *   各自最新的字段合并在一起 —— 手机改标题、平板改时间可以同时保留。
 * - **其余**（整行 LWW）：比较 `hlc`，大者胜；`delete` 与 `upsert` 同等参与比较。
 *
 * 纯函数式：不碰数据库、不碰文件，方便单测与跨平台移植。
 */
object Merger {

    /**
     * 只增不减的集合型实体。
     *
     * 目前**没有**：习惯打卡也有"取消打卡"，必须能被同步过去，
     * 所以 habit_log 走逐元素 LWW（新打卡/取消都是同一 uhlc 比较）。
     */
    val UNION_TYPES = emptySet<String>()

    /** 需要逐字段合并的实体。 */
    val FIELD_LEVEL_TYPES = setOf("task")

    /** 合并后的一个记录。 */
    data class Record(
        val key: String,
        val type: String,
        val id: String,
        val hlc: String,
        val deleted: Boolean,
        val data: Map<String, Any?>,
        val fieldHlc: Map<String, String>
    )

    /**
     * 把一条 op 并入状态表。
     *
     * @return true 表示状态有变化（调用方据此决定是否写库）
     */
    fun apply(state: MutableMap<String, Record>, op: SyncOp): Boolean {
        // 协议校验：不支持的 op 版本 / 未知操作类型 / 畸形 HLC 不参与合并。
        // 尤其畸形 HLC 若参与字符串比较可能「恒胜」，这里直接拒绝。
        if (!op.isSupportedVersion || !op.isKnownKind || !op.hasValidHlc) return false
        val existing = state[op.key]

        if (op.type in UNION_TYPES) {
            if (existing != null) return false
            state[op.key] = Record(
                key = op.key,
                type = op.type,
                id = op.id,
                hlc = op.hlc,
                deleted = op.isDelete,
                data = op.data,
                fieldHlc = fieldHlcOf(op)
            )
            return true
        }

        if (existing == null) {
            state[op.key] = Record(
                key = op.key,
                type = op.type,
                id = op.id,
                hlc = op.hlc,
                deleted = op.isDelete,
                data = op.data,
                fieldHlc = fieldHlcOf(op)
            )
            return true
        }

        // 逐字段合并：只有 task 这类需要，且两边都不是删除
        if (op.type in FIELD_LEVEL_TYPES && !op.isDelete && !existing.deleted) {
            val merged = mergeFields(existing, op)
            return if (merged != existing) {
                state[op.key] = merged
                true
            } else {
                false
            }
        }

        // 整行 LWW
        if (Hlc.compare(op.hlc, existing.hlc) > 0) {
            state[op.key] = Record(
                key = op.key,
                type = op.type,
                id = op.id,
                hlc = op.hlc,
                deleted = op.isDelete,
                data = op.data,
                fieldHlc = fieldHlcOf(op)
            )
            return true
        }
        return false
    }

    /** 批量合并。 */
    fun merge(state: MutableMap<String, Record>, ops: Iterable<SyncOp>): Int {
        var changed = 0
        ops.forEach { if (apply(state, it)) changed++ }
        return changed
    }

    private fun mergeFields(existing: Record, op: SyncOp): Record {
        val incomingFieldHlc = fieldHlcOf(op)
        val mergedData = LinkedHashMap(existing.data)
        val mergedFieldHlc = LinkedHashMap(existing.fieldHlc)
        var changed = false

        op.data.forEach { (field, value) ->
            if (field == FIELD_HLC) return@forEach
            val incomingStamp = incomingFieldHlc[field] ?: op.hlc
            val currentStamp = mergedFieldHlc[field]
            if (currentStamp == null || Hlc.compare(incomingStamp, currentStamp) > 0) {
                // 深度相等判断，避免"值没变但时间戳换了"造成无意义写库
                if (mergedData[field] != value) {
                    mergedData[field] = value
                    changed = true
                }
                mergedFieldHlc[field] = incomingStamp
            }
        }

        val winnerHlc = Hlc.max(existing.hlc, op.hlc) ?: op.hlc
        val newFieldHlcChanged = mergedFieldHlc != existing.fieldHlc
        if (!changed && !newFieldHlcChanged && winnerHlc == existing.hlc) return existing
        // data 里的 fieldHlc 同步成合并后的表：否则两端的"字段值相同、时间戳表不同"，
        // 会被误判为状态不一致
        mergedData[FIELD_HLC] = mergedFieldHlc
        return existing.copy(
            hlc = winnerHlc,
            data = mergedData,
            fieldHlc = mergedFieldHlc
        )
    }

    const val FIELD_HLC = "fieldHlc"

    @Suppress("UNCHECKED_CAST")
    fun fieldHlcOf(op: SyncOp): Map<String, String> {
        val raw = op.data[FIELD_HLC] as? Map<String, Any?> ?: return emptyMap()
        // 字段时间戳同样先归一化；畸形/空时间戳直接丢弃（等于没有这个字段的时间戳），
        // 让合并层退回用 op.hlc，避免畸形 stamp 恒胜或卡住更旧的合法修改。
        return raw.mapNotNull { (k, v) ->
            val normalized = (v as? String)?.let { Hlc.normalize(it) }
            if (normalized == null) null else k to normalized
        }.toMap()
    }
}
