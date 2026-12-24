package app.quipo.ai.data

/**
 * 工具层看到的实体快照。
 *
 * 与 PC 的 `Merger.Entity` 对应：`id` 是跨端稳定 id（Android 上统一用各行的
 * `uuid`，habit_log 用 `habitUuid@epochDay`），`data` 是字段名到值的映射。
 *
 * 字段名沿用 PC 同步实体的命名（title/notes/dueAt/listUuid/remindAt/...），
 * Android 本地的自增 id、Long 型 listId 等差异由 [app.quipo.ai.data]
 * 的端口实现负责转换；工具层不直接接触 Room 行类型。
 */
data class AiEntity(
    val type: String,
    val id: String,
    val data: Map<String, Any?> = emptyMap()
)

fun AiEntity.longField(name: String): Long? = (data[name] as? Number)?.toLong()

fun AiEntity.intField(name: String, default: Int): Int =
    (data[name] as? Number)?.toInt() ?: default

fun AiEntity.boolField(name: String): Boolean = when (val value = data[name]) {
    is Boolean -> value
    is Number -> value.toInt() == 1
    else -> false
}

fun AiEntity.stringField(name: String, default: String = ""): String =
    data[name]?.toString() ?: default

fun AiEntity.isDone(): Boolean = boolField("done")

fun AiEntity.dueAt(): Long? = longField("dueAt")

fun AiEntity.dueDate(zone: java.time.ZoneId): java.time.LocalDate? =
    dueAt()?.let { millis ->
        java.time.Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
    }
