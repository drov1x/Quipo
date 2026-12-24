package app.quipo.desktop

import app.quipo.core.Merger
import app.quipo.core.RepeatRule
import app.quipo.core.occurrenceDoneAt
import app.quipo.core.occurrenceEpochDay
import app.quipo.core.occurrenceScheduledAt
import app.quipo.core.occurrenceStatus
import app.quipo.core.occurrenceTaskUuid
import app.quipo.core.repeatMode
import java.time.Instant
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt

/**
 * 重复日程 occurrence 口径的统计辅助（纯函数，便于单测）。
 *
 * 口径（ToA §5 统一公式）：
 *  - 有 occurrence 历史或 `repeatMode != NONE` 的任务按 occurrence 算；其余任务沿用任务行旧口径。
 *  - 某天到期 = 该日 `epochDay` 的 occurrence 数（PENDING/DONE/SKIPPED 都算应做）。
 *  - 某天完成 = `DONE` 且 `doneAt` 的本地日期在该日的 occurrence 数；`SKIPPED` 不计完成。
 *  - 今天完成率分母只算今天到期；提前完成的未来期只进 `doneAt` 当天的完成数。
 *  - 逾期/积压 = `PENDING` 且 `epochDay < 今天`。
 *  - 四象限 / 清单占比 / 我的一天条数仍按任务行、每任务一次（不在此文件展开）。
 */

/** 今日完成率（普通任务与重复 occurrence 混合后的结果）。 */
internal data class TodayStat(
    val due: Int,
    val done: Int,
    val rate: Int?,
    /** 今天完成、但不是今天到期的（只提示，不进分母）。 */
    val extraDone: Int,
    val yesterdayRate: Int?,
    /** 昨日到期/完成数：只用于「较昨日」说明，不参与完成率计算。 */
    val yesterdayDone: Int = 0,
    val yesterdayDue: Int = 0
)

/** 近 7 天中的一天。[created] 是当天新建任务数（任务行口径，与 Android DayPoint 一致）。 */
internal data class DayTrend(val day: LocalDate, val due: Int, val done: Int, val created: Int = 0)

/**
 * 近 7 天趋势里的“最佳日”：完成数最高的一天。
 * 并列时取**最早的一天**（与列表时间顺序一致，结果确定）；全为 0 时仍返回最早一天，由调用方决定是否展示。
 */
internal fun bestTrendDay(trend: List<DayTrend>): DayTrend? =
    trend.fold<DayTrend, DayTrend?>(null) { best, item ->
        if (best == null || item.done > best.done) item else best
    }

/** 逾期卡片数据。 */
internal data class OverdueStat(
    /** 逾期条目数：普通任务按任务行、重复任务按未完成 occurrence 逐条。 */
    val count: Int,
    /** 逾期最久的天数（普通任务按 due 日、重复任务按最早逾期 epochDay）。 */
    val oldestDays: Int,
    /** 任务行口径的逾期任务数：重复任务只算 1 项。 */
    val taskCount: Int = count,
    /** 重复任务的积压次数：PENDING 且 epochDay 早于今天的 occurrence 数。 */
    val backlog: Int = 0
)

/** 未完成任务年龄分档（口径与 Android 一致）。 */
internal data class AgeBucket(val label: String, val count: Int)

/**
 * Android 独有、Desktop 补齐的日程统计指标（D7 并集；口径与 Android `StatsSnapshot` 一致）：
 * - [heatmap]：近 28 天完成记录按完成时间（本地时区）的星期×小时计数，7 行（周一…周日）× 24 列；
 * - [clearedThisWeek]：本自然周（周一起）完成且完成时间晚于原到期/计划时间的条数；
 * - [overdueByList]：逾期按清单聚合，取前 2；
 * - [oldestUnfinishedDays]：未完成任务行按 createdAt 的最大日龄；
 * - [ageBuckets]：未完成任务按创建日龄分档；
 * - [onTime]/[late]：近 30 天有 doneAt 的完成记录，occurrence 比较 scheduledAt、普通任务比较 dueAt。
 */
internal data class AgendaInsights(
    val heatmap: List<List<Int>>,
    val heatmapMax: Int,
    val clearedThisWeek: Int,
    val overdueByList: List<Pair<String, Int>>,
    val oldestUnfinishedDays: Int,
    val ageBuckets: List<AgeBucket>,
    val onTime: Int,
    val late: Int
) {
    val onTimeRate: Int?
        get() = if (onTime + late == 0) null else (onTime * 100f / (onTime + late)).roundToInt()
}

/** 见 [AgendaInsights] 的口径说明。 */
internal fun agendaInsights(
    scopeTasks: List<Merger.Entity>,
    today: LocalDate,
    occurrences: List<Merger.Entity> = emptyList(),
    zone: ZoneId = ZoneId.systemDefault()
): AgendaInsights {
    val occurrenceRows = occurrenceRowsFor(scopeTasks, occurrences)
    val repeatIds = repeatCaliberTaskIds(scopeTasks, occurrenceRows)
    val plainTasks = scopeTasks.filter { it.id !in repeatIds }
    val pending = scopeTasks.filter { !isDone(it) }

    // 时段热力：近 28 天（含今天）完成时间分布。
    val heatmapStart = today.minusDays(27)
    val heatmap = MutableList(7) { MutableList(24) { 0 } }
    fun addHeat(millis: Long?) {
        val day = millisDay(millis, zone) ?: return
        if (day.isBefore(heatmapStart) || day.isAfter(today)) return
        val hour = Instant.ofEpochMilli(millis!!).atZone(zone).hour
        heatmap[day.dayOfWeek.value - 1][hour]++
    }
    occurrenceRows
        .filter { it.occurrenceStatus() == RepeatRule.STATUS_DONE }
        .forEach { addHeat(it.occurrenceDoneAt()) }
    plainTasks
        .filter { isDone(it) }
        .forEach { addHeat((it.data["doneAt"] as? Number)?.toLong()) }
    val heatmapMax = heatmap.maxOfOrNull { row -> row.max() } ?: 0

    // 本周清掉的欠账：完成时间晚于原计划。
    val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val weekStartMillis = weekStart.atStartOfDay(zone).toInstant().toEpochMilli()
    val clearedThisWeek = occurrenceRows.count {
        val doneAt = it.occurrenceDoneAt()
        it.occurrenceStatus() == RepeatRule.STATUS_DONE && doneAt != null &&
            doneAt >= weekStartMillis && doneAt > it.occurrenceScheduledAt()
    } + plainTasks.count { task ->
        val doneAt = (task.data["doneAt"] as? Number)?.toLong()
        val dueAt = (task.data["dueAt"] as? Number)?.toLong()
        isDone(task) && doneAt != null && dueAt != null && doneAt >= weekStartMillis && doneAt > dueAt
    }

    // 逾期最集中清单（前 2）。
    val todayEpochDay = today.toEpochDay()
    val overdueOccurrences = occurrenceRows.filter {
        it.occurrenceStatus() == RepeatRule.STATUS_PENDING && it.occurrenceEpochDay() < todayEpochDay
    }
    val overdueTasks = plainTasks.filter { !isDone(it) && dueDate(it)?.isBefore(today) == true }
    val taskById = scopeTasks.associateBy { it.id }
    val overdueByListCounts = HashMap<String, Int>()
    overdueOccurrences.forEach { occ ->
        val name = taskById[occ.occurrenceTaskUuid()]?.data?.get("listName")?.toString()?.ifBlank { "收件箱" } ?: "收件箱"
        overdueByListCounts[name] = (overdueByListCounts[name] ?: 0) + 1
    }
    overdueTasks.groupBy { it.data["listName"]?.toString()?.ifBlank { "收件箱" } ?: "收件箱" }
        .forEach { (name, list) -> overdueByListCounts[name] = (overdueByListCounts[name] ?: 0) + list.size }
    val overdueByList = overdueByListCounts
        .map { it.key to it.value }
        .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
        .take(2)

    // 任务年龄分档。
    fun ageDays(task: Merger.Entity): Int {
        val created = millisDay((task.data["createdAt"] as? Number)?.toLong(), zone) ?: today
        return ChronoUnit.DAYS.between(created, today).toInt()
    }
    val ageBuckets = listOf(
        "今天加的" to pending.count { ageDays(it) <= 0 },
        "2–7 天" to pending.count { ageDays(it) in 1..6 },
        "8–30 天" to pending.count { ageDays(it) in 7..29 },
        "超过 30 天" to pending.count { ageDays(it) >= 30 }
    ).map { AgeBucket(it.first, it.second) }
    val oldestUnfinishedDays = pending.maxOfOrNull { ageDays(it) } ?: 0

    // 近 30 天准时完成率。
    val onTimeWindowStart = today.minusDays(29)
    var onTime = 0
    var late = 0
    occurrenceRows.forEach { occ ->
        val doneAt = occ.occurrenceDoneAt()
        if (occ.occurrenceStatus() != RepeatRule.STATUS_DONE || doneAt == null) return@forEach
        val day = millisDay(doneAt, zone) ?: return@forEach
        if (day.isBefore(onTimeWindowStart) || day.isAfter(today)) return@forEach
        if (doneAt <= occ.occurrenceScheduledAt()) onTime++ else late++
    }
    plainTasks.forEach { task ->
        val doneAt = (task.data["doneAt"] as? Number)?.toLong()
        val dueAt = (task.data["dueAt"] as? Number)?.toLong()
        if (!isDone(task) || doneAt == null || dueAt == null) return@forEach
        val day = millisDay(doneAt, zone) ?: return@forEach
        if (day.isBefore(onTimeWindowStart) || day.isAfter(today)) return@forEach
        if (doneAt <= dueAt) onTime++ else late++
    }

    return AgendaInsights(
        heatmap = heatmap,
        heatmapMax = heatmapMax,
        clearedThisWeek = clearedThisWeek,
        overdueByList = overdueByList,
        oldestUnfinishedDays = oldestUnfinishedDays,
        ageBuckets = ageBuckets,
        onTime = onTime,
        late = late
    )
}

/** 今天完成率：普通任务沿用旧口径，重复任务按 occurrence，两者相加。 */
internal fun todayStat(
    scopeTasks: List<Merger.Entity>,
    today: LocalDate,
    occurrences: List<Merger.Entity> = emptyList(),
    zone: ZoneId = ZoneId.systemDefault()
): TodayStat {
    val occurrenceRows = occurrenceRowsFor(scopeTasks, occurrences)
    val repeatIds = repeatCaliberTaskIds(scopeTasks, occurrenceRows)
    val plainTasks = scopeTasks.filter { it.id !in repeatIds }

    val todayEpochDay = today.toEpochDay()
    val yesterday = today.minusDays(1)
    val yesterdayEpochDay = yesterday.toEpochDay()
    val todayOccurrences = occurrenceRows.filter { it.occurrenceDayOrNull() == todayEpochDay }
    val yesterdayOccurrences = occurrenceRows.filter { it.occurrenceDayOrNull() == yesterdayEpochDay }

    val plainDueToday = plainTasks.filter { dueDate(it) == today }
    val plainDueYesterday = plainTasks.filter { dueDate(it) == yesterday }

    val due = plainDueToday.size + todayOccurrences.size
    val done = plainDueToday.count { isDone(it) } +
        todayOccurrences.count { it.occurrenceStatus() == RepeatRule.STATUS_DONE }
    val rate = if (due == 0) null else (done * 100f / due).roundToInt()

    // 额外完成：今天完成但今天不到期。普通任务看 doneAt；occurrence 同样看 doneAt 的本地日期。
    val extraDone = plainTasks.count {
        isDone(it) && taskDoneDay(it, zone) == today && dueDate(it) != today
    } + occurrenceRows.count {
        it.occurrenceStatus() == RepeatRule.STATUS_DONE &&
            millisDay(it.occurrenceDoneAt(), zone) == today &&
            it.occurrenceDayOrNull() != todayEpochDay
    }

    val yesterdayDue = plainDueYesterday.size + yesterdayOccurrences.size
    val yesterdayDone = plainDueYesterday.count { isDone(it) } +
        yesterdayOccurrences.count { it.occurrenceStatus() == RepeatRule.STATUS_DONE }
    val yesterdayRate = if (yesterdayDue == 0) null else (yesterdayDone * 100f / yesterdayDue).roundToInt()

    return TodayStat(
        due = due,
        done = done,
        rate = rate,
        extraDone = extraDone,
        yesterdayRate = yesterdayRate,
        yesterdayDone = yesterdayDone,
        yesterdayDue = yesterdayDue
    )
}

/** 近 7 天趋势（含今天）：普通任务沿用旧口径，重复任务按 occurrence 逐日相加。 */
internal fun trend(
    scopeTasks: List<Merger.Entity>,
    today: LocalDate,
    occurrences: List<Merger.Entity> = emptyList(),
    zone: ZoneId = ZoneId.systemDefault()
): List<DayTrend> {
    val occurrenceRows = occurrenceRowsFor(scopeTasks, occurrences)
    val repeatIds = repeatCaliberTaskIds(scopeTasks, occurrenceRows)
    val plainTasks = scopeTasks.filter { it.id !in repeatIds }

    return (6 downTo 0).map { offset ->
        val day = today.minusDays(offset.toLong())
        val epochDay = day.toEpochDay()
        val due = plainTasks.count { dueDate(it) == day } +
            occurrenceRows.count { it.occurrenceDayOrNull() == epochDay }
        val done = plainTasks.count { task ->
            val doneDay = taskDoneDay(task, zone)
            isDone(task) && (doneDay == day || (dueDate(task) == day && doneDay == null))
        } + occurrenceRows.count {
            it.occurrenceStatus() == RepeatRule.STATUS_DONE && millisDay(it.occurrenceDoneAt(), zone) == day
        }
        // 新增 = 当天创建的任务行（不把 occurrence 镜像重复计入，与 Android 口径一致）。
        val created = scopeTasks.count {
            millisDay((it.data["createdAt"] as? Number)?.toLong(), zone) == day
        }
        DayTrend(day = day, due = due, done = done, created = created)
    }
}

/** 逾期：普通任务按任务行，重复任务按 PENDING 且早于今天的 occurrence；积压单独计数。 */
internal fun overdueStat(
    tasks: List<Merger.Entity>,
    today: LocalDate,
    occurrences: List<Merger.Entity> = emptyList()
): OverdueStat {
    val occurrenceRows = occurrenceRowsFor(tasks, occurrences)
    val repeatIds = repeatCaliberTaskIds(tasks, occurrenceRows)
    val todayEpochDay = today.toEpochDay()

    val plainOverdue = tasks
        .filter { !isDone(it) && it.id !in repeatIds && dueDate(it)?.isBefore(today) == true }
        .sortedBy { dueDate(it) }
    val plainOldest = plainOverdue.firstOrNull()
        ?.let { dueDate(it) }
        ?.let { ChronoUnit.DAYS.between(it, today).toInt() }
        ?: 0

    val overdueOccurrences = occurrenceRows.filter {
        it.occurrenceStatus() == RepeatRule.STATUS_PENDING &&
            (it.occurrenceDayOrNull() ?: Long.MAX_VALUE) < todayEpochDay
    }
    // 最久逾期 = 今天 - 最早逾期 epochDay，即各逾期行天数差的最大值。
    val occurrenceOldest = overdueOccurrences.maxOfOrNull {
        (todayEpochDay - it.occurrenceEpochDay()).toInt()
    } ?: 0

    return OverdueStat(
        count = plainOverdue.size + overdueOccurrences.size,
        oldestDays = maxOf(plainOldest, occurrenceOldest),
        taskCount = plainOverdue.size + overdueOccurrences.map { it.occurrenceTaskUuid() }.distinct().size,
        backlog = overdueOccurrences.size
    )
}

// ---------------- 内部工具 ----------------

/** 只保留归属于 [tasks]（当前范围/全部任务）的 occurrence 行。 */
private fun occurrenceRowsFor(tasks: List<Merger.Entity>, occurrences: List<Merger.Entity>): List<Merger.Entity> {
    if (occurrences.isEmpty()) return emptyList()
    val taskIds = tasks.mapTo(HashSet()) { it.id }
    return occurrences.filter { it.occurrenceTaskUuid() in taskIds }
}

/**
 * 重复口径任务：repeatMode != NONE 或已有 occurrence 历史；这些任务不再走任务行口径。
 *
 * 即使暂无 occurrence 行（尚未生成/加载），repeatMode != NONE 的任务也按 occurrence 口径算 0，
 * 不回退成任务行，避免与后续生成的 occurrence 重复计数（ToA §4.2）。
 */
private fun repeatCaliberTaskIds(tasks: List<Merger.Entity>, occurrenceRows: List<Merger.Entity>): Set<String> {
    val withHistory = occurrenceRows.mapTo(HashSet()) { it.occurrenceTaskUuid() }
    return tasks
        .filter { it.repeatMode() != RepeatRule.MODE_NONE || it.id in withHistory }
        .mapTo(HashSet()) { it.id }
}

/** occurrence 的 epochDay；缺失/非法（Long.MIN_VALUE 兜底）视为无效行。 */
private fun Merger.Entity.occurrenceDayOrNull(): Long? =
    occurrenceEpochDay().takeIf { it != Long.MIN_VALUE }

private fun millisDay(millis: Long?, zone: ZoneId): LocalDate? =
    millis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }

private fun taskDoneDay(task: Merger.Entity, zone: ZoneId): LocalDate? =
    millisDay((task.data["doneAt"] as? Number)?.toLong(), zone)
