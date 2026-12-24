package app.quipo.notify

/**
 * 提醒的类型 / 强度 / 一条待执行的提醒。
 *
 * 这些类型决定了：默认走哪个通知渠道、点通知跳到哪、通知上有什么动作。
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
    /** 每日/每周汇总 */
    DIGEST
}

/**
 * 提醒的强度，从轻到重。
 *
 * - [SILENT]：只进通知栏，不响不震；
 * - [NOTIFICATION]：通知 + 提示音 + 震动（默认）；
 * - [ALARM]：全屏闹铃，按闹钟音量响铃，必须处理（需要用户显式选择）。
 */
enum class ReminderStrength(val code: Int) {
    SILENT(0),
    NOTIFICATION(1),
    ALARM(2);

    companion object {
        fun of(code: Int): ReminderStrength =
            entries.firstOrNull { it.code == code } ?: NOTIFICATION
    }
}

/** 一条规划出来、准备挂到 AlarmManager 的提醒。 */
data class ReminderSpec(
    val type: ReminderType,
    val refId: Long,
    val triggerAt: Long,
    val strength: ReminderStrength,
    val title: String = "",
    val body: String = "",
    /** 测试提醒：不查库、不受分类开关影响。 */
    val test: Boolean = false,
    /**
     * 同一实体多条提醒时的区分位（例如一门课一周上两次）。
     * 0 表示"这个实体只有一条"。
     */
    val slot: Long = 0L,
    /** 稍后提醒产生的那条：响过之后要从"稍后列表"里删掉。 */
    val snooze: Boolean = false,
    /**
     * 重复任务：这条提醒对应的 occurrence 本地日期（epochDay）。
     *
     * 普通任务/非日程提醒为 null。它同时进入 [key] 和 [requestCode]：
     * 同一任务不同日期各自提醒、互不覆盖；通知动作也靠它定位到具体哪一期。
     */
    val occurrenceDay: Long? = null,
    /** 重复任务：occurrence 所属任务的 uuid（跨端稳定身份，随通知携带用于校验/排查）。 */
    val occurrenceTaskUuid: String = ""
) {
    /**
     * PendingIntent 的 requestCode。
     *
     * 分类型留出区间，避免 taskId 截断后和别的类型撞车；
     * 同一实体（比如同一个习惯）明天再排会复用同一个 code，自动覆盖旧闹钟。
     * 重复任务的 occurrence 用 (taskId, epochDay) 混算，保证同一任务不同日期不互相覆盖。
     */
    val requestCode: Int
        get() {
            val base = type.ordinal * 1_000_000
            if (type == ReminderType.TASK && occurrenceDay != null && !snooze) {
                return base + occurrenceRequestCode(refId, occurrenceDay)
            }
            return base + (((refId % 800_000).toInt() + (slot % 100_000).toInt()) % 900_000)
        }

    /** 用于持久化"已经挂过哪些闹钟"，对账时先全部取消。 */
    val key: String
        get() {
            val base = when {
                occurrenceDay != null -> "${type.name}:$refId:o$occurrenceDay"
                slot == 0L -> "${type.name}:$refId"
                else -> "${type.name}:$refId:$slot"
            }
            // 稍后提醒要和原提醒共存：原提醒的 key 不能被稍后覆盖
            return if (snooze && occurrenceDay != null) "$base:s$slot" else base
        }

    companion object {
        /** occurrence 的 requestCode（0..899_999）：同一任务不同日期唯一，跨任务冲突概率极低。 */
        fun occurrenceRequestCode(refId: Long, epochDay: Long): Int {
            val raw = (refId * 1_000_003L + epochDay) % 900_000L
            return ((raw + 900_000L) % 900_000L).toInt()
        }

        /**
         * [key] 的反解（对账取消旧闹钟时用）：无法解析返回 null。
         *
         * 兼容三种 key：`TYPE:id`、`TYPE:id:slot`、`TYPE:id:o<epochDay>[:s<slot>]`。
         */
        fun fromKey(key: String): ReminderSpec? {
            val parts = key.split(':')
            if (parts.size < 2) return null
            val type = ReminderType.entries.firstOrNull { it.name == parts[0] } ?: return null
            val refId = parts[1].toLongOrNull() ?: return null
            var slot = 0L
            var occurrenceDay: Long? = null
            var snooze = false
            parts.drop(2).forEach { part ->
                when {
                    part.startsWith("o") -> occurrenceDay = part.drop(1).toLongOrNull()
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

/** 规划结果最多排多少条闹钟，防止数据异常时把系统闹钟表刷爆。 */
const val MAX_REMINDER_SPECS = 96
