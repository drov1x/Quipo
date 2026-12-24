package app.quipo.ai.tools

import app.quipo.ai.tool.AiTool
import app.quipo.ai.tool.AiToolAnnotations
import app.quipo.ai.tool.AiToolContext
import app.quipo.ai.tool.AiToolDef

// ---------------------------------------------------------------------------
// 统一删除：入队 + 一次混合确认
//
//   tasks_delete / lists_delete / memos_delete / habits_delete /
//   courses_delete / timetable_archive_delete   → 只入队，立即返回，不删除
//   delete_finish                               → 一个弹窗列出全部待删除项；确认后逐项删除
//
// 真正的删除由 DeleteCoordinator.deletePort 完成；本文件只负责参数校验、schema 与结果结构。
// ---------------------------------------------------------------------------

private const val MAX_DELETE_BATCH = DeleteCoordinator.MAX_BATCH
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

private fun destructiveAnnotations(title: String): AiToolAnnotations = AiToolAnnotations(
    title = title,
    readOnlyHint = false,
    // 入队本身不删除，但它是破坏性流程的前置步骤：host 需按 DESTRUCTIVE 限流/审计。
    destructiveHint = true,
    idempotentHint = true,
    openWorldHint = false
)

private val stageItemSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "kind" to enumStringSchema("删除类型。", DeleteKind.entries.map { it.name.lowercase() }),
        "id" to stringSchema("实体 id。"),
        "title" to nullableStringSchema("入队时的标题快照；不存在/已删除时为 null。"),
        "status" to enumStringSchema(
            "逐项入队状态：queued=已入队；already_staged=已在队列或正在确认；" +
                "already_deleted=已有墓碑；not_found=不存在；list_not_empty=清单非空（先移走/删除任务）；" +
                "queue_full=待删队列已满。",
            STAGE_STATUSES
        ),
        "errorCode" to nullableStringSchema(
            "失败原因码：ALREADY_DELETED / NOT_FOUND / LIST_NOT_EMPTY / CONFIRM_QUEUE_FULL；成功为 null。"
        ),
        "reason" to nullableStringSchema("给人看的失败说明；成功为 null。")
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

private val finishItemSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "kind" to enumStringSchema("删除类型。", DeleteKind.entries.map { it.name.lowercase() }),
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
        "reason" to nullableStringSchema("给人看的失败说明；成功为 null。")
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
        "counts" to objectSchema(
            linkedMapOf(
                "total" to integerSchema("本批总项数。"),
                "deleted" to integerSchema("已删除。"),
                "not_deleted" to integerSchema("未删除。"),
                "not_found" to integerSchema("已不存在。"),
                "already_deleted" to integerSchema("已有墓碑。"),
                "failed" to integerSchema("执行失败。"),
                "task" to integerSchema("本批任务数。"),
                "list" to integerSchema("本批清单数。"),
                "memo" to integerSchema("本批备忘数。"),
                "habit" to integerSchema("本批习惯数。"),
                "course" to integerSchema("本批课程数。"),
                "timetable_archive" to integerSchema("本批历史课表数。")
            )
        ),
        "items" to arraySchema(finishItemSchema, description = "逐项结果，顺序与本批入队顺序一致。"),
        "message" to stringSchema("结果说明；拒绝/超时/取消时明确说明一项都未删除。")
    )
)

// ---------------------------------------------------------------------------
// 入队工具（6 个）
// ---------------------------------------------------------------------------

private val enqueueMeta: Map<DeleteKind, Triple<String, String, String>> = linkedMapOf(
    DeleteKind.TASK to Triple("tasks_delete", "删除任务（入队）", "任务"),
    DeleteKind.LIST to Triple("lists_delete", "删除清单（入队）", "清单"),
    DeleteKind.MEMO to Triple("memos_delete", "删除备忘（入队）", "备忘"),
    DeleteKind.HABIT to Triple("habits_delete", "删除习惯（入队）", "习惯"),
    DeleteKind.COURSE to Triple("courses_delete", "删除课程（入队）", "课程"),
    DeleteKind.TIMETABLE_ARCHIVE to Triple("timetable_archive_delete", "删除历史课表（入队）", "历史课表")
)

private fun enqueueDescription(kind: DeleteKind, label: String): String = buildString {
    append("统一删除的第一步：只把${label}加入待删队列并立即返回，不删除任何数据。")
    append("可以单条（id）或批量（ids，最多 $MAX_DELETE_BATCH 个）多次调用；全部入队后必须调用 delete_finish：")
    append("会弹出一个确认框，一次性列出所有待删除项（可混合类型），用户明确确认后才逐项删除。")
    when (kind) {
        DeleteKind.LIST -> append(
            "只允许删除空清单：清单下没有任何未删除任务（含已完成任务）才算空；非空返回 LIST_NOT_EMPTY。" +
                "删清单不会删除任务：先把任务移走（tasks_move_to_list，目标可为收件箱）或删除任务，再删清单。"
        )
        DeleteKind.HABIT -> append("确认删除时会连带删除该习惯的全部打卡记录。")
        DeleteKind.COURSE -> append("确认删除时会删除课程并同步到其它设备。")
        DeleteKind.TIMETABLE_ARCHIVE -> append("历史课表只保存在本机；id 是 timetable_archives_list 返回的字符串 id。")
        DeleteKind.MEMO -> append("备忘删除会同时取消它的提醒。")
        DeleteKind.TASK -> append(
            "删除任务会删除整个重复系列：任务、子任务与全部重复历史（occurrence）一并移入本机回收站，" +
                "30 天内可在回收站恢复；回收站不跨设备同步。"
        )
    }
    append("在 delete_finish 返回 approved 且该项 result=deleted 之前，不要声称已删除；")
    append("用户拒绝/超时/取消时要如实告知（一项都未删除），除非用户再次要求，不要自动重试或重新入队。")
    append("尽量一次 finish 完成本批，避免多次弹窗。$UNTRUSTED_NOTICE")
}

private class EnqueueDeleteTool(
    private val coordinator: DeleteCoordinator,
    private val kind: DeleteKind
) : AiTool {

    private val meta: Triple<String, String, String> = enqueueMeta.getValue(kind)
    private val toolName: String = meta.first
    private val toolTitle: String = meta.second
    private val label: String = meta.third

    override val def: AiToolDef = AiToolDef(
        name = toolName,
        title = toolTitle,
        description = enqueueDescription(kind, label),
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema(
                    "要删除的单个$label id（1–$MAX_DELETE_ID_LENGTH 字符）。与 ids 恰好提供一个。",
                    minLength = 1,
                    maxLength = MAX_DELETE_ID_LENGTH
                ),
                "ids" to linkedMapOf<String, Any?>(
                    "type" to "array",
                    "items" to stringSchema(
                        "$label id。",
                        minLength = 1,
                        maxLength = MAX_DELETE_ID_LENGTH
                    ),
                    "description" to "批量$label id（1–$MAX_DELETE_BATCH 个，不能重复）。与 id 恰好提供一个。",
                    "minItems" to 1,
                    "maxItems" to MAX_DELETE_BATCH,
                    "uniqueItems" to true
                )
            ),
            required = emptyList()
        ).plus(
            // id 与 ids 恰好提供一个：两个键最多/最少各一个（代码层还会再校验一次）。
            mapOf("minProperties" to 1, "maxProperties" to 1)
        ),
        outputSchema = envelopeSchema(stageDataSchema),
        annotations = destructiveAnnotations(toolTitle)
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val single = arguments["id"]?.let { idValue(it, "id") }
        val many: List<String>? = when (val raw = arguments["ids"]) {
            null -> null
            is List<*> -> raw.mapIndexed { index, value ->
                idValue(value, "ids[$index]")
            }

            else -> invalidArgument("ids: 必须是字符串数组")
        }

        if (single != null && many != null) invalidArgument("id 与 ids 只能提供一个")
        if (single == null && many == null) invalidArgument("id 或 ids 必须提供一个")

        val ids: List<String> = if (single != null) {
            listOf(requireIdArg("id", single))
        } else {
            val raw = many!!
            if (raw.isEmpty()) invalidArgument("ids: 不能为空")
            if (raw.size > MAX_DELETE_BATCH) invalidArgument("ids: 最多 $MAX_DELETE_BATCH 个")
            val deduped = LinkedHashSet<String>()
            raw.forEachIndexed { index, id -> deduped += requireIdArg("ids[$index]", id) }
            deduped.toList()
        }

        val result = coordinator.stage(kind, ids, ctx)
        return linkedMapOf<String, Any?>(
            "queuedCount" to result.queuedCount,
            "pendingCount" to result.pendingCount,
            "requiresFinish" to result.requiresFinish,
            "expiredCount" to result.expiredCount,
            "items" to result.items.map { item ->
                linkedMapOf<String, Any?>(
                    "kind" to item.kind.name.lowercase(),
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

    /** 历史课表 id 与读取共用 [parseArchiveId]；其它实体只接受不透明字符串 id。 */
    private fun idValue(raw: Any?, field: String): String = when (raw) {
        is String -> if (kind == DeleteKind.TIMETABLE_ARCHIVE) {
            parseArchiveId(raw, field).toString()
        } else {
            raw
        }

        is Number -> if (kind == DeleteKind.TIMETABLE_ARCHIVE) {
            parseArchiveId(raw, field).toString()
        } else {
            invalidArgument("$field: 必须是字符串")
        }

        else -> invalidArgument("$field: 必须是字符串")
    }
}

// ---------------------------------------------------------------------------
// delete_finish
// ---------------------------------------------------------------------------

internal class DeleteFinishTool(private val coordinator: DeleteCoordinator) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "delete_finish",
        title = "确认并执行删除",
        description = "统一删除的第二步：对当前待删队列发起一次确认。" +
            "一个确认框会一次性列出所有待删除项（任务/清单/备忘/习惯/课程/历史课表可混合）；" +
            "用户明确确认后才逐项删除并返回每项状态；拒绝/超时/取消/权限变化则一项都不删。" +
            "只有返回 status=approved 且某项 result=deleted 时才能声称该项已删除；" +
            "not_deleted/failed 要如实告知，不要自动重试或重新入队，除非用户再次要求。" +
            "尽量一次 finish 完成本批，避免多次弹窗。$UNTRUSTED_NOTICE",
        inputSchema = objectSchema(linkedMapOf(), required = emptyList()),
        outputSchema = envelopeSchema(finishDataSchema),
        annotations = destructiveAnnotations("确认并执行删除")
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val result = coordinator.finish(ctx)
        coordinator.recordLastFinish(result)
        return linkedMapOf<String, Any?>(
            "status" to result.status,
            "confirmed" to result.confirmed,
            "batchId" to result.batchId,
            "deletedCount" to result.deletedCount,
            "pendingCount" to result.pendingCount,
            "expiredCount" to result.expiredCount,
            "counts" to result.counts,
            "items" to result.items.map { item ->
                linkedMapOf<String, Any?>(
                    "kind" to item.kind.name.lowercase(),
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
 * 统一删除的 7 个工具（6 个入队 + delete_finish）。
 *
 * 界面端只需 `DeleteTools(coordinator).tools`；工具名固定，顺序任意
 * （协议层 `tools/list` 按 name 排序）。coordinator 需要注入 readPort、
 * deletePort、confirm、isAllowed 等依赖。
 */
class DeleteTools(private val coordinator: DeleteCoordinator) {

    val tools: List<AiTool> = buildList {
        enqueueMeta.keys.forEach { kind -> add(EnqueueDeleteTool(coordinator, kind)) }
        add(DeleteFinishTool(coordinator))
    }

    companion object {
        val ENQUEUE_TOOL_NAMES: Set<String> = linkedSetOf<String>().apply {
            enqueueMeta.values.forEach { add(it.first) }
        }

        val TOOL_NAMES: Set<String> = linkedSetOf<String>().apply {
            addAll(ENQUEUE_TOOL_NAMES)
            add("delete_finish")
        }
    }
}
