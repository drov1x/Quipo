package app.quipo.core

import java.time.LocalDate
import kotlin.math.floor

// ---------------------------------------------------------------------------
// 习惯的共享纯函数（Desktop：UI / MCP / 提醒 / 统计同源）。
//
// 口径来自 tmp/F05-decision-final.md Q6/Q8/Q9：
//  - isDueOn = 未停用 && date >= startEpochDay &&（周几位图 或 每N天 floorMod）。
//  - 只有 repeatType 0（周几）/ 1（每 N 天）；未知类型不再被当间隔接受。
//  - 打卡只允许：未停用、start <= date <= today、当天应做。
//  - 统计：activeCount / dueToday / doneToday / checkedInToday / rate / 本周 / 近7天 /
//    最易掉链子前3 / 当前与最长连续（有效坚持日 = 当天至少一个当前未停用且应做的习惯有完成日志）。
// ---------------------------------------------------------------------------

const val HABIT_NOTE_MAX = 1000
const val HABIT_REPEAT_WEEKLY = 0
const val HABIT_REPEAT_INTERVAL = 1
const val HABIT_INTERVAL_MIN = 1
const val HABIT_INTERVAL_MAX = 90

private fun Merger.Entity.habitBool(name: String): Boolean = when (val value = data[name]) {
    is Boolean -> value
    is Number -> value.toInt() == 1
    else -> false
}

private fun Merger.Entity.habitInt(name: String, default: Int): Int =
    (data[name] as? Number)?.toInt() ?: default

/** archived 同时接受 Boolean（Android 旧数据）与 Number（0/1）。 */
fun habitArchived(habit: Merger.Entity): Boolean = habit.habitBool("archived")

fun habitRepeatType(habit: Merger.Entity): Int = habit.habitInt("repeatType", HABIT_REPEAT_WEEKLY)

fun habitWeekdays(habit: Merger.Entity): Int = habit.habitInt("weekdays", 0b1111111)

/** 间隔天数：旧数据 0/负数按 1（每天）保守读取；新写入由编辑器限制 1–90。 */
fun habitIntervalDays(habit: Merger.Entity): Int =
    habit.habitInt("intervalDays", 2).let { if (it <= 0) 1 else it }

fun habitStartEpochDay(habit: Merger.Entity): Long =
    (dataOf(habit, "startEpochDay") as? Number)?.toLong() ?: 0L

private fun dataOf(habit: Merger.Entity, name: String): Any? = habit.data[name]

fun habitName(habit: Merger.Entity): String =
    habit.data["name"]?.toString()?.ifBlank { "习惯" } ?: "习惯"

/** 习惯级备注：纯文本，缺省 ""（旧数据/旧备份兼容）。 */
fun habitNote(habit: Merger.Entity): String = habit.data["note"]?.toString() ?: ""

/** 备注的展示单行摘要；空备注返回 ""（UI 不占位）。 */
fun habitNoteSummary(habit: Merger.Entity): String =
    habitNote(habit).replace(Regex("\\s+"), " ").trim()

/**
 * 习惯在某天是否应做。
 *
 * 先判停用与开始日（两者都满足才继续），再按 repeatType：
 * 0 = 周几位图（bit0=周一）；1 = 每 N 天 floorMod。未知类型返回 false（不静默当间隔）。
 */
fun isHabitDueOn(habit: Merger.Entity, date: LocalDate): Boolean {
    if (habitArchived(habit)) return false
    if (date.toEpochDay() < habitStartEpochDay(habit)) return false
    return when (habitRepeatType(habit)) {
        HABIT_REPEAT_WEEKLY -> {
            val bit = date.dayOfWeek.value - 1
            (habitWeekdays(habit) shr bit) and 1 == 1
        }

        HABIT_REPEAT_INTERVAL -> {
            val interval = habitIntervalDays(habit).coerceIn(HABIT_INTERVAL_MIN, HABIT_INTERVAL_MAX)
            Math.floorMod(date.toEpochDay() - habitStartEpochDay(habit), interval.toLong()) == 0L
        }

        else -> false
    }
}

/**
 * 打卡/取消的合法性校验（Store 是最终校验，UI/MCP/提醒只做前置提示）。
 * @return 中文错误；null = 允许。
 */
fun habitCheckInError(habit: Merger.Entity, date: LocalDate, today: LocalDate): String? {
    if (habitArchived(habit)) return "习惯已停用，不能打卡"
    if (habitRepeatType(habit) != HABIT_REPEAT_WEEKLY && habitRepeatType(habit) != HABIT_REPEAT_INTERVAL) {
        return "习惯的重复类型无效，不能打卡"
    }
    if (date.toEpochDay() < habitStartEpochDay(habit)) return "该日期在习惯开始日之前，不能打卡"
    if (date.isAfter(today)) return "不能给未来日期打卡"
    if (!isHabitDueOn(habit, date)) return "该日期不是这个习惯的应做日，不能打卡"
    return null
}

/** habit_log 的 (habitUuid, epochDay) 集合；字段缺失时从 `habitUuid@epochDay` 的 id 反推。 */
fun habitLogDays(logs: List<Merger.Entity>): Set<Pair<String, Long>> = logs.mapNotNull { log ->
    if (log.deleted) return@mapNotNull null
    val habitUuid = log.data["habitUuid"]?.toString()
        ?: log.id.substringBefore('@').takeIf { it.isNotBlank() }
        ?: return@mapNotNull null
    val epochDay = (log.data["epochDay"] as? Number)?.toLong()
        ?: log.id.substringAfter('@', "").toLongOrNull()
        ?: return@mapNotNull null
    habitUuid to epochDay
}.toHashSet()

/** 完成率：无应做 → null；否则 done/due 百分数四舍五入到整数（floor(x+0.5)）。 */
fun habitRate(done: Int, due: Int): Int? =
    if (due <= 0) null else floor(done * 100.0 / due + 0.5).toInt()

data class HabitDayStat(val date: LocalDate, val due: Int, val done: Int) {
    val rate: Int? get() = habitRate(done, due)
}

data class HabitWorst(val habitId: String, val name: String, val due: Int, val done: Int) {
    val rate: Int get() = habitRate(done, due) ?: 100
}

data class HabitStats(
    val activeCount: Int,
    val dueToday: Int,
    val doneToday: Int,
    val checkedInToday: Int,
    val rate: Int?,
    val weekly: List<HabitDayStat>,
    val last7: List<HabitDayStat>,
    val worst3: List<HabitWorst>,
    val currentStreak: Int,
    val longestStreak: Int
) {
    val weeklyDue: Int get() = weekly.sumOf { it.due }
    val weeklyDone: Int get() = weekly.sumOf { it.done }
    val weeklyRate: Int? get() = habitRate(weeklyDone, weeklyDue)
    val last7Due: Int get() = last7.sumOf { it.due }
    val last7Done: Int get() = last7.sumOf { it.done }
    val last7Rate: Int? get() = habitRate(last7Done, last7Due)

    /** MCP `stats_overview.habits` / `stats_habits` 输出；保留旧字段名与含义。 */
    fun mcpFields(): LinkedHashMap<String, Any?> = linkedMapOf(
        "activeCount" to activeCount,
        "dueToday" to dueToday,
        "doneToday" to doneToday,
        "rate" to rate,
        "checkedInToday" to checkedInToday,
        "weeklyDue" to weeklyDue,
        "weeklyDone" to weeklyDone,
        "weeklyRate" to weeklyRate,
        "last7Due" to last7Due,
        "last7Done" to last7Done,
        "last7Rate" to last7Rate,
        "currentStreak" to currentStreak,
        "longestStreak" to longestStreak,
        "weekly" to weekly.map { linkedMapOf("date" to it.date.toString(), "due" to it.due, "done" to it.done, "rate" to it.rate) },
        "last7" to last7.map { linkedMapOf("date" to it.date.toString(), "due" to it.due, "done" to it.done, "rate" to it.rate) },
        "worst3" to worst3.map {
            linkedMapOf("habitId" to it.habitId, "name" to it.name, "due" to it.due, "done" to it.done, "rate" to it.rate)
        }
    )
}

/**
 * 共享习惯统计。全部按本地 civil date（epochDay），固定 today 便于测试。
 *
 * 近7天 = today-6..today；本周 = 自然周周一..today（未来日不进分母）。
 * 有效坚持日：当天至少一个**当前未停用且当天应做**的习惯有完成日志。
 */
fun computeHabitStats(
    habits: List<Merger.Entity>,
    logs: List<Merger.Entity>,
    today: LocalDate
): HabitStats {
    val active = habits.filter { !it.deleted && !habitArchived(it) }
    val logged = habitLogDays(logs)
    fun done(habit: Merger.Entity, date: LocalDate): Boolean = (habit.id to date.toEpochDay()) in logged
    fun dayStat(date: LocalDate): HabitDayStat {
        val due = active.filter { isHabitDueOn(it, date) }
        return HabitDayStat(date, due.size, due.count { done(it, date) })
    }

    val todayStat = dayStat(today)
    val weekStart = today.minusDays((today.dayOfWeek.value - 1).toLong())
    val weekly = generateSequence(weekStart) { it.plusDays(1) }
        .takeWhile { !it.isAfter(today) }
        .map { dayStat(it) }
        .toList()
    val last7 = (6 downTo 0).map { dayStat(today.minusDays(it.toLong())) }

    val worst = active.mapNotNull { habit ->
        var due = 0
        var done = 0
        last7.forEach { day ->
            if (isHabitDueOn(habit, day.date)) {
                due++
                if (done(habit, day.date)) done++
            }
        }
        if (due > 0 && done < due) HabitWorst(habit.id, habitName(habit), due, done) else null
    }.sortedWith(
        compareBy<HabitWorst> { it.rate }
            .thenByDescending { it.due }
            .thenBy { it.habitId }
    ).take(3)

    // 有效坚持日只可能落在“有日志的日期”上（日志是必要条件），不用从 1970 扫。
    val validDays = logged.map { it.second }.distinct().filter { epochDay ->
        val date = LocalDate.ofEpochDay(epochDay)
        if (date.isAfter(today)) return@filter false
        active.any { isHabitDueOn(it, date) && (it.id to epochDay) in logged }
    }.toSortedSet()

    var longest = 0
    var run = 0
    var previous: Long? = null
    validDays.forEach { day ->
        run = if (previous != null && day == previous!! + 1) run + 1 else 1
        if (run > longest) longest = run
        previous = day
    }

    var current = 0
    var cursor = if (today.toEpochDay() in validDays) today else today.minusDays(1)
    while (cursor.toEpochDay() in validDays) {
        current++
        cursor = cursor.minusDays(1)
    }

    return HabitStats(
        activeCount = active.size,
        dueToday = todayStat.due,
        doneToday = todayStat.done,
        checkedInToday = active.count { done(it, today) },
        rate = todayStat.rate,
        weekly = weekly,
        last7 = last7,
        worst3 = worst,
        currentStreak = current,
        longestStreak = longest
    )
}
