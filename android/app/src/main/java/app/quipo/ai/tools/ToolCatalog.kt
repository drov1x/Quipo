package app.quipo.ai.tools

import app.quipo.ai.data.AiDataPort
import app.quipo.ai.data.AiWritePort
import app.quipo.ai.contract.AiContract
import app.quipo.ai.store.AiIdempotencyStore
import app.quipo.ai.tool.AiTool
import app.quipo.ai.tool.AiToolContext
import app.quipo.ai.tool.AiToolDef

/**
 * 36 个工具的名字（与 PC `:mcp` 完全一致）。
 *
 * 只读 14、写/动作 15、删除 7。`tasks_delete_finish` 已改名为 `delete_finish`，
 * 不再出现在工具清单里（历史会话工具卡展示仍可兼容旧名）。
 */
object AiToolNames {
    val READ: Set<String> = linkedSetOf(
        "context_today",
        "tasks_search",
        "entity_get",
        "lists_list",
        "memos_list",
        "habits_list",
        "sync_status",
        "my_day_list",
        "timetable_get",
        "courses_list",
        "timetable_archives_list",
        "timetable_archive_get",
        "stats_overview",
        "quadrant_list"
    )

    val WRITE: Set<String> = linkedSetOf(
        "tasks_create",
        "tasks_update",
        "tasks_set_done",
        "tasks_repeat_stop",
        "tasks_move_to_list",
        "lists_create",
        "lists_update",
        "memos_create",
        "memos_update",
        "habits_check_in",
        "sync_trigger",
        "timetable_update",
        "courses_create_batch",
        "courses_update",
        "timetable_start_new"
    )

    val DELETE: Set<String> = linkedSetOf(
        "tasks_delete",
        "lists_delete",
        "memos_delete",
        "habits_delete",
        "courses_delete",
        "timetable_archive_delete",
        "delete_finish"
    )

    val ALL: Set<String> = linkedSetOf<String>().apply {
        addAll(READ)
        addAll(WRITE)
        addAll(DELETE)
    }
}

/**
 * 组装全部工具。
 *
 * 这个函数是工具层的唯一入口，不依赖 Compose/Activity：UI 的 ViewModel、未来的
 * 本地 MCP server 或其它本地 agent 都可以用同一套工具 + 管线。
 */
fun buildAiTools(
    readPort: AiDataPort,
    writePort: AiWritePort,
    idempotencyStore: AiIdempotencyStore? = null,
    deleteCoordinator: DeleteCoordinator,
    nowProvider: () -> Long = { System.currentTimeMillis() },
    /** 「开始新课表」的独立确认回调；默认拒绝（零改动）。 */
    timetableConfirm: suspend (TimetableStartConfirmRequest) -> DeleteDecision = { DeleteDecision.DENIED },
    /** 确认前后的权限复验；默认允许（由界面端注入真实权限）。 */
    isAllowed: (AiToolContext) -> Boolean = { true }
): List<AiTool> = buildList {
    addAll(ReadTools(readPort).tools)
    addAll(
        WriteTools(
            writePort,
            readPort,
            idempotencyStore,
            nowProvider,
            timetableConfirm = timetableConfirm,
            isAllowed = isAllowed
        ).tools
    )
    addAll(DeleteTools(deleteCoordinator).tools)
}.map { CanonicalTool(it) }

/**
 * 用 `contracts/ai/v1/tools.json` 的 canonical 定义覆盖工具元数据。
 *
 * 处理器仍是本仓实现；name/title/category/description/inputSchema/outputSchema/annotations
 * 只有一个来源（打包资源），避免第二份手写文案漂移。行为与返回结构由工具测试单独约束。
 */
private class CanonicalTool(private val delegate: AiTool) : AiTool {
    override val def: AiToolDef = AiContract.toolDef(delegate.def.name)

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? =
        delegate.call(arguments, ctx)
}
