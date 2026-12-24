package app.quipo.mcp.tools

import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.ToolAnnotations
import app.quipo.sync.Json
import java.nio.charset.StandardCharsets

/**
 * `contracts/ai/v1/tools.json` 的运行时投影。
 *
 * 资源由 `desktop/tools/sync-ai-contract.ps1` 机械复制；本类把 canonical 定义覆盖到
 * 实际工具实例上（handler 不变），因此名称/标题/描述/schema/注解不会与真源漂移。
 * 处理函数仍必须实现 canonical 的入参与结果语义。
 */
object CanonicalToolCatalog {
    private const val RESOURCE = "/app/quipo/mcp/canonical/tools.json"

    /** canonical 中的一个工具条目（`category` 只用于契约对照，不进入 MCP 协议）。 */
    data class CanonicalTool(
        val name: String,
        val title: String,
        val category: String,
        val description: String,
        val inputSchema: Map<String, Any?>,
        val outputSchema: Map<String, Any?>,
        val annotations: ToolAnnotations
    ) {
        fun toDef(): McpToolDef = McpToolDef(
            name = name,
            title = title,
            description = description,
            inputSchema = inputSchema,
            outputSchema = outputSchema,
            annotations = annotations
        )
    }

    private val entries: List<CanonicalTool> by lazy { load() }

    fun canonicalTools(): List<CanonicalTool> = entries

    fun categoryOf(name: String): String? = entries.firstOrNull { it.name == name }?.category

    /**
     * 用 canonical 定义替换 [tools] 中同名工具的 def，保留原 handler。
     *
     * 不在 canonical 里的工具（测试替身等）原样保留；重复工具名视为编程错误。
     */
    fun apply(tools: List<McpTool>): List<McpTool> {
        val byName = entries.associateBy { it.name }
        val seen = HashSet<String>()
        return tools.map { tool ->
            val name = tool.def.name
            check(seen.add(name)) { "重复工具名：$name" }
            val canonical = byName[name] ?: return@map tool
            OverlaidMcpTool(tool, canonical.toDef())
        }
    }

    /** 生产工具目录必须是完整的 36 项、名称集合与 canonical 完全一致。 */
    fun requireComplete(tools: List<McpTool>) {
        val names = tools.map { it.def.name }
        check(names.size == names.toSet().size) { "工具名重复" }
        val expected = entries.map { it.name }.toSet()
        check(names.toSet() == expected) {
            "工具目录与 canonical 不一致：缺 ${expected - names.toSet()}，多 ${names.toSet() - expected}"
        }
    }

    private class OverlaidMcpTool(
        private val base: McpTool,
        override val def: McpToolDef
    ) : McpTool {
        override fun call(arguments: Map<String, Any?>, ctx: app.quipo.mcp.protocol.ToolContext): Any? =
            base.call(arguments, ctx)
    }

    private fun load(): List<CanonicalTool> {
        val stream = CanonicalToolCatalog::class.java.getResourceAsStream(RESOURCE)
            ?: error("缺少 AI 契约资源：$RESOURCE")
        val text = stream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
        val array = Json.parse(text) as? List<*>
            ?: error("tools.json 必须是数组")
        return array.mapIndexed { index, raw ->
            val entry = raw as? Map<*, *> ?: error("tools.json[$index] 必须是对象")
            fun text(key: String): String =
                entry[key] as? String ?: error("tools.json[$index].$key 必须是字符串")
            @Suppress("UNCHECKED_CAST")
            fun obj(key: String): Map<String, Any?> =
                entry[key] as? Map<String, Any?> ?: error("tools.json[$index].$key 必须是对象")
            val annotations = obj("annotations")
            fun hint(key: String): Boolean =
                annotations[key] as? Boolean ?: error("tools.json[$index].annotations.$key 必须是布尔值")
            CanonicalTool(
                name = text("name"),
                title = text("title"),
                category = text("category"),
                description = text("description"),
                inputSchema = obj("inputSchema"),
                outputSchema = obj("outputSchema"),
                annotations = ToolAnnotations(
                    title = null,
                    readOnlyHint = hint("readOnlyHint"),
                    destructiveHint = hint("destructiveHint"),
                    idempotentHint = hint("idempotentHint"),
                    openWorldHint = hint("openWorldHint")
                )
            )
        }
    }
}
