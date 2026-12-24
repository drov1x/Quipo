package app.quipo.sync

/**
 * 一条同步操作。序列化成一行 JSON（JSONL），永远只追加、不修改。
 *
 * `data` 存的是**整行快照**而不是 diff：这样重放是幂等的，
 * 合并时也不需要按顺序回放历史，任意两条同 id 的 op 都能直接比较。
 *
 * P1-1 协议校验：
 * - `v`（op 版本）：缺省按 1 处理（老包宽容）；`v < 1` 直接拒绝解析；
 *   `v > [SUPPORTED_VERSION]` 的「未来 op」不解释、不应用，但原样存进仓库以便转发（与未知实体类型同一策略）。
 * - `op`：目前只有 `upsert` / `delete`；其它操作（未来可能加的 `patch`）同样只保存转发、不应用。
 * - `hlc`：合法 HLC 在解析时归一化成规范形式；畸形 HLC 原样保留（由合并层拒绝应用，不能恒胜）。
 */
data class SyncOp(
    val version: Int = 1,
    /** `upsert` 或 `delete`。 */
    val op: String,
    /** 实体类型：task / list / habit / habit_log / memo / course / subtask。 */
    val type: String,
    /** 稳定标识：LWW 实体是 uuid；集合型实体是合成键（如 habitUuid@epochDay）。 */
    val id: String,
    val hlc: String,
    val origin: String,
    val data: Map<String, Any?> = emptyMap()
) {

    val isDelete: Boolean get() = op == OP_DELETE

    /** 是否为本实现支持的操作类型（upsert / delete）。未知操作类型只保存转发，不解释。 */
    val isKnownKind: Boolean get() = op == OP_UPSERT || op == OP_DELETE

    /** 版本是否受支持；未来版本（v > 1）不应用。 */
    val isSupportedVersion: Boolean get() = version == SUPPORTED_VERSION

    /** HLC 是否合法（畸形 HLC 不能参与 LWW 比较，否则可能靠字符串巧合恒胜）。 */
    val hasValidHlc: Boolean get() = Hlc.isValid(hlc)

    /** 同类型 + 同 id 的身份键，合并时用它归组。 */
    val key: String get() = "$type:$id"

    fun toJson(): String = Json.write(toMap())

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "v" to version,
        "op" to op,
        "type" to type,
        "id" to id,
        "hlc" to hlc,
        "origin" to origin,
        "data" to data
    )

    fun toJsonLine(): String = toJson()

    companion object {
        const val OP_UPSERT = "upsert"
        const val OP_DELETE = "delete"

        /** 本实现支持的 op 信封版本。 */
        const val SUPPORTED_VERSION = 1

        fun fromJson(text: String): SyncOp {
            val map = Json.parseObject(text)
            @Suppress("UNCHECKED_CAST")
            val data = (map["data"] as? Map<String, Any?>) ?: emptyMap()
            val version = (map["v"] as? Long)?.toInt() ?: 1
            require(version >= 1) { "非法 op 版本 v=$version" }
            val type = map["type"] as? String ?: error("op 缺少 type")
            val id = map["id"] as? String ?: error("op 缺少 id")
            require(type.isNotBlank()) { "op 的 type 不能为空" }
            require(id.isNotBlank()) { "op 的 id 不能为空" }
            val rawHlc = map["hlc"] as? String ?: error("op 缺少 hlc")
            return SyncOp(
                version = version,
                op = map["op"] as? String ?: OP_UPSERT,
                type = type,
                id = id,
                // 合法 HLC 归一化（大小写/设备号统一）；畸形 HLC 原样保留，留给合并层拒绝
                hlc = Hlc.normalize(rawHlc) ?: rawHlc,
                origin = map["origin"] as? String ?: "",
                data = data
            )
        }

        fun compareByHlc(a: SyncOp, b: SyncOp): Int = Hlc.compare(a.hlc, b.hlc)
    }
}
