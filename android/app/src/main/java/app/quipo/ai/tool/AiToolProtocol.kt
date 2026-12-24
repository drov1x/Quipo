package app.quipo.ai.tool

import java.time.ZoneId

/**
 * 工具调用来源。
 *
 * 目前只有内置 AI 助手（[AI]）；[MCP] 留给后续把同一套工具注册表开放给手机本地
 * MCP server / 其它本地 agent 时使用，权限判断可按来源区分。
 */
enum class AiToolOrigin { AI, MCP }

/** 工具元数据提示，与 MCP 的 ToolAnnotations 语义一致。 */
data class AiToolAnnotations(
    val title: String? = null,
    val readOnlyHint: Boolean = false,
    val destructiveHint: Boolean = false,
    val idempotentHint: Boolean = false,
    val openWorldHint: Boolean = false
)

/** 一个工具的完整声明：名字、描述、入参/出参 schema 与提示。 */
data class AiToolDef(
    /** 小写蛇形、稳定且唯一。 */
    val name: String,
    val title: String,
    val description: String,
    /** JSON Schema object，描述工具入参。 */
    val inputSchema: Map<String, Any?>,
    /** JSON Schema object，描述成功时的 data。 */
    val outputSchema: Map<String, Any?>,
    val annotations: AiToolAnnotations,
    /** canonical 分类：read / write / delete；运行时目录由契约填充。 */
    val category: String = ""
)

/**
 * 一次工具调用的上下文。
 *
 * [nowMillis] / [zone] 由调用方注入，工具层不直接读系统时钟，便于测试与统一时区口径；
 * [requestId] 只用于审计，不进入模型可见内容。
 */
data class AiToolContext(
    val requestId: String? = null,
    val nowMillis: Long,
    val zone: ZoneId,
    val clientName: String? = null,
    val clientVersion: String? = null,
    val origin: AiToolOrigin = AiToolOrigin.AI
)

/**
 * 工具业务错误。执行管线会把它映射成模型可见的
 * `{ok:false,error:{code,message,retryable}}`，而不是抛给上层。
 */
class AiToolException(
    val code: String,
    message: String,
    val retryable: Boolean = false,
    val details: Map<String, Any?>? = null
) : RuntimeException(message)

/**
 * 工具实现。
 *
 * [call] 的返回值会放进成功结果的 `data`，必须是可被仓库 Json 工具序列化的
 * JSON 结构（object/array/string/number/boolean/null）。
 */
interface AiTool {
    val def: AiToolDef
    suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any?
}

/**
 * 一次工具执行的统一结果。
 *
 * [ToolError] 对应 [AiToolException]；[InvalidArguments] 对应入参 schema 校验失败；
 * [InternalError] 只带异常类名，绝不带消息/堆栈。
 */
sealed class AiToolCallOutcome {
    data class Success(val data: Any?) : AiToolCallOutcome()
    data class ToolError(
        val code: String,
        val message: String?,
        val retryable: Boolean,
        val details: Map<String, Any?>? = null
    ) : AiToolCallOutcome()

    data class InvalidArguments(val message: String) : AiToolCallOutcome()
    data class InternalError(val exceptionName: String) : AiToolCallOutcome()
}

/** 可插拔的执行器：把 schema 校验/执行/异常映射收敛到共享管线。 */
interface AiToolInvoker {
    suspend fun invoke(tool: AiTool, arguments: Map<String, Any?>, ctx: AiToolContext): AiToolCallOutcome
}

/** 进程内（AI 助手）一次工具调用的最终结果。 */
data class InProcessToolResult(
    val ok: Boolean,
    val data: Any? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val retryable: Boolean = false,
    val auditFailed: Boolean = false
)
