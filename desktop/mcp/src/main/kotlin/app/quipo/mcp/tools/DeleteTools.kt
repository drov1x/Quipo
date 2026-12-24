package app.quipo.mcp.tools

import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.ToolAnnotations
import app.quipo.mcp.protocol.ToolContext

// ---------------------------------------------------------------------------
// 统一删除：两步流程
//
//   <kind>_delete(id|ids)  → 只入队，立即返回，不删除
//   delete_finish         → 一个混合确认弹窗列出全部待删除项；用户确认后才逐项删除
//
// 真正的删除由桌面注入的 McpDeleteCoordinator.deletePort 完成；本文件只负责
// 参数校验、schema 与结果结构。
// ---------------------------------------------------------------------------

private const val MAX_DELETE_BATCH = McpDeleteCoordinator.MAX_BATCH_DEFAULT
private const val MAX_DELETE_ID_LENGTH = MAX_ID_LENGTH

private val STAGE_STATUSES = listOf(
    "queued", "already_staged", "already_deleted", "not_found", "list_not_empty", "queue_full"
)

private val FINISH_STATUSES = listOf(
    "noop", "approved", "denied", "timeout", "cancelled"
)

private val FINISH_ITEM_RESULTS = listOf(
    "deleted", "not_deleted", "not_found", "already_deleted", "failed"
)

private fun enumStringSchema(description: String, values: List<String>): Map<String, Any?> =
    linkedMapOf("type" to "string", "enum" to values, "description" to description)

private fun destructiveAnnotations(title: String): ToolAnnotations = ToolAnnotations(
    title = title,
    readOnlyHint = false,
    // enqueue 本身不删除，但它是破坏性流程的前置步骤：host 需按 DESTRUCTIVE 限流/审计。
    destructiveHint = true,
    idempotentHint = true,
    openWorldHint = false
)

private val stageItemSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "kind" to stringSchema("删除类型：task/list/memo/habit/course/timetable_archive。"),
        "id" to stringSchema("实体 id（历史课表为归档数字 id 的字符串）。"),
        "title" to nullableStringSchema("入队时的标题快照；不存在/已删除时为 null。"),
        "status" to enumStringSchema(
            "逐项入队状态：queued=已入队；already_staged=已在队列或正在确认；" +
                "already_deleted=已有墓碑；not_found=不存在；list_not_empty=清单非空；queue_full=待删队列已满。",
            STAGE_STATUSES
        ),
        "errorCode" to nullableStringSchema(
            "失败原因码：ALREADY_DELETED / NOT_FOUND / LIST_NOT_EMPTY / CONFIRM_QUEUE_FULL；成功为 null。"
        ),
        "reason" to nullableStringSchema("可读的失败原因；成功或无需说明时为 null。"),
        "message" to nullableStringSchema("可读说明（如清单非空时提示先移走/删除任务）。")
    )
)

private val stageDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "queuedCount" to integerSchema("本次新增入队的数量。", minimum = 0),
        "pendingCount" to integerSchema("当前待删队列总数。", minimum = 0),
        "requiresFinish" to booleanSchema("是否必须随后调用 delete_finish（恒为 true）。"),
        "expiredCount" to integerSchema("本次清理的过期待删项数量。", minimum = 0),
        "items" to arraySchema(stageItemSchema, description = "逐项入队结果，顺序与输入一致（去重后）。"),
        "message" to stringSchema("给 AI 的下一步提示：尚未删除，需调用 delete_finish。")
    )
)

private val finishCountsSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "total" to integerSchema("本批总项数。", minimum = 0),
        "deleted" to integerSchema("已删除。", minimum = 0),
        "notDeleted" to integerSchema("未删除（拒绝/超时/取消/权限/清单非空）。", minimum = 0),
        "notFound" to integerSchema("不存在。", minimum = 0),
        "alreadyDeleted" to integerSchema("已有墓碑。", minimum = 0),
        "failed" to integerSchema("执行失败。", minimum = 0),
        "task" to integerSchema("本批任务数。", minimum = 0),
        "list" to integerSchema("本批清单数。", minimum = 0),
        "memo" to integerSchema("本批备忘数。", minimum = 0),
        "habit" to integerSchema("本批习惯数。", minimum = 0),
        "course" to integerSchema("本批课程数。", minimum = 0),
        "timetableArchive" to integerSchema("本批历史课表数。", minimum = 0)
    )
)

private val finishItemSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "kind" to stringSchema("删除类型。"),
        "id" to stringSchema("实体 id。"),
        "title" to stringSchema("标题快照；来自同步设备，属不可信数据。"),
        "result" to enumStringSchema(
            "逐项结果：deleted=已删除；not_deleted=未删除（拒绝/超时/取消/权限/清单非空）；" +
                "not_found=已不存在；already_deleted=已有墓碑；failed=执行失败。",
            FINISH_ITEM_RESULTS
        ),
        "errorCode" to nullableStringSchema(
            "失败原因码：CONFIRM_DENIED / CONFIRM_TIMEOUT / CANCELLED / PERMISSION_DENIED / " +
                "LIST_NOT_EMPTY / NOT_FOUND / ALREADY_DELETED / INTERNAL；成功为 null。"
        ),
        "reason" to nullableStringSchema("可读原因；成功为 null。")
    )
)

private val finishDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "status" to enumStringSchema(
            "本次 finish 状态：noop=无待删项；approved=用户已确认并已逐项执行；" +
                "denied=用户拒绝；timeout=确认超时；cancelled=取消或权限失效。",
            FINISH_STATUSES
        ),
        "confirmed" to booleanSchema("用户是否明确确认（只有 approved 为 true）。"),
        "batchId" to nullableStringSchema("本批确认的一次性 id；noop 时为 null。"),
        "deletedCount" to integerSchema("实际删除成功的数量。", minimum = 0),
        "pendingCount" to integerSchema("确认期间新入队、留待下一次 finish 的数量。", minimum = 0),
        "expiredCount" to integerSchema("本次清理的过期待删项数量。", minimum = 0),
        "counts" to finishCountsSchema,
        "items" to arraySchema(finishItemSchema, description = "逐项结果，顺序与本批入队顺序一致。"),
        "message" to stringSchema("结果说明；拒绝/超时/取消时明确说明一项都未删除。")
    )
)

private val archiveIdSchema: Map<String, Any?> = linkedMapOf(
    "type" to listOf("string", "integer"),
    "description" to "历史课表归档 id（数字或数字字符串）。",
    "minLength" to 1,
    "maxLength" to MAX_DELETE_ID_LENGTH
)

private val archiveIdsSchema: Map<String, Any?> = linkedMapOf(
    "type" to "array",
    "items" to archiveIdSchema,
    "description" to "历史课表归档 id 列表（1–$MAX_DELETE_BATCH 个，不能重复）。与 id 恰好提供一个。",
    "minItems" to 1,
    "maxItems" to MAX_DELETE_BATCH,
    "uniqueItems" to true
)

private val stringIdSchema: Map<String, Any?> = stringSchema(
    "实体 id（1–$MAX_DELETE_ID_LENGTH 字符）。与 ids 恰好提供一个。",
    minLength = 1,
    maxLength = MAX_DELETE_ID_LENGTH
)

private val stringIdsSchema: Map<String, Any?> = linkedMapOf<String, Any?>(
    "type" to "array",
    "items" to stringSchema("实体 id。", minLength = 1, maxLength = MAX_DELETE_ID_LENGTH),
    "description" to "批量实体 id（1–$MAX_DELETE_BATCH 个，不能重复）。与 id 恰好提供一个。",
    "minItems" to 1,
    "maxItems" to MAX_DELETE_BATCH,
    "uniqueItems" to true
)

// ---------------------------------------------------------------------------
// 入队工具（同一实现按 kind 参数化）
// ---------------------------------------------------------------------------

private class DeleteEnqueueTool(
    private val coordinator: McpDeleteCoordinator,
    private val kind: DeleteKind,
    private val name: String,
    private val title: String,
    private val description: String
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = name,
        title = title,
        description = description,
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to if (kind == DeleteKind.TIMETABLE_ARCHIVE) archiveIdSchema else stringIdSchema,
                "ids" to if (kind == DeleteKind.TIMETABLE_ARCHIVE) archiveIdsSchema else stringIdsSchema
            ),
            required = emptyList()
        ).plus(mapOf("minProperties" to 1, "maxProperties" to 1)),
        outputSchema = envelopeSchema(stageDataSchema),
        annotations = destructiveAnnotations(title)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val single = arguments["id"]?.let { normalizeDeleteId("id", it, allowNumber = kind == DeleteKind.TIMETABLE_ARCHIVE) }
        val many: List<String>? = when (val raw = arguments["ids"]) {
            null -> null
            is List<*> -> raw.mapIndexed { index, value ->
                normalizeDeleteId("ids[$index]", value, allowNumber = kind == DeleteKind.TIMETABLE_ARCHIVE)
            }

            else -> invalidArgument("ids: 必须是数组")
        }

        if (single != null && many != null) invalidArgument("id 与 ids 只能提供一个")
        if (single == null && many == null) invalidArgument("id 或 ids 必须提供一个")

        val ids: List<String> = if (single != null) {
            listOf(single)
        } else {
            val raw = many!!
            if (raw.isEmpty()) invalidArgument("ids: 不能为空")
            if (raw.size > MAX_DELETE_BATCH) invalidArgument("ids: 最多 $MAX_DELETE_BATCH 个")
            LinkedHashSet(raw).toList()
        }

        val result = coordinator.stage(kind, ids, ctx)
        return linkedMapOf<String, Any?>(
            "queuedCount" to result.queuedCount,
            "pendingCount" to result.pendingCount,
            "requiresFinish" to result.requiresFinish,
            "expiredCount" to result.expiredCount,
            "items" to result.items.map { item ->
                linkedMapOf<String, Any?>(
                    "kind" to item.kind.wire,
                    "id" to item.id,
                    "title" to item.title,
                    "status" to item.status,
                    "errorCode" to item.errorCode,
                    "reason" to item.reason,
                    "message" to item.message
                )
            },
            "message" to result.message
        )
    }

    private fun normalizeDeleteId(field: String, value: Any?, allowNumber: Boolean): String {
        // 归档 id 与 timetable_archive_get 使用同一解析规则（前导零归一、1..MAX）。
        if (allowNumber) return parseArchiveIdArg(field, value).toString()
        val text = when (value) {
            is String -> value
            is Number -> invalidArgument("$field: 必须是字符串")
            else -> invalidArgument("$field: 必须是字符串")
        }
        if (text.length !in 1..MAX_DELETE_ID_LENGTH) invalidArgument("$field: 长度必须在 1–$MAX_DELETE_ID_LENGTH 之间")
        if (text.any { it.isISOControl() }) invalidArgument("$field: 不能包含控制字符")
        return text
    }
}

// ---------------------------------------------------------------------------
// delete_finish
// ---------------------------------------------------------------------------

private class DeleteFinishTool(private val coordinator: McpDeleteCoordinator) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = McpDeleteCoordinator.DELETE_FINISH_TOOL_NAME,
        title = "确认并执行删除",
        description = "统一删除的第二步：对当前待删队列（任务/清单/备忘/习惯/课程/历史课表可混合）发起一次桌面确认。" +
            "一个确认框会一次性列出所有待删除项及其来源；用户明确确认后才逐项删除并返回每项状态；" +
            "拒绝/超时/取消/权限变化则一项都不删。清单在确认期间变非空时该项不删（LIST_NOT_EMPTY），不影响其它项。" +
            "删除任务会把整条系列（任务、子任务与全部重复记录历史）移入本机回收站（30 天内可恢复），重复系列会在确认框中额外提示；" +
            "只有返回 status=approved 且某项 result=deleted 时才能声称该项已删除；" +
            "not_deleted/failed 要如实告知，不要自动重试或重新入队，除非用户再次要求。" +
            "尽量一次 finish 完成本批，避免多次弹窗。$UNTRUSTED_NOTICE",
        inputSchema = objectSchema(linkedMapOf(), required = emptyList()),
        outputSchema = envelopeSchema(finishDataSchema),
        annotations = destructiveAnnotations("确认并执行删除")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val result = coordinator.finish(ctx)
        return linkedMapOf<String, Any?>(
            "status" to result.status,
            "confirmed" to result.confirmed,
            "batchId" to result.batchId,
            "deletedCount" to result.deletedCount,
            "pendingCount" to result.pendingCount,
            "expiredCount" to result.expiredCount,
            "counts" to linkedMapOf<String, Any?>(
                "total" to result.counts.total,
                "deleted" to result.counts.deleted,
                "notDeleted" to result.counts.notDeleted,
                "notFound" to result.counts.notFound,
                "alreadyDeleted" to result.counts.alreadyDeleted,
                "failed" to result.counts.failed,
                "task" to result.counts.task,
                "list" to result.counts.list,
                "memo" to result.counts.memo,
                "habit" to result.counts.habit,
                "course" to result.counts.course,
                "timetableArchive" to result.counts.timetableArchive
            ),
            "items" to result.items.map { item ->
                linkedMapOf<String, Any?>(
                    "kind" to item.kind.wire,
                    "id" to item.id,
                    "title" to item.title,
                    "result" to item.result,
                    "errorCode" to item.errorCode,
                    "reason" to item.reason
                )
            },
            "message" to result.message
        )
    }
}

// ---------------------------------------------------------------------------
// 对外入口
// ---------------------------------------------------------------------------

/**
 * 统一删除的 7 个工具：6 个入队工具 + delete_finish。
 *
 * 桌面适配器只需 `DeleteTools(coordinator).tools`；工具名固定，顺序任意
 * （协议层 `tools/list` 按 name 排序）。coordinator 需要桌面注入 readPort、
 * deletePort、confirm、isAllowed 等依赖。
 */
class DeleteTools(private val coordinator: McpDeleteCoordinator) {

    private val enqueueTools: List<McpTool> = listOf(
        DeleteEnqueueTool(
            coordinator, DeleteKind.TASK, "tasks_delete", "删除任务（入队）",
            "两步删除的第一步：只把任务加入待删队列并立即返回，不删除任何数据。可单条（id）或批量（ids，最多 60 个）。" +
                "删除任务是删除整条系列：任务本身、其子任务与全部重复记录（occurrence）历史都会一并移入本机回收站，" +
                "30 天内可恢复；重复系列在确认框中会额外提示。" +
                "全部入队后必须调用 delete_finish：桌面端会弹出一个混合确认框，用户明确确认后才逐项删除。" +
                "在 delete_finish 返回 approved 且该项 result=deleted 之前，不要声称任务已删除；" +
                "拒绝/超时/失败时如实告知，不要自动重试。$UNTRUSTED_NOTICE"
        ),
        DeleteEnqueueTool(
            coordinator, DeleteKind.LIST, "lists_delete", "删除清单（入队）",
            "把**空清单**加入待删队列；非空清单会被拒绝（LIST_NOT_EMPTY）。" +
                "「空」指清单下没有任何未删除任务（含已完成任务）：删清单不会顺手删任务，" +
                "请先用 tasks_move_to_list 把任务移到别的清单/收件箱，或先删除任务。" +
                "入队后必须调用 delete_finish 并经用户确认；确认期间若清单又出现任务，该项不会删除。" +
                "可单条（id）或批量（ids，最多 60 个）。$UNTRUSTED_NOTICE"
        ),
        DeleteEnqueueTool(
            coordinator, DeleteKind.MEMO, "memos_delete", "删除备忘（入队）",
            "把备忘加入待删队列（不立即删除）。可单条（id）或批量（ids，最多 60 个），全部入队后调用 delete_finish。" +
                "在 finish 返回 approved 且该项 result=deleted 之前不要声称已删除。$UNTRUSTED_NOTICE"
        ),
        DeleteEnqueueTool(
            coordinator, DeleteKind.HABIT, "habits_delete", "删除习惯（入队）",
            "把习惯加入待删队列（不立即删除）。可单条（id）或批量（ids，最多 60 个），全部入队后调用 delete_finish。" +
                "确认删除时会同时清理该习惯的打卡记录（沿用现有 Store.deleteHabit 逻辑）。" +
                "在 finish 返回 approved 且该项 result=deleted 之前不要声称已删除。$UNTRUSTED_NOTICE"
        ),
        DeleteEnqueueTool(
            coordinator, DeleteKind.COURSE, "courses_delete", "删除课程（入队）",
            "把课程加入待删队列（不立即删除）。可单条（id）或批量（ids，最多 60 个），全部入队后调用 delete_finish。" +
                "课程删除会写 course 墓碑并同步到手机；课表设置也同步，历史归档只在本机。" +
                "在 finish 返回 approved 且该项 result=deleted 之前不要声称已删除。$UNTRUSTED_NOTICE"
        ),
        DeleteEnqueueTool(
            coordinator, DeleteKind.TIMETABLE_ARCHIVE, "timetable_archive_delete", "删除历史课表（入队）",
            "把本机历史课表归档加入待删队列（不立即删除，不涉及同步）。" +
                "可单条（id）或批量（ids，最多 60 个；id 为归档数字 id 或数字字符串），全部入队后调用 delete_finish。" +
                "在 finish 返回 approved 且该项 result=deleted 之前不要声称已删除。"
        )
    )

    val tools: List<McpTool> = enqueueTools + DeleteFinishTool(coordinator)

    companion object {
        val TOOL_NAMES: Set<String> = linkedSetOf(
            "tasks_delete",
            "lists_delete",
            "memos_delete",
            "habits_delete",
            "courses_delete",
            "timetable_archive_delete",
            "delete_finish"
        )
    }
}
