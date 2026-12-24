package app.quipo.domain.stats

import app.quipo.domain.Today
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * 番茄/专注统计的唯一计算源（`tmp/F04-stats-sync-design.md` §1.1/§5）。
 *
 * UI、小组件、MCP 都必须调用这里，**不得**再从原始 `pomodoro_sessions` 计算。
 * 输入是全部未删除的贡献（本地 + 各设备同步来的）；`d(c)=epochDay`，`m(c)=minutes`。
 *
 * 口径：
 * - 只统计自然完成的工作轮（贡献本身只由自然完成产生）；休息/跳过/取消/重置不入账；
 * - `minutes` 是设定专注时长，不是墙钟；跨午夜记开始日；
 * - 今天/本周（周一起）/本月（1 日起）以**查看端当前本地日**为锚点；
 * - `d > today`（时钟偏差到未来）不计入周期窗口，但仍计入累计/最近记录。
 */
data class PomodoroStats(
    val today: LocalDate,
    val todayCount: Int,
    val todayMinutes: Int,
    val weekCount: Int,
    val weekMinutes: Int,
    val monthCount: Int,
    val monthMinutes: Int,
    /** 本月分钟 / 已过天数（含今天，至少 1）。 */
    val monthDailyAverageMinutes: Int,
    /** 目标进度：`min(todayCount, GOAL_TARGET)`。 */
    val goalProgress: Int,
    /** 近 7 天（旧→新，最后一个是今天）。 */
    val last7: List<PomodoroDay>,
    /** 近 28 天（旧→新，最后一个是今天）。 */
    val last28: List<PomodoroDay>,
    /** 连续专注天数：从今天（今天没有则昨天）起算。 */
    val streakDays: Int,
    val longestStreakDays: Int,
    val totalCount: Int,
    val totalMinutes: Int,
    /** 近 28 天 24 小时分布。 */
    val hours: List<Int>,
    /** 峰值小时，并列取最小；没有记录为 null。 */
    val peakHour: Int?,
    /** 近 28 天按分钟 Top10。 */
    val topTasks28: List<PomodoroTaskTotal>,
    /** 近 7 天按分钟 Top3。 */
    val topTasks7: List<PomodoroTaskTotal>,
    /** 最近 30 条（新→旧）。 */
    val recent30: List<PomodoroContribution>,
    /** 最近 4 条（新→旧）。 */
    val recent4: List<PomodoroContribution>,
    /** 按任务的累计（全部贡献，分钟倒序）。 */
    val byTask: List<PomodoroTaskTotal>
) {
    val last7Counts: List<Int> get() = last7.map { it.count }

    companion object {
        /** 目标格数（Desktop 固定 4 格，Android 补齐）。 */
        const val GOAL_TARGET = 4

        val EMPTY = PomodoroStats(
            today = LocalDate.ofEpochDay(0),
            todayCount = 0, todayMinutes = 0, weekCount = 0, weekMinutes = 0,
            monthCount = 0, monthMinutes = 0, monthDailyAverageMinutes = 0,
            goalProgress = 0, last7 = emptyList(), last28 = emptyList(),
            streakDays = 0, longestStreakDays = 0, totalCount = 0, totalMinutes = 0,
            hours = List(24) { 0 }, peakHour = null, topTasks28 = emptyList(),
            topTasks7 = emptyList(), recent30 = emptyList(), recent4 = emptyList(),
            byTask = emptyList()
        )
    }
}

/** 一天（或一个 28 天格）的聚合。 */
data class PomodoroDay(
    val epochDay: Long,
    val date: LocalDate,
    val count: Int,
    val minutes: Int
)

/** 按任务聚合（[taskUuid] 为 null 表示自由专注）。 */
data class PomodoroTaskTotal(
    val taskUuid: String?,
    val count: Int,
    val minutes: Int
)

/** 便捷入口：给定「现在」和时区。 */
fun computePomodoroStats(
    contributions: List<PomodoroContribution>,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault()
): PomodoroStats = computePomodoroStats(
    contributions,
    Today.dateOf(nowMillis, zone)
)

/**
 * 主入口：给定查看端本地「今天」。
 */
fun computePomodoroStats(
    contributions: List<PomodoroContribution>,
    today: LocalDate
): PomodoroStats {
    // 异常/损坏贡献（分钟非正）不参与任何统计；与 Desktop 同一口径。
    val valid = contributions.filter { it.minutes > 0 }
    val todayE = today.toEpochDay()
    val weekStartE = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toEpochDay()
    val monthStartE = today.withDayOfMonth(1).toEpochDay()

    fun inWeek(c: PomodoroContribution) = c.epochDay in weekStartE..todayE
    fun inMonth(c: PomodoroContribution) = c.epochDay in monthStartE..todayE
    fun countOf(list: List<PomodoroContribution>) = list.sumOf { it.count }
    fun minutesOf(list: List<PomodoroContribution>) = list.sumOf { it.minutes }

    val todayList = valid.filter { it.epochDay == todayE }
    val weekList = valid.filter(::inWeek)
    val monthList = valid.filter(::inMonth)

    // 近 7 / 28 天：按 epochDay 聚合成固定长度的窗口（没有记录补 0）
    fun window(days: Int): List<PomodoroDay> {
        val start = todayE - (days - 1)
        val byDay = valid
            .filter { it.epochDay in start..todayE }
            .groupBy { it.epochDay }
        return (0 until days).map { i ->
            val e = start + i
            val list = byDay[e].orEmpty()
            PomodoroDay(e, LocalDate.ofEpochDay(e), countOf(list), minutesOf(list))
        }
    }

    // 连续天数：有记录的去重日集合
    val activeDays = valid.filter { it.count > 0 }.map { it.epochDay }.toSortedSet()
    fun streakFrom(startE: Long): Int {
        var d = startE
        var n = 0
        while (activeDays.contains(d)) {
            n++
            d--
        }
        return n
    }

    val streakDays = if (activeDays.contains(todayE)) streakFrom(todayE) else streakFrom(todayE - 1)
    var longest = 0
    var run = 0
    var prev: Long? = null
    for (d in activeDays) {
        run = if (prev != null && d == prev + 1) run + 1 else 1
        if (run > longest) longest = run
        prev = d
    }

    // 近 28 天的 24 小时分布与峰值
    val last28Start = todayE - 27
    val hours = MutableList(24) { 0 }
    valid.filter { it.epochDay in last28Start..todayE }.forEach { c ->
        hours[c.hour] += c.count
    }
    val peakHour = hours.indices.filter { hours[it] > 0 }.maxByOrNull { hours[it] }

    fun topTasks(days: Int, limit: Int): List<PomodoroTaskTotal> {
        val start = todayE - (days - 1)
        return valid
            .filter { it.epochDay in start..todayE }
            .groupBy { it.taskUuid }
            .map { (uuid, list) -> PomodoroTaskTotal(uuid, countOf(list), minutesOf(list)) }
            // 契约：并列只按 minutes desc → taskUuid asc；不附加 count 键（与 Desktop 一致）。
            .sortedWith(compareByDescending<PomodoroTaskTotal> { it.minutes }
                .thenBy { it.taskUuid ?: "" })
            .take(limit)
    }

    val recent = valid.sortedWith(
        compareByDescending<PomodoroContribution> { it.startedAt }.thenByDescending { it.id }
    )

    val monthDays = today.dayOfMonth.coerceAtLeast(1)
    val monthMinutes = minutesOf(monthList)

    return PomodoroStats(
        today = today,
        todayCount = countOf(todayList),
        todayMinutes = minutesOf(todayList),
        weekCount = countOf(weekList),
        weekMinutes = minutesOf(weekList),
        monthCount = countOf(monthList),
        monthMinutes = monthMinutes,
        monthDailyAverageMinutes = monthMinutes / monthDays,
        goalProgress = countOf(todayList).coerceAtMost(PomodoroStats.GOAL_TARGET),
        last7 = window(7),
        last28 = window(28),
        streakDays = streakDays,
        longestStreakDays = longest,
        totalCount = countOf(valid),
        totalMinutes = minutesOf(valid),
        hours = hours,
        peakHour = peakHour,
        topTasks28 = topTasks(28, 10),
        topTasks7 = topTasks(7, 3),
        recent30 = recent.take(30),
        recent4 = recent.take(4),
        byTask = valid.groupBy { it.taskUuid }
            .map { (uuid, list) -> PomodoroTaskTotal(uuid, countOf(list), minutesOf(list)) }
            .sortedWith(compareByDescending<PomodoroTaskTotal> { it.minutes }.thenBy { it.taskUuid ?: "" })
    )
}

/**
 * 目标进度（4 格）作为统计并集里 Desktop 独有的一项：Android 页面/小组件可直接用
 * [PomodoroStats.goalProgress]；这里再给一个只算格数的便捷函数。
 */
fun pomodoroGoalProgress(contributions: List<PomodoroContribution>, today: LocalDate): Int =
    contributions.filter { it.minutes > 0 && it.epochDay == today.toEpochDay() }
        .sumOf { it.count }
        .coerceAtMost(PomodoroStats.GOAL_TARGET)

/**
 * 任务显示名（§5）：
 * - 无任务 → 自由专注；
 * - 任务存在 → 当前标题（改名实时反映）；
 * - 有墓碑/已删 → 原日程已删除；
 * - 其它（还没同步到）→ 日程未同步。
 */
fun pomodoroTaskLabel(
    taskUuid: String?,
    titleByUuid: Map<String, String>,
    deletedUuids: Set<String> = emptySet()
): String = when {
    taskUuid == null -> "自由专注"
    titleByUuid[taskUuid] != null -> titleByUuid.getValue(taskUuid)
    taskUuid in deletedUuids -> "原日程已删除"
    else -> "日程未同步"
}
