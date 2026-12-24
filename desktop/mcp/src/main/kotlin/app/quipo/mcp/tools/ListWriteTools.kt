package app.quipo.mcp.tools

import app.quipo.core.ColorPalette
import app.quipo.mcp.data.FieldUpdate
import app.quipo.mcp.data.ListPatch
import app.quipo.mcp.data.ListUpdateStatus
import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.data.McpWritePort
import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.McpToolException
import app.quipo.mcp.protocol.ToolContext

// ---------------------------------------------------------------------------
// lists_update
// ---------------------------------------------------------------------------

private val updateListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "list" to listSummarySchema,
        "changed" to booleanSchema("是否有字段实际变化；无变化也返回成功。"),
        "changedFields" to arraySchema(
            stringSchema("实际变化的字段名。"),
            description = "实际变化的字段名；无变化为空数组。"
        ),
        "sync" to syncHintSchema
    )
)

internal class ListsUpdateTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "lists_update",
        title = "修改清单",
        description = "按 id 修改清单的 name/note/colorIndex（至少一个）。name trim 后非空且不能与其它清单重名" +
            "（重名返回 LIST_NAME_CONFLICT，不自动合并）；colorIndex 范围 0–18。清单不存在返回 NOT_FOUND。" +
            "清单是同步实体，修改会同步到其它设备。$WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema("清单 id（不透明，1–128 字符）。", minLength = 1, maxLength = MAX_ID_LENGTH),
                "name" to stringSchema("新清单名；trim 后非空，≤100。", minLength = 1, maxLength = MAX_LIST_NAME_LENGTH),
                "note" to stringSchema("新备注；≤500。", maxLength = MAX_LIST_NOTE_LENGTH),
                "colorIndex" to integerSchema(
                    "颜色索引；范围 0–18。色表：" + ColorPalette.shortTableText() + "。",
                    minimum = LIST_COLOR_INDEX_MIN,
                    maximum = LIST_COLOR_INDEX_MAX
                )
            ),
            required = listOf("id")
        ).plus(mapOf("minProperties" to 2)),
        outputSchema = envelopeSchema(updateListDataSchema),
        annotations = writeAnnotations("修改清单", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val id = requireIdArg("id", arguments.stringArg("id"))
        readPort.entity("list", id) ?: notFound("id: 未找到清单")

        var patch = ListPatch()
        if (arguments.containsKey("name")) {
            val name = requireText(
                "name",
                arguments.stringArg("name")?.trim(),
                MAX_LIST_NAME_LENGTH,
                required = true
            )!!
            patch = patch.copy(name = FieldUpdate.Set(name))
        }
        if (arguments.containsKey("note")) {
            val note = arguments.stringArg("note") ?: invalidArgument("note: 必须是字符串")
            if (note.codePointCount(0, note.length) > MAX_LIST_NOTE_LENGTH) {
                invalidArgument("note: 长度不能超过 $MAX_LIST_NOTE_LENGTH 个字符")
            }
            patch = patch.copy(note = FieldUpdate.Set(note))
        }
        if (arguments.containsKey("colorIndex")) {
            val color = arguments.intArg("colorIndex")
                ?: invalidArgument("colorIndex: 必须是整数")
            if (color !in LIST_COLOR_INDEX_MIN..LIST_COLOR_INDEX_MAX) {
                invalidArgument("colorIndex: 必须在 $LIST_COLOR_INDEX_MIN–$LIST_COLOR_INDEX_MAX 之间")
            }
            patch = patch.copy(colorIndex = FieldUpdate.Set(color))
        }
        if (patch.isEmpty) invalidArgument("name/note/colorIndex: 至少提供一个字段")

        val outcome = port.updateList(id, patch)
        when (outcome.status) {
            ListUpdateStatus.NOT_FOUND -> notFound("id: 未找到清单")
            ListUpdateStatus.NAME_CONFLICT -> throw McpToolException(
                code = "LIST_NAME_CONFLICT",
                message = "清单名已存在；请换一个名称（不会自动合并）",
                retryable = false
            )

            ListUpdateStatus.UPDATED -> Unit
        }
        val entity = outcome.entity ?: notFound("id: 未找到清单")
        return linkedMapOf<String, Any?>(
            "list" to listSummary(entity),
            "changed" to outcome.changed,
            "changedFields" to outcome.changedFields
                .map { if (it == "color") "colorIndex" else it }
                .sorted(),
            "sync" to syncHint(readPort.syncStatus(), SCOPE_TASKS)
        )
    }
}
