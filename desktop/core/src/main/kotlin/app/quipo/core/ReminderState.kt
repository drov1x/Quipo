package app.quipo.core

import app.quipo.sync.Json
import java.io.File

/**
 * 一条持久化的「稍后提醒」。
 *
 * 必须单独存：稍后项对应的业务数据往往已经不在未来 7 天的规划结果里，
 * 重新 plan 会把它弄丢。
 */
data class ReminderSnooze(
    val type: ReminderType,
    val refId: String,
    val triggerAt: Long,
    val strength: ReminderStrength,
    val title: String,
    val body: String,
    val slot: Long = 0L,
    /** 重复任务：稍后对应的 occurrence 日期；旧文件 / 普通提醒为 null。 */
    val occurrenceDay: Long? = null,
    /** 重复任务：occurrence 所属任务 uuid；旧文件 / 普通提醒为空。 */
    val occurrenceTaskUuid: String = ""
) {
    /** 转成调度器能直接合并进计划表的 spec。 */
    fun toSpec(): ReminderSpec = ReminderSpec(
        type = type,
        refId = refId,
        triggerAt = triggerAt,
        strength = strength,
        title = title,
        body = body,
        slot = slot,
        snooze = true,
        occurrenceDay = occurrenceDay,
        occurrenceTaskUuid = occurrenceTaskUuid
    )

    fun toJson(): String = Json.write(toJsonMap())

    internal fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "type" to type.name,
        "refId" to refId,
        "triggerAt" to triggerAt,
        "strength" to strength.code,
        "title" to title,
        "body" to body,
        "slot" to slot,
        "occurrenceDay" to occurrenceDay,
        "occurrenceTaskUuid" to occurrenceTaskUuid
    )

    companion object {
        fun fromJson(raw: String): ReminderSnooze? = runCatching {
            fromJsonMap(Json.parseObject(raw))
        }.getOrNull()

        internal fun fromJsonMap(raw: Map<*, *>): ReminderSnooze? {
            val type = ReminderType.entries.firstOrNull { it.name == raw["type"]?.toString() }
                ?: return null
            val refId = raw["refId"]?.toString() ?: return null
            val triggerAt = (raw["triggerAt"] as? Number)?.toLong() ?: return null
            return ReminderSnooze(
                type = type,
                refId = refId,
                triggerAt = triggerAt,
                strength = ReminderStrength.of((raw["strength"] as? Number)?.toInt() ?: 1),
                title = raw["title"]?.toString().orEmpty(),
                body = raw["body"]?.toString().orEmpty(),
                slot = (raw["slot"] as? Number)?.toLong() ?: 0L,
                // 旧文件没有这两个字段：按“无 occurrence 的普通稍后”处理。
                occurrenceDay = (raw["occurrenceDay"] as? Number)?.toLong(),
                occurrenceTaskUuid = raw["occurrenceTaskUuid"]?.toString().orEmpty()
            )
        }
    }
}

/**
 * 提醒子系统的运行状态（本地，不同步）。
 *
 * - [fired]：去重水位，key 是 `TYPE:refId`（重复任务 occurrence 是 `TYPE:refId:o<epochDay>`，
 *   稍后是 `...:snooze`）；旧 key 原样保留可读；
 * - [snoozes]：还没到点的稍后项；
 * - [catchupReady]：错过补齐是否已初始化，首轮只记账不打扰。
 */
data class ReminderState(
    val fired: MutableMap<String, String> = linkedMapOf(),
    val snoozes: MutableList<ReminderSnooze> = mutableListOf(),
    var catchupReady: Boolean = false
) {
    fun firedValue(key: String): String? = fired[key]

    fun markFired(key: String, value: String) {
        fired[key] = value
    }

    /**
     * 这个实体（可指定 occurrence）当前是否有一条还没到点的「稍后提醒」。
     *
     * [occurrenceDay] 为 null 时只匹配无 occurrence 的旧式稍后项，保持旧行为。
     */
    fun hasPendingSnooze(
        type: ReminderType,
        refId: String,
        nowMillis: Long = System.currentTimeMillis(),
        occurrenceDay: Long? = null
    ): Boolean = snoozes.any {
        it.type == type && it.refId == refId && it.occurrenceDay == occurrenceDay &&
            it.triggerAt > nowMillis
    }

    /** 同一 type + refId + occurrence 只保留最新一条稍后。 */
    fun addSnooze(snooze: ReminderSnooze) {
        snoozes.removeAll {
            it.type == snooze.type && it.refId == snooze.refId &&
                it.occurrenceDay == snooze.occurrenceDay
        }
        snoozes += snooze
    }

    fun removeSnooze(type: ReminderType, refId: String, occurrenceDay: Long? = null) {
        snoozes.removeAll {
            it.type == type && it.refId == refId && it.occurrenceDay == occurrenceDay
        }
    }

    /** 对账 / 启动时清掉已经过点的稍后项（它们已经被投递或永远错过）。 */
    fun pruneExpiredSnoozes(nowMillis: Long) {
        snoozes.removeAll { it.triggerAt <= nowMillis }
    }

    fun toJson(): String = Json.write(
        linkedMapOf(
            "fired" to fired,
            "snoozes" to snoozes.map { it.toJsonMap() },
            "catchupReady" to catchupReady
        )
    )

    companion object {
        /** 文件损坏 / 字段非法时尽量保留能读的部分，整体解析失败返回空状态。 */
        fun fromJson(raw: String): ReminderState {
            val root = runCatching { Json.parseObject(raw) }.getOrNull() ?: return ReminderState()
            val fired = linkedMapOf<String, String>()
            (root["fired"] as? Map<*, *>)?.forEach { (key, value) ->
                if (key != null && value != null) fired[key.toString()] = value.toString()
            }
            val snoozes = mutableListOf<ReminderSnooze>()
            (root["snoozes"] as? List<*>)?.forEach { item ->
                (item as? Map<*, *>)?.let { map ->
                    ReminderSnooze.fromJsonMap(map)?.let { snoozes += it }
                }
            }
            return ReminderState(
                fired = fired,
                snoozes = snoozes,
                catchupReady = root["catchupReady"] == true
            )
        }
    }
}

/** 提醒状态的本地 JSON 文件；不存在或损坏时返回空状态。 */
class ReminderStateStore(private val file: File) {

    fun load(): ReminderState = runCatching {
        if (!file.exists()) ReminderState() else ReminderState.fromJson(file.readText())
    }.getOrDefault(ReminderState())

    fun save(state: ReminderState) {
        atomicWriteUtf8(file, state.toJson())
    }
}
