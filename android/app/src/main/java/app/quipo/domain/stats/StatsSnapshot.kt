package app.quipo.domain.stats

import app.quipo.data.Course
import app.quipo.data.Habit
import app.quipo.data.HabitLog
import app.quipo.data.PomodoroSession
import app.quipo.data.Task
import app.quipo.data.TaskOccurrence
import app.quipo.domain.Quadrant
import app.quipo.domain.TimetableSettings
import app.quipo.domain.isDueOn
import app.quipo.domain.occurrencesOn
import app.quipo.domain.quadrant
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.max

/**
 * 日程统计快照：一次全量扫描算好，UI 只读它。
 *
 * 纯 Kotlin（不碰 Room / Compose），可以单测，也可以和 PC 端用同一份数据对数。
 * 统计只在本地算，**不进同步**、不写库。
 */
data class StatsSnapshot(
    val generatedAt: Long,
    /** 今天：到期/完成/完成率/专注/逾期 */
    val today: TodayStats,
    /** 当前范围摘要：按任务行、每任务一次（对齐 Desktop M0）。 */
    val range: RangeStats,
    /** 昨天的到期/完成（对齐 Desktop M1 的“较昨日”）。 */
    val yesterday: YesterdayStats,
    /** 近 7 天（含今天），索引 0 = D-6，索引 6 = 今天 */
    val week: List<DayPoint>,
    /** 时段热力：7 行（周一…周日）× 24 列，值为「完成任务数」，统计近 [HEATMAP_DAYS] 天 */
    val heatmap: List<List<Int>>,
    val heatmapMax: Int,
    /** 未完成任务的四象限分布，百分比合计 100 */
    val quadrants: List<QuadrantSlice>,
    val overdue: OverdueStats,
    /** 未完成任务按「年龄」分档 */
    val ages: List<AgeBucket>,
    /** 最老的未完成任务已经放了几天 */
    val oldestUnfinishedDays: Int,
    /** 未完成任务里数量最多的前 3 个清单 */
    val listTop: List<ListSlice>,
    /** 准时完成率：只统计有 doneAt 且 30 天内的完成记录 */
    val onTime: OnTimeStats,
    val focus: FocusStats,
    /** 没有习惯数据时为 null（对应分组直接不显示） */
    val habits: HabitStats?,
    /** 没有课程数据时为 null */
    val timetable: TimetableStats?
) {
    /** 首页「我的一天」色块里那行钩子文案。 */
    val hookText: String
        get() {
            val done7 = week.sumOf { it.done }
            return "近 7 天完成 $done7 · 专注 ${focus.weekMinutes} 分钟 · 逾期 ${overdue.count} 项"
        }

    companion object {
        /** 时段热力统计最近多少天 */
        const val HEATMAP_DAYS = 28
    }
}

data class TodayStats(
    /** 今天到期的任务数（含已完成） */
    val due: Int,
    /** 其中已完成 */
    val done: Int,
    /** 今天完成、但不是今天到期的（只提示，不进分母） */
    val doneWithoutDue: Int,
    /** 今天开始的番茄数 */
    val focusSessions: Int,
    val focusMinutes: Int
) {
    /** 分母为 0 返回 null，界面显示 `—` */
    val rate: Float? get() = if (due <= 0) null else done.toFloat() / due
    /** 整数百分比（四舍五入），与 Desktop 的“较昨日”差值同口径。 */
    val percent: Int? get() = if (due <= 0) null else Math.round(done * 100f / due)
}

/** 当前范围摘要：任务行口径，重复任务只算 1 次（Desktop M0 同口径）。 */
data class RangeStats(val total: Int, val done: Int) {
    val pending: Int get() = (total - done).coerceAtLeast(0)
    /** 已完成占比（0–100，四舍五入）。 */
    val donePercent: Int get() = if (total <= 0) 0 else Math.round(done * 100f / total)
}

/** 昨天的到期/完成；口径与今天一致（occurrence 优先，普通任务按任务行）。 */
data class YesterdayStats(val due: Int, val done: Int) {
    val rate: Float? get() = if (due <= 0) null else done.toFloat() / due
    val percent: Int? get() = if (due <= 0) null else Math.round(done * 100f / due)
}

data class DayPoint(
    val epochDay: Long,
    val weekdayLabel: String,
    /** 当天到期的任务数 */
    val due: Int,
    /** 当天完成的任务数 */
    val done: Int,
    /** 当天新建的任务数 */
    val created: Int
)

data class QuadrantSlice(val quadrant: Quadrant, val count: Int, val percent: Int)

data class OverdueStats(
    /** 逾期条目数：重复任务按未完成 occurrence 逐条计，普通任务按任务行计。 */
    val count: Int,
    /** 逾期最久的那条已经过了几天 */
    val oldestDays: Int,
    /** 逾期最集中的清单（最多 2 个） */
    val byList: List<ListSlice>,
    /** 本周「逾期之后才完成」的数量，即本周清掉的欠账 */
    val clearedThisWeek: Int,
    /** 任务行口径：逾期任务数，重复任务只算 1 项。 */
    val taskCount: Int = 0,
    /** 重复任务的积压次数：PENDING 且 epochDay 早于今天的 occurrence 数。 */
    val backlog: Int = 0
)

data class AgeBucket(val label: String, val count: Int)

data class ListSlice(val name: String, val count: Int)

data class OnTimeStats(
    val onTime: Int,
    val late: Int,
    val windowDays: Int = 30
) {
    val total: Int get() = onTime + late
    val rate: Float? get() = if (total <= 0) null else onTime.toFloat() / total
}

data class FocusStats(
    val todaySessions: Int,
    val todayMinutes: Int,
    val weekSessions: Int,
    val weekMinutes: Int,
    /** 近 7 天每天的番茄数，索引 0 = D-6 */
    val last7: List<Int>,
    /** 近 7 天按专注分钟排的前 3 个任务 */
    val topTasks: List<TaskFocus>
)

data class TaskFocus(val title: String, val sessions: Int, val minutes: Int)

data class HabitStats(
    val currentStreak: Int,
    val longestStreak: Int,
    /** 今天「该做的习惯」完成数 / 总数 */
    val todayDone: Int,
    val todayDue: Int,
    /** 近 7 天「该做的次数」完成数 / 总数 */
    val weekDone: Int,
    val weekDue: Int,
    /** 近 7 天达成率最低的习惯（最多 3 个） */
    val worst: List<HabitRate>,
    /** 近 7 天每天的打卡数，索引 0 = D-6 */
    val last7: List<Int>
)

data class HabitRate(val name: String, val done: Int, val due: Int) {
    val rate: Float get() = if (due <= 0) 1f else done.toFloat() / due
}

data class TimetableStats(
    val weekSessions: Int,
    val weekMinutes: Int,
    val busiestDay: String?,
    val busiestDayCount: Int,
    /** 本周最早一节课的开始分钟（480 = 08:00） */
    val earliestMinute: Int?
)

/**
 * 算一份统计快照。
 *
 * @param nowMillis 以它为准算「今天」，测试里可以固定。
 * @param zone 日期归属用的时区，测试里固定成 Asia/Shanghai 保证结果稳定。
 */
fun computeStats(
    tasks: List<Task>,
    habits: List<Habit> = emptyList(),
    habitLogs: List<HabitLog> = emptyList(),
    sessions: List<PomodoroSession> = emptyList(),
    courses: List<Course> = emptyList(),
    timetable: TimetableSettings = TimetableSettings(),
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
    /**
     * 重复日程的 occurrence 快照（可选，尾部参数保持旧调用兼容）。
     *
     * 传空列表时与旧口径完全一致；有记录的任务改按 occurrence 统计，
     * 任务行只参与「每任务一次」的口径（四象限 / 清单占比 / 我的一天条数）。
     */
    occurrences: List<TaskOccurrence> = emptyList(),
    /**
     * F04：番茄统计的唯一口径（[computePomodoroStats] 的结果）。传入后「专注」卡片与
     * 今日专注数字全部由它映射，不再从 [sessions] 二次计算；为 null 时保留旧口径
     * （仅测试/旧调用兼容）。
     */
    pomodoroStats: PomodoroStats? = null,
    /** 已删除任务的 uuid（同步墓碑），用于把悬空 taskUuid 显示成「原日程已删除」。 */
    deletedTaskUuids: Set<String> = emptySet()
): StatsSnapshot {
    val todayDate = toDate(nowMillis, zone)
    val todayEpochDay = todayDate.toEpochDay()
    val todayStart = startOfDayMillis(todayDate, zone)
    val weekStartDate = todayDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val weekStartMillis = startOfDayMillis(weekStartDate, zone)
    val windowStart = todayDate.minusDays(6)

    fun dueDay(task: Task): LocalDate? = task.dueAt?.let { toDate(it, zone) }
    fun doneDay(task: Task): LocalDate? = task.doneAt?.let { toDate(it, zone) }

    /*
     * occurrence 口径（toPC §4.2）：
     * - 有 occurrence 记录的任务，其「到期/完成/逾期/准时」都按 occurrence 行算，任务行不再重复计入；
     * - 没有 occurrence 记录的任务（含非重复任务）完全沿用旧口径；
     * - 四象限 / 清单占比 / 我的一天条数这类「任务行」口径不展开 occurrence。
     */
    val taskById = tasks.associateBy { it.id }
    val occurrenceRows = occurrences.filter { it.taskId in taskById }
    val occurrenceTaskIds = occurrenceRows.map { it.taskId }.toHashSet()
    val plainTasks = tasks.filter { it.id !in occurrenceTaskIds }
    fun isDone(occurrence: TaskOccurrence): Boolean =
        occurrence.status == TaskOccurrence.STATUS_DONE
    fun occurrenceDoneDay(occurrence: TaskOccurrence): LocalDate? =
        occurrence.doneAt?.let { toDate(it, zone) }

    // ---------- 今天 ----------
    val todayOccurrences = occurrenceRows.filter { it.epochDay == todayEpochDay }
    val todayPlainDueTasks = plainTasks.filter { dueDay(it) == todayDate }
    val todayDueCount = todayOccurrences.size + todayPlainDueTasks.size
    val todayDoneCount = todayOccurrences.count { isDone(it) } + todayPlainDueTasks.count { it.done }
    val doneWithoutDue =
        occurrenceRows.count {
            isDone(it) && occurrenceDoneDay(it) == todayDate && it.epochDay != todayEpochDay
        } + plainTasks.count {
            it.done && doneDay(it) == todayDate && dueDay(it) != todayDate
        }
    val todayFocusSessions = sessions.filter { toDate(it.startedAt, zone) == todayDate }
    val todayStats = TodayStats(
        due = todayDueCount,
        done = todayDoneCount,
        doneWithoutDue = doneWithoutDue,
        focusSessions = pomodoroStats?.todayCount ?: todayFocusSessions.size,
        focusMinutes = pomodoroStats?.todayMinutes ?: todayFocusSessions.sumOf { it.minutes }
    )

    // ---------- 当前范围摘要 / 昨日对比 ----------
    val rangeStats = RangeStats(total = tasks.size, done = tasks.count { it.done })
    val yesterdayDate = todayDate.minusDays(1)
    val yesterdayEpochDay = yesterdayDate.toEpochDay()
    val yesterdayOccurrences = occurrenceRows.filter { it.epochDay == yesterdayEpochDay }
    val yesterdayPlainDue = plainTasks.filter { dueDay(it) == yesterdayDate }
    val yesterdayStats = YesterdayStats(
        due = yesterdayOccurrences.size + yesterdayPlainDue.size,
        done = yesterdayOccurrences.count { isDone(it) } + yesterdayPlainDue.count { it.done }
    )

    // ---------- 近 7 天 ----------
    val week = (0..6).map { offset ->
        val date = windowStart.plusDays(offset.toLong())
        val epochDay = date.toEpochDay()
        val due = occurrenceRows.count { it.epochDay == epochDay } +
            plainTasks.count { dueDay(it) == date }
        val done = occurrenceRows.count { isDone(it) && occurrenceDoneDay(it) == date } +
            plainTasks.count { task ->
                doneDay(task) == date || (task.done && task.doneAt == null && dueDay(task) == date)
            }
        val created = tasks.count { toDate(it.createdAt, zone) == date }
        DayPoint(
            epochDay = date.toEpochDay(),
            weekdayLabel = weekdayLabel(date),
            due = due,
            done = done,
            created = created
        )
    }

    // ---------- 时段热力（近 4 周完成时间分布）----------
    val heatmapStart = todayDate.minusDays((StatsSnapshot.HEATMAP_DAYS - 1).toLong())
    val heatmap = MutableList(7) { MutableList(24) { 0 } }
    fun addHeat(day: LocalDate, hour: Int) {
        if (day.isBefore(heatmapStart) || day.isAfter(todayDate)) return
        heatmap[day.dayOfWeek.value - 1][hour] = heatmap[day.dayOfWeek.value - 1][hour] + 1
    }
    occurrenceRows.forEach { occurrence ->
        if (!isDone(occurrence)) return@forEach
        val at = occurrence.doneAt ?: return@forEach
        addHeat(toDate(at, zone), toDateTime(at, zone).hour)
    }
    plainTasks.forEach { task ->
        if (!task.done) return@forEach
        val at = task.doneAt ?: return@forEach
        addHeat(toDate(at, zone), toDateTime(at, zone).hour)
    }
    val heatmapMax = heatmap.maxOfOrNull { row -> row.max() } ?: 0

    // ---------- 四象限（只算未完成）----------
    val pending = tasks.filter { !it.done }
    val quadTotal = pending.size
    val quadCounts = Quadrant.entries.map { q -> q to pending.count { it.quadrant() == q } }
    var remainingPercent = 100
    val quadrants = quadCounts.mapIndexed { index, (q, count) ->
        val percent = when {
            quadTotal <= 0 -> 0
            index == quadCounts.lastIndex -> max(0, remainingPercent)
            else -> Math.round(count * 100f / quadTotal)
        }
        if (index != quadCounts.lastIndex) remainingPercent -= percent
        QuadrantSlice(q, count, percent)
    }

    // ---------- 逾期 ----------
    val overdueOccurrences = occurrenceRows.filter {
        it.status == TaskOccurrence.STATUS_PENDING && it.epochDay < todayEpochDay
    }
    val overdueTasks = plainTasks.filter { task ->
        !task.done && task.dueAt != null && task.dueAt < todayStart
    }
    val oldestOverdueDays = maxOf(
        overdueOccurrences.maxOfOrNull { (todayEpochDay - it.epochDay).toInt() } ?: 0,
        overdueTasks.mapNotNull { dueDay(it) }
            .minOrNull()
            ?.let { ChronoUnit.DAYS.between(it, todayDate).toInt() }
            ?: 0
    )
    // 两个来源的同名清单必须相加：Map + Map 会让后者覆盖前者（收件箱 2 条 occurrence + 1 条普通任务曾只剩 1）。
    val overdueByListCounts = overdueOccurrences
        .groupingBy { taskById[it.taskId]?.listName?.ifBlank { "收件箱" } ?: "收件箱" }
        .eachCount()
        .toMutableMap()
    overdueTasks.groupBy { it.listName.ifBlank { "收件箱" } }
        .forEach { (name, list) -> overdueByListCounts[name] = (overdueByListCounts[name] ?: 0) + list.size }
    val overdueByList = overdueByListCounts
        .map { (name, count) -> ListSlice(name, count) }
        .sortedWith(compareByDescending<ListSlice> { it.count }.thenBy { it.name })
        .take(2)
    val clearedThisWeek =
        occurrenceRows.count {
            isDone(it) && it.doneAt != null && it.doneAt >= weekStartMillis && it.doneAt > it.scheduledAt
        } + plainTasks.count { task ->
            task.done && task.doneAt != null && task.doneAt >= weekStartMillis &&
                task.dueAt != null && task.doneAt > task.dueAt
        }
    val overdue = OverdueStats(
        count = overdueOccurrences.size + overdueTasks.size,
        oldestDays = oldestOverdueDays,
        byList = overdueByList,
        clearedThisWeek = clearedThisWeek,
        taskCount = overdueOccurrences.map { it.taskId }.toSet().size + overdueTasks.size,
        backlog = overdueOccurrences.size
    )

    // ---------- 任务年龄 ----------
    val ageBuckets = listOf(
        "今天加的" to pending.count { ageDays(it, todayDate, zone) <= 0 },
        "2–7 天" to pending.count { ageDays(it, todayDate, zone) in 1..6 },
        "8–30 天" to pending.count { ageDays(it, todayDate, zone) in 7..29 },
        "超过 30 天" to pending.count { ageDays(it, todayDate, zone) >= 30 }
    ).map { (label, count) -> AgeBucket(label, count) }
    val oldestUnfinishedDays = pending.maxOfOrNull { ageDays(it, todayDate, zone) } ?: 0

    // ---------- 清单占比 Top3（未完成）----------
    val listTop = pending
        .groupBy { it.listName.ifBlank { "收件箱" } }
        .map { (name, list) -> ListSlice(name, list.size) }
        .sortedWith(compareByDescending<ListSlice> { it.count }.thenBy { it.name })
        .take(3)

    // ---------- 准时完成率（近 30 天有 doneAt 的记录）----------
    val onTimeWindowStart = todayDate.minusDays(29)
    var onTime = 0
    var late = 0
    occurrenceRows.forEach { occurrence ->
        if (!isDone(occurrence) || occurrence.doneAt == null) return@forEach
        val d = toDate(occurrence.doneAt, zone)
        if (d.isBefore(onTimeWindowStart) || d.isAfter(todayDate)) return@forEach
        if (occurrence.doneAt <= occurrence.scheduledAt) onTime++ else late++
    }
    plainTasks.forEach { task ->
        if (!task.done || task.doneAt == null || task.dueAt == null) return@forEach
        val d = toDate(task.doneAt, zone)
        if (d.isBefore(onTimeWindowStart) || d.isAfter(todayDate)) return@forEach
        if (task.doneAt <= task.dueAt) onTime++ else late++
    }

    // ---------- 专注 ----------
    val focus = if (pomodoroStats != null) {
        val titleByUuid = tasks.associate { it.uuid to it.title }
        FocusStats(
            todaySessions = pomodoroStats.todayCount,
            todayMinutes = pomodoroStats.todayMinutes,
            weekSessions = pomodoroStats.weekCount,
            weekMinutes = pomodoroStats.weekMinutes,
            last7 = pomodoroStats.last7Counts,
            topTasks = pomodoroStats.topTasks7.map {
                TaskFocus(
                    title = pomodoroTaskLabel(it.taskUuid, titleByUuid, deletedTaskUuids),
                    sessions = it.count,
                    minutes = it.minutes
                )
            }
        )
    } else {
        val focusLast7 = (0..6).map { offset ->
            val date = windowStart.plusDays(offset.toLong())
            sessions.count { toDate(it.startedAt, zone) == date }
        }
        val weekSessions = sessions.filter { it.startedAt >= weekStartMillis }
        val focusWindowStartMillis = weekStartMillis.coerceAtMost(startOfDayMillis(windowStart, zone))
        val titleById = tasks.associate { it.id to it.title }
        val focusTop = sessions
            .filter { it.startedAt >= focusWindowStartMillis }
            .groupBy { it.taskId }
            .map { (taskId, list) ->
                TaskFocus(
                    title = taskId?.let { titleById[it] } ?: "未绑定任务",
                    sessions = list.size,
                    minutes = list.sumOf { it.minutes }
                )
            }
            .sortedWith(compareByDescending<TaskFocus> { it.minutes }.thenBy { it.title })
            .take(3)
        FocusStats(
            todaySessions = todayStats.focusSessions,
            todayMinutes = todayStats.focusMinutes,
            weekSessions = weekSessions.size,
            weekMinutes = weekSessions.sumOf { it.minutes },
            last7 = focusLast7,
            topTasks = focusTop
        )
    }

    // ---------- 习惯 ----------
    val habits = computeHabitSnapshotStats(habits, habitLogs, todayDate, windowStart)

    // ---------- 课表 ----------
    val timetableStats = computeTimetableStats(
        courses,
        timetable,
        todayDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    )

    return StatsSnapshot(
        generatedAt = nowMillis,
        today = todayStats,
        range = rangeStats,
        yesterday = yesterdayStats,
        week = week,
        heatmap = heatmap.map { it.toList() },
        heatmapMax = heatmapMax,
        quadrants = quadrants,
        overdue = overdue,
        ages = ageBuckets,
        oldestUnfinishedDays = oldestUnfinishedDays,
        listTop = listTop,
        onTime = OnTimeStats(onTime = onTime, late = late),
        focus = focus,
        habits = habits,
        timetable = timetableStats
    )
}

private fun computeHabitSnapshotStats(
    habits: List<Habit>,
    habitLogs: List<HabitLog>,
    today: LocalDate,
    windowStart: LocalDate
): HabitStats? {
    val items = habits.map {
        HabitStatItem(it.id, it.name, it.archived, it.repeatType, it.weekdays, it.intervalDays, it.startEpochDay)
    }
    val result = computeHabitStats(items, habitLogs.map { it.habitId to it.epochDay }.toSet(), today)
    if (result.activeCount == 0) return null
    return HabitStats(
        currentStreak = result.currentStreak,
        longestStreak = result.longestStreak,
        todayDone = result.doneToday,
        todayDue = result.dueToday,
        weekDone = result.weekDone,
        weekDue = result.weekDue,
        worst = result.worst.map { HabitRate(it.name, it.done, it.due) },
        last7 = result.last7
    )
}

private fun computeTimetableStats(
    courses: List<Course>,
    timetable: TimetableSettings,
    monday: LocalDate
): TimetableStats? {
    // F06 Q4：口径抽到 domain.TimetableLoad（与 AI/MCP 投影共用同一纯计算与并列规则）
    val load = app.quipo.domain.timetableLoad(courses, timetable, monday) ?: return null
    return TimetableStats(
        weekSessions = load.weekSessions,
        weekMinutes = load.weekMinutes,
        busiestDay = load.busiestWeekday?.let { weekdayLabel(monday.plusDays((it - 1).toLong())) },
        busiestDayCount = load.busiestDayCount,
        earliestMinute = load.earliestMinute
    )
}

// ---------------- 小工具 ----------------

private fun toDate(millis: Long, zone: ZoneId): LocalDate =
    Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()

private fun toDateTime(millis: Long, zone: ZoneId): java.time.LocalDateTime =
    Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime()

private fun startOfDayMillis(date: LocalDate, zone: ZoneId): Long =
    date.atStartOfDay(zone).toInstant().toEpochMilli()

private fun ageDays(task: Task, today: LocalDate, zone: ZoneId): Int =
    ChronoUnit.DAYS.between(toDate(task.createdAt, zone), today).toInt()

private fun weekdayLabel(date: LocalDate): String =
    listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[date.dayOfWeek.value - 1]

/** 比例格式化：分母为 0 时给 `—`（不显示 0% / NaN）。 */
fun formatRate(rate: Float?): String = if (rate == null) "—" else "${Math.round(rate * 100)}%"

/** 分钟数格式化：`1 小时 25 分` / `25 分钟`。 */
fun formatMinutes(minutes: Int): String = when {
    minutes <= 0 -> "0 分钟"
    minutes < 60 -> "$minutes 分钟"
    minutes % 60 == 0 -> "${minutes / 60} 小时"
    else -> "${minutes / 60} 小时 ${minutes % 60} 分"
}
