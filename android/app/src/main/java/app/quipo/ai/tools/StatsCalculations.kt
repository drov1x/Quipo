package app.quipo.ai.tools

import app.quipo.ai.data.AiEntity
import app.quipo.ai.data.AiPomodoroSession
import app.quipo.domain.stats.PomodoroContribution
import app.quipo.domain.stats.computePomodoroStats
import app.quipo.domain.stats.HabitStatItem
import app.quipo.domain.stats.computeHabitStats
import app.quipo.domain.stats.isHabitDueOn
import app.quipo.domain.stats.ratePercent
import app.quipo.ai.data.boolField
import app.quipo.ai.data.dueAt
import app.quipo.ai.data.intField
import app.quipo.ai.data.isDone
import app.quipo.ai.data.longField
import app.quipo.ai.data.stringField
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------
// 统计 / 四象限口径（纯函数，便于测试与两端对拍）
//
// 口径以 ToA（2026-12-18）§2.1/§3 为准：
// - 日界/周界一律按调用方给的 zone；
// - today/trend7/quadrants/listShares 按 scope 选出的任务集合；
// - overdue/pomodoro/habits 是全局统计，不受 scope 影响。
// ---------------------------------------------------------------------------

internal object StatsScope {
    const val ALL = "all"
    const val MY_DAY = "myday"
    const val INBOX = "inbox"
    const val PENDING = "pending"
    const val DONE = "done"
    const val PAST7 = "past7"
    const val NEXT7 = "next7"
    const val LIST = "list"

    val VALUES: List<String> = listOf(ALL, MY_DAY, INBOX, PENDING, DONE, PAST7, NEXT7, LIST)
}

internal fun dueDateOf(task: AiEntity, zone: ZoneId): LocalDate? =
    task.dueAt()?.let { localDateOf(it, zone) }

/** 完成日：只有 done=true 且 doneAt 存在时才有值。 */
internal fun doneDateOf(task: AiEntity, zone: ZoneId): LocalDate? =
    if (task.isDone()) task.longField("doneAt")?.let { localDateOf(it, zone) } else null

// ---------------------------------------------------------------------------
// occurrence 口径（toPC §4.2）
//
// 有 occurrence 记录（或 repeatMode != NONE）的任务，到期/完成/逾期按 occurrence 行计算，
// 任务行不再重复计入；四象限/清单占比/我的一天条数仍按任务行只算一次。
// 无 occurrence 历史的普通任务完全沿用旧口径。
// ---------------------------------------------------------------------------

internal data class OccurrenceRow(
    val taskId: String,
    val epochDay: Long,
    val scheduledAt: Long,
    val status: String,
    val doneAt: Long?
) {
    val isPending: Boolean get() = status == "PENDING"
    val isDone: Boolean get() = status == "DONE"
    val isSkipped: Boolean get() = status == "SKIPPED"
}

/** occurrence 快照索引：一次构建，供 today/trend/overdue 共用。 */
internal class OccurrenceIndex private constructor(
    val byTask: Map<String, List<OccurrenceRow>>
) {
    val all: List<OccurrenceRow> get() = byTask.values.flatten()

    fun has(taskId: String): Boolean = byTask.containsKey(taskId)

    /** 有 occurrence 历史或重复规则的任务按 occurrence 口径统计。 */
    fun isRepeating(task: AiEntity): Boolean = has(task.id) || task.repeatMode() != REPEAT_MODE_NONE

    /** 只保留给定任务集合的 occurrence（scope 过滤）。 */
    fun forTasks(tasks: List<AiEntity>): List<OccurrenceRow> {
        val ids = tasks.mapTo(HashSet()) { it.id }
        return all.filter { it.taskId in ids }
    }

    companion object {
        val EMPTY: OccurrenceIndex = OccurrenceIndex(emptyMap())

        fun of(entities: List<AiEntity>): OccurrenceIndex {
            val grouped = LinkedHashMap<String, MutableList<OccurrenceRow>>()
            entities.forEach { entity ->
                val taskId = occurrenceTaskId(entity) ?: return@forEach
                val epochDay = entity.longField("epochDay") ?: return@forEach
                val row = OccurrenceRow(
                    taskId = taskId,
                    epochDay = epochDay,
                    scheduledAt = entity.longField("scheduledAt") ?: 0L,
                    status = entity.stringField("status", "PENDING"),
                    doneAt = entity.longField("doneAt")
                )
                grouped.getOrPut(taskId) { ArrayList() }.add(row)
            }
            return OccurrenceIndex(grouped)
        }
    }
}

/** 完成率（四舍五入到整数）；分母 0 返回 null（不是 0%）。 */
internal fun rateOf(done: Int, total: Int): Int? =
    if (total == 0) null else ((done * 100.0) / total).roundToInt()

/**
 * 按 scope 选出任务集合。
 *
 * - `inbox` 按 ToA 是「未完成且无到期日」的智能范围，**不是** `listUuid == null`；
 * - `list` 在清单不存在时按空集合处理（不报错）；
 * - `past7` = 到期日在 `[date-7, date)`；`next7` = `[date, date+7)`。
 */
internal fun scopeTasks(
    tasks: List<AiEntity>,
    scope: String,
    date: LocalDate,
    zone: ZoneId,
    promotions: Set<String>,
    dismissed: Set<String>,
    resolvedListId: String?,
    listExists: Boolean
): List<AiEntity> = when (scope) {
    StatsScope.ALL -> tasks
    StatsScope.MY_DAY -> tasks.filter { myDayBelongs(it, date, promotions, dismissed, zone) }
    StatsScope.INBOX -> tasks.filter { !it.isDone() && it.dueAt() == null }
    StatsScope.PENDING -> tasks.filter { !it.isDone() }
    StatsScope.DONE -> tasks.filter { it.isDone() }
    StatsScope.PAST7 -> tasks.filter { task ->
        val due = dueDateOf(task, zone) ?: return@filter false
        !due.isBefore(date.minusDays(7)) && due.isBefore(date)
    }

    StatsScope.NEXT7 -> tasks.filter { task ->
        val due = dueDateOf(task, zone) ?: return@filter false
        !due.isBefore(date) && due.isBefore(date.plusDays(7))
    }

    StatsScope.LIST -> if (!listExists) {
        emptyList()
    } else {
        tasks.filter { it.data["listUuid"]?.toString() == resolvedListId }
    }

    else -> emptyList()
}

internal data class TodayStats(
    val due: Int,
    val done: Int,
    val rate: Int?,
    val extraDone: Int,
    val yesterdayRate: Int?
)

internal fun todayStats(
    selected: List<AiEntity>,
    date: LocalDate,
    zone: ZoneId,
    occurrences: OccurrenceIndex = OccurrenceIndex.EMPTY
): TodayStats {
    val rows = occurrences.forTasks(selected)
    val repeatingIds = selected.filter { occurrences.isRepeating(it) }.mapTo(HashSet()) { it.id }
    val plainTasks = selected.filter { it.id !in repeatingIds }

    val dueTasks = plainTasks.filter { dueDateOf(it, zone) == date }
    val dueOccurrences = rows.filter { it.epochDay == date.toEpochDay() }
    val done = dueTasks.count { it.isDone() } + dueOccurrences.count { it.isDone }
    val due = dueTasks.size + dueOccurrences.size
    val extraDone = plainTasks.count { task ->
        task.isDone() && doneDateOf(task, zone) == date && dueDateOf(task, zone) != date
    } + rows.count {
        it.isDone && it.epochDay != date.toEpochDay() &&
            it.doneAt?.let { at -> localDateOf(at, zone) } == date
    }
    val yesterdayDay = date.minusDays(1)
    val yesterdayPlain = plainTasks.filter { dueDateOf(it, zone) == yesterdayDay }
    val yesterdayOccurrences = rows.filter { it.epochDay == yesterdayDay.toEpochDay() }
    return TodayStats(
        due = due,
        done = done,
        rate = rateOf(done, due),
        extraDone = extraDone,
        yesterdayRate = rateOf(
            yesterdayPlain.count { it.isDone() } + yesterdayOccurrences.count { it.isDone },
            yesterdayPlain.size + yesterdayOccurrences.size
        )
    )
}

internal data class TrendDay(val date: LocalDate, val due: Int, val done: Int)

/**
 * 近 7 天（date-6..date，旧→新）。
 *
 * 每天的 done：该集合中 `done=true` 且（完成日=该天 或（到期日=该天 且完成日为 null））。
 */
internal fun trend7(
    selected: List<AiEntity>,
    date: LocalDate,
    zone: ZoneId,
    occurrences: OccurrenceIndex = OccurrenceIndex.EMPTY
): List<TrendDay> {
    val rows = occurrences.forTasks(selected)
    val repeatingIds = selected.filter { occurrences.isRepeating(it) }.mapTo(HashSet()) { it.id }
    val plainTasks = selected.filter { it.id !in repeatingIds }
    return (6 downTo 0).map { offset ->
        val day = date.minusDays(offset.toLong())
        val dayOccurrences = rows.filter { it.epochDay == day.toEpochDay() }
        TrendDay(
            date = day,
            due = plainTasks.count { dueDateOf(it, zone) == day } + dayOccurrences.size,
            done = plainTasks.count { task ->
                task.isDone() && (
                    doneDateOf(task, zone) == day ||
                        (dueDateOf(task, zone) == day && doneDateOf(task, zone) == null)
                    )
            } + rows.count {
                it.isDone && it.doneAt?.let { at -> localDateOf(at, zone) } == day
            }
        )
    }
}

internal data class QuadrantCounts(val q1: Int, val q2: Int, val q3: Int, val q4: Int) {
    val total: Int get() = q1 + q2 + q3 + q4
}

/** 四象限名称：1=重要且紧急 … 4=都不紧急。 */
internal fun quadrantOf(task: AiEntity): String {
    val important = task.boolField("important")
    val urgent = task.boolField("urgent")
    return when {
        important && urgent -> "q1"
        important -> "q2"
        urgent -> "q3"
        else -> "q4"
    }
}

/** 只统计未完成任务（ToA §3.1）。 */
internal fun quadrantCounts(selected: List<AiEntity>): QuadrantCounts {
    val unfinished = selected.filter { !it.isDone() }
    return QuadrantCounts(
        q1 = unfinished.count { quadrantOf(it) == "q1" },
        q2 = unfinished.count { quadrantOf(it) == "q2" },
        q3 = unfinished.count { quadrantOf(it) == "q3" },
        q4 = unfinished.count { quadrantOf(it) == "q4" }
    )
}

internal data class OverdueStats(val count: Int, val oldestDays: Int)

/** 全局：所有未完成且到期日早于 date 的任务；oldestDays 为最久逾期天数。 */
internal fun overdueStats(
    tasks: List<AiEntity>,
    date: LocalDate,
    zone: ZoneId,
    occurrences: OccurrenceIndex = OccurrenceIndex.EMPTY
): OverdueStats {
    val repeatingIds = tasks.filter { occurrences.isRepeating(it) }.mapTo(HashSet()) { it.id }
    val overdueTasks = tasks.filter { it.id !in repeatingIds }.mapNotNull { task ->
        if (task.isDone()) return@mapNotNull null
        val due = dueDateOf(task, zone) ?: return@mapNotNull null
        if (due.isBefore(date)) date.toEpochDay() - due.toEpochDay() else null
    }
    // 逾期 = PENDING 且 occurrence 日期早于今天（自然日口径）；积压数量即这类行数。
    val overdueOccurrences = occurrences.forTasks(tasks)
        .filter { it.isPending && it.epochDay < date.toEpochDay() }
        .map { date.toEpochDay() - it.epochDay }
    val overdue = overdueTasks + overdueOccurrences
    return OverdueStats(
        count = overdue.size,
        oldestDays = overdue.maxOrNull()?.toInt() ?: 0
    )
}

internal data class ListShare(
    val listId: String?,
    val listName: String,
    val colorIndex: Int?,
    val count: Int
)

/**
 * 未完成任务按清单分组（返回全部分组，不按 UI 截断）。
 *
 * 排序：无清单（listId=null，名称「其他」）永远最后；其余按 count 降序、
 * 再按清单名、清单 id 升序（并列时确定性）。缺失清单用 uuid 兜底。
 */
internal fun listShares(selected: List<AiEntity>, lists: List<AiEntity>): List<ListShare> {
    val byId = lists.associateBy { it.id }
    val groups = LinkedHashMap<String?, Int>()
    selected.filter { !it.isDone() }.forEach { task ->
        val listId = task.data["listUuid"]?.toString()?.takeIf { it.isNotBlank() }
        groups[listId] = (groups[listId] ?: 0) + 1
    }
    val shares = groups.map { (listId, count) ->
        if (listId == null) {
            ListShare(null, "其他", null, count)
        } else {
            val list = byId[listId]
            ListShare(
                listId = listId,
                listName = list?.stringField("name")?.ifBlank { listId } ?: listId,
                colorIndex = list?.intField("color", 0),
                count = count
            )
        }
    }
    return shares.sortedWith(
        compareBy<ListShare> { it.listId == null }
            .thenByDescending { it.count }
            .thenBy { it.listName }
            .thenBy { it.listId ?: "" }
    )
}

internal data class PomodoroStats(
    val todayCount: Int,
    val todayMinutes: Int,
    val weekCount: Int,
    val totalCount: Int,
    val last7Days: List<Int>
)

/**
 * 全局番茄钟统计：把 AI 端口拿到的番茄记录投影成同步贡献，再交给唯一的统计纯函数
 * [computePomodoroStats]（与 UI/小组件同口径）。
 *
 * `weekCount` 口径（本轮选择）：基准日所在周的周一（含）到基准日结束（date+1 天，不含），
 * 即「本周至今」；默认 date=今天时与 UI 本周一致。last7Days 为 date-6..date 每天记录数。
 */
internal fun pomodoroStats(
    sessions: List<AiPomodoroSession>,
    date: LocalDate,
    zone: ZoneId
): PomodoroStats {
    val contributions = sessions.map { session ->
        val local = java.time.Instant.ofEpochMilli(session.startedAt).atZone(zone)
        PomodoroContribution(
            id = "",
            origin = "",
            startedAt = session.startedAt,
            epochDay = session.epochDay ?: local.toLocalDate().toEpochDay(),
            minuteOfDay = session.minuteOfDay ?: (local.hour * 60 + local.minute),
            tzOffsetMinutes = session.tzOffsetMinutes ?: (local.offset.totalSeconds / 60),
            minutes = session.minutes,
            taskUuid = session.taskUuid,
            count = 1
        )
    }
    val stats = computePomodoroStats(contributions, date)
    return PomodoroStats(
        todayCount = stats.todayCount,
        todayMinutes = stats.todayMinutes,
        weekCount = stats.weekCount,
        totalCount = stats.totalCount,
        last7Days = stats.last7Counts
    )
}

internal data class HabitStats(
    val activeCount: Int,
    val dueToday: Int,
    val doneToday: Int,
    val rate: Int?,
    val checkedInToday: Int,
    val weeklyDue: Int,
    val weeklyDone: Int,
    val weeklyRate: Int?,
    val last7Due: Int,
    val last7Done: Int,
    val last7Rate: Int?,
    val currentStreak: Int,
    val longestStreak: Int,
    val weekly: List<LinkedHashMap<String, Any?>>,
    val last7: List<LinkedHashMap<String, Any?>>,
    val worst3: List<LinkedHashMap<String, Any?>>
)

/** 全局习惯统计；due 用现有 [habitDueOn]（含归档/重复规则）。 */
internal fun habitStats(habits: List<AiEntity>, habitLogs: List<AiEntity>, date: LocalDate): HabitStats {
    val items = habits.map {
        HabitStatItem(
            key = it.id,
            name = it.stringField("name").orEmpty(),
            archived = it.boolField("archived"),
            repeatType = it.intField("repeatType", 0),
            weekdays = it.intField("weekdays", 0b1111111),
            intervalDays = it.intField("intervalDays", 2),
            startEpochDay = it.longField("startEpochDay") ?: 0L
        )
    }
    val logged = loggedHabitDays(habitLogs)
    val result = computeHabitStats(items, logged, date)
    val todayEpoch = date.toEpochDay()

    fun dueOn(item: HabitStatItem<String>, day: LocalDate): Boolean = isHabitDueOn(
        item.archived, item.repeatType, item.weekdays, item.intervalDays, item.startEpochDay, day
    )

    fun doneOn(item: HabitStatItem<String>, day: LocalDate): Boolean =
        day.toEpochDay() <= todayEpoch && (item.key to day.toEpochDay()) in logged && dueOn(item, day)

    fun dayRow(day: LocalDate): LinkedHashMap<String, Any?> {
        val active = items.filter { !it.archived }
        val due = active.count { dueOn(it, day) }
        val done = active.count { doneOn(it, day) }
        return linkedMapOf(
            "date" to day.toString(),
            "due" to due,
            "done" to done,
            "rate" to ratePercent(done, due)
        )
    }

    val last7Days = (0..6).map { date.minusDays((6 - it).toLong()) }
    val weekStart = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val weekDays = generateSequence(weekStart) { it.plusDays(1) }
        .takeWhile { !it.isAfter(date) }
        .toList()

    val worst3 = items.filter { !it.archived }
        .map { habit ->
            val due = last7Days.count { dueOn(habit, it) }
            val done = last7Days.count { doneOn(habit, it) }
            Triple(habit, due, done)
        }
        .filter { (_, due, done) -> due > 0 && done < due }
        .sortedWith(
            compareBy<Triple<HabitStatItem<String>, Int, Int>> { (_, due, done) ->
                if (due <= 0) 1.0 else done.toDouble() / due
            }.thenByDescending { (_, due, _) -> due }.thenBy { (habit, _, _) -> habit.name }
        )
        .take(3)
        .map { (habit, due, done) ->
            linkedMapOf<String, Any?>(
                "habitId" to habit.key,
                "name" to habit.name,
                "due" to due,
                "done" to done,
                "rate" to (ratePercent(done, due) ?: 0)
            )
        }

    return HabitStats(
        activeCount = result.activeCount,
        dueToday = result.dueToday,
        doneToday = result.doneToday,
        rate = result.rateToday,
        checkedInToday = result.checkedInToday,
        weeklyDue = result.weekDue,
        weeklyDone = result.weekDone,
        weeklyRate = ratePercent(result.weekDone, result.weekDue),
        last7Due = result.last7Due,
        last7Done = result.last7Done,
        last7Rate = ratePercent(result.last7Done, result.last7Due),
        currentStreak = result.currentStreak,
        longestStreak = result.longestStreak,
        weekly = weekDays.map { dayRow(it) },
        last7 = last7Days.map { dayRow(it) },
        worst3 = worst3
    )
}
