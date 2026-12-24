package app.quipo.ai.tool

import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.model.AiToolSpec

/**
 * Agent 与共享 MCP 工具执行层之间的桥。
 *
 * [tools] 必须已按权限过滤（只读时不得返回写/删工具）；[execute] 负责参数解析与
 * 把结果转换成安全的模型可读 JSON。生产实现是
 * [app.quipo.ai.provider.McpHostAiToolExecutor]。
 */
interface AiToolExecutor {
    fun tools(permission: AiPermission): List<AiToolSpec>

    fun execute(call: AiToolCall, permission: AiPermission, requestId: String? = null): AiToolResult
}

/**
 * 一次工具执行的标准结果。
 *
 * [contentForModel] 是回填给模型的 JSON 字符串（成功 `{ok:true,data:...}`；
 * 失败 `{ok:false,error:{code,message,retryable}}`），必须是安全、可截断的。
 * [resultData] 只在成功且 data 为 object 时给出，供 UI 生成摘要/跳转引用。
 */
data class AiToolResult(
    val ok: Boolean,
    val contentForModel: String,
    val resultData: Map<String, Any?>? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val retryable: Boolean = false,
    val auditFailed: Boolean = false
)
