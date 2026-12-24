package app.quipo.desktop

import app.quipo.core.Merger
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * 新建/编辑日程表单的纯逻辑：提醒集合与校验、清单下拉数据、时间区间、脏状态。
 *
 * 口径对齐 Android `TaskEditScreen` / `ReminderOptions` / `ListMenuOptions` / `TimeRangeLayout` / `TaskEditDirty`；
 * 只做显示与校验，不写 Store，也不改任何数据语义。
 */
object TaskForm {

    const val INBOX_NAME = "收件箱"
    const val MIN_REMINDER_MINUTES = 0
    const val MAX_REMINDER_MINUTES = 10080
    const val ONE_HOUR_MILLIS = 3_600_000L

    // ---------------- 四象限选择卡 ----------------

    data class QuadrantOption(
        val index: Int,
        val numeral: String,
        val name: String,
        val hint: String
    )

    /** 固定位置：左上 Q1、右上 Q2、左下 Q3、右下 Q4。 */
    val quadrantOptions: List<QuadrantOption> = listOf(
        QuadrantOption(0, "Ⅰ", QuadrantNames.q1, "马上做"),
        QuadrantOption(1, "Ⅱ", QuadrantNames.q2, "计划做"),
        QuadrantOption(2, "Ⅲ", QuadrantNames.q3, "尽快处理"),
        QuadrantOption(3, "Ⅳ", QuadrantNames.q4, "有空再说")
    )

    fun quadrantIndex(important: Boolean, urgent: Boolean): Int = when {
        important && urgent -> 0
        important -> 1
        urgent -> 2
        else -> 3
    }

    fun applyQuadrant(index: Int): Pair<Boolean, Boolean> = when (index) {
        0 -> true to true
        1 -> true to false
        2 -> false to true
        else -> false to false
    }

    // ---------------- 提醒 ----------------

    data class ReminderPreset(val minutes: Int, val label: String)

    /** 与 Android 一致：不提醒 / 准时 / 5 / 10 / 30 分钟 / 1 / 2 小时 / 1 天。 */
    val reminderPresets: List<ReminderPreset> = listOf(
        ReminderPreset(-1, "不提醒"),
        ReminderPreset(0, "准时"),
        ReminderPreset(5, "5 分钟"),
        ReminderPreset(10, "10 分钟"),
        ReminderPreset(30, "30 分钟"),
        ReminderPreset(60, "1 小时"),
        ReminderPreset(120, "2 小时"),
        ReminderPreset(1440, "1 天")
    )

    fun reminderLabel(minutes: Int): String {
        if (minutes < 0) return "不提醒"
        if (minutes == 0) return "准时"
        val days = minutes / 1440
        val hours = (minutes % 1440) / 60
        val mins = minutes % 60
        val parts = buildList {
            if (days > 0) add("$days 天")
            if (hours > 0) add("$hours 小时")
            if (mins > 0) add("$mins 分钟")
        }
        return "提前 " + parts.joinToString(" ")
    }

    /**
     * 自定义 chip 文案：值不是预设时显示当前值，避免“选中了却不知道是多少”。
     * 预设命中时由预设 chip 选中，自定义 chip 不选中（不双选）。
     */
    fun customReminderChipLabel(minutes: Int): String =
        if (minutes < 0) "自定义 · 不提醒" else "自定义 · ${reminderLabel(minutes)}"

    fun isPresetReminder(minutes: Int): Boolean = reminderPresets.any { it.minutes == minutes }

    /** 自定义提醒输入校验；合法返回 null。范围与仓库/服务层一致 0..10080。 */
    fun customReminderError(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return "请输入分钟数"
        val minutes = trimmed.toIntOrNull() ?: return "请输入 0–10080 的整数"
        return if (minutes in MIN_REMINDER_MINUTES..MAX_REMINDER_MINUTES) {
            null
        } else {
            "需在 0–10080 分钟之间（最多 7 天）"
        }
    }

    // ---------------- 清单下拉 ----------------

    data class ListOption(
        val uuid: String?,
        val name: String,
        val colorIndex: Int?,
        val selected: Boolean
    )

    /** 收件箱永远第一（中性色点），其余按传入顺序；同一时刻最多一项 selected。 */
    fun listOptions(lists: List<Merger.Entity>, current: String?): List<ListOption> = buildList {
        add(ListOption(null, INBOX_NAME, null, current == null))
        lists.forEach { list ->
            add(
                ListOption(
                    uuid = list.id,
                    name = list.data["name"]?.toString()?.ifBlank { "清单" } ?: "清单",
                    colorIndex = (list.data["color"] as? Number)?.toInt(),
                    selected = current == list.id
                )
            )
        }
    }

    // ---------------- 时间与区间 ----------------

    fun defaultRangeEnd(startMillis: Long): Long = startMillis + ONE_HOUR_MILLIS

    fun parseDateTime(dateText: String, timeText: String, zone: ZoneId): Long? = runCatching {
        LocalDate.parse(dateText.trim())
            .atTime(LocalTime.parse(timeText.trim().ifBlank { "09:00" }))
            .atZone(zone).toInstant().toEpochMilli()
    }.getOrNull()

    /** 区间校验：只在启用区间时要求结束严格晚于开始；不限同一天。 */
    fun rangeError(startMillis: Long?, endMillis: Long?, rangeEnabled: Boolean): String? {
        if (!rangeEnabled) return null
        if (endMillis == null) return "结束时间格式不对"
        if (startMillis == null) return "开始时间格式不对"
        return if (endMillis <= startMillis) "结束时间要晚于开始时间" else null
    }

    /** 日期/时间文本的可见错误；null = 合法。 */
    fun dateTimeError(dateText: String, timeText: String, zone: ZoneId): String? {
        if (dateText.isBlank()) return "请选择日期"
        if (parseDateTime(dateText, timeText, zone) == null) return "日期或时间格式不对"
        return null
    }

    // ---------------- 脏状态 ----------------

    /**
     * 保存意义上的一组值。初始快照在打开表单时取一次；比较时标题/备注 trim，
     * 区间关闭时结束值不参与（开了又关不算脏）。
     */
    data class EditorSnapshot(
        val title: String,
        val notes: String,
        val dueMillis: Long?,
        val dueText: String,
        val listUuid: String?,
        val important: Boolean,
        val urgent: Boolean,
        val reminderMinutes: Int,
        val repeatMode: String,
        val repeatWeekdays: Int,
        val repeatIntervalDays: Int,
        val repeatEndEpochDay: Long?,
        val repeatAutoSkip: Boolean,
        val rangeEnabled: Boolean,
        val rangeEndMillis: Long?,
        val rangeEndText: String
    ) {
        fun normalized(): List<Any?> = listOf(
            title.trim(),
            notes.trim(),
            dueMillis ?: dueText.trim(),
            listUuid ?: "",
            important,
            urgent,
            reminderMinutes,
            repeatMode,
            repeatWeekdays,
            repeatIntervalDays,
            repeatEndEpochDay ?: -1L,
            repeatAutoSkip,
            // 区间只通过保存结果参与比较：开了又关不算脏。
            if (rangeEnabled) (rangeEndMillis ?: rangeEndText.trim()) else ""
        )
    }

    fun isDirty(initial: EditorSnapshot, current: EditorSnapshot): Boolean =
        initial.normalized() != current.normalized()

    /** 主按钮可用性：标题非空、日期时间合法、重复与区间无错。 */
    fun canSave(
        title: String,
        dateTimeError: String?,
        repeatError: String?,
        rangeError: String?
    ): Boolean = title.isNotBlank() && dateTimeError == null && repeatError == null && rangeError == null
}
