package app.quipo.core

import app.quipo.sync.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId

/**
 * 提醒子系统的基础模型（PC 端）。
 *
 * 与 Android `notify/ReminderModel.kt` 对齐，但 `refId` 使用跨端实体 uuid（String）：
 * PC 的任务 / 习惯 / 备忘 id 本来就是 uuid，不再经过本地自增 id。
 */
enum class ReminderType {
    /** 日程到点前 */
    TASK,
    /** 习惯每天固定时间 */
    HABIT,
    /** 备忘一次性时间点 */
    MEMO,
    /** 课表上课前 */
    COURSE,
    /** 番茄钟阶段结束 */
    POMODORO,
    /** 每日 / 每周汇总 */
    DIGEST
}

/** 提醒强度，从轻到重：静默 / 提示音 / 闹铃。 */
enum class ReminderStrength(val code: Int) {
    SILENT(0),
    NOTIFICATION(1),
    ALARM(2);

    companion object {
        /** 非法值回退到提示音（与 Android 一致）。 */
        fun of(code: Int): ReminderStrength = entries.firstOrNull { it.code == code } ?: NOTIFICATION
    }
}

/**
 * 一条规划出来、准备交给桌面端调度的提醒。
 *
 * [slot] 用于区分同一实体的多条提醒（例如一门课一周上两次）。
 * [snooze] 表示这条是「稍后」产生的，响过之后要从稍后列表里删掉。
 * [occurrenceDay] / [occurrenceTaskUuid] 只对重复日程的 occurrence 提醒非空：
 * 同一任务不同日期各自一条，身份（key / fired 去重）必须含 epochDay，互不覆盖。
 */
data class ReminderSpec(
    val type: ReminderType,
    val refId: String,
    val triggerAt: Long,
    val strength: ReminderStrength,
    val title: String = "",
    val body: String = "",
    val slot: Long = 0L,
    val snooze: Boolean = false,
    /** 重复任务：这条提醒对应的 occurrence 本地日期（epochDay）；普通任务/其它类型为 null。 */
    val occurrenceDay: Long? = null,
    /** 重复任务：occurrence 所属任务的 uuid（跨端稳定身份）。 */
    val occurrenceTaskUuid: String = ""
) {
    /**
     * 调度用的稳定身份：同一实体明天再排会复用同一个 key。
     *
     * 重复任务的 occurrence 用 `TASK:<refId>:o<epochDay>`，保证同一任务相邻两期互不覆盖；
     * 普通任务 / 习惯 / 备忘 / 课表 / 汇总保持旧格式 `TYPE:refId[:slot]`。
     */
    val key: String
        get() {
            val base = when {
                occurrenceDay != null -> "${type.name}:$refId:o$occurrenceDay"
                slot == 0L -> "${type.name}:$refId"
                else -> "${type.name}:$refId:$slot"
            }
            // 稍后提醒要和原提醒共存：原提醒的 key 不能被稍后覆盖。
            return if (snooze && occurrenceDay != null) "$base:s$slot" else base
        }

    /** 稍后提醒单独的去重 key，绝不覆盖原提醒的 fired 水位。 */
    val snoozeDedupKey: String
        get() = if (occurrenceDay != null) {
            "${type.name}:$refId:o$occurrenceDay:snooze"
        } else {
            "${type.name}:$refId:snooze"
        }

    /** 原提醒用 `TYPE:refId[:o<epochDay>]`；稍后用独立的 `...:snooze`。 */
    fun firedKey(snooze: Boolean = false): String =
        if (snooze) snoozeDedupKey else if (occurrenceDay != null) {
            "${type.name}:$refId:o$occurrenceDay"
        } else {
            "${type.name}:$refId"
        }

    /** 是否是一条重复日程 occurrence 的提醒。 */
    val isOccurrence: Boolean get() = occurrenceDay != null

    /**
     * 去重水位里记录的规范值（与 Android `ReminderReceiver.canonicalFiredValue` 对齐）：
     * TASK / MEMO = 计划触发时刻；HABIT = 当天 epochDay；其余类型 = 本次触发时刻。
     *
     * HABIT 用「当天」而不是触发时刻，是为了跨零点稍后时不误伤新一天。
     */
    fun canonicalFiredValue(
        zone: ZoneId = ZoneId.systemDefault(),
        nowMillis: Long = System.currentTimeMillis()
    ): String = when (type) {
        ReminderType.TASK, ReminderType.MEMO -> triggerAt.toString()
        ReminderType.HABIT ->
            Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate().toEpochDay().toString()
        ReminderType.COURSE, ReminderType.POMODORO, ReminderType.DIGEST -> triggerAt.toString()
    }

    companion object {
        /**
         * [key] 的反解（对账 / 取消旧提醒时用）：无法解析返回 null。
         *
         * 兼容旧格式 `TYPE:refId`、`TYPE:refId:slot` 与 occurrence 格式
         * `TYPE:refId:o<epochDay>[:s<slot>|:snooze]`。解析出的 spec 不含正文与真实触发时刻。
         */
        fun fromKey(key: String): ReminderSpec? {
            val parts = key.split(':')
            if (parts.size < 2) return null
            val type = ReminderType.entries.firstOrNull { it.name == parts[0] } ?: return null
            val refId = parts[1].takeIf { it.isNotBlank() } ?: return null
            var slot = 0L
            var occurrenceDay: Long? = null
            var snooze = false
            parts.drop(2).forEach { part ->
                when {
                    part.startsWith("o") -> {
                        occurrenceDay = part.drop(1).toLongOrNull() ?: return null
                    }

                    part == "snooze" -> snooze = true
                    part.startsWith("s") -> {
                        snooze = true
                        slot = part.drop(1).toLongOrNull() ?: 0L
                    }

                    else -> slot = part.toLongOrNull() ?: 0L
                }
            }
            return ReminderSpec(
                type = type,
                refId = refId,
                triggerAt = 0L,
                strength = ReminderStrength.NOTIFICATION,
                slot = slot,
                snooze = snooze,
                occurrenceDay = occurrenceDay
            )
        }
    }
}

/** 规划结果最多排多少条，防止数据异常时把调度表刷爆。 */
const val MAX_REMINDER_SPECS = 96

/** 往后规划多少天。 */
const val WINDOW_DAYS = 7L

/**
 * 汇总提醒的 refId。
 *
 * 用可读字符串而不是 Android 的 0 / -1 / -2：PC 端 id 本来就是 String，
 * 可读值在日志和持久化文件里更不容易看错，也不会和真实实体 uuid 混淆。
 */
const val DIGEST_EVENING = "evening"
const val DIGEST_MORNING = "morning"
const val DIGEST_WEEKLY = "weekly"

/**
 * 提醒偏好（本地，不同步）。
 *
 * 每台设备怎么响是设备自己的事；任务 / 习惯 / 备忘上的提醒时间已经随同步走。
 * JSON 里的数字解析回来可能是 Long 或 Double，所有读取都经过 [Number]。
 */
data class ReminderPrefs(
    val enabled: Boolean = true,
    val typeEnabled: Map<ReminderType, Boolean> = ReminderType.entries.associateWith {
        it != ReminderType.COURSE && it != ReminderType.DIGEST
    },
    val typeStrength: Map<ReminderType, ReminderStrength> = ReminderType.entries.associateWith {
        if (it == ReminderType.DIGEST) ReminderStrength.SILENT else ReminderStrength.NOTIFICATION
    },
    val quietEnabled: Boolean = false,
    val quietStartMinute: Int = 23 * 60,
    val quietEndMinute: Int = 7 * 60,
    val snoozeMinutes: Int = 10,
    val courseMinutes: Int = 10,
    val digestEvening: Boolean = true,
    val digestEveningMinute: Int = 21 * 60,
    val digestMorning: Boolean = false,
    val digestMorningMinute: Int = 8 * 60,
    val weeklyReview: Boolean = false,
    val weeklyReviewMinute: Int = 20 * 60,
    /** 普通提示音播放秒数（桌面端用）。 */
    val notifySoundSeconds: Int = 8,
    /** 闹铃响铃秒数（桌面端用）。 */
    val alarmRingSeconds: Int = 60
) {
    /** 总开关 + 分类开关。 */
    fun enabled(type: ReminderType): Boolean =
        enabled && (typeEnabled[type]
            ?: (type != ReminderType.COURSE && type != ReminderType.DIGEST))

    fun strength(type: ReminderType): ReminderStrength =
        typeStrength[type]
            ?: if (type == ReminderType.DIGEST) ReminderStrength.SILENT else ReminderStrength.NOTIFICATION

    fun toJson(): String = Json.write(
        linkedMapOf(
            "enabled" to enabled,
            "typeEnabled" to typeEnabled.entries.associate { it.key.name to it.value },
            "typeStrength" to typeStrength.entries.associate { it.key.name to it.value.code },
            "quietEnabled" to quietEnabled,
            "quietStartMinute" to quietStartMinute,
            "quietEndMinute" to quietEndMinute,
            "snoozeMinutes" to snoozeMinutes,
            "courseMinutes" to courseMinutes,
            "digestEvening" to digestEvening,
            "digestEveningMinute" to digestEveningMinute,
            "digestMorning" to digestMorning,
            "digestMorningMinute" to digestMorningMinute,
            "weeklyReview" to weeklyReview,
            "weeklyReviewMinute" to weeklyReviewMinute,
            "notifySoundSeconds" to notifySoundSeconds,
            "alarmRingSeconds" to alarmRingSeconds
        )
    )

    companion object {
        /** 解析失败或字段损坏时逐项回退默认值，不抛异常。 */
        fun fromJson(raw: String): ReminderPrefs {
            val defaults = ReminderPrefs()
            val root = runCatching { Json.parseObject(raw) }.getOrNull() ?: return defaults

            fun bool(key: String, def: Boolean): Boolean = root[key] as? Boolean ?: def
            fun int(key: String, def: Int): Int = (root[key] as? Number)?.toInt() ?: def
            fun minute(key: String, def: Int): Int = int(key, def).coerceIn(0, 1439)

            val typeEnabled = defaults.typeEnabled.toMutableMap()
            (root["typeEnabled"] as? Map<*, *>)?.forEach { (key, value) ->
                val type = ReminderType.entries.firstOrNull { it.name == key?.toString() }
                    ?: return@forEach
                (value as? Boolean)?.let { typeEnabled[type] = it }
            }
            val typeStrength = defaults.typeStrength.toMutableMap()
            (root["typeStrength"] as? Map<*, *>)?.forEach { (key, value) ->
                val type = ReminderType.entries.firstOrNull { it.name == key?.toString() }
                    ?: return@forEach
                (value as? Number)?.toInt()?.let { typeStrength[type] = ReminderStrength.of(it) }
            }

            return ReminderPrefs(
                enabled = bool("enabled", defaults.enabled),
                typeEnabled = typeEnabled,
                typeStrength = typeStrength,
                quietEnabled = bool("quietEnabled", defaults.quietEnabled),
                quietStartMinute = minute("quietStartMinute", defaults.quietStartMinute),
                quietEndMinute = minute("quietEndMinute", defaults.quietEndMinute),
                snoozeMinutes = int("snoozeMinutes", defaults.snoozeMinutes).coerceAtLeast(1),
                courseMinutes = int("courseMinutes", defaults.courseMinutes).coerceAtLeast(0),
                digestEvening = bool("digestEvening", defaults.digestEvening),
                digestEveningMinute = minute("digestEveningMinute", defaults.digestEveningMinute),
                digestMorning = bool("digestMorning", defaults.digestMorning),
                digestMorningMinute = minute("digestMorningMinute", defaults.digestMorningMinute),
                weeklyReview = bool("weeklyReview", defaults.weeklyReview),
                weeklyReviewMinute = minute("weeklyReviewMinute", defaults.weeklyReviewMinute),
                notifySoundSeconds = int("notifySoundSeconds", defaults.notifySoundSeconds)
                    .coerceIn(1, 30),
                alarmRingSeconds = int("alarmRingSeconds", defaults.alarmRingSeconds)
                    .coerceIn(5, 300)
            )
        }
    }
}

/** 提醒偏好的本地 JSON 文件；文件损坏时返回默认值。 */
class ReminderPrefsStore(private val file: File) {

    fun load(): ReminderPrefs = runCatching {
        if (!file.exists()) ReminderPrefs() else ReminderPrefs.fromJson(file.readText())
    }.getOrDefault(ReminderPrefs())

    fun save(prefs: ReminderPrefs) {
        atomicWriteUtf8(file, prefs.toJson())
    }
}

fun loadPrefs(file: File): ReminderPrefs = ReminderPrefsStore(file).load()

fun savePrefs(file: File, prefs: ReminderPrefs) = ReminderPrefsStore(file).save(prefs)

/**
 * 原子写入：先写同目录临时文件，再 move 覆盖目标。
 *
 * 提醒状态 / 偏好必须在进程中途被杀时也保持「旧文件或新文件」二者之一，
 * 不能被截断成半个 JSON。Windows 上 ATOMIC_MOVE 偶尔不被文件系统支持，退化为普通覆盖。
 */
internal fun atomicWriteUtf8(file: File, text: String) {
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
