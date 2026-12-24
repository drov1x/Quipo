package app.quipo.ai.agent

import app.quipo.ai.model.AiPermission
import app.quipo.sync.Json
import java.nio.charset.StandardCharsets

/**
 * 从 `contracts/ai/v1` 机械同步来的资源读取系统提示词真源。
 *
 * 资源由 `desktop/tools/sync-ai-contract.ps1` 复制，测试断言其与真源逐字节一致；
 * 本类不手写任何提示词正文。
 */
internal object CanonicalPrompt {
    private const val RESOURCE_DIR = "/app/quipo/ai/canonical"

    private fun resource(name: String): String {
        val stream = CanonicalPrompt::class.java.getResourceAsStream("$RESOURCE_DIR/$name")
            ?: error("缺少 AI 契约资源：$RESOURCE_DIR/$name")
        return stream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
    }

    val template: String by lazy { resource("system-prompt.template.txt") }

    val dynamicTimeTemplate: String by lazy { resource("dynamic-time.template.txt") }

    private val permissions: Map<String, Any?> by lazy { Json.parseObject(resource("permissions.json")) }

    /** `{{PERMISSION}}` 的取值；只读/读写各一项，不追加其它文字。 */
    fun permissionText(permission: AiPermission): String {
        val values = permissions["values"] as? Map<*, *>
            ?: error("permissions.json 缺少 values")
        val key = when (permission) {
            AiPermission.READ_ONLY -> "read_only"
            AiPermission.READ_WRITE -> "read_write"
        }
        return values[key] as? String ?: error("permissions.json 缺少 values.$key")
    }
}
