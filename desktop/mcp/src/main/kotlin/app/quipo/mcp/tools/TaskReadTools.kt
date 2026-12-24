package app.quipo.mcp.tools

import app.quipo.core.MyDayRule
import app.quipo.core.isHabitDueOn
import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.ToolContext
import java.time.LocalDate
import java.time.ZoneId

private val SCOPES = listOf("all", "inbox", "myday", "today", "upcoming", "overdue")

// ---------------------------------------------------------------------------
// context_today
// ---------------------------------------------------------------------------

private val contextTodayDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "now" to integerSchema("服务端当前时刻 epoch 毫秒。"),
        "nowIso" to stringSchema("服务端当前时刻 ISO-8601（按返回的 zone）。"),
        "today" to stringSchema("本次上下文使用的日期 yyyy-MM-dd。"),
        "zone" to stringSchema("本次上下文使用的 IANA 时区。"),
        "myDay" to arraySchema(taskSummarySchema, description = "「我的一天」任务（含今天完成/手动拉进，已减去移出）。"),
        "dueToday" to arraySchema(taskSummarySchema, description = "未完成且今天到期的任务。"),
        "overdue" to arraySchema(taskSummarySchema, description = "未完成且到期日早于今天的任务。"),
        "habitsDue" to arraySchema(habitDueSummarySchema, description = "今天应做的非归档习惯，带当天打卡状态。"),
        "lists" to arraySchema(listSummarySchema, description = "清单摘要（不含收件箱）。"),
        "counts" to countsSchema,
        "sync" to syncStatusSchema
    )
)

internal class ContextTodayTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "context_today",
        title = "今天的上下文",
        description = "返回指定日期/时区下的「我的一天」、今天到期、逾期、今天应做习惯、清单、" +
            "同步计数与脱敏同步状态。sync.enabled=false / lastSyncOk=false 在单机或未开启同步时正常，" +
            "不代表操作失败。只读。$UNTRUSTED_NOTICE",
        inputSchema = objectSchema(
            linkedMapOf(
                "date" to stringSchema(
                    "上下文日期，yyyy-MM-dd；默认按 zone 的今天。",
                    pattern = DATE_PATTERN
                ),
                "zone" to stringSchema(
                    "IANA 时区（如 Asia/Shanghai）；默认使用调用上下文时区。",
                    minLength = 1,
                    maxLength = 64
                )
            ),
            required = emptyList()
        ),
        outputSchema = envelopeSchema(contextTodayDataSchema),
        annotations = readOnlyAnnotations("今天的上下文")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val zone: ZoneId = resolveZone(arguments.stringArg("zone"), ctx.zone)
        val today: LocalDate = arguments.stringArg("date")?.let { parseDateArg("date", it) }
            ?: localDateOf(ctx.nowMillis, zone)

        val tasks = port.tasks()
        val promoted = port.promotions(today.toString())
        val dismissed = port.dismissed()
        val listIds = ListIds(port)
        val logs = port.habitLogs()
        val loggedDays = loggedHabitDays(logs)
        val epochDay = today.toEpochDay()
        val repeat = repeatIndexOf(port, epochDay)

        val myDay = tasks
            .filter { MyDayRule.belongs(it, today, promoted, dismissed, zone) }
            .sortedWith(taskOrder)
            .map { taskSummary(it, zone, listIds, repeat) }

        val dueToday = tasks
            .filter { !it.isDone() && it.dueDate(zone) == today }
            .sortedWith(taskOrder)
            .map { taskSummary(it, zone, listIds, repeat) }

        val overdue = tasks
            .filter { !it.isDone() && it.dueDate(zone)?.isBefore(today) == true }
            .sortedWith(taskOrder)
            .map { taskSummary(it, zone, listIds, repeat) }

        val habitsDue = port.habits()
            .filter { !it.boolField("archived") && isHabitDueOn(it, today) }
            .sortedWith(compareBy({ it.stringField("name") }, { it.id }))
            .map { habit ->
                linkedMapOf<String, Any?>(
                    "id" to habit.id,
                    "name" to habit.stringField("name", "习惯").ifBlank { "习惯" },
                    "colorIndex" to habit.intField("colorIndex", 0),
                    "remindMinute" to habit.longField("remindMinute")?.toInt(),
                    "archived" to habit.boolField("archived"),
                    "done" to ((habit.id to epochDay) in loggedDays)
                )
            }

        val lists = port.lists()
            .sortedWith(listOrder)
            .map { listSummary(it) }

        val counts = port.counts()
        val sync = port.syncStatus()

        return linkedMapOf<String, Any?>(
            "now" to ctx.nowMillis,
            "nowIso" to isoTime(ctx.nowMillis, zone),
            "today" to today.toString(),
            "zone" to zone.id,
            "myDay" to myDay,
            "dueToday" to dueToday,
            "overdue" to overdue,
            "habitsDue" to habitsDue,
            "lists" to lists,
            "counts" to countsMap(counts),
            "sync" to syncStatusMap(sync, zone)
        )
    }
}

// ---------------------------------------------------------------------------
// my_day_list
// ---------------------------------------------------------------------------

private val myDayListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "date" to stringSchema("查询日期 yyyy-MM-dd。"),
        "zone" to stringSchema("计算日期使用的 IANA 时区。"),
        "items" to arraySchema(taskSummarySchema, description = "「我的一天」任务摘要。"),
        "total" to integerSchema("任务数。"),
        "localOnly" to booleanSchema("恒为 true：我的一天是本地标记，不同步到其它设备。")
    )
)

internal class MyDayListTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "my_day_list",
        title = "我的一天",
        description = "返回指定日期（默认今天）的「我的一天」任务列表，与 context_today.myDay 同源：" +
            "今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 手动拉进 − 已移出。只读；" +
            "「我的一天」是本地标记，不同步到其它设备，也没有加入/移出的写工具。$UNTRUSTED_NOTICE",
        inputSchema = objectSchema(
            linkedMapOf(
                "date" to stringSchema("日期 yyyy-MM-dd；默认上下文时区的今天。", pattern = DATE_PATTERN),
                "zone" to stringSchema(
                    "IANA 时区（如 Asia/Shanghai）；默认使用调用上下文时区。",
                    minLength = 1,
                    maxLength = 64
                )
            ),
            required = emptyList()
        ),
        outputSchema = envelopeSchema(myDayListDataSchema),
        annotations = readOnlyAnnotations("我的一天")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val zone: ZoneId = resolveZone(arguments.stringArg("zone"), ctx.zone)
        val date: LocalDate = arguments.stringArg("date")?.let { parseDateArg("date", it) }
            ?: localDateOf(ctx.nowMillis, zone)
        val listIds = ListIds(port)
        val promotedIds = port.promotions(date.toString())
        val dismissedIds = port.dismissed()
        val repeat = repeatIndexOf(port, date.toEpochDay())
        val items = port.tasks()
            .filter {
                MyDayRule.belongs(
                    task = it,
                    today = date,
                    promotedIds = promotedIds,
                    dismissedIds = dismissedIds,
                    zone = zone
                )
            }
            .sortedWith(taskOrder)
            .map { taskSummary(it, zone, listIds, repeat) }
        return linkedMapOf<String, Any?>(
            "date" to date.toString(),
            "zone" to zone.id,
            "items" to items,
            "total" to items.size,
            "localOnly" to true
        )
    }
}

// ---------------------------------------------------------------------------
// tasks_search
// ---------------------------------------------------------------------------

private val tasksSearchDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "items" to arraySchema(taskSummarySchema, description = "当前页任务摘要。"),
        "nextCursor" to nullableStringSchema("下一页游标；没有更多时为 null。"),
        "total" to integerSchema("当前过滤条件下的总条数（分页前）。")
    )
)

internal class TasksSearchTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "tasks_search",
        title = "搜索任务",
        description = "按范围/清单/完成状态/到期日/关键词分页查询任务摘要，稳定排序（未完成优先、" +
            "dueAt 升序空值后置、id）。只读，不返回备注正文。$UNTRUSTED_NOTICE",
        inputSchema = objectSchema(
            linkedMapOf(
                "query" to stringSchema(
                    "在 title/notes 中不区分大小写包含匹配；空白视为不过滤。",
                    maxLength = 200
                ),
                "scope" to linkedMapOf<String, Any?>(
                    "type" to "string",
                    "enum" to SCOPES,
                    "default" to "all",
                    "description" to "all=全部；inbox=未完成且无到期时间；myday=「我的一天」；" +
                        "today=今天到期；upcoming=到期日晚于今天；overdue=未完成且已逾期。"
                ),
                "listId" to stringSchema(
                    "清单 id（不透明，1–128 字符；接受别名并归一到 canonical id）。",
                    minLength = 1,
                    maxLength = MAX_ID_LENGTH
                ),
                "done" to booleanSchema("若提供，只保留对应完成状态的任务。"),
                "dueFrom" to stringSchema("到期日下界（含），yyyy-MM-dd。", pattern = DATE_PATTERN),
                "dueTo" to stringSchema("到期日上界（含），yyyy-MM-dd。", pattern = DATE_PATTERN),
                "limit" to integerSchema("每页条数。", minimum = 1, maximum = 100, default = 20),
                "cursor" to stringSchema(
                    "上一页返回的不透明游标；参数变化后旧游标会被拒绝。",
                    maxLength = MAX_CURSOR_LENGTH
                )
            ),
            required = emptyList()
        ),
        outputSchema = envelopeSchema(tasksSearchDataSchema),
        annotations = readOnlyAnnotations("搜索任务")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val zone = ctx.zone
        val today = localDateOf(ctx.nowMillis, zone)

        val query = arguments.stringArg("query")?.trim()?.takeIf { it.isNotEmpty() }
        val scope = arguments.stringArg("scope") ?: "all"
        if (scope !in SCOPES) invalidArgument("scope: 必须是 ${SCOPES.joinToString("/")} 之一")
        val listIdRaw = optionalIdArg("listId", arguments.stringArg("listId"))
        val done = arguments.boolArg("done")
        val dueFrom = arguments.stringArg("dueFrom")?.let { parseDateArg("dueFrom", it) }
        val dueTo = arguments.stringArg("dueTo")?.let { parseDateArg("dueTo", it) }
        if (dueFrom != null && dueTo != null && dueFrom.isAfter(dueTo)) {
            invalidArgument("dueFrom: 不能晚于 dueTo")
        }
        val limit = arguments.intArg("limit") ?: 20
        if (limit !in 1..100) invalidArgument("limit: 必须在 1–100 之间")
        val cursor = arguments.stringArg("cursor")

        val listIds = ListIds(port)
        val wantedListId = listIdRaw?.let { listIds.of(it) }
        val promoted = if (scope == "myday") port.promotions(today.toString()) else emptySet()
        val dismissed = if (scope == "myday") port.dismissed() else emptySet()
        val repeat = repeatIndexOf(port, today.toEpochDay())

        val filtered = port.tasks().filter { task ->
            when (scope) {
                "all" -> true
                "inbox" -> !task.isDone() && task.dueAt() == null
                "myday" -> MyDayRule.belongs(task, today, promoted, dismissed, zone)
                "today" -> task.dueDate(zone) == today
                "upcoming" -> task.dueDate(zone)?.isAfter(today) == true
                "overdue" -> !task.isDone() && task.dueDate(zone)?.isBefore(today) == true
                else -> false
            }
        }.filter { task ->
            wantedListId == null || listIds.of(task.data["listUuid"]?.toString()) == wantedListId
        }.filter { task ->
            done == null || task.isDone() == done
        }.filter { task ->
            if (query == null) return@filter true
            task.stringField("title").contains(query, ignoreCase = true) ||
                task.stringField("notes").contains(query, ignoreCase = true)
        }.filter { task ->
            if (dueFrom == null && dueTo == null) return@filter true
            val due = task.dueDate(zone) ?: return@filter false
            (dueFrom == null || !due.isBefore(dueFrom)) && (dueTo == null || !due.isAfter(dueTo))
        }

        val sorted = filtered.sortedWith(taskOrder)
        val fingerprint = parameterFingerprint(
            listOf("tasks_search", "v1", query, scope, wantedListId, done, dueFrom, dueTo, limit)
        )
        val offset = cursor?.let { decodeCursor(it, fingerprint) } ?: 0
        val page = sorted.drop(offset).take(limit)
        val nextOffset = offset + page.size
        val nextCursor = if (nextOffset < sorted.size) encodeCursor(nextOffset, fingerprint) else null

        return linkedMapOf<String, Any?>(
            "items" to page.map { taskSummary(it, zone, listIds, repeat) },
            "nextCursor" to nextCursor,
            "total" to sorted.size
        )
    }
}
