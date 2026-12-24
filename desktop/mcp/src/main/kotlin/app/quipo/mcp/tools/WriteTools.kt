package app.quipo.mcp.tools

import app.quipo.core.ColorPalette
import app.quipo.core.RepeatBacklogAction
import app.quipo.core.RepeatRule
import app.quipo.core.TaskRepeatRules
import app.quipo.core.occurrenceEpochDay
import app.quipo.core.occurrenceStatus
import app.quipo.core.occurrenceTaskUuid
import app.quipo.core.repeatEffectiveEpochDay
import app.quipo.core.repeatEndEpochDay
import app.quipo.core.repeatIntervalDays
import app.quipo.core.repeatMode
import app.quipo.core.repeatWeekdays
import app.quipo.mcp.data.FieldUpdate
import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.data.McpIdempotencyStore
import app.quipo.mcp.data.McpWritePort
import app.quipo.mcp.data.MemoCreateInput
import app.quipo.mcp.data.MemoPatch
import app.quipo.mcp.data.SyncTriggerStatus
import app.quipo.mcp.data.TaskCreateInput
import app.quipo.mcp.data.TaskPatch
import app.quipo.mcp.data.canonicalArgumentsHash
import app.quipo.mcp.data.isProvided
import app.quipo.mcp.data.providedValueOrNull
import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.McpToolException
import app.quipo.mcp.protocol.ToolContext

/**
 * 本轮 15 个写/动作工具（任务/清单/备忘/习惯/同步 + 课表设置与课程 + 开始新课表）。
 *
 * 桌面适配器只需要实现 [McpWritePort] 与已有的 [McpDataPort]，然后暴露
 * `WriteTools(writePort, readPort, idempotencyStore).tools`。工具名固定，
 * 顺序任意（协议层 `tools/list` 按 name 排序）。
 *
 * [idempotencyStore] 为 null 时创建类工具退化为非幂等（仍可用）；
 * [nowProvider] 只在端口没有返回完成时刻时兜底，便于测试注入。
 */
class WriteTools(
    private val port: McpWritePort,
    private val readPort: McpDataPort,
    private val idempotencyStore: McpIdempotencyStore? = null,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val startNewConfirm: ((TimetableStartNewRequest) -> TimetableStartNewDecision)? = null
) {

    val tools: List<McpTool> = listOf(
        TasksCreateTool(port, readPort, idempotencyStore),
        TasksUpdateTool(port, readPort),
        TasksSetDoneTool(port, readPort, nowProvider),
        TasksRepeatStopTool(port, readPort),
        TasksMoveToListTool(port, readPort),
        ListsCreateTool(port, readPort),
        MemosCreateTool(port, readPort, idempotencyStore),
        MemosUpdateTool(port, readPort),
        HabitsCheckInTool(port, readPort),
        SyncTriggerTool(port),
        ListsUpdateTool(port, readPort),
        TimetableUpdateTool(port, readPort),
        CoursesCreateBatchTool(port, readPort),
        CoursesUpdateTool(port, readPort),
        TimetableStartNewTool(port, readPort, startNewConfirm, nowProvider)
    )

    companion object {
        val TOOL_NAMES: Set<String> = linkedSetOf(
            "tasks_create",
            "tasks_update",
            "tasks_set_done",
            "tasks_repeat_stop",
            "tasks_move_to_list",
            "lists_create",
            "memos_create",
            "memos_update",
            "habits_check_in",
            "sync_trigger",
            "lists_update",
            "timetable_update",
            "courses_create_batch",
            "courses_update",
            "timetable_start_new"
        )
    }
}

// ---------------------------------------------------------------------------
// 公共辅助
// ---------------------------------------------------------------------------

/** 解析 listId：null = 收件箱；否则 canonical 化并确认清单存在，返回 (listUuid, listName)。 */
private fun resolveList(readPort: McpDataPort, listIdRaw: String?): Pair<String?, String> {
    if (listIdRaw == null) return null to "收件箱"
    val canonical = ListIds(readPort).of(listIdRaw) ?: listIdRaw
    val list = readPort.entity("list", canonical) ?: notFound("listId: 清单不存在")
    val name = list.stringField("name", "收件箱").ifBlank { "收件箱" }
    return list.id to name
}

/**
 * 幂等预检：命中且参数哈希一致返回原条目；参数不同抛 CONFLICT。
 *
 * 说明：get 与 record 之间不是原子的；同一 clientRequestId 的**并发**调用仍可能各创建一次。
 * 宿主对写工具串行化或后续加 reserve 语义可消除该窗口；顺序重试是安全的。
 */
private fun checkIdempotency(
    store: McpIdempotencyStore?,
    tool: String,
    clientRequestId: String?,
    argsHash: String
): McpIdempotencyStore.Entry? {
    if (store == null || clientRequestId == null) return null
    val existing = store.get(tool, clientRequestId) ?: return null
    if (existing.argsHash != argsHash) {
        throw McpToolException(
            code = "CONFLICT",
            message = "$tool: clientRequestId 已用于不同参数；请复用原参数或换一个 clientRequestId",
            retryable = false
        )
    }
    return existing
}

private fun recordIdempotency(
    store: McpIdempotencyStore?,
    tool: String,
    clientRequestId: String?,
    argsHash: String,
    entityId: String
) {
    if (store == null || clientRequestId == null) return
    store.record(tool, clientRequestId, argsHash, entityId)
}

internal fun intValue(field: String, raw: Any?): Int {
    val number = raw as? Number ?: invalidArgument("$field: 必须是整数")
    val asLong = number.toLong()
    if (asLong < Int.MIN_VALUE || asLong > Int.MAX_VALUE || number.toDouble() % 1.0 != 0.0) {
        invalidArgument("$field: 必须是整数")
    }
    return asLong.toInt()
}

// ---------------------------------------------------------------------------
// 重复规则参数（tasks_create / tasks_update / tasks_set_done / tasks_repeat_stop）
// ---------------------------------------------------------------------------

internal const val BACKLOG_DECISION_REQUIRED: String = "BACKLOG_DECISION_REQUIRED"

private fun repeatModeArgSchema(withDefault: Boolean): Map<String, Any?> =
    linkedMapOf<String, Any?>(
        "type" to "string",
        "enum" to REPEAT_MODES,
        "description" to
            "重复方式：NONE=不重复；WEEKLY=每周固定几天（用 repeatWeekdays）；INTERVAL=每隔 N 天" +
            "（用 repeatIntervalDays）。重复从保存当天起生效，不补开启/修改前的日期。"
    ).apply { if (withDefault) put("default", RepeatRule.MODE_NONE) }

private fun repeatWeekdaysArgSchema(withDefault: Boolean): Map<String, Any?> =
    integerSchema(
        "每周重复的星期位图：周一=bit0、周二=bit1 … 周日=bit6，至少 1 位（1–127）。" +
            "例如周一三五=1+4+16=21；非 WEEKLY 时保留默认值。",
        minimum = 1,
        maximum = RepeatRule.ALL_WEEKDAYS,
        default = if (withDefault) RepeatRule.ALL_WEEKDAYS else null
    )

private fun repeatIntervalArgSchema(withDefault: Boolean): Map<String, Any?> =
    integerSchema(
        "每隔几天重复（INTERVAL 用），范围 ${RepeatRule.MIN_INTERVAL_DAYS}–${RepeatRule.MAX_INTERVAL_DAYS}；" +
            "非 INTERVAL 时保留默认值。",
        minimum = RepeatRule.MIN_INTERVAL_DAYS,
        maximum = RepeatRule.MAX_INTERVAL_DAYS,
        default = if (withDefault) RepeatRule.DEFAULT_INTERVAL_DAYS else null
    )

private val repeatEndEpochDayArgSchema: Map<String, Any?> = linkedMapOf(
    "type" to listOf("integer", "null"),
    "description" to
        "重复结束日期（本地 epochDay，含当天；可用 context_today 的 today 换算）；null 或不传=永不结束。" +
        "不能早于当前这一期的日期。"
)

private fun repeatAutoSkipArgSchema(withDefault: Boolean): Map<String, Any?> =
    booleanSchema("是否在新一期开始时自动跳过更早的未完成期（逾期自动跳过）；默认 false。")
        .let { schema -> if (withDefault) LinkedHashMap(schema).apply { put("default", false) } else schema }

/** 解析 repeatMode；未提供返回 null。 */
private fun parseRepeatModeArg(name: String, raw: Any?): String? {
    if (raw == null) return null
    val value = raw as? String ?: invalidArgument("$name: 必须是字符串")
    if (value !in REPEAT_MODES) invalidArgument("$name: 必须是 NONE/WEEKLY/INTERVAL 之一")
    return value
}

/** 解析重复结束日期 epochDay；显式 null 返回 null。 */
private fun parseEpochDayArg(field: String, raw: Any?): Long? {
    if (raw == null) return null
    val number = raw as? Number ?: invalidArgument("$field: 必须是整数 epochDay 或 null")
    if (number.toDouble() % 1.0 != 0.0) invalidArgument("$field: 必须是整数 epochDay")
    return number.toLong()
}

/**
 * 语义校验最终重复规则（schema 与类型校验之后）。
 *
 * [activeEpochDay] 是当前活动 occurrence 的日期（没有历史时退回任务到期日/今天）：
 * 结束日期不能早于它。NONE 直接通过（字段由数据层复位）。
 */
private fun validateRepeatRule(
    mode: String,
    weekdays: Int,
    intervalDays: Int,
    endEpochDay: Long?,
    effectiveEpochDay: Long?,
    activeEpochDay: Long?,
    todayEpochDay: Long
) {
    val error = TaskRepeatRules.validationError(
        mode = mode,
        weekdays = weekdays,
        intervalDays = intervalDays,
        endEpochDay = endEpochDay,
        effectiveEpochDay = if (mode == RepeatRule.MODE_NONE) null else effectiveEpochDay,
        activeEpochDay = activeEpochDay,
        todayEpochDay = todayEpochDay
    )
    if (error != null) invalidArgument(error)
}

/** 当前活动 occurrence 的 epochDay；没有 occurrence 时退回任务到期日，再退回今天。 */
private fun activeRepeatEpochDay(
    readPort: McpDataPort,
    taskId: String,
    task: app.quipo.core.Merger.Entity,
    zone: java.time.ZoneId,
    todayEpochDay: Long
): Long {
    val active = readPort.allOccurrences()
        .filter { it.occurrenceTaskUuid() == taskId }
        .filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
        .minOfOrNull { it.occurrenceEpochDay() }
    if (active != null) return active
    val anchor = (task.data["dueAt"] as? Number)?.toLong()
        ?: (task.data["startAt"] as? Number)?.toLong()
        ?: (task.data["endAt"] as? Number)?.toLong()
    return anchor?.let { localDateOf(it, zone).toEpochDay() } ?: todayEpochDay
}

/** 解析 tasks_update 的 patch 对象；未知字段、空 patch、错误类型都在这里拒绝。 */
private fun parseTaskPatch(raw: Any?): TaskPatch {
    val map = raw as? Map<*, *> ?: invalidArgument("patch: 必须是对象")
    @Suppress("UNCHECKED_CAST")
    val args = map as Map<String, Any?>
    val allowed = setOf(
        "title", "notes", "dueAt", "startAt", "endAt", "important", "urgent", "reminderMinutes",
        "repeatMode", "repeatWeekdays", "repeatIntervalDays", "repeatEndEpochDay", "repeatAutoSkipOverdue"
    )
    args.keys.forEach { key ->
        if (key !in allowed) invalidArgument("patch: 不支持字段 $key（可接受 done/listId 的专用工具，或 createdAt 等由系统维护的字段）")
    }
    if (args.isEmpty()) invalidArgument("patch: 至少提供一个字段")

    var patch = TaskPatch()
    if (args.containsKey("title")) {
        val value = args["title"] as? String ?: invalidArgument("patch.title: 必须是字符串")
        patch = patch.copy(title = FieldUpdate.Set(requireText("patch.title", value, MAX_TITLE_LENGTH, true)!!))
    }
    if (args.containsKey("notes")) {
        val value = args["notes"] as? String ?: invalidArgument("patch.notes: 必须是字符串")
        patch = patch.copy(notes = FieldUpdate.Set(requireText("patch.notes", value, MAX_BODY_LENGTH, false)!!))
    }
    if (args.containsKey("dueAt")) {
        patch = patch.copy(dueAt = FieldUpdate.Set(parseTimeArg("patch.dueAt", args["dueAt"])))
    }
    if (args.containsKey("startAt")) {
        patch = patch.copy(startAt = FieldUpdate.Set(parseTimeArg("patch.startAt", args["startAt"])))
    }
    if (args.containsKey("endAt")) {
        patch = patch.copy(endAt = FieldUpdate.Set(parseTimeArg("patch.endAt", args["endAt"])))
    }
    if (args.containsKey("important")) {
        val value = args["important"] as? Boolean ?: invalidArgument("patch.important: 必须是布尔值")
        patch = patch.copy(important = FieldUpdate.Set(value))
    }
    if (args.containsKey("urgent")) {
        val value = args["urgent"] as? Boolean ?: invalidArgument("patch.urgent: 必须是布尔值")
        patch = patch.copy(urgent = FieldUpdate.Set(value))
    }
    if (args.containsKey("reminderMinutes")) {
        val value = intValue("patch.reminderMinutes", args["reminderMinutes"])
        patch = patch.copy(reminderMinutes = FieldUpdate.Set(requireReminderMinutes(value)))
    }
    if (args.containsKey("repeatMode")) {
        val value = parseRepeatModeArg("patch.repeatMode", args["repeatMode"])!!
        patch = patch.copy(repeatMode = FieldUpdate.Set(value))
    }
    if (args.containsKey("repeatWeekdays")) {
        val value = intValue("patch.repeatWeekdays", args["repeatWeekdays"])
        if (value !in 1..RepeatRule.ALL_WEEKDAYS) {
            invalidArgument("patch.repeatWeekdays: 必须在 1–${RepeatRule.ALL_WEEKDAYS} 之间（每周重复至少选择一天）")
        }
        patch = patch.copy(repeatWeekdays = FieldUpdate.Set(value))
    }
    if (args.containsKey("repeatIntervalDays")) {
        val value = intValue("patch.repeatIntervalDays", args["repeatIntervalDays"])
        if (value !in RepeatRule.MIN_INTERVAL_DAYS..RepeatRule.MAX_INTERVAL_DAYS) {
            invalidArgument(
                "patch.repeatIntervalDays: 必须在 ${RepeatRule.MIN_INTERVAL_DAYS}–${RepeatRule.MAX_INTERVAL_DAYS} 之间"
            )
        }
        patch = patch.copy(repeatIntervalDays = FieldUpdate.Set(value))
    }
    if (args.containsKey("repeatEndEpochDay")) {
        patch = patch.copy(
            repeatEndEpochDay = FieldUpdate.Set(parseEpochDayArg("patch.repeatEndEpochDay", args["repeatEndEpochDay"]))
        )
    }
    if (args.containsKey("repeatAutoSkipOverdue")) {
        val value = args["repeatAutoSkipOverdue"] as? Boolean
            ?: invalidArgument("patch.repeatAutoSkipOverdue: 必须是布尔值")
        patch = patch.copy(repeatAutoSkipOverdue = FieldUpdate.Set(value))
    }
    return patch
}

// ---------------------------------------------------------------------------
// tasks_create
// ---------------------------------------------------------------------------

private val createTaskDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "entity" to nullableObjectSchema(writeTaskDetailSchema, "创建的任务；幂等重放且原实体已删除时为 null。"),
        "id" to stringSchema("任务 id。"),
        "changed" to booleanSchema("本次调用是否产生写入；幂等重放为 false。"),
        "idempotentReplay" to booleanSchema("是否命中 clientRequestId 幂等缓存。"),
        "deleted" to booleanSchema("幂等重放时原实体是否已不存在/已删除；正常创建为 false。"),
        "sync" to syncHintSchema
    )
)

private class TasksCreateTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort,
    private val idempotencyStore: McpIdempotencyStore?
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "tasks_create",
        title = "创建任务",
        description = "在本机创建一条任务并立即进入同步队列：标题 trim 后非空（≤500），dueAt 必填（日程必须有日期与具体时刻），" +
            "可选备注、开始/结束时间、" +
            "重要/紧急、清单（null=收件箱）、提醒分钟数与重复规则" +
            "（repeatMode=NONE/WEEKLY/INTERVAL 及 repeatWeekdays/repeatIntervalDays/repeatEndEpochDay/repeatAutoSkipOverdue；" +
            "重复从保存当天起生效）。清单名由工具根据 listId 查出，不接受调用方传 listName。" +
            "日程类任务（有起止时间）请传 startAt/endAt，通常同时传 dueAt=startAt 以便出现在「我的一天」/时间线；" +
            "备注（考场、座位等）写 notes；需要新清单时先 lists_create 建清单拿到 listId。" +
            "传 clientRequestId 时同一 id + 相同参数 24 小时内重试不会重复创建（不同参数返回 CONFLICT）；不传则不保证幂等。" +
            "写操作立即对本机生效并进入同步，但不承诺已到手机。$DELETE_NOT_HERE_NOTE $WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "title" to stringSchema(
                    "任务标题；trim 后必须非空，最多 500 个字符。",
                    minLength = 1,
                    maxLength = MAX_TITLE_LENGTH
                ),
                "notes" to stringSchema("备注；最多 20000 个字符。", maxLength = MAX_BODY_LENGTH),
                "dueAt" to timeArgSchema("到期时间（必填）：epoch 毫秒或带偏移 ISO-8601；10 位秒级时间戳会被拒绝。"),
                "startAt" to timeArgSchema("开始时间：epoch 毫秒或带偏移 ISO-8601。"),
                "endAt" to timeArgSchema("结束时间：epoch 毫秒或带偏移 ISO-8601；不能早于 startAt。"),
                "important" to booleanSchema("是否重要；默认 false。"),
                "urgent" to booleanSchema("是否紧急；默认 false。"),
                "listId" to nullableIdSchema("清单 id；null 或省略表示收件箱。工具会归一到 canonical id 并查出清单名。"),
                "reminderMinutes" to integerSchema(
                    "提前提醒分钟数；默认 10，-1 表示关闭，范围 -1–10080。",
                    minimum = REMINDER_MINUTES_MIN,
                    maximum = REMINDER_MINUTES_MAX,
                    default = DEFAULT_REMINDER_MINUTES
                ),
                "repeatMode" to repeatModeArgSchema(withDefault = true),
                "repeatWeekdays" to repeatWeekdaysArgSchema(withDefault = true),
                "repeatIntervalDays" to repeatIntervalArgSchema(withDefault = true),
                "repeatEndEpochDay" to repeatEndEpochDayArgSchema,
                "repeatAutoSkipOverdue" to repeatAutoSkipArgSchema(withDefault = true),
                "clientRequestId" to stringSchema(
                    "可选幂等键（1–128 字符）：同一 id + 相同参数 24 小时内重试不会重复创建；不同参数返回 CONFLICT。",
                    minLength = 1,
                    maxLength = MAX_CLIENT_REQUEST_ID_LENGTH
                )
            ),
            required = listOf("title", "dueAt")
        ),
        outputSchema = envelopeSchema(createTaskDataSchema),
        annotations = writeAnnotations("创建任务", idempotent = false)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val zone = ctx.zone
        val title = requireText("title", arguments.stringArg("title"), MAX_TITLE_LENGTH, required = true)!!
        val notes = requireText("notes", arguments.stringArg("notes"), MAX_BODY_LENGTH, required = false) ?: ""
        val dueAt = parseTimeArg("dueAt", arguments["dueAt"])
            ?: invalidArgument("dueAt: 必填；日程必须包含日期与具体时刻")
        val startAt = parseTimeArg("startAt", arguments["startAt"])
        val endAt = parseTimeArg("endAt", arguments["endAt"])
        validateTimeRange(startAt, endAt)
        val important = arguments.boolArg("important") ?: false
        val urgent = arguments.boolArg("urgent") ?: false
        val listIdRaw = optionalIdArg("listId", arguments.stringArg("listId"))
        val (listUuid, listName) = resolveList(readPort, listIdRaw)
        val reminderMinutes = requireReminderMinutes(arguments.intArg("reminderMinutes"))
        val clientRequestId = requireClientRequestId(arguments.stringArg("clientRequestId"))

        val todayEpochDay = localDateOf(ctx.nowMillis, zone).toEpochDay()
        val repeatMode = parseRepeatModeArg("repeatMode", arguments["repeatMode"]) ?: RepeatRule.MODE_NONE
        val repeatFieldsProvided = listOf(
            "repeatWeekdays", "repeatIntervalDays", "repeatEndEpochDay", "repeatAutoSkipOverdue"
        ).any { arguments.containsKey(it) }
        if (repeatMode == RepeatRule.MODE_NONE && repeatFieldsProvided) {
            invalidArgument(
                "repeatMode: 设置 repeatWeekdays/repeatIntervalDays/repeatEndEpochDay/repeatAutoSkipOverdue " +
                    "时必须同时指定 repeatMode=WEEKLY 或 INTERVAL（NONE 表示不重复）"
            )
        }
        val repeatWeekdays = arguments.intArg("repeatWeekdays") ?: RepeatRule.ALL_WEEKDAYS
        val repeatIntervalDays = arguments.intArg("repeatIntervalDays") ?: RepeatRule.DEFAULT_INTERVAL_DAYS
        val repeatEndEpochDay = parseEpochDayArg("repeatEndEpochDay", arguments["repeatEndEpochDay"])
        val repeatAutoSkipOverdue = arguments.boolArg("repeatAutoSkipOverdue") ?: false
        val anchorEpochDay = (dueAt ?: startAt ?: endAt)
            ?.let { localDateOf(it, zone).toEpochDay() }
            ?: todayEpochDay
        validateRepeatRule(
            mode = repeatMode,
            weekdays = repeatWeekdays,
            intervalDays = repeatIntervalDays,
            endEpochDay = repeatEndEpochDay,
            effectiveEpochDay = todayEpochDay,
            activeEpochDay = anchorEpochDay,
            todayEpochDay = todayEpochDay
        )

        val argsHash = canonicalArgumentsHash(
            linkedMapOf(
                "title" to title,
                "notes" to notes,
                "dueAt" to dueAt,
                "startAt" to startAt,
                "endAt" to endAt,
                "important" to important,
                "urgent" to urgent,
                "listUuid" to listUuid,
                "reminderMinutes" to reminderMinutes,
                "repeatMode" to repeatMode,
                "repeatWeekdays" to if (repeatMode == RepeatRule.MODE_NONE) RepeatRule.ALL_WEEKDAYS else repeatWeekdays,
                "repeatIntervalDays" to if (repeatMode == RepeatRule.MODE_NONE) RepeatRule.DEFAULT_INTERVAL_DAYS else repeatIntervalDays,
                "repeatEndEpochDay" to if (repeatMode == RepeatRule.MODE_NONE) null else repeatEndEpochDay,
                "repeatAutoSkipOverdue" to (repeatMode != RepeatRule.MODE_NONE && repeatAutoSkipOverdue)
            )
        )

        val replay = checkIdempotency(idempotencyStore, "tasks_create", clientRequestId, argsHash)
        if (replay != null) {
            val current = readPort.entity("task", replay.entityId)
            return linkedMapOf<String, Any?>(
                "entity" to current?.let {
                    taskDetail(it, zone, ListIds(readPort), repeatIndexOf(readPort, todayEpochDay))
                },
                "id" to replay.entityId,
                "changed" to false,
                "idempotentReplay" to true,
                "deleted" to (current == null),
                "sync" to syncHint(readPort.syncStatus(), SCOPE_TASKS)
            )
        }

        val created = port.createTask(
            TaskCreateInput(
                title = title,
                notes = notes,
                dueAt = dueAt,
                startAt = startAt,
                endAt = endAt,
                important = important,
                urgent = urgent,
                listUuid = listUuid,
                listName = listName,
                reminderMinutes = reminderMinutes,
                repeatMode = repeatMode,
                repeatWeekdays = repeatWeekdays,
                repeatIntervalDays = repeatIntervalDays,
                repeatEndEpochDay = repeatEndEpochDay,
                repeatAutoSkipOverdue = repeatAutoSkipOverdue
            )
        )
        // 先记录幂等键再回查：即使回查失败，重试也不会重复创建。
        recordIdempotency(idempotencyStore, "tasks_create", clientRequestId, argsHash, created.id)
        val confirmed = readPort.entity("task", created.id)
            ?: throw McpToolException(
                code = "INTERNAL",
                message = "任务已创建但无法回查；请稍后用 entity_get 确认",
                retryable = true,
                details = linkedMapOf("id" to created.id)
            )
        return linkedMapOf<String, Any?>(
            "entity" to taskDetail(
                confirmed,
                zone,
                ListIds(readPort),
                repeatIndexOf(readPort, todayEpochDay)
            ),
            "id" to created.id,
            "changed" to true,
            "idempotentReplay" to false,
            "deleted" to false,
            "sync" to syncHint(readPort.syncStatus(), SCOPE_TASKS)
        )
    }
}

// ---------------------------------------------------------------------------
// tasks_update
// ---------------------------------------------------------------------------

private val taskPatchProperties: LinkedHashMap<String, Any?> = linkedMapOf(
    "title" to stringSchema("新标题；trim 后非空，≤500。", minLength = 1, maxLength = MAX_TITLE_LENGTH),
    "notes" to stringSchema("新备注；≤20000。", maxLength = MAX_BODY_LENGTH),
    "dueAt" to timeArgSchema("新到期时间；不能清除（日程必须有日期与具体时刻）。", nullable = true),
    "startAt" to timeArgSchema("新开始时间；显式 null 清除。", nullable = true),
    "endAt" to timeArgSchema("新结束时间；显式 null 清除；最终值不能早于 startAt。", nullable = true),
    "important" to booleanSchema("是否重要。"),
    "urgent" to booleanSchema("是否紧急。"),
    "reminderMinutes" to integerSchema(
        "提醒分钟数；-1 关闭，范围 -1–10080。",
        minimum = REMINDER_MINUTES_MIN,
        maximum = REMINDER_MINUTES_MAX
    ),
    "repeatMode" to repeatModeArgSchema(withDefault = false),
    "repeatWeekdays" to repeatWeekdaysArgSchema(withDefault = false),
    "repeatIntervalDays" to repeatIntervalArgSchema(withDefault = false),
    "repeatEndEpochDay" to repeatEndEpochDayArgSchema,
    "repeatAutoSkipOverdue" to repeatAutoSkipArgSchema(withDefault = false)
)

private val taskPatchSchema: Map<String, Any?> = withKeywords(
    objectSchema(taskPatchProperties, required = emptyList()),
    "minProperties" to 1
)

private val updateTaskDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "entity" to writeTaskDetailSchema,
        "changed" to booleanSchema("是否有字段实际变化；无变化也返回成功。"),
        "changedFields" to arraySchema(stringSchema("实际变化的字段名。"), description = "实际变化的字段名；无变化为空数组。"),
        "sync" to syncHintSchema
    )
)

private class TasksUpdateTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "tasks_update",
        title = "修改任务",
        description = "按 id 修改任务的指定字段（patch 至少一个字段）：title/notes/dueAt/startAt/endAt/important/urgent/" +
            "reminderMinutes/repeatMode/repeatWeekdays/repeatIntervalDays/repeatEndEpochDay/repeatAutoSkipOverdue。" +
            "只改提供的字段；startAt/endAt 显式 null 表示清除，dueAt 不能清除（日程必须有日期与具体时刻）。不接受 done/listId/createdAt：" +
            "完成状态用 tasks_set_done，清单归属用 tasks_move_to_list。" +
            "重复规则：可打开重复、改频率/截止/自动跳过；但不能用 repeatMode=NONE 停止重复，" +
            "停止必须用 tasks_repeat_stop（避免误清积压）。任务不存在返回 NOT_FOUND。" +
            "写操作立即对本机生效并进入同步，但不承诺已到手机。$DELETE_NOT_HERE_NOTE $WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema("任务 id（不透明，1–128 字符）。", minLength = 1, maxLength = MAX_ID_LENGTH),
                "patch" to taskPatchSchema
            ),
            required = listOf("id", "patch")
        ),
        outputSchema = envelopeSchema(updateTaskDataSchema),
        annotations = writeAnnotations("修改任务", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val id = requireIdArg("id", arguments.stringArg("id"))
        val current = readPort.entity("task", id) ?: notFound("id: 未找到任务")
        val patch = parseTaskPatch(arguments["patch"])
        if (patch.dueAt.isProvided && patch.dueAt.providedValueOrNull() == null) {
            invalidArgument("dueAt: 不能清除；日程必须包含日期与具体时刻")
        }
        val zone = ctx.zone
        val todayEpochDay = localDateOf(ctx.nowMillis, zone).toEpochDay()

        val finalStart = if (patch.startAt.isProvided) patch.startAt.providedValueOrNull() else current.longField("startAt")
        val finalEnd = if (patch.endAt.isProvided) patch.endAt.providedValueOrNull() else current.longField("endAt")
        validateTimeRange(finalStart, finalEnd)

        val repeatPatchProvided = listOf(
            patch.repeatMode, patch.repeatWeekdays, patch.repeatIntervalDays,
            patch.repeatEndEpochDay, patch.repeatAutoSkipOverdue
        ).any { it.isProvided }
        if (repeatPatchProvided) {
            val repeatFieldNames = setOf(
                "repeatMode", "repeatWeekdays", "repeatIntervalDays",
                "repeatEndEpochDay", "repeatAutoSkipOverdue"
            )
            val providedRepeatFields = patch.fieldNames.filter { it in repeatFieldNames }
            val currentMode = current.repeatMode()
            if (patch.repeatMode.isProvided && patch.repeatMode.providedValueOrNull() == RepeatRule.MODE_NONE) {
                if (currentMode != RepeatRule.MODE_NONE) {
                    throw McpToolException(
                        code = "INVALID_ARGUMENT",
                        message = "repeatMode: 不能用 tasks_update 把重复改为 NONE 来停止重复；" +
                            "请调用 tasks_repeat_stop（保留当前一期为普通任务、跳过其余积压、保留历史）",
                        retryable = false
                    )
                }
                if (providedRepeatFields.size > 1) {
                    invalidArgument("repeatMode: 任务本身不重复时不能再设置其它重复字段")
                }
            }
            val finalMode = patch.repeatMode.providedValueOrNull() ?: currentMode
            if (finalMode == RepeatRule.MODE_NONE && providedRepeatFields.any { it != "repeatMode" }) {
                invalidArgument("repeatMode: 先设置 repeatMode=WEEKLY 或 INTERVAL 才能修改其它重复字段")
            }
            val finalWeekdays = patch.repeatWeekdays.providedValueOrNull() ?: current.repeatWeekdays()
            val finalInterval = patch.repeatIntervalDays.providedValueOrNull() ?: current.repeatIntervalDays()
            val finalRepeatEnd = if (patch.repeatEndEpochDay.isProvided) {
                patch.repeatEndEpochDay.providedValueOrNull()
            } else {
                current.repeatEndEpochDay()
            }
            val finalDue = if (patch.dueAt.isProvided) patch.dueAt.providedValueOrNull() else current.longField("dueAt")
            val scheduleChanged = finalDue != current.longField("dueAt") ||
                finalStart != current.longField("startAt") ||
                finalEnd != current.longField("endAt")
            // 写端只在改规则字段或日程时间时把生效日重置为今天；只切 autoSkip/其它字段保留旧生效日。
            val ruleFieldTouched = providedRepeatFields.any {
                it == "repeatMode" || it == "repeatWeekdays" || it == "repeatIntervalDays" || it == "repeatEndEpochDay"
            }
            val effectiveEpochDay = if (ruleFieldTouched || scheduleChanged) {
                todayEpochDay
            } else {
                current.repeatEffectiveEpochDay() ?: todayEpochDay
            }
            val anchorEpochDay = (finalDue ?: finalStart ?: finalEnd)
                ?.let { localDateOf(it, zone).toEpochDay() }
                ?: todayEpochDay
            validateRepeatRule(
                mode = finalMode,
                weekdays = finalWeekdays,
                intervalDays = finalInterval,
                endEpochDay = finalRepeatEnd,
                effectiveEpochDay = effectiveEpochDay,
                // 改期时按新锚点校验；否则按当前活动期（最早 PENDING，退回任务日期）。
                activeEpochDay = if (scheduleChanged) {
                    anchorEpochDay
                } else {
                    activeRepeatEpochDay(readPort, id, current, zone, todayEpochDay)
                },
                todayEpochDay = todayEpochDay
            )
        }

        val outcome = (
            try {
                port.updateTask(id, patch, "AI：tasks_update")
            } catch (e: IllegalArgumentException) {
                // Store 的撞期/规则校验等业务拒绝：保留中文原因，映射为 INVALID_ARGUMENT（不重试、不误报成功）。
                invalidArgument(e.message?.takeIf { it.isNotBlank() } ?: "任务更新被拒绝：参数或重复规则无效")
            }
            ) ?: notFound("id: 未找到任务")
        return linkedMapOf<String, Any?>(
            "entity" to taskDetail(
                outcome.entity,
                zone,
                ListIds(readPort),
                repeatIndexOf(readPort, todayEpochDay)
            ),
            "changed" to outcome.changed,
            "changedFields" to outcome.changedFields.sorted(),
            "sync" to syncHint(readPort.syncStatus(), SCOPE_TASKS)
        )
    }
}

// ---------------------------------------------------------------------------
// tasks_set_done
// ---------------------------------------------------------------------------

private val setDoneDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "task" to writeTaskDetailSchema,
        "done" to booleanSchema("最终完成状态。"),
        "doneAt" to nullableIntegerSchema("完成时刻 epoch 毫秒；未完成为 null。"),
        "doneAtIso" to nullableStringSchema("完成时刻 ISO-8601；未完成为 null。"),
        "changed" to booleanSchema("状态是否实际变化；已满足时为 false 且不写 op。"),
        "overdueOthers" to integerSchema(
            "除本次外仍 PENDING 且早于今天的 occurrence 数（重复任务；普通任务为 0）。"
        ),
        "skippedBacklog" to integerSchema(
            "本次被标为 SKIPPED 的积压条数；只有显式 repeatBacklogAction=SKIP 才会 > 0。"
        ),
        "repeatPendingCount" to integerSchema("操作后该任务剩余 PENDING occurrence 数；普通任务为 0。"),
        "sync" to syncHintSchema
    )
)

private class TasksSetDoneTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort,
    private val nowProvider: () -> Long
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "tasks_set_done",
        title = "设置任务完成状态",
        description = "把任务设为完成（done=true）或未完成（done=false）。普通任务比较当前状态，已满足则不写 op。" +
            "重复任务只作用于当前活动一期；若除本次外还有逾期未完成（积压），必须传 repeatBacklogAction 才能完成：" +
            "KEEP=只完成本次（积压保留）；SKIP=完成本次并跳过其余逾期（不记完成）。未传时返回 " +
            "BACKLOG_DECISION_REQUIRED（含 backlogCount），应先询问用户，不要自行选择 SKIP。" +
            "注意：重复任务每次调用完成的是当前最早一期，再次用相同参数调用会继续完成下一期；" +
            "本工具不保证幂等，不要自动重试。" +
            "done=false 只撤销最近完成的一期，忽略 repeatBacklogAction。普通任务忽略该参数。" +
            "返回最终 done/doneAt、overdueOthers/skippedBacklog 与任务实体。任务不存在返回 NOT_FOUND。" +
            "写操作立即对本机生效并进入同步，但不承诺已到手机。$DELETE_NOT_HERE_NOTE $WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema("任务 id（不透明，1–128 字符）。", minLength = 1, maxLength = MAX_ID_LENGTH),
                "done" to booleanSchema("期望的完成状态：true=完成，false=未完成。"),
                "repeatBacklogAction" to linkedMapOf<String, Any?>(
                    "type" to "string",
                    "enum" to listOf("KEEP", "SKIP"),
                    "description" to
                        "仅 done=true 的重复任务有意义：KEEP=只完成本次；SKIP=本次并跳过其余逾期。" +
                        "有积压时未传会返回 BACKLOG_DECISION_REQUIRED，必须先问用户再传。"
                )
            ),
            required = listOf("id", "done")
        ),
        outputSchema = envelopeSchema(setDoneDataSchema),
        // 重复任务连续两次 done=true 会完成两期，不能声明幂等，避免客户端自动重试。
        annotations = writeAnnotations("设置任务完成状态", idempotent = false)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val id = requireIdArg("id", arguments.stringArg("id"))
        val done = arguments.boolArg("done") ?: invalidArgument("done: 必填")
        val backlogRaw = arguments.stringArg("repeatBacklogAction")
        val backlogAction = when (backlogRaw) {
            null -> null
            "KEEP" -> RepeatBacklogAction.KEEP
            "SKIP" -> RepeatBacklogAction.SKIP
            else -> invalidArgument("repeatBacklogAction: 必须是 KEEP 或 SKIP")
        }
        readPort.entity("task", id) ?: notFound("id: 未找到任务")
        val todayEpochDay = localDateOf(ctx.nowMillis, ctx.zone).toEpochDay()
        val pending = if (done) {
            readPort.allOccurrences()
                .filter { it.occurrenceTaskUuid() == id }
                .filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
        } else {
            emptyList()
        }
        val activeId = pending.minByOrNull { it.occurrenceEpochDay() }?.id
        val overdueOthers = pending.count {
            it.id != activeId && it.occurrenceEpochDay() < todayEpochDay
        }
        if (done && overdueOthers > 0 && backlogAction == null) {
            throw McpToolException(
                code = "INVALID_ARGUMENT",
                message = "BACKLOG_DECISION_REQUIRED: 该重复任务还有 $overdueOthers 次逾期未完成。" +
                    "请先询问用户「只完成本次」还是「本次并跳过其余逾期」，用户明确后再传 " +
                    "repeatBacklogAction=KEEP 或 SKIP。",
                retryable = false,
                details = linkedMapOf(
                    "code" to BACKLOG_DECISION_REQUIRED,
                    "backlogCount" to overdueOthers,
                    "taskId" to id
                )
            )
        }
        val outcome = port.setTaskDone(
            id = id,
            done = done,
            undoLabel = "AI：tasks_set_done",
            backlogAction = if (done) backlogAction else null
        )
            ?: notFound("id: 未找到任务")
        val doneAt = outcome.doneAt
            ?: outcome.entity.longField("doneAt")
            ?: if (outcome.done) nowProvider() else null
        val repeat = repeatIndexOf(readPort, todayEpochDay)
        return linkedMapOf<String, Any?>(
            "task" to taskDetail(outcome.entity, ctx.zone, ListIds(readPort), repeat),
            "done" to outcome.done,
            "doneAt" to doneAt,
            "doneAtIso" to isoTime(doneAt, ctx.zone),
            "changed" to outcome.changed,
            "overdueOthers" to outcome.overdueOthers,
            "skippedBacklog" to outcome.skippedBacklog,
            "repeatPendingCount" to outcome.pendingCount,
            "sync" to syncHint(readPort.syncStatus(), SCOPE_TASKS)
        )
    }
}

// ---------------------------------------------------------------------------
// tasks_repeat_stop
// ---------------------------------------------------------------------------

private val repeatStopDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "task" to writeTaskDetailSchema,
        "repeatMode" to stringSchema("停止后的重复方式；成功停止后恒为 NONE。"),
        "skippedBacklog" to integerSchema("本次被标为 SKIPPED 的积压条数；已经停止过则为 0。"),
        "keptOccurrenceEpochDay" to nullableIntegerSchema(
            "保留为当前一期的 occurrence 日期（epochDay）；没有 PENDING 时为 null。"
        ),
        "alreadyStopped" to booleanSchema("调用前就已经不是重复任务（幂等重放）时为 true。"),
        "note" to stringSchema("固定说明：历史 occurrence 保留；不再生成后续期。"),
        "sync" to syncHintSchema
    )
)

private class TasksRepeatStopTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "tasks_repeat_stop",
        title = "停止重复",
        description = "停止一个重复任务：清除重复规则，保留最早一期以及今天/已存在的未来未完成 occurrence 为普通待完成，" +
            "只把今天之前的额外逾期积压标为跳过（SKIPPED），不再生成未来期；已完成的 occurrence 历史保留。" +
            "只有用户明确表达「停止重复/不要再重复」时才调用；调用前必须用中文说明并确认后果" +
            "（停止后续重复、今天及未来已存在的期保留、只跳过更早的逾期积压、历史保留）。" +
            "已经停止过的任务幂等返回 skippedBacklog=0；任务不存在返回 NOT_FOUND。" +
            "写操作立即对本机生效并进入同步，但不承诺已到手机。$WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema("任务 id（不透明，1–128 字符）。", minLength = 1, maxLength = MAX_ID_LENGTH)
            ),
            required = listOf("id")
        ),
        outputSchema = envelopeSchema(repeatStopDataSchema),
        annotations = writeAnnotations("停止重复", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val id = requireIdArg("id", arguments.stringArg("id"))
        readPort.entity("task", id) ?: notFound("id: 未找到任务")
        val outcome = port.stopRepeat(id, "AI：tasks_repeat_stop")
            ?: notFound("id: 未找到任务")
        val todayEpochDay = localDateOf(ctx.nowMillis, ctx.zone).toEpochDay()
        return linkedMapOf<String, Any?>(
            "task" to taskDetail(
                outcome.entity,
                ctx.zone,
                ListIds(readPort),
                repeatIndexOf(readPort, todayEpochDay)
            ),
            "repeatMode" to outcome.entity.repeatMode(),
            "skippedBacklog" to outcome.skippedBacklog,
            "keptOccurrenceEpochDay" to outcome.keptOccurrenceEpochDay,
            "alreadyStopped" to outcome.alreadyStopped,
            "note" to "已停止后续重复：最早一期以及今天/未来已存在的期保留为待完成，只跳过今天之前的额外逾期积压，历史 occurrence 记录保留。",
            "sync" to syncHint(readPort.syncStatus(), SCOPE_TASKS)
        )
    }
}

// ---------------------------------------------------------------------------
// tasks_move_to_list
// ---------------------------------------------------------------------------

private val moveTaskDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "task" to writeTaskDetailSchema,
        "changed" to booleanSchema("清单归属是否实际变化；已在该清单时为 false。"),
        "sync" to syncHintSchema
    )
)

private class TasksMoveToListTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "tasks_move_to_list",
        title = "移动任务到清单",
        description = "把任务移入指定清单（listId=null 表示收件箱）。工具会 canonical 化 listId 并校验清单存在，" +
            "同时写出 listUuid 与 listName；已在该清单则不写 op。任务不存在返回 NOT_FOUND。" +
            "写操作立即对本机生效并进入同步，但不承诺已到手机。$DELETE_NOT_HERE_NOTE $WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema("任务 id（不透明，1–128 字符）。", minLength = 1, maxLength = MAX_ID_LENGTH),
                "listId" to nullableIdSchema("目标清单 id；null 或省略表示收件箱。")
            ),
            required = listOf("id")
        ),
        outputSchema = envelopeSchema(moveTaskDataSchema),
        annotations = writeAnnotations("移动任务到清单", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val id = requireIdArg("id", arguments.stringArg("id"))
        val listIdRaw = optionalIdArg("listId", arguments.stringArg("listId"))
        val (listUuid, listName) = resolveList(readPort, listIdRaw)
        val outcome = port.moveTaskToList(id, listUuid, listName, "AI：tasks_move_to_list")
            ?: notFound("id: 未找到任务")
        val todayEpochDay = localDateOf(ctx.nowMillis, ctx.zone).toEpochDay()
        return linkedMapOf<String, Any?>(
            "task" to taskDetail(
                outcome.entity,
                ctx.zone,
                ListIds(readPort),
                repeatIndexOf(readPort, todayEpochDay)
            ),
            "changed" to outcome.changed,
            "sync" to syncHint(readPort.syncStatus(), SCOPE_TASKS)
        )
    }
}

// ---------------------------------------------------------------------------
// lists_create
// ---------------------------------------------------------------------------

private val createListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "list" to listSummarySchema,
        "created" to booleanSchema("是否新建；同名清单已存在时为 false 并返回已有清单。"),
        "sync" to syncHintSchema
    )
)

private class ListsCreateTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "lists_create",
        title = "创建清单",
        description = "创建清单（或复用同名清单）：name trim 后非空（≤100），可选 colorIndex（0–18）与 note（≤500）。" +
            "清单名唯一：同名清单已存在时不会重复创建，直接返回已有清单且 created=false。" +
            "需要新清单（例如期末考试）时先调用 lists_create 取得 list.id，再用 tasks_create 的 listId 放入；" +
            "清单会同步到其他设备。写操作立即对本机生效并进入同步，但不承诺已到手机。$WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "name" to stringSchema(
                    "清单名；trim 后必须非空，最多 100 个字符。",
                    minLength = 1,
                    maxLength = MAX_LIST_NAME_LENGTH
                ),
                "colorIndex" to integerSchema(
                    "颜色索引；范围 0–18。省略时自动选择一个未使用的颜色。色表：" +
                        ColorPalette.shortTableText() + "。",
                    minimum = LIST_COLOR_INDEX_MIN,
                    maximum = LIST_COLOR_INDEX_MAX
                ),
                "note" to stringSchema("清单备注；最多 500 个字符，默认空。", maxLength = MAX_LIST_NOTE_LENGTH)
            ),
            required = listOf("name")
        ),
        outputSchema = envelopeSchema(createListDataSchema),
        annotations = writeAnnotations("创建清单", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val name = requireText(
            "name",
            arguments.stringArg("name")?.trim(),
            MAX_LIST_NAME_LENGTH,
            required = true
        )!!
        val colorIndex = arguments.intArg("colorIndex")
        if (colorIndex != null && colorIndex !in LIST_COLOR_INDEX_MIN..LIST_COLOR_INDEX_MAX) {
            invalidArgument("colorIndex: 必须在 $LIST_COLOR_INDEX_MIN–$LIST_COLOR_INDEX_MAX 之间")
        }
        val note = arguments.stringArg("note") ?: ""
        if (note.codePointCount(0, note.length) > MAX_LIST_NOTE_LENGTH) {
            invalidArgument("note: 长度不能超过 $MAX_LIST_NOTE_LENGTH 个字符")
        }

        val outcome = port.createList(name, colorIndex, note)
        val confirmed = readPort.entity("list", outcome.entity.id) ?: outcome.entity
        return linkedMapOf<String, Any?>(
            "list" to listSummary(confirmed),
            "created" to outcome.created,
            "sync" to syncHint(readPort.syncStatus(), SCOPE_TASKS)
        )
    }
}

// ---------------------------------------------------------------------------
// memos_create
// ---------------------------------------------------------------------------

private val createMemoDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "entity" to nullableObjectSchema(memoDetailSchema, "创建的备忘；幂等重放且原实体已删除时为 null。"),
        "id" to stringSchema("备忘 id。"),
        "changed" to booleanSchema("本次调用是否产生写入；幂等重放为 false。"),
        "idempotentReplay" to booleanSchema("是否命中 clientRequestId 幂等缓存。"),
        "deleted" to booleanSchema("幂等重放时原实体是否已不存在/已删除；正常创建为 false。"),
        "sync" to syncHintSchema
    )
)

private class MemosCreateTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort,
    private val idempotencyStore: McpIdempotencyStore?
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "memos_create",
        title = "创建备忘",
        description = "在本机创建一条备忘（正文 trim 后非空，≤20000 code point），可选自定义标题与提醒时间。" +
            "标题 trim 后单行、≤200 code point，空串表示由正文派生。传 clientRequestId 时同一 id + " +
            "相同参数 24 小时内重试不会重复创建（不同参数返回 CONFLICT）；不传则不保证幂等。" +
            "写操作立即对本机生效并进入同步，但不承诺已到手机。$DELETE_NOT_HERE_NOTE $WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "text" to stringSchema("备忘正文；trim 后非空，最多 20000 个字符。", minLength = 1, maxLength = MAX_BODY_LENGTH),
                "title" to stringSchema("可选自定义标题；trim 后单行、最多 200 个字符，空串=由正文派生标题。", maxLength = 200),
                "remindAt" to timeArgSchema("提醒时间：epoch 毫秒或带偏移 ISO-8601。"),
                "clientRequestId" to stringSchema(
                    "可选幂等键（1–128 字符）：同一 id + 相同参数 24 小时内重试不会重复创建；不同参数返回 CONFLICT。",
                    minLength = 1,
                    maxLength = MAX_CLIENT_REQUEST_ID_LENGTH
                )
            ),
            required = listOf("text")
        ),
        outputSchema = envelopeSchema(createMemoDataSchema),
        annotations = writeAnnotations("创建备忘", idempotent = false)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val zone = ctx.zone
        val text = requireText("text", arguments.stringArg("text"), MAX_BODY_LENGTH, required = true)!!
        val title = memoTitleArg(arguments.stringArg("title"))
        val remindAt = parseTimeArg("remindAt", arguments["remindAt"])
        val clientRequestId = requireClientRequestId(arguments.stringArg("clientRequestId"))
        val argsHash = canonicalArgumentsHash(
            linkedMapOf<String, Any?>("text" to text, "title" to title, "remindAt" to remindAt)
        )

        val replay = checkIdempotency(idempotencyStore, "memos_create", clientRequestId, argsHash)
        if (replay != null) {
            val current = readPort.entity("memo", replay.entityId)
            return linkedMapOf<String, Any?>(
                "entity" to current?.let { memoDetail(it, zone) },
                "id" to replay.entityId,
                "changed" to false,
                "idempotentReplay" to true,
                "deleted" to (current == null),
                "sync" to syncHint(readPort.syncStatus(), SCOPE_MEMOS)
            )
        }

        val created = port.createMemo(MemoCreateInput(text = text, remindAt = remindAt, title = title))
        recordIdempotency(idempotencyStore, "memos_create", clientRequestId, argsHash, created.id)
        val confirmed = readPort.entity("memo", created.id)
            ?: throw McpToolException(
                code = "INTERNAL",
                message = "备忘已创建但无法回查；请稍后用 entity_get 确认",
                retryable = true,
                details = linkedMapOf("id" to created.id)
            )
        return linkedMapOf<String, Any?>(
            "entity" to memoDetail(confirmed, zone),
            "id" to created.id,
            "changed" to true,
            "idempotentReplay" to false,
            "deleted" to false,
            "sync" to syncHint(readPort.syncStatus(), SCOPE_MEMOS)
        )
    }
}

// ---------------------------------------------------------------------------
// memos_update
// ---------------------------------------------------------------------------

private val updateMemoDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "entity" to memoDetailSchema,
        "changed" to booleanSchema("是否有字段实际变化；无变化也返回成功。"),
        "changedFields" to arraySchema(stringSchema("实际变化的字段名。"), description = "实际变化的字段名；无变化为空数组。"),
        "sync" to syncHintSchema
    )
)

private class MemosUpdateTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "memos_update",
        title = "修改备忘",
        description = "按 id 修改备忘的 text、title 和/或 remindAt（至少一个）。remindAt 显式 null 表示清除提醒，" +
            "未提供则不改；title 传空串清空回派生标题，未提供则不改；text trim 后非空且 ≤20000 code point。" +
            "只改 title/remindAt 时不会因旧正文超长被拒。备忘不存在返回 NOT_FOUND。" +
            "写操作立即对本机生效并进入同步，但不承诺已到手机。$DELETE_NOT_HERE_NOTE $WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema("备忘 id（不透明，1–128 字符）。", minLength = 1, maxLength = MAX_ID_LENGTH),
                "text" to stringSchema("新正文；trim 后非空，≤20000。", minLength = 1, maxLength = MAX_BODY_LENGTH),
                "title" to stringSchema("新标题；trim 后单行、≤200 字符；空串=清空回派生标题。", maxLength = 200),
                "remindAt" to timeArgSchema("新提醒时间；显式 null 清除提醒。", nullable = true)
            ),
            required = listOf("id")
        ),
        outputSchema = envelopeSchema(updateMemoDataSchema),
        annotations = writeAnnotations("修改备忘", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val id = requireIdArg("id", arguments.stringArg("id"))
        readPort.entity("memo", id) ?: notFound("id: 未找到备忘")

        var patch = MemoPatch()
        if (arguments.containsKey("text")) {
            val value = arguments.stringArg("text") ?: invalidArgument("text: 必须是字符串")
            patch = patch.copy(text = FieldUpdate.Set(requireText("text", value, MAX_BODY_LENGTH, true)!!))
        }
        if (arguments.containsKey("title")) {
            val raw = arguments.stringArg("title") ?: invalidArgument("title: 必须是字符串")
            patch = patch.copy(title = FieldUpdate.Set(memoTitleArg(raw)))
        }
        if (arguments.containsKey("remindAt")) {
            patch = patch.copy(remindAt = FieldUpdate.Set(parseTimeArg("remindAt", arguments["remindAt"])))
        }
        if (patch.isEmpty) invalidArgument("text/title/remindAt: 至少提供一个字段")

        val outcome = port.updateMemo(id, patch)
            ?: notFound("id: 未找到备忘")
        return linkedMapOf<String, Any?>(
            "entity" to memoDetail(outcome.entity, ctx.zone),
            "changed" to outcome.changed,
            "changedFields" to outcome.changedFields.sorted(),
            "sync" to syncHint(readPort.syncStatus(), SCOPE_MEMOS)
        )
    }
}

// ---------------------------------------------------------------------------
// habits_check_in
// ---------------------------------------------------------------------------

private val checkInDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "habitId" to stringSchema("习惯 id。"),
        "epochDay" to integerSchema("日期对应的 epoch day（自 1970-01-01 起的天数）。"),
        "date" to stringSchema("打卡日期 yyyy-MM-dd。"),
        "done" to booleanSchema("最终是否已打卡（以端口返回时为准）。"),
        "habitLogId" to nullableStringSchema("打卡记录 id（habitId@epochDay）；取消打卡后为 null。"),
        "changed" to booleanSchema("状态是否实际变化；已满足时为 false 且不写 op。"),
        "sync" to syncHintSchema
    )
)

private class HabitsCheckInTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "habits_check_in",
        title = "习惯打卡",
        description = "幂等地设置某个习惯在某一天的打卡状态（done 默认 true，date 默认上下文时区的今天）。" +
            "只允许：习惯未停用、开始日 ≤ date ≤ 今天、且 date 是应做日；过去应做日可补卡，" +
            "未来/非应做/开始日前/已停用一律拒绝并返回中文错误。工具与 Store 同层校验。" +
            "habit_log 是整行 LWW：返回的是本次端口读到的最终状态，另一端并发操作仍可能覆盖。" +
            "习惯不存在返回 NOT_FOUND。写操作立即对本机生效并进入同步，但不承诺已到手机。$WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "habitId" to stringSchema("习惯 id（不透明，1–128 字符）。", minLength = 1, maxLength = MAX_ID_LENGTH),
                "date" to stringSchema("打卡日期 yyyy-MM-dd；默认上下文时区的今天。", pattern = DATE_PATTERN),
                "done" to booleanSchema("期望状态：true=打卡，false=取消；默认 true。")
            ),
            required = listOf("habitId")
        ),
        outputSchema = envelopeSchema(checkInDataSchema),
        annotations = writeAnnotations("习惯打卡", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val habitId = requireIdArg("habitId", arguments.stringArg("habitId"))
        val date = arguments.stringArg("date")?.let { parseDateArg("date", it) }
            ?: localDateOf(ctx.nowMillis, ctx.zone)
        val done = arguments.boolArg("done") ?: true
        val habit = readPort.entity("habit", habitId) ?: notFound("habitId: 未找到习惯")
        app.quipo.core.habitCheckInError(habit, date, localDateOf(ctx.nowMillis, ctx.zone))
            ?.let { invalidArgument("date: $it") }
        val epochDay = date.toEpochDay()
        val outcome = port.setHabitDone(habitId, epochDay, done)
            ?: notFound("habitId: 未找到习惯")
        return linkedMapOf<String, Any?>(
            "habitId" to habitId,
            "epochDay" to outcome.epochDay,
            "date" to date.toString(),
            "done" to outcome.done,
            "habitLogId" to outcome.logId,
            "changed" to outcome.changed,
            "sync" to syncHint(readPort.syncStatus(), SCOPE_HABITS)
        )
    }
}

// ---------------------------------------------------------------------------
// sync_trigger
// ---------------------------------------------------------------------------

private val syncTriggerDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "ok" to booleanSchema("成功时为 true。"),
        "status" to linkedMapOf<String, Any?>(
            "type" to "string",
            "enum" to listOf("ok"),
            "description" to "同步结果状态；失败由协议层以工具错误返回。"
        ),
        "sentOps" to integerSchema("本轮发送的 op 数。"),
        "applied" to integerSchema("本轮应用的远端 op 数。"),
        "peersOk" to integerSchema("成功的对端数。"),
        "peersFailed" to integerSchema("失败的对端数。"),
        "message" to nullableStringSchema("安全摘要；不含地址、设备名或原始异常。")
    )
)

private class SyncTriggerTool(private val port: McpWritePort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "sync_trigger",
        title = "立即同步",
        description = "显式触发一轮同步并等待结果（默认 30 秒，范围 1–60 秒）。同步未启用返回 SYNC_DISABLED，" +
            "已在同步返回 SYNC_BUSY，超时返回 TIMEOUT。只返回计数与安全摘要，不返回地址/设备名/原始异常。" +
            "只在用户明确要求同步时调用；SYNC_DISABLED 表示当前是单机/未开启同步，不是同步失败。" +
            "限流由宿主负责。",
        inputSchema = objectSchema(
            linkedMapOf(
                "timeoutMs" to integerSchema(
                    "最长等待毫秒数；默认 30000，范围 1000–60000。",
                    minimum = SYNC_TIMEOUT_MIN,
                    maximum = SYNC_TIMEOUT_MAX,
                    default = SYNC_TIMEOUT_DEFAULT
                )
            ),
            required = emptyList()
        ),
        outputSchema = envelopeSchema(syncTriggerDataSchema),
        annotations = syncActionAnnotations("立即同步")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val timeoutMs = arguments.intArg("timeoutMs") ?: SYNC_TIMEOUT_DEFAULT
        if (timeoutMs !in SYNC_TIMEOUT_MIN..SYNC_TIMEOUT_MAX) {
            invalidArgument("timeoutMs: 必须在 $SYNC_TIMEOUT_MIN–$SYNC_TIMEOUT_MAX 之间")
        }
        val outcome = port.syncNow(timeoutMs.toLong())
        when (outcome.status) {
            SyncTriggerStatus.OK -> Unit
            SyncTriggerStatus.SYNC_DISABLED -> throw McpToolException(
                code = "SYNC_DISABLED",
                message = "同步未启用，无法触发同步",
                retryable = false
            )
            SyncTriggerStatus.SYNC_BUSY -> throw McpToolException(
                code = "SYNC_BUSY",
                message = "已有同步在进行中，请稍后重试",
                retryable = true
            )
            SyncTriggerStatus.TIMEOUT -> throw McpToolException(
                code = "TIMEOUT",
                message = "同步在 ${timeoutMs}ms 内未完成，请稍后重试",
                retryable = true
            )
        }
        return linkedMapOf<String, Any?>(
            "ok" to true,
            "status" to "ok",
            "sentOps" to outcome.sentOps,
            "applied" to outcome.applied,
            "peersOk" to outcome.peersOk,
            "peersFailed" to outcome.peersFailed,
            "message" to (sanitizeSyncMessage(outcome.message) ?: "同步完成")
        )
    }
}
