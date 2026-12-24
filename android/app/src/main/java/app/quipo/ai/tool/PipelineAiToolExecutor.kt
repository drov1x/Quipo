package app.quipo.ai.tool

import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.model.AiToolSpec
import app.quipo.sync.Json
import java.time.ZoneId

/**
 * 把 [AiToolPipeline] 接到 Agent。
 *
 * 与外部入口共用同一套工具注册表、权限过滤、限流、审计、幂等与删除确认；
 * 不依赖 Compose/Activity，未来的本地 MCP server 也可以复用同一管线。
 */
class PipelineAiToolExecutor(
    private val pipeline: AiToolPipeline,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() }
) : AiToolExecutor {

    override fun tools(permission: AiPermission): List<AiToolSpec> =
        pipeline.toolDefs(permission.wireValue).map { def ->
            AiToolSpec(name = def.name, description = def.description, inputSchema = def.inputSchema)
        }

    override suspend fun execute(
        call: AiToolCall,
        permission: AiPermission,
        requestId: String?
    ): AiToolResult {
        val arguments = try {
            Json.parse(call.argumentsJson) as? Map<String, Any?>
                ?: return invalidArguments("工具参数必须是 JSON 对象")
        } catch (_: Exception) {
            return invalidArguments("工具参数不是合法 JSON")
        }
        val now = nowProvider()
        val result = pipeline.invokeInProcess(
            name = call.name,
            arguments = arguments,
            permissionMode = permission.wireValue,
            clientName = "AI 助手",
            clientVersion = "deepseek-flash",
            requestId = requestId,
            nowMillis = now,
            zone = zoneProvider(),
            origin = AiToolOrigin.AI
        )
        val content = pipeline.contentForModel(result)
        return if (result.ok) {
            @Suppress("UNCHECKED_CAST")
            AiToolResult(
                ok = true,
                contentForModel = content,
                resultData = result.data as? Map<String, Any?>,
                auditFailed = result.auditFailed
            )
        } else {
            AiToolResult(
                ok = false,
                contentForModel = content,
                errorCode = result.errorCode,
                errorMessage = result.errorMessage,
                retryable = result.retryable,
                auditFailed = result.auditFailed
            )
        }
    }

    private fun invalidArguments(message: String): AiToolResult = AiToolResult(
        ok = false,
        contentForModel = Json.write(
            linkedMapOf<String, Any?>(
                "ok" to false,
                "error" to linkedMapOf<String, Any?>(
                    "code" to "INVALID_ARGUMENTS",
                    "message" to message,
                    "retryable" to false
                )
            )
        ),
        errorCode = "INVALID_ARGUMENTS",
        errorMessage = message,
        retryable = false
    )
}
