package app.quipo.desktop

import app.quipo.core.ReminderStrength
import app.quipo.sync.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 活动提醒卡的本地持久化（`dataDir/reminder-cards.json`，不同步）。
 *
 * 提醒卡以前只在内存里：应用崩溃 / 重启 / 退出时用户还没处理，卡片就消失了，
 * 而对应的 fired 水位已经记下，导致这条提醒再也不会出现。现在把还没处理的卡
 * 写盘，下次 [ReminderService.start] 原样恢复（不再重复通知 / 响铃）。
 *
 * - 结构：`{"cards":[{...}, ...]}`，每张卡保存 [ReminderCardUi] 的全部字段；
 * - `TEST` 卡是纯演示，永远不落盘；
 * - 文件不存在 / 损坏 / 单张卡字段非法时安全回退（跳过坏卡），绝不抛异常。
 */
class ReminderCardStore(private val file: File) {

    /** 读取全部可解析的卡；文件缺失或损坏返回空列表。 */
    fun load(): List<ReminderCardUi> = runCatching {
        if (!file.exists()) {
            emptyList()
        } else {
            val root = Json.parseObject(file.readText())
            (root["cards"] as? List<*>).orEmpty().mapNotNull { item ->
                (item as? Map<*, *>)?.let(::cardFromMap)
            }
        }
    }.getOrDefault(emptyList())

    /** 覆盖写入；过滤掉 TEST 卡，没有剩余卡时直接删除文件。 */
    fun save(cards: List<ReminderCardUi>) {
        val payload = cards.filter { it.type != TEST_CARD_TYPE }.map { it.toJsonMap() }
        if (payload.isEmpty()) {
            clear()
            return
        }
        atomicWriteUtf8(file, Json.write(linkedMapOf("cards" to payload)))
    }

    /** 清空持久化卡片（总开关关闭 / 没有剩余卡）。 */
    fun clear() {
        runCatching {
            if (!file.exists()) return
            if (!file.delete()) {
                // 删不掉（句柄未释放等）时至少写回一个合法的空结构，避免下次恢复旧卡。
                atomicWriteUtf8(file, Json.write(linkedMapOf("cards" to emptyList<Any>())))
            }
        }
    }
}

private const val TEST_CARD_TYPE = "TEST"

private fun ReminderCardUi.toJsonMap(): Map<String, Any?> = linkedMapOf(
    "id" to id,
    "type" to type,
    "refId" to refId,
    "slot" to slot,
    "label" to label,
    "title" to title,
    "body" to body,
    "strength" to strength,
    "alwaysOnTop" to alwaysOnTop,
    "urgent" to urgent,
    "canComplete" to canComplete,
    "canSnooze" to canSnooze,
    "completeLabel" to completeLabel,
    "snoozeMinutes" to snoozeMinutes,
    "createdAt" to createdAt,
    "occurrenceDay" to occurrenceDay,
    "occurrenceTaskUuid" to occurrenceTaskUuid
)

/**
 * 单张卡解析：
 *
 * - [ReminderCardUi.id] / [ReminderCardUi.type] 是恢复时的身份，缺失或非法就丢弃这张卡；
 * - 其它字段缺失时按 UI 默认值回退，保证旧版本文件 / 手改文件也能读。
 */
private fun cardFromMap(raw: Map<*, *>): ReminderCardUi? {
    val id = (raw["id"] as? Number)?.toLong() ?: return null
    val type = raw["type"]?.toString()?.takeIf { it.isNotBlank() } ?: return null
    return ReminderCardUi(
        id = id,
        type = type,
        refId = raw["refId"]?.toString().orEmpty(),
        slot = (raw["slot"] as? Number)?.toLong() ?: 0L,
        label = raw["label"]?.toString().orEmpty(),
        title = raw["title"]?.toString().orEmpty(),
        body = raw["body"]?.toString().orEmpty(),
        strength = raw["strength"]?.toString()?.takeIf { it.isNotBlank() }
            ?: ReminderStrength.NOTIFICATION.name,
        alwaysOnTop = raw["alwaysOnTop"] as? Boolean ?: true,
        urgent = raw["urgent"] as? Boolean ?: false,
        canComplete = raw["canComplete"] as? Boolean ?: false,
        canSnooze = raw["canSnooze"] as? Boolean ?: false,
        completeLabel = raw["completeLabel"]?.toString().orEmpty(),
        snoozeMinutes = (raw["snoozeMinutes"] as? Number)?.toInt() ?: 10,
        createdAt = (raw["createdAt"] as? Number)?.toLong() ?: 0L,
        // 旧版本文件没有这两个字段：按普通提醒恢复。
        occurrenceDay = (raw["occurrenceDay"] as? Number)?.toLong(),
        occurrenceTaskUuid = raw["occurrenceTaskUuid"]?.toString().orEmpty()
    )
}

/**
 * 原子写入：先写同目录临时文件，再 move 覆盖目标。
 *
 * 进程中途被杀时目标文件必须保持「旧文件或新文件」二者之一，不能是半个 JSON。
 * Windows 上 ATOMIC_MOVE 偶尔不被文件系统支持，退化为普通覆盖。
 */
private fun atomicWriteUtf8(file: File, text: String) {
    val target = file.absoluteFile
    val parent = target.parentFile ?: File(".")
    parent.mkdirs()
    val temp = File.createTempFile(target.name + ".", ".tmp", parent)
    try {
        temp.writeText(text, Charsets.UTF_8)
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        if (temp.exists()) temp.delete()
    }
}
