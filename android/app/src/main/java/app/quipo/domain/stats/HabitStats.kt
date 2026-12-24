package app.quipo.domain.stats

import app.quipo.data.Habit
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlin.math.floor
import kotlin.math.max

/**
 * 习惯应做/统计的唯一语义来源（F05 Q6/Q8/Q9）。
 *
 * 纯 Kotlin、无 Android 依赖：备忘页、总统计、AI/MCP 统计都必须调用这里，
 * 不允许各写一份重复规则。
 */

/** 习惯的统计输入，两端/各层把实体映射成它。 */
data class HabitStatItem<K>(
    val key: K,
    val name: String,
    val archived: Boolean,
    val repeatType: Int,
    val weekdays: Int,
    val intervalDays: Int,
    val startEpochDay: Long
)

/** 某习惯某天是否应做：先排除停用和开始日前，再按 0=周几 / 1=每 N 天。 */
fun isHabitDueOn(
    archived: Boolean,
    repeatType: Int,
    weekdays: Int,
    intervalDays: Int,
    startEpochDay: Long,
    date: LocalDate
): Boolean {
    if (archived) return false
    val epochDay = date.toEpochDay()
    if (epochDay < startEpochDay) return false
    return when (repeatType) {
        Habit.REPEAT_WEEKLY -> {
            val bit = date.dayOfWeek.value - 1 // 周一 = 0
            (weekdays shr bit) and 1 == 1
        }
        Habit.REPEAT_INTERVAL -> {
            // 只接受 1..90；未知/脏数据保守视为不可应做，不能被当成间隔默默接受。
            if (intervalDays !in 1..90) return false
            Math.floorMod(epochDay - startEpochDay, intervalDays.toLong()) == 0L
        }
        else -> false
    }
}

/** 是否允许在 [date] 打卡/取消：未停用、start<=date<=today、且当天应做。 */
fun isHabitCheckableOn(item: HabitStatItem<*>, date: LocalDate, today: LocalDate): Boolean {
    if (item.archived) return false
    val epochDay = date.toEpochDay()
    if (epochDay < item.startEpochDay || epochDay > today.toEpochDay()) return false
    return isHabitDueOn(item.archived, item.repeatType, item.weekdays, item.intervalDays, item.startEpochDay, date)
}

data class HabitRateStat(val name: String, val done: Int, val due: Int) {
    val rate: Double get() = if (due <= 0) 1.0 else done.toDouble() / due
}

data class HabitStatsResult(
    val activeCount: Int,
    val dueToday: Int,
    val doneToday: Int,
    /** 未停用习惯中今天有日志的个数，不要求今天应做；与 [doneToday] 分开。 */
    val checkedInToday: Int,
    /** 今日完成率整数（四舍五入）；无应做为 null。 */
    val rateToday: Int?,
    val currentStreak: Int,
    val longestStreak: Int,
    /** 自然周周一..今天 */
    val weekDue: Int,
    val weekDone: Int,
    /** 近 7 天 today-6..today */
    val last7Due: Int,
    val last7Done: Int,
    val last7: List<Int>,
    val worst: List<HabitRateStat>
)

fun ratePercent(done: Int, due: Int): Int? =
    if (due <= 0) null else floor(done * 100.0 / due + 0.5).toInt()

/**
 * 一份共享统计结果。
 *
 * - 有效完成 = 该习惯当天未停用、当天应做、且 date<=today 的日志；
 * - checkedInToday 只要求未停用且今天有日志（可以大于 doneToday）；
 * - 连续天数按「有效坚持日」的自然日连续：今天没完成不打断，从昨天起算。
 */
fun <K> computeHabitStats(
    items: List<HabitStatItem<K>>,
    logged: Set<Pair<K, Long>>,
    today: LocalDate
): HabitStatsResult {
    val todayEpoch = today.toEpochDay()
    val byKey = items.associateBy { it.key }
    val active = items.filter { !it.archived }

    fun dueOn(item: HabitStatItem<K>, date: LocalDate): Boolean = isHabitDueOn(
        item.archived, item.repeatType, item.weekdays, item.intervalDays, item.startEpochDay, date
    )

    fun doneOn(item: HabitStatItem<K>, date: LocalDate): Boolean =
        date.toEpochDay() <= todayEpoch && (item.key to date.toEpochDay()) in logged && dueOn(item, date)

    // 有效坚持日：至少一个当前未停用、当天应做的习惯当天有完成日志。
    val validDays = logged.asSequence()
        .filter { (key, day) -> day <= todayEpoch }
        .mapNotNull { (key, day) ->
            val item = byKey[key] ?: return@mapNotNull null
            val date = LocalDate.ofEpochDay(day)
            if (!item.archived && dueOn(item, date)) day else null
        }
        .toSortedSet()

    // 当前连续：今天没打卡不罚站，从昨天起算。
    var cursor = if (todayEpoch in validDays) todayEpoch else todayEpoch - 1
    var currentStreak = 0
    while (cursor in validDays) {
        currentStreak++
        cursor--
    }

    var longest = 0
    var run = 0
    var previous: Long? = null
    validDays.forEach { day ->
        run = if (previous != null && day == previous!! + 1) run + 1 else 1
        longest = max(longest, run)
        previous = day
    }

    val windowDays = (0..6).map { today.minusDays((6 - it).toLong()) }
    val weekStart = today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
    val weekDays = generateSequence(weekStart) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }.toList()

    fun dueCount(date: LocalDate): Int = active.count { dueOn(it, date) }
    fun doneCount(date: LocalDate): Int = active.count { doneOn(it, date) }

    val dueToday = dueCount(today)
    val doneToday = doneCount(today)
    val checkedInToday = active.count { (it.key to todayEpoch) in logged }
    val last7 = windowDays.map { doneCount(it) }
    val last7Due = windowDays.sumOf { dueCount(it) }
    val last7Done = last7.sum()
    val weekDue = weekDays.sumOf { dueCount(it) }
    val weekDone = weekDays.sumOf { doneCount(it) }

    val worst = active.map { habit ->
        val due = windowDays.count { dueOn(habit, it) }
        val done = windowDays.count { date -> doneOn(habit, date) }
        HabitRateStat(habit.name, done, due)
    }
        .filter { it.due > 0 && it.done < it.due }
        .sortedWith(
            compareBy<HabitRateStat> { it.rate }
                .thenByDescending { it.due }
                .thenBy { it.name }
        )
        .take(3)

    return HabitStatsResult(
        activeCount = active.size,
        dueToday = dueToday,
        doneToday = doneToday,
        checkedInToday = checkedInToday,
        rateToday = ratePercent(doneToday, dueToday),
        currentStreak = currentStreak,
        longestStreak = longest,
        weekDue = weekDue,
        weekDone = weekDone,
        last7Due = last7Due,
        last7Done = last7Done,
        last7 = last7,
        worst = worst
    )
}
