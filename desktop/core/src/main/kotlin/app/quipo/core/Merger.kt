package app.quipo.core

/**
 * PC 业务层的实体投影（文档型）。
 *
 * 合并规则已整体移到 `:sync` 模块的 `Merger` / `SyncMerger`；这里只保留业务代码
 * 和投影读写用的实体结构，以及两个字段级常量。
 */
object Merger {

    const val FIELD_HLC = "fieldHlc"

    /** 逐字段合并的实体类型（只有 task，和 Android 一致）。 */
    val FIELD_LEVEL_TYPES = setOf("task")

    data class Entity(
        val type: String,
        val id: String,
        val hlc: String,
        val origin: String,
        val deleted: Boolean,
        val data: Map<String, Any?>,
        val fieldHlc: Map<String, String>
    )
}
