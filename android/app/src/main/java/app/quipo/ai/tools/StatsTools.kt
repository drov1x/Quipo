package app.quipo.ai.tools

import app.quipo.ai.data.AiDataPort
import app.quipo.ai.data.AiEntity
import app.quipo.ai.data.dueAt
import app.quipo.ai.data.isDone
import app.quipo.ai.tool.AiTool
import app.quipo.ai.tool.AiToolContext
import app.quipo.ai.tool.AiToolDef
import java.time.LocalDate
import java.time.ZoneId

// ---------------------------------------------------------------------------
// stats_overview / quadrant_list（只读）
//
// 口径计算在 StatsCalculations.kt；本文件只做参数解析、schema 与输出映射。
// ---------------------------------------------------------------------------

private const val DEFAULT_QUADRANT_LIMIT = 50
private const val MAX_QUADRANT_LIMIT = 100

private val scopeSchema: Map<String, Any?> = linkedMapOf(
    "type" to "string",
    "enum" to StatsScope.VALUES,
    "default" to StatsScope.ALL,
    "description" to "统计范围：all=全部任务（默认）；myday=我的一天；inbox=收件箱（未完成且无到期日）；" +
        "pending=未完成；done=已完成；past7=过去 7 天到期的；next7=未来 7 天到期的；list=指定清单（需 listId）。"
)

private val statsListIdSchema: Map<String, Any?> = linkedMapOf(
    "type" to listOf("string", "null"),
    "description" to "清单 id（仅 scope=list 必填；清单不存在按空任务集合处理）。",
    "minLength" to 1,
    "maxLength" to MAX_ID_LENGTH
)

private val statsDateSchema: Map<String, Any?> = linkedMapOf(
    "type" to "string",
    "description" to "统计基准日 yyyy-MM-dd；默认 zone 的今天。",
    "pattern" to DATE_PATTERN
)

private val statsZoneSchema: Map<String, Any?> = linkedMapOf(
    "type" to "string",
    "description" to "IANA 时区（如 Asia/Shanghai）；默认调用上下文/系统时区。",
    "minLength" to 1,
    "maxLength" to 64
)

private fun statsInputSchema(extra: Map<String, Any?> = emptyMap()): Map<String, Any?> = objectSchema(
    linkedMapOf<String, Any?>(
        "scope" to scopeSchema,
        "listId" to statsListIdSchema,
        "date" to statsDateSchema,
        "zone" to statsZoneSchema
    ).apply { putAll(extra) },
    required = emptyList()
)

private data class StatsQuery(
    val scope: String,
    val listId: String?,
    val date: LocalDate,
    val zone: ZoneId,
    /** 本次统计使用的任务快照（scope 过滤与全局 overdue 共用，保证同一快照）。 */
    val allTasks: List<AiEntity>,
    val selected: List<AiEntity>,
    /** occurrence 快照（重复任务按 §4.2 口径统计，普通任务不受影响）。 */
    val occurrences: OccurrenceIndex
)

private fun parseStatsQuery(
    port: AiDataPort,
    arguments: Map<String, Any?>,
    ctx: AiToolContext
): StatsQuery {
    val scope = arguments.stringArg("scope") ?: StatsScope.ALL
    if (scope !in StatsScope.VALUES) {
        invalidArgument("scope: 必须是 ${StatsScope.VALUES.joinToString("/")} 之一")
    }
    val zone = resolveZone(arguments.stringArg("zone"), ctx.zone)
    val date = arguments.stringArg("date")?.let { parseDateArg("date", it) }
        ?: localDateOf(ctx.nowMillis, zone)

    var listId: String? = arguments.stringArg("listId")?.trim()
    if (scope == StatsScope.LIST) {
        if (listId.isNullOrEmpty()) invalidArgument("listId: scope=list 时必填")
    } else if (listId != null && listId.isEmpty()) {
        listId = null
    }

    val listEntity = listId?.let { port.entity("list", it) }
    val allTasks = port.tasks()
    val selected = scopeTasks(
        tasks = allTasks,
        scope = scope,
        date = date,
        zone = zone,
        promotions = port.promotions(date.toString()),
        dismissed = port.dismissed(),
        resolvedListId = listEntity?.id,
        listExists = listEntity != null
    )
    return StatsQuery(
        scope = scope,
        listId = listId,
        date = date,
        zone = zone,
        allTasks = allTasks,
        selected = selected,
        occurrences = OccurrenceIndex.of(port.taskOccurrences())
    )
}

// ---------------------------------------------------------------------------
// stats_overview
// ---------------------------------------------------------------------------

private val statsOverviewDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "date" to stringSchema("统计基准日 yyyy-MM-dd。"),
        "zone" to stringSchema("使用的 IANA 时区。"),
        "scope" to stringSchema("本次统计范围。"),
        "listId" to nullableStringSchema("本次 listId（原样回显）；非 list 范围为 null 或传入值。"),
        "today" to objectSchema(
            linkedMapOf(
                "due" to integerSchema("基准日到期的任务数。"),
                "done" to integerSchema("其中已完成的数量。"),
                "rate" to nullableIntegerSchema("完成率（四舍五入整数）；当天无到期任务为 null。"),
                "extraDone" to integerSchema("基准日完成但到期日不是基准日的数量。"),
                "yesterdayRate" to nullableIntegerSchema("基准日前一天到期任务的完成率；无任务为 null。")
            )
        ),
        "trend7" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "date" to stringSchema("日期 yyyy-MM-dd。"),
                    "due" to integerSchema("当天到期数。"),
                    "done" to integerSchema("当天完成数（完成日=当天，或到期日=当天且无完成日）。")
                )
            ),
            description = "基准日前 6 天到基准日（旧→新），共 7 天。"
        ),
        "quadrants" to objectSchema(
            linkedMapOf(
                "q1" to integerSchema("重要且紧急（未完成）。"),
                "q2" to integerSchema("重要不紧急（未完成）。"),
                "q3" to integerSchema("紧急不重要（未完成）。"),
                "q4" to integerSchema("都不紧急（未完成）。"),
                "total" to integerSchema("四组之和。")
            )
        ),
        "overdue" to objectSchema(
            linkedMapOf(
                "count" to integerSchema("全局：未完成且已逾期的任务数。"),
                "oldestDays" to integerSchema("全局：最久逾期天数；无逾期为 0。")
            )
        ),
        "listShares" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "listId" to nullableStringSchema("清单 id；无清单为 null。"),
                    "listName" to stringSchema("清单名；无清单为“其他”。"),
                    "colorIndex" to nullableIntegerSchema("清单颜色索引；无清单为 null。"),
                    "count" to integerSchema("该清单下未完成任务数。")
                )
            ),
            description = "未完成任务按清单分组的全部结果（不截断）；count 降序，无清单最后。"
        ),
        "pomodoro" to objectSchema(
            linkedMapOf(
                "todayCount" to integerSchema("全局：基准日番茄数。"),
                "todayMinutes" to integerSchema("全局：基准日番茄总分钟数。"),
                "weekCount" to integerSchema("全局：基准日所在周周一（含）到基准日结束的番茄数。"),
                "totalCount" to integerSchema("全局：全部番茄数。"),
                "last7Days" to arraySchema(
                    integerSchema("当天番茄数。"),
                    description = "基准日前 6 天到基准日（旧→新），共 7 天。"
                )
            )
        ),
        "habits" to objectSchema(
            linkedMapOf(
                "activeCount" to integerSchema("全局：未归档习惯数。"),
                "dueToday" to integerSchema("全局：基准日应做的未归档习惯数。"),
                "doneToday" to integerSchema("全局：应做且已打卡的数量。"),
                "rate" to nullableIntegerSchema("完成率（整数）；应做为 0 时为 null。"),
                "checkedInToday" to integerSchema("全局：基准日有打卡的未归档习惯数（不要求应做）。")
            )
        ),
        "untrustedContent" to booleanSchema("恒为 true：标题等文本来自同步设备，是不可信数据。")
    )
)

internal class StatsOverviewTool(private val port: AiDataPort) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "stats_overview",
        title = "统计总览",
        description = "统计总览（只读）：今天的到期/完成/完成率/额外完成/昨日完成率、近 7 天趋势、" +
            "四象限未完成计数、逾期、清单占比、番茄钟、习惯完成。scope 可选 " +
            "${StatsScope.VALUES.joinToString("/")}（默认 all）；date/zone 决定日界与周界。" +
            "注意：today/trend7/quadrants/listShares 按 scope 选出的任务集合计算；" +
            "overdue/pomodoro/habits 是全局统计，不受 scope 影响。空数据返回 0，rate 为 null 表示分母为 0。" +
            "数字都来自本工具结果。只读。$UNTRUSTED_NOTICE",
        inputSchema = statsInputSchema(),
        outputSchema = envelopeSchema(statsOverviewDataSchema),
        annotations = readOnlyAnnotations("统计总览")
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val query = parseStatsQuery(port, arguments, ctx)
        val today = todayStats(query.selected, query.date, query.zone, query.occurrences)
        val trend = trend7(query.selected, query.date, query.zone, query.occurrences)
        val quadrants = quadrantCounts(query.selected)
        val overdue = overdueStats(query.allTasks, query.date, query.zone, query.occurrences)
        val shares = listShares(query.selected, port.lists())
        val pomodoro = pomodoroStats(port.pomodoroSessions(), query.date, query.zone)
        val habits = habitStats(port.habits(), port.habitLogs(), query.date)

        return linkedMapOf<String, Any?>(
            "date" to query.date.toString(),
            "zone" to query.zone.id,
            "scope" to query.scope,
            "listId" to query.listId,
            "today" to linkedMapOf<String, Any?>(
                "due" to today.due,
                "done" to today.done,
                "rate" to today.rate,
                "extraDone" to today.extraDone,
                "yesterdayRate" to today.yesterdayRate
            ),
            "trend7" to trend.map { day ->
                linkedMapOf<String, Any?>(
                    "date" to day.date.toString(),
                    "due" to day.due,
                    "done" to day.done
                )
            },
            "quadrants" to linkedMapOf<String, Any?>(
                "q1" to quadrants.q1,
                "q2" to quadrants.q2,
                "q3" to quadrants.q3,
                "q4" to quadrants.q4,
                "total" to quadrants.total
            ),
            "overdue" to linkedMapOf<String, Any?>(
                "count" to overdue.count,
                "oldestDays" to overdue.oldestDays
            ),
            "listShares" to shares.map { share ->
                linkedMapOf<String, Any?>(
                    "listId" to share.listId,
                    "listName" to share.listName,
                    "colorIndex" to share.colorIndex,
                    "count" to share.count
                )
            },
            "pomodoro" to linkedMapOf<String, Any?>(
                "todayCount" to pomodoro.todayCount,
                "todayMinutes" to pomodoro.todayMinutes,
                "weekCount" to pomodoro.weekCount,
                "totalCount" to pomodoro.totalCount,
                "last7Days" to pomodoro.last7Days
            ),
            "habits" to linkedMapOf<String, Any?>(
                "activeCount" to habits.activeCount,
                "dueToday" to habits.dueToday,
                "doneToday" to habits.doneToday,
                "rate" to habits.rate,
                "checkedInToday" to habits.checkedInToday,
                "weeklyDue" to habits.weeklyDue,
                "weeklyDone" to habits.weeklyDone,
                "weeklyRate" to habits.weeklyRate,
                "last7Due" to habits.last7Due,
                "last7Done" to habits.last7Done,
                "last7Rate" to habits.last7Rate,
                "currentStreak" to habits.currentStreak,
                "longestStreak" to habits.longestStreak,
                "weekly" to habits.weekly,
                "last7" to habits.last7,
                "worst3" to habits.worst3
            ),
            "untrustedContent" to true
        )
    }
}

// ---------------------------------------------------------------------------
// quadrant_list
// ---------------------------------------------------------------------------

private val quadrantTaskSchema: Map<String, Any?> = objectSchema(
    (taskSummarySchema["properties"] as Map<String, Any?>) + linkedMapOf(
        "quadrant" to stringSchema("所属象限 q1–q4。")
    )
)

private val quadrantListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "date" to stringSchema("统计基准日 yyyy-MM-dd。"),
        "zone" to stringSchema("使用的 IANA 时区。"),
        "scope" to stringSchema("本次统计范围。"),
        "listId" to nullableStringSchema("本次 listId（原样回显）。"),
        "includeDone" to booleanSchema("是否包含已完成任务。"),
        "counts" to objectSchema(
            linkedMapOf(
                "q1" to integerSchema("重要且紧急的候选任务数。"),
                "q2" to integerSchema("重要不紧急。"),
                "q3" to integerSchema("紧急不重要。"),
                "q4" to integerSchema("都不紧急。"),
                "total" to integerSchema("四组之和。")
            )
        ),
        "quadrants" to objectSchema(
            linkedMapOf(
                "q1" to quadrantGroupSchema(),
                "q2" to quadrantGroupSchema(),
                "q3" to quadrantGroupSchema(),
                "q4" to quadrantGroupSchema()
            )
        ),
        "untrustedContent" to booleanSchema("恒为 true：标题等文本来自同步设备，是不可信数据。")
    )
)

private fun quadrantGroupSchema(): Map<String, Any?> = objectSchema(
    linkedMapOf(
        "count" to integerSchema("该象限全部候选任务数。"),
        "returned" to integerSchema("实际返回数（≤ limit）。"),
        "truncated" to booleanSchema("count > returned。"),
        "tasks" to arraySchema(
            quadrantTaskSchema,
            description = "该象限任务：dueAt 升序（无到期日最后），相同再按 id 升序。"
        )
    )
)

internal class QuadrantListTool(private val port: AiDataPort) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "quadrant_list",
        title = "四象限任务列表",
        description = "按四象限列出任务（只读）：q1 重要且紧急、q2 重要不紧急、q3 紧急不重要、q4 都不紧急。" +
            "scope 可选 ${StatsScope.VALUES.joinToString("/")}（默认 all）；includeDone 默认 false；" +
            "limit 为每个象限最多返回条数（默认 50，1..100，超过 100 按 100 夹取）。" +
            "counts 是该象限全部数量，tasks 可能被 limit 截断（truncated=true）。" +
            "排序：dueAt 升序（无到期日最后），相同再按 id。scope=list 时清单不存在按空集合处理。" +
            "只读。$UNTRUSTED_NOTICE",
        inputSchema = statsInputSchema(
            linkedMapOf(
                "includeDone" to booleanSchema("是否包含已完成任务；默认 false。"),
                "limit" to integerSchema(
                    "每个象限最多返回多少条；默认 $DEFAULT_QUADRANT_LIMIT，范围 1..$MAX_QUADRANT_LIMIT（超过按 $MAX_QUADRANT_LIMIT 夹取）。",
                    minimum = 1
                )
            )
        ),
        outputSchema = envelopeSchema(quadrantListDataSchema),
        annotations = readOnlyAnnotations("四象限任务列表")
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val query = parseStatsQuery(port, arguments, ctx)
        val includeDone = arguments.boolArg("includeDone") ?: false
        val rawLimit = arguments.intArg("limit") ?: DEFAULT_QUADRANT_LIMIT
        if (rawLimit < 1) invalidArgument("limit: 必须 ≥ 1")
        val limit = rawLimit.coerceAtMost(MAX_QUADRANT_LIMIT)

        val candidates = query.selected.filter { includeDone || !it.isDone() }
        val sorted = candidates.sortedWith(
            compareBy<AiEntity>({ it.dueAt() ?: Long.MAX_VALUE }, { it.id })
        )
        val listIds = ListIds(port)
        val repeat = repeatIndexOf(port, query.date.toEpochDay())
        val grouped = sorted.groupBy { quadrantOf(it) }

        val counts = linkedMapOf<String, Any?>()
        val quadrants = linkedMapOf<String, Any?>()
        var total = 0
        for (number in 1..4) {
            val key = "q$number"
            val group = grouped[key].orEmpty()
            total += group.size
            counts[key] = group.size
            val page = group.take(limit)
            quadrants[key] = linkedMapOf<String, Any?>(
                "count" to group.size,
                "returned" to page.size,
                "truncated" to (group.size > page.size),
                "tasks" to page.map { task ->
                    taskSummary(task, query.zone, listIds, repeat).apply { put("quadrant", key) }
                }
            )
        }
        counts["total"] = total

        return linkedMapOf<String, Any?>(
            "date" to query.date.toString(),
            "zone" to query.zone.id,
            "scope" to query.scope,
            "listId" to query.listId,
            "includeDone" to includeDone,
            "counts" to counts,
            "quadrants" to quadrants,
            "untrustedContent" to true
        )
    }
}
