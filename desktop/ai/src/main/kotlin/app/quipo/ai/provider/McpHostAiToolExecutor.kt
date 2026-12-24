package app.quipo.ai.provider

import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.model.AiToolSpec
import app.quipo.ai.tool.AiToolExecutor
import app.quipo.ai.tool.AiToolResult
import app.quipo.mcp.host.InProcessToolResult
import app.quipo.mcp.host.McpHost
import app.quipo.sync.Json

/**
 * 把 [McpHost] 的进程内工具 API 接到 Agent。
 *
 * 与外部 MCP 客户端共用同一套工具注册表、权限过滤、限流、审计、幂等和删除确认；
 * 不经过回环 HTTP/token，也不依赖 MCP 设置里的启用开关。
 */
class McpHostAiToolExecutor(private val host: McpHost) : AiToolExecutor {

    override fun tools(permission: AiPermission): List<AiToolSpec> =
        host.inProcessTools(permission.wireValue).map { def ->
            AiToolSpec(
                name = def.name,
                description = def.description,
                inputSchema = def.inputSchema
            )
        }

    override fun execute(call: AiToolCall, permission: AiPermission, requestId: String?): AiToolResult {
        val arguments = try {
            Json.parse(call.argumentsJson) as? Map<String, Any?>
                ?: return invalidArguments("工具参数必须是 JSON 对象")
        } catch (_: Exception) {
            return invalidArguments("工具参数不是合法 JSON")
        }
        val result = try {
            host.invokeInProcess(
                name = call.name,
                arguments = arguments,
                permissionMode = permission.wireValue,
                clientName = "AI 助手",
                clientVersion = "deepseek-flash",
                requestId = requestId
            )
        } catch (_: Exception) {
            return AiToolResult(
                ok = false,
                contentForModel = errorJson("TOOL_INTERNAL", "工具执行失败，请稍后重试", false),
                errorCode = "TOOL_INTERNAL",
                errorMessage = "工具执行失败，请稍后重试",
                retryable = false
            )
        }
        return fromHost(result)
    }

    private fun fromHost(result: InProcessToolResult): AiToolResult {
        if (result.ok) {
            val content = Json.write(linkedMapOf("ok" to true, "data" to result.data))
            return AiToolResult(
                ok = true,
                contentForModel = content,
                resultData = result.data as? Map<String, Any?>,
                auditFailed = result.auditFailed
            )
        }
        val code = result.errorCode?.takeIf { it.isNotBlank() } ?: "TOOL_ERROR"
        val message = result.errorMessage?.takeIf { it.isNotBlank() } ?: "工具执行失败"
        return AiToolResult(
            ok = false,
            contentForModel = errorJson(code, message, result.retryable),
            errorCode = code,
            errorMessage = message,
            retryable = result.retryable,
            auditFailed = result.auditFailed
        )
    }

    private fun invalidArguments(message: String): AiToolResult = AiToolResult(
        ok = false,
        contentForModel = errorJson("INVALID_ARGUMENTS", message, false),
        errorCode = "INVALID_ARGUMENTS",
        errorMessage = message,
        retryable = false
    )

    private fun errorJson(code: String, message: String, retryable: Boolean): String = Json.write(
        mapOf(
            "ok" to false,
            "error" to mapOf(
                "code" to code,
                "message" to message,
                "retryable" to retryable
            )
        )
    )
}
