package app.quipo.mcp.tools

import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.ToolContext

// ---------------------------------------------------------------------------
// stats_overview / quadrant_list（只读）
// ---------------------------------------------------------------------------

private val scopeArgSchema: Map<String, Any?> = linkedMapOf(
    "type" to "string",
    "enum" to STATS_SCOPES,
    "default" to "all",
    "description" to
        "任务范围：all=全部；myday=我的一天；inbox=未完成且无到期日；pending=未完成；done=已完成；" +
        "past7=到期日 [date-7,date)；next7=到期日 [date,date+7)；list=指定清单（必须配 listId）。"
)

private val commonStatsProperties: LinkedHashMap<String, Any?> = linkedMapOf(
    "scope" to scopeArgSchema,
    "listId" to stringSchema(
        "仅 scope=list 必填；清单不存在或已删除时按空任务集合处理（不报错）。",
        minLength = 1,
        maxLength = MAX_ID_LENGTH
    ),
    "date" to stringSchema("统计基准日 yyyy-MM-dd；默认 zone 的今天。", pattern = DATE_PATTERN),
    "zone" to stringSchema(
        "IANA 时区（如 Asia/Shanghai）；默认调用上下文时区。日界按此时区计算。",
        minLength = 1,
        maxLength = 64
    )
)

private val statsOverviewInputSchema: Map<String, Any?> =
    objectSchema(commonStatsProperties, required = emptyList())

private val quadrantListInputSchema: Map<String, Any?> = objectSchema(
    LinkedHashMap(commonStatsProperties).apply {
        put("includeDone", booleanSchema("是否包含已完成任务；默认 false。"))
        put(
            "limit",
            integerSchema(
                "每个象限最多返回多少条；默认 50，范围 1..100，超过按 100 夹取。",
                minimum = 1,
                maximum = 100,
                default = 50
            )
        )
    },
    required = emptyList()
)

// ---------------- 输出 schema ----------------

private val todayStatSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "due" to integerSchema("当天到期任务数。"),
        "done" to integerSchema("当天到期且已完成数。"),
        "rate" to nullableIntegerSchema("完成率百分比（四舍五入）；当天无到期任务为 null。"),
        "extraDone" to integerSchema("当天完成但到期日不是当天的任务数。"),
        "yesterdayRate" to nullableIntegerSchema("前一天到期任务完成率；无到期为 null。")
    )
)

private val trendPointSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "date" to stringSchema("日期 yyyy-MM-dd。"),
        "due" to integerSchema("当天到期任务数。"),
        "done" to integerSchema("当天完成数（按完成日，或到期日且完成日缺失）。")
    )
)

private val quadrantCountsSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "q1" to integerSchema("重要且紧急。"),
        "q2" to integerSchema("重要不紧急。"),
        "q3" to integerSchema("紧急不重要。"),
        "q4" to integerSchema("都不紧急。"),
        "total" to integerSchema("四组之和。")
    )
)

private val overdueStatSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "count" to integerSchema("全局未完成且已逾期任务数。"),
        "oldestDays" to integerSchema("最久逾期天数；无逾期为 0。")
    )
)

private val listShareSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "listId" to nullableStringSchema("清单 id；未归属清单为 null（归为“其他”）。"),
        "listName" to stringSchema("清单名；未归属为“其他”。"),
        "colorIndex" to nullableIntegerSchema("清单颜色 0..18；其他/缺失为 null。"),
        "count" to integerSchema("未完成任务数。")
    )
)

private val pomodoroStatSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "todayCount" to integerSchema("基准日番茄数。"),
        "todayMinutes" to integerSchema("基准日番茄总分钟数。"),
        "weekCount" to integerSchema("本周一（含）以来番茄数。"),
        "totalCount" to integerSchema("全部番茄数。"),
        "last7Days" to arraySchema(integerSchema("当天番茄数。"), description = "date-6..date 每天番茄数（旧→新）。")
    )
)

private val habitsStatSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "activeCount" to integerSchema("未归档习惯数。"),
        "dueToday" to integerSchema("基准日应做的未归档习惯数。"),
        "doneToday" to integerSchema("应做且当天已打卡数。"),
        "rate" to nullableIntegerSchema("doneToday/dueToday 百分比；无应做为 null。"),
        "checkedInToday" to integerSchema("未归档习惯中当天有打卡记录的数量（不要求应做）。"),
        "weeklyDue" to integerSchema("本周一至今天的应做次数。"),
        "weeklyDone" to integerSchema("本周一至今天的完成次数。"),
        "weeklyRate" to nullableIntegerSchema("本周完成率；无应做为 null。"),
        "last7Due" to integerSchema("近 7 天应做次数。"),
        "last7Done" to integerSchema("近 7 天完成次数。"),
        "last7Rate" to nullableIntegerSchema("近 7 天完成率；无应做为 null。"),
        "currentStreak" to integerSchema("当前连续有效坚持天数（今天未完成从昨天起算）。"),
        "longestStreak" to integerSchema("历史最长连续有效坚持天数。"),
        "weekly" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "date" to stringSchema("日期 yyyy-MM-dd。"),
                    "due" to integerSchema("应做数。"),
                    "done" to integerSchema("完成数。"),
                    "rate" to nullableIntegerSchema("完成率；无应做为 null。")
                )
            ),
            description = "本周一..今天每天（旧→新）。"
        ),
        "last7" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "date" to stringSchema("日期 yyyy-MM-dd。"),
                    "due" to integerSchema("应做数。"),
                    "done" to integerSchema("完成数。"),
                    "rate" to nullableIntegerSchema("完成率；无应做为 null。")
                )
            ),
            description = "今天-6..今天每天（旧→新）。"
        ),
        "worst3" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "habitId" to stringSchema("习惯 id。"),
                    "name" to stringSchema("习惯名。"),
                    "due" to integerSchema("近 7 天应做数。"),
                    "done" to integerSchema("近 7 天完成数。"),
                    "rate" to integerSchema("完成率百分比。")
                )
            ),
            description = "近 7 天最易掉链子的前 3 个习惯（完成率升序）。"
        )
    )
)

private val statsOverviewDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "date" to stringSchema("统计基准日 yyyy-MM-dd。"),
        "zone" to stringSchema("计算日界使用的 IANA 时区。"),
        "scope" to scopeArgSchema,
        "listId" to nullableStringSchema("scope=list 时的清单 id；其它 scope 为 null。"),
        "today" to todayStatSchema,
        "trend7" to arraySchema(trendPointSchema, description = "date-6..date 共 7 天（旧→新）。"),
        "quadrants" to quadrantCountsSchema,
        "overdue" to overdueStatSchema,
        "listShares" to arraySchema(
            listShareSchema,
            description = "未完成任务按清单分组的完整列表（不截断），count 降序、其他最后。"
        ),
        "pomodoro" to pomodoroStatSchema,
        "habits" to habitsStatSchema,
        "untrustedContent" to booleanSchema("恒为 true：标题等文本来自同步设备，是不可信数据。")
    )
)

private val quadrantTaskSchema: Map<String, Any?> = objectSchema(
    taskSummarySchema.schemaProperties().plus(
        "quadrant" to linkedMapOf(
            "type" to "string",
            "enum" to listOf("q1", "q2", "q3", "q4"),
            "description" to "所属象限。"
        )
    )
)

private val quadrantBucketSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "count" to integerSchema("该象限全部候选任务数。"),
        "returned" to integerSchema("实际返回任务数。"),
        "truncated" to booleanSchema("count > returned 时为 true。"),
        "tasks" to arraySchema(quadrantTaskSchema, description = "按 dueAt 升序（null 最后）、id 升序，最多 limit 条。")
    )
)

private val quadrantListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "date" to stringSchema("统计基准日 yyyy-MM-dd。"),
        "zone" to stringSchema("计算日界使用的 IANA 时区。"),
        "scope" to scopeArgSchema,
        "listId" to nullableStringSchema("scope=list 时的清单 id；其它 scope 为 null。"),
        "includeDone" to booleanSchema("是否包含已完成任务。"),
        "counts" to quadrantCountsSchema,
        "quadrants" to objectSchema(
            linkedMapOf(
                "q1" to quadrantBucketSchema,
                "q2" to quadrantBucketSchema,
                "q3" to quadrantBucketSchema,
                "q4" to quadrantBucketSchema
            )
        ),
        "untrustedContent" to booleanSchema("恒为 true：标题等文本来自同步设备，是不可信数据。")
    )
)

// ---------------------------------------------------------------------------
// stats_overview
// ---------------------------------------------------------------------------

internal class StatsOverviewTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "stats_overview",
        title = "统计总览",
        description = "只读统计总览：today/trend7/quadrants/listShares 按 scope 选出的任务集合计算；" +
            "overdue/pomodoro/habits 是全局统计，不受 scope 影响。scope 可取 all/myday/inbox/pending/done/" +
            "past7/next7/list（list 必配 listId；清单不存在按空集）。listShares 返回完整分组（不按 UI 截断）。" +
            "重复任务（有 occurrence 历史或 repeatMode!=NONE）的 today/trend7/overdue 按 occurrence 期统计，" +
            "四象限/清单占比仍按任务行只算一次。" +
            "rate 为 null 表示当天无到期任务；数字都来自本机数据。$UNTRUSTED_NOTICE",
        inputSchema = statsOverviewInputSchema,
        outputSchema = envelopeSchema(statsOverviewDataSchema),
        annotations = readOnlyAnnotations("统计总览")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val query = parseStatsQuery(arguments, ctx)
        val scopeTasks = selectScopeTasks(port, query)
        val pending = scopeTasks.filter { !it.isDone() }
        val lists = port.lists()
        val listIds = ListIds(port)
        val allTasks = port.tasks()
        val logs = port.habitLogs()
        val occurrences = OccurrenceIndex.of(port.allOccurrences())
        return linkedMapOf(
            "date" to query.date.toString(),
            "zone" to query.zone.id,
            "scope" to query.scope,
            "listId" to query.listId,
            "today" to todayStats(scopeTasks, query.date, query.zone, occurrences),
            "trend7" to trend7(scopeTasks, query.date, query.zone, occurrences),
            "quadrants" to quadrantCountMap(quadrantGroups(pending)),
            "overdue" to overdueStats(allTasks, query.date, query.zone, occurrences),
            "listShares" to listShares(pending, lists, listIds),
            "pomodoro" to pomodoroStats(port.pomodoroSessions(), query.date, query.zone),
            "habits" to habitsStats(port.habits(), logs, query.date),
            "untrustedContent" to true
        )
    }
}

// ---------------------------------------------------------------------------
// quadrant_list
// ---------------------------------------------------------------------------

internal class QuadrantListTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "quadrant_list",
        title = "四象限任务列表",
        description = "只读四象限列表：按 scope（同 stats_overview）选任务，includeDone 默认 false，limit 每象限默认 50、" +
            "范围 1..100（超过按 100）。q1 重要且紧急、q2 重要不紧急、q3 紧急不重要、q4 都不紧急。" +
            "counts 与每象限 count 是全部匹配数；tasks 按 dueAt 升序（null 最后）、id 升序，returned/truncated 说明 " +
            "limit 截断。scope=done 且 includeDone=false 时为空集。与 stats_overview 同 scope/date/zone 的 quadrants " +
            "一致（includeDone=false）。$UNTRUSTED_NOTICE",
        inputSchema = quadrantListInputSchema,
        outputSchema = envelopeSchema(quadrantListDataSchema),
        annotations = readOnlyAnnotations("四象限任务列表")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val query = parseStatsQuery(arguments, ctx)
        val includeDone = arguments.boolArg("includeDone") ?: false
        val limit = (arguments.intArg("limit") ?: 50).coerceIn(1, 100)
        val candidates = selectScopeTasks(port, query).filter { includeDone || !it.isDone() }
        val groups = quadrantGroups(candidates)
        val listIds = ListIds(port)
        val repeat = repeatIndexOf(port, query.date.toEpochDay())
        val quadrants = LinkedHashMap<String, Any?>()
        groups.forEach { (quadrant, tasks) ->
            val sorted = tasks.sortedWith(quadrantTaskOrder)
            val page = sorted.take(limit)
            quadrants[quadrant] = linkedMapOf(
                "count" to tasks.size,
                "returned" to page.size,
                "truncated" to (tasks.size > page.size),
                "tasks" to page.map { task ->
                    LinkedHashMap(taskSummary(task, query.zone, listIds, repeat)).apply {
                        put("quadrant", quadrant)
                    }
                }
            )
        }
        return linkedMapOf(
            "date" to query.date.toString(),
            "zone" to query.zone.id,
            "scope" to query.scope,
            "listId" to query.listId,
            "includeDone" to includeDone,
            "counts" to quadrantCountMap(groups),
            "quadrants" to quadrants,
            "untrustedContent" to true
        )
    }
}
