package app.quipo.ai.contract

import app.quipo.ai.model.AiPermission
import app.quipo.ai.tool.AiToolAnnotations
import app.quipo.ai.tool.AiToolDef
import app.quipo.sync.Json
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * F07 AI 契约的 Android 运行时入口。
 *
 * 数据来自 `contracts/ai/v1`（项目根唯一真源），由 `android/tools/sync-ai-contract.ps1`
 * 机械复制到 `app/src/main/resources/ai-contract/v1/`；本对象只读取打包资源，不手写文案。
 * 防漂移由 `AiContractTest` 对真源逐字节/逐字段断言。
 */
object AiContract {
    const val VERSION: String = "ai-contract/1"

    private const val ROOT = "ai-contract/v1/"
    private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private fun text(path: String): String =
        AiContract::class.java.classLoader!!.getResourceAsStream(ROOT + path)
            ?.use { String(it.readBytes(), StandardCharsets.UTF_8) }
            ?: error("缺少 AI 契约资源: $path（先运行 android/tools/sync-ai-contract.ps1）")

    private val promptTemplate: String = text("system-prompt.template.txt")
    private val dynamicTemplate: String = text("dynamic-time.template.txt")
    private val permissions: Map<String, Any?> by lazy { Json.parseObject(text("permissions.json")) }

    /** canonical 36 工具定义，按 name 索引；顺序保持 tools.json 的 name 升序。 */
    private val canonicalTools: List<Map<String, Any?>> by lazy {
        (Json.parse(text("tools.json")) as? List<*>)
            ?.filterIsInstance<Map<String, Any?>>()
            ?: error("tools.json 不是对象数组")
    }

    private val canonicalByName: Map<String, Map<String, Any?>> by lazy {
        canonicalTools.associateBy { it["name"] as String }
    }

    fun toolNames(): List<String> = canonicalTools.map { it["name"] as String }

    fun toolNames(category: String): List<String> =
        canonicalTools.filter { it["category"] == category }.map { it["name"] as String }

    fun canonicalTool(name: String): Map<String, Any?>? = canonicalByName[name]

    fun permissionText(permission: AiPermission): String {
        val values = permissions["values"] as? Map<*, *> ?: error("permissions.json 缺少 values")
        return values[permission.wireValue] as? String
            ?: error("permissions.json 缺少 ${permission.wireValue}")
    }

    /** 稳定段：模板唯一占位符 `{{PERMISSION}}` 整行替换为 canonical 权限文本。 */
    fun stablePrompt(permission: AiPermission): String =
        promptTemplate.replace("{{PERMISSION}}", permissionText(permission))

    /** 动态段：`当前时间：yyyy-MM-dd HH:mm（IANA 时区）`。 */
    fun dynamicTime(nowMillis: Long, zone: ZoneId): String {
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone).format(TIME_FORMAT)
        return dynamicTemplate
            .replace("{{NOW}}", now)
            .replace("{{TIMEZONE}}", zone.id)
    }

    /** canonical 工具定义 → 运行时 [AiToolDef]（7 字段：name/title/category/description/inputSchema/outputSchema/annotations）。 */
    fun toolDef(name: String): AiToolDef {
        val tool = canonicalByName[name]
            ?: error("AI 契约里没有工具: $name")
        val annotations = tool["annotations"] as? Map<*, *> ?: error("$name: 缺少 annotations")
        return AiToolDef(
            name = tool["name"] as String,
            title = tool["title"] as String,
            description = tool["description"] as String,
            inputSchema = tool["inputSchema"] as Map<String, Any?>,
            outputSchema = tool["outputSchema"] as Map<String, Any?>,
            annotations = AiToolAnnotations(
                // canonical 的 title 是顶层字段；annotations 只含 4 个 hint（README §3）。
                title = null,
                readOnlyHint = annotations["readOnlyHint"] as Boolean,
                destructiveHint = annotations["destructiveHint"] as Boolean,
                idempotentHint = annotations["idempotentHint"] as Boolean,
                openWorldHint = annotations["openWorldHint"] as Boolean
            ),
            category = tool["category"] as String
        )
    }
}
