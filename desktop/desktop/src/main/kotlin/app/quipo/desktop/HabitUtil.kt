package app.quipo.desktop

import app.quipo.core.HabitStats
import app.quipo.core.Merger
import app.quipo.core.computeHabitStats
import app.quipo.core.habitLogDays
import app.quipo.core.habitNote
import app.quipo.core.habitNoteSummary
import java.time.LocalDate

// ---------------- 习惯字段（对齐 Android 的 habit 实体） ----------------
// 到期/停用/统计规则全部委托 core/HabitSchedule.kt（UI / MCP / 提醒同源）。

fun habitColorIndex(habit: Merger.Entity): Int =
    (habit.data["colorIndex"] as? Number)?.toInt() ?: 0

fun habitRemindMinute(habit: Merger.Entity): Int? =
    (habit.data["remindMinute"] as? Number)?.toInt()

fun habitRepeatType(habit: Merger.Entity): Int = app.quipo.core.habitRepeatType(habit)

fun habitWeekdays(habit: Merger.Entity): Int = app.quipo.core.habitWeekdays(habit)

fun habitIntervalDays(habit: Merger.Entity): Int = app.quipo.core.habitIntervalDays(habit)

fun habitStartEpochDay(habit: Merger.Entity): Long = app.quipo.core.habitStartEpochDay(habit)

fun habitArchived(habit: Merger.Entity): Boolean = app.quipo.core.habitArchived(habit)

fun habitName(habit: Merger.Entity): String = app.quipo.core.habitName(habit)

fun habitNoteText(habit: Merger.Entity): String = habitNote(habit)

fun habitNoteLine(habit: Merger.Entity): String = habitNoteSummary(habit)

/** 习惯在某天是否该出现（core 统一实现）。 */
fun isHabitDueOn(habit: Merger.Entity, date: LocalDate): Boolean =
    app.quipo.core.isHabitDueOn(habit, date)

/** 「每天 / 周一、三、五 / 每隔 N 天」的文字。 */
fun habitRepeatLabel(habit: Merger.Entity): String = when (habitRepeatType(habit)) {
    0 -> {
        val names = listOf("一", "二", "三", "四", "五", "六", "日")
        val picked = names.filterIndexed { index, _ -> (habitWeekdays(habit) shr index) and 1 == 1 }
        if (picked.size == 7) "每天" else "周" + picked.joinToString("、")
    }
    else -> "每隔 ${habitIntervalDays(habit)} 天"
}

fun formatMinuteOfDay(minute: Int): String =
    "%02d:%02d".format(minute / 60, minute % 60)

/** 解析习惯提醒 `HH:mm`；超出 0..1439 或格式不对返回 null（保存前防御）。 */
fun parseHabitRemindMinute(text: String): Int? {
    val parts = text.trim().split(":")
    if (parts.size != 2) return null
    val hour = parts[0].toIntOrNull() ?: return null
    val minute = parts[1].toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return hour * 60 + minute
}

// ---------------- 备忘字段 ----------------

fun memoText(memo: Merger.Entity): String = memo.data["text"]?.toString() ?: ""

fun memoTitle(memo: Merger.Entity): String = memo.data["title"]?.toString()?.trim().orEmpty()

fun memoRemindAt(memo: Merger.Entity): Long? =
    (memo.data["remindAt"] as? Number)?.toLong()

fun memoUpdatedAt(memo: Merger.Entity): Long =
    (memo.data["updatedAt"] as? Number)?.toLong() ?: 0L

private val mdHm = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")

fun formatMemoTime(millis: Long): String =
    java.time.Instant.ofEpochMilli(millis)
        .atZone(java.time.ZoneId.systemDefault())
        .format(mdHm)

/** 某天该做的习惯做完几个。 */
fun habitDoneCount(
    habits: List<Merger.Entity>,
    logs: List<Merger.Entity>,
    date: LocalDate,
    habitUuidToId: (String) -> String = { it }
): Int {
    val doneKeys = habitLogDays(logs)
    return habits.count { habit ->
        isHabitDueOn(habit, date) && (habit.id to date.toEpochDay()) in doneKeys
    }
}

/** UI 与 MCP 共用的统计结果。 */
fun habitStats(habits: List<Merger.Entity>, logs: List<Merger.Entity>, today: LocalDate): HabitStats =
    computeHabitStats(habits, logs, today)
