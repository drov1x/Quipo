package app.quipo.mcp.protocol

import java.time.ZoneId

/** 传输类型。P0 协议层只区分 stdio 与 Streamable HTTP。 */
enum class TransportKind { STDIO, HTTP }

/**
 * 一次工具调用的来源：外部 MCP 客户端（HTTP/stdio）还是内置 AI 页（进程内）。
 *
 * 删除协调器等注入的权限判断按来源分别读取权限（AI 页的权限独立于 MCP 设置）。
 */
enum class ToolOrigin { MCP, AI }

/**
 * 一次协议调用的传输上下文。
 *
 * HTTP 的 [headers] 使用「小写头名 -> 值」；STDIO 没有 HTTP 头，传空 map 即可。
 * [nowMillis] 与 [zone] 由宿主提供，协议层不直接读系统时钟，便于测试和统一时区口径。
 */
data class TransportContext(
    val kind: TransportKind,
    val headers: Map<String, String> = emptyMap(),
    val nowMillis: Long,
    val zone: ZoneId,
    val clientName: String? = null,
    val clientVersion: String? = null
)

data class ServerInfo(val name: String = "quipo", val version: String = "0.1.0")

data class ToolAnnotations(
    val title: String? = null,
    val readOnlyHint: Boolean = false,
    val destructiveHint: Boolean = false,
    val idempotentHint: Boolean = false,
    val openWorldHint: Boolean = false
)

data class McpToolDef(
    /** 小写蛇形、稳定且唯一。 */
    val name: String,
    val title: String,
    val description: String,
    /** JSON Schema object，描述工具入参。 */
    val inputSchema: Map<String, Any?>,
    /** JSON Schema object，描述 structuredContent。 */
    val outputSchema: Map<String, Any?>,
    val annotations: ToolAnnotations
)

/** 工具调用上下文：由协议层根据本次请求填充。 */
data class ToolContext(
    val requestId: String?,
    val protocolVersion: String,
    val nowMillis: Long,
    val zone: ZoneId,
    val clientName: String? = null,
    val clientVersion: String? = null,
    val origin: ToolOrigin = ToolOrigin.MCP
)

/**
 * 工具业务错误。协议层会把它转换成 `isError:true` 的结构化结果，
 * 而不是 JSON-RPC 层的 error。错误码见设计稿附录 B。
 */
class McpToolException(
    val code: String,
    message: String,
    val retryable: Boolean = false,
    val details: Map<String, Any?>? = null
) : RuntimeException(message)

/**
 * 工具实现。
 *
 * [call] 的返回值会放进 `structuredContent.data`，必须是可被仓库 Json 工具序列化的
 * JSON 结构（object/array/string/number/boolean/null）。
 */
interface McpTool {
    val def: McpToolDef
    fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any?
}

/**
 * 一次工具执行的统一结果，供协议层与进程内入口（AI 页）共用同一套映射。
 *
 * [ToolError] 对应 [McpToolException]；[InvalidArguments] 对应输入 schema 校验失败；
 * [InternalError] 只带异常类名，绝不带消息/堆栈。
 */
sealed class ToolCallOutcome {
    data class Success(val data: Any?) : ToolCallOutcome()
    data class ToolError(
        val code: String,
        val message: String?,
        val retryable: Boolean,
        val details: Map<String, Any?>? = null
    ) : ToolCallOutcome()

    data class InvalidArguments(val message: String) : ToolCallOutcome()
    data class InternalError(val exceptionName: String) : ToolCallOutcome()
}

/** 可插拔的工具执行器：宿主用它把校验/执行/异常映射收敛到共享管线。 */
fun interface ToolInvoker {
    fun invoke(tool: McpTool, arguments: Map<String, Any?>, ctx: ToolContext): ToolCallOutcome
}

/**
 * 协议层响应。
 *
 * [json] 为 null 表示通知/无需响应；[httpStatus] 与 [headers] 只由 HTTP 宿主使用，
 * stdio 宿主应忽略。HTTP 宿主负责 Content-Type 等通用响应头；协议层目前不写额外头。
 */
data class ProtocolResponse(
    val json: String?,
    val httpStatus: Int = 200,
    val headers: Map<String, String> = emptyMap()
)
