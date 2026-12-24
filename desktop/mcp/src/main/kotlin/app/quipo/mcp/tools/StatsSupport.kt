package app.quipo.mcp.tools

import app.quipo.core.Merger
import app.quipo.core.MyDayRule
import app.quipo.core.PomodoroContribution
import app.quipo.core.RepeatRule
import app.quipo.core.computePomodoroStats
import app.quipo.core.isHabitDueOn
import app.quipo.core.occurrenceDoneAt
import app.quipo.core.occurrenceEpochDay
import app.quipo.core.occurrenceScheduledAt
import app.quipo.core.occurrenceStatus
import app.quipo.core.occurrenceTaskUuid
import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.data.McpPomodoroSession
import app.quipo.mcp.protocol.ToolContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------
// stats_overview / quadrant_list 共用的 scope、日期与统计口径。
//
// 纯计算 + 只读端口：不依赖 UI / Store / 同步。
// ---------------------------------------------------------------------------

internal val STATS_SCOPES = listOf("all", "myday", "inbox", "pending", "done", "past7", "next7", "list")

internal data class StatsQuery(
    val scope: String,
    val listId: String?,
    val date: LocalDate,
    val zone: ZoneId
)

/** 解析两个工具共用的参数；listId 只在 scope=list 时生效并要求非空。 */
internal fun parseStatsQuery(arguments: Map<String, Any?>, ctx: ToolContext): StatsQuery {
    val scope = arguments.stringArg("scope") ?: "all"
    if (scope !in STATS_SCOPES) invalidArgument("scope: 必须是 ${STATS_SCOPES.joinToString("/")} 之一")
    val zone = resolveZone(arguments.stringArg("zone"), ctx.zone)
    val date = arguments.stringArg("date")?.let { parseDateArg("date", it) }
        ?: localDateOf(ctx.nowMillis, zone)
    val listId = if (scope == "list") {
        val raw = arguments.stringArg("listId")?.trim()
        if (raw.isNullOrEmpty()) invalidArgument("listId: scope=list 时必填且不能为空")
        requireIdArg("listId", raw)
    } else {
        null
    }
    return StatsQuery(scope = scope, listId = listId, date = date, zone = zone)
}

internal fun dueDateOf(task: Merger.Entity, zone: ZoneId): LocalDate? =
    task.dueAt()?.let { localDateOf(it, zone) }

internal fun completionDateOf(task: Merger.Entity, zone: ZoneId): LocalDate? =
    task.longField("doneAt")?.let { localDateOf(it, zone) }

// ---------------------------------------------------------------------------
// occurrence 口径（ToA §5）
//
// 有 occurrence 记录（或 repeatMode != NONE）的任务，到期/完成/逾期按 occurrence 行计算，
// 任务行不再重复计入；四象限/清单占比仍按任务行只算一次。无 occurrence 历史的普通任务沿用旧口径。
// ---------------------------------------------------------------------------

internal data class OccurrenceRow(
    val taskId: String,
    val epochDay: Long,
    val scheduledAt: Long,
    val status: String,
    val doneAt: Long?
) {
    val isPending: Boolean get() = status == RepeatRule.STATUS_PENDING
    val isDone: Boolean get() = status == RepeatRule.STATUS_DONE
    val isSkipped: Boolean get() = status == RepeatRule.STATUS_SKIPPED
}

/** occurrence 快照索引：一次构建，供 today/trend/overdue 共用。 */
internal class OccurrenceIndex private constructor(
    val byTask: Map<String, List<OccurrenceRow>>
) {
    val all: List<OccurrenceRow> get() = byTask.values.flatten()

    fun has(taskId: String): Boolean = byTask.containsKey(taskId)

    /** 有 occurrence 历史或重复规则的任务按 occurrence 口径统计。 */
    fun isRepeating(task: Merger.Entity): Boolean =
        has(task.id) || task.projectedRepeatMode() != RepeatRule.MODE_NONE

    /** 只保留给定任务集合的 occurrence（scope 过滤）。 */
    fun forTasks(tasks: List<Merger.Entity>): List<OccurrenceRow> {
        val ids = tasks.mapTo(HashSet()) { it.id }
        return all.filter { it.taskId in ids }
    }

    companion object {
        val EMPTY: OccurrenceIndex = OccurrenceIndex(emptyMap())

        fun of(entities: List<Merger.Entity>): OccurrenceIndex {
            val grouped = LinkedHashMap<String, MutableList<OccurrenceRow>>()
            entities.forEach { entity ->
                val taskId = entity.occurrenceTaskUuid().takeIf { it.isNotBlank() } ?: return@forEach
                val epochDay = entity.occurrenceEpochDay().takeIf { it != Long.MIN_VALUE } ?: return@forEach
                val row = OccurrenceRow(
                    taskId = taskId,
                    epochDay = epochDay,
                    scheduledAt = entity.occurrenceScheduledAt(),
                    status = entity.occurrenceStatus(),
                    doneAt = entity.occurrenceDoneAt()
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
 * 按 scope 选任务集合。
 *
 * list scope：清单不存在/已删按空集合处理；任务 listUuid 先 canonical 化再比较。
 */
internal fun selectScopeTasks(port: McpDataPort, query: StatsQuery): List<Merger.Entity> {
    val tasks = port.tasks()
    return when (query.scope) {
        "all" -> tasks
        "myday" -> {
            val promoted = port.promotions(query.date.toString())
            val dismissed = port.dismissed()
            tasks.filter { MyDayRule.belongs(it, query.date, promoted, dismissed, query.zone) }
        }

        "inbox" -> tasks.filter { !it.isDone() && dueDateOf(it, query.zone) == null }
        "pending" -> tasks.filter { !it.isDone() }
        "done" -> tasks.filter { it.isDone() }
        "past7" -> tasks.filter { task ->
            dueDateOf(task, query.zone)?.let {
                !it.isBefore(query.date.minusDays(7)) && it.isBefore(query.date)
            } == true
        }

        "next7" -> tasks.filter { task ->
            dueDateOf(task, query.zone)?.let {
                !it.isBefore(query.date) && it.isBefore(query.date.plusDays(7))
            } == true
        }

        "list" -> {
            val list = port.entity("list", query.listId!!) ?: return emptyList()
            val listIds = ListIds(port)
            tasks.filter { listIds.of(it.data["listUuid"]?.toString()) == list.id }
        }

        else -> emptyList()
    }
}

// ---------------------------------------------------------------------------
// 今日 / 趋势 / 四象限 / 清单占比
// ---------------------------------------------------------------------------

internal fun todayStats(
    tasks: List<Merger.Entity>,
    date: LocalDate,
    zone: ZoneId,
    occurrences: OccurrenceIndex = OccurrenceIndex.EMPTY
): LinkedHashMap<String, Any?> {
    val rows = occurrences.forTasks(tasks)
    val repeatingIds = tasks.filter { occurrences.isRepeating(it) }.mapTo(HashSet()) { it.id }
    val plainTasks = tasks.filter { it.id !in repeatingIds }

    val dueTasks = plainTasks.filter { dueDateOf(it, zone) == date }
    val dueOccurrences = rows.filter { it.epochDay == date.toEpochDay() }
    val done = dueTasks.count { it.isDone() } + dueOccurrences.count { it.isDone }
    val due = dueTasks.size + dueOccurrences.size
    val extraDone = plainTasks.count {
        it.isDone() && completionDateOf(it, zone) == date && dueDateOf(it, zone) != date
    } + rows.count {
        it.isDone && it.epochDay != date.toEpochDay() &&
            it.doneAt?.let { at -> localDateOf(at, zone) } == date
    }
    val yesterday = date.minusDays(1)
    val yesterdayPlain = plainTasks.filter { dueDateOf(it, zone) == yesterday }
    val yesterdayOccurrences = rows.filter { it.epochDay == yesterday.toEpochDay() }
    return linkedMapOf(
        "due" to due,
        "done" to done,
        "rate" to rateOf(done, due),
        "extraDone" to extraDone,
        "yesterdayRate" to rateOf(
            yesterdayPlain.count { it.isDone() } + yesterdayOccurrences.count { it.isDone },
            yesterdayPlain.size + yesterdayOccurrences.size
        )
    )
}

internal fun trend7(
    tasks: List<Merger.Entity>,
    date: LocalDate,
    zone: ZoneId,
    occurrences: OccurrenceIndex = OccurrenceIndex.EMPTY
): List<LinkedHashMap<String, Any?>> {
    val rows = occurrences.forTasks(tasks)
    val repeatingIds = tasks.filter { occurrences.isRepeating(it) }.mapTo(HashSet()) { it.id }
    val plainTasks = tasks.filter { it.id !in repeatingIds }
    return (6 downTo 0).map { offset ->
        val day = date.minusDays(offset.toLong())
        val dayOccurrences = rows.filter { it.epochDay == day.toEpochDay() }
        val due = plainTasks.count { dueDateOf(it, zone) == day } + dayOccurrences.size
        val done = plainTasks.count {
            it.isDone() && (
                completionDateOf(it, zone) == day ||
                    (dueDateOf(it, zone) == day && completionDateOf(it, zone) == null)
                )
        } + rows.count {
            it.isDone && it.doneAt?.let { at -> localDateOf(at, zone) } == day
        }
        linkedMapOf("date" to day.toString(), "due" to due, "done" to done)
    }
}

internal fun quadrantOf(task: Merger.Entity): String = when {
    task.boolField("important") && task.boolField("urgent") -> "q1"
    task.boolField("important") -> "q2"
    task.boolField("urgent") -> "q3"
    else -> "q4"
}

/** q1..q4 分组；始终包含四个 key（可能为空列表）。 */
internal fun quadrantGroups(tasks: List<Merger.Entity>): LinkedHashMap<String, List<Merger.Entity>> {
    val groups = linkedMapOf<String, MutableList<Merger.Entity>>(
        "q1" to mutableListOf(),
        "q2" to mutableListOf(),
        "q3" to mutableListOf(),
        "q4" to mutableListOf()
    )
    tasks.forEach { groups.getValue(quadrantOf(it)) += it }
    return LinkedHashMap(groups.mapValues { it.value.toList() })
}

internal fun quadrantCountMap(groups: Map<String, List<Merger.Entity>>): LinkedHashMap<String, Any?> {
    val q1 = groups["q1"].orEmpty().size
    val q2 = groups["q2"].orEmpty().size
    val q3 = groups["q3"].orEmpty().size
    val q4 = groups["q4"].orEmpty().size
    return linkedMapOf("q1" to q1, "q2" to q2, "q3" to q3, "q4" to q4, "total" to (q1 + q2 + q3 + q4))
}

/** 四象限任务排序：dueAt 升序（null 最后）→ id 升序。 */
internal val quadrantTaskOrder: Comparator<Merger.Entity> = compareBy<Merger.Entity>(
    { it.dueAt() ?: Long.MAX_VALUE },
    { it.id }
)

internal fun listShares(
    pending: List<Merger.Entity>,
    lists: List<Merger.Entity>,
    listIds: ListIds
): List<LinkedHashMap<String, Any?>> {
    val grouped = LinkedHashMap<String?, Int>()
    pending.forEach { task ->
        val listId = listIds.of(task.data["listUuid"]?.toString())
        grouped[listId] = (grouped[listId] ?: 0) + 1
    }
    val byId = lists.associateBy { it.id }
    val rows = grouped.map { (listId, count) ->
        val list = listId?.let { byId[it] }
        linkedMapOf<String, Any?>(
            "listId" to listId,
            "listName" to when {
                listId == null -> "其他"
                list != null -> list.stringField("name", "清单").ifBlank { "清单" }
                else -> "其他"
            },
            "colorIndex" to (list?.data?.get("color") as? Number)?.toInt(),
            "count" to count
        )
    }
    return rows.sortedWith(
        compareByDescending<LinkedHashMap<String, Any?>> { it["count"] as Int }
            .thenBy { it["listId"] == null }
            .thenBy { it["listId"]?.toString() ?: "" }
    )
}

// ---------------------------------------------------------------------------
// 全局块：逾期 / 番茄钟 / 习惯
// ---------------------------------------------------------------------------

internal fun overdueStats(
    allTasks: List<Merger.Entity>,
    date: LocalDate,
    zone: ZoneId,
    occurrences: OccurrenceIndex = OccurrenceIndex.EMPTY
): LinkedHashMap<String, Any?> {
    val repeatingIds = allTasks.filter { occurrences.isRepeating(it) }.mapTo(HashSet()) { it.id }
    val overdueTasks = allTasks.filter { it.id !in repeatingIds }.mapNotNull { task ->
        if (task.isDone()) return@mapNotNull null
        val due = dueDateOf(task, zone) ?: return@mapNotNull null
        if (due.isBefore(date)) date.toEpochDay() - due.toEpochDay() else null
    }
    // 逾期 = PENDING 且 occurrence 日期早于今天（自然日口径）；积压数量即这类行数。
    val overdueOccurrences = occurrences.forTasks(allTasks)
        .filter { it.isPending && it.epochDay < date.toEpochDay() }
        .map { date.toEpochDay() - it.epochDay }
    val overdue = overdueTasks + overdueOccurrences
    return linkedMapOf(
        "count" to overdue.size,
        "oldestDays" to (overdue.maxOrNull()?.toInt() ?: 0)
    )
}

internal fun pomodoroStats(
    sessions: List<McpPomodoroSession>,
    date: LocalDate,
    zone: ZoneId
): LinkedHashMap<String, Any?> {
    // 与桌面/安卓同一份纯函数：只读贡献，不读原始会话。
    val contributions = sessions.map { session ->
        val zoned = Instant.ofEpochMilli(session.startedAt).atZone(zone)
        PomodoroContribution(
            uuid = session.id.ifEmpty { "pc1-00000000-${session.startedAt.toString(16).padStart(32, '0')}" },
            origin = session.origin.ifEmpty { "00000000" },
            startedAt = session.startedAt,
            epochDay = session.epochDay ?: zoned.toLocalDate().toEpochDay(),
            minuteOfDay = session.minuteOfDay ?: (zoned.hour * 60 + zoned.minute),
            tzOffsetMinutes = session.tzOffsetMinutes ?: (zoned.offset.totalSeconds / 60),
            minutes = session.minutes,
            taskUuid = session.taskId,
            count = 1
        )
    }
    return computePomodoroStats(contributions, date).mcpFields()
}

internal fun habitsStats(
    habits: List<Merger.Entity>,
    logs: List<Merger.Entity>,
    date: LocalDate
): LinkedHashMap<String, Any?> = app.quipo.core.computeHabitStats(habits, logs, date).mcpFields()
