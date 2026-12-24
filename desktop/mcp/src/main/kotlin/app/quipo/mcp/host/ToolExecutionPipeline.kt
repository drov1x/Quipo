package app.quipo.mcp.host

import app.quipo.mcp.protocol.JsonSchemaValidationException
import app.quipo.mcp.protocol.JsonSchemaValidator
import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.McpToolException
import app.quipo.mcp.protocol.ToolCallOutcome
import app.quipo.mcp.protocol.ToolContext
import app.quipo.mcp.tools.McpDeleteCoordinator
import app.quipo.sync.Json

/**
 * 外部 MCP（HTTP/stdio）与内置 AI 页（进程内）共用的工具执行管线。
 *
 * 只收敛真正共享的部分，避免两份逻辑漂移：
 * - 权限过滤（`read_only` 仅只读工具；`read_write`/`full` 全部；非法模式按只读）；
 * - 限流（同一个 [McpRateLimiter] 实例/配置，按工具名分桶）与被限流时的审计；
 * - 审计 intent/result（同一个 [McpAuditLog]，字段与脱敏一致）；
 * - 参数摘要脱敏、工具执行（schema 校验 + 异常映射）、协议响应的审计状态推导。
 *
 * HTTP 宿主仍负责 JSON-RPC 信封、HTTP 状态码/429/500 结构与认证；进程内入口
 * （[McpHost.invokeInProcess]）负责把结果映射成 [InProcessToolResult]。
 */
internal class ToolExecutionPipeline(
    private val tools: List<McpTool>,
    private val rateLimiter: McpRateLimiter,
    private val auditLog: McpAuditLog,
    private val nowProvider: () -> Long
) {

    private companion object {
        const val DELETE_FINISH_TOOL = McpDeleteCoordinator.DELETE_FINISH_TOOL_NAME

        val SAFE_ARG_KEYS = setOf(
            "date", "zone", "scope", "listId", "done", "limit", "dueFrom", "dueTo",
            "includeBody", "type", "id", "habitId", "includeArchived", "includeTaskCount",
            "remindAtFrom", "remindAtTo", "timeoutMs", "verbose", "day", "epochDay",
            "taskId", "memoId", "listName", "from", "to", "offset", "expectedDone",
            "repeatMode", "repeatBacklogAction"
        )
        val SKIP_ARG_KEYS = setOf(
            "text", "notes", "body", "content", "token", "authorization", "password", "secret"
        )
    }

    private val toolsByName: Map<String, McpTool> = tools.associateBy { it.def.name }

    // ------------------------------------------------------------------
    // 权限过滤
    // ------------------------------------------------------------------

    /** 按权限模式过滤工具（保持原始顺序）。 */
    fun filterTools(mode: String): List<McpTool> = when (mode) {
        McpModes.READ_ONLY -> tools.filter { it.def.annotations.readOnlyHint }
        // read_write 已包含删除等破坏性工具（删除由工具层两步流程 + 桌面确认把关）；
        // full 是旧设置的兼容别名，行为与 read_write 完全一致。
        McpModes.READ_WRITE, McpModes.FULL -> tools
        else -> tools.filter { it.def.annotations.readOnlyHint }
    }

    /** 按权限模式过滤后的工具定义，按 name 排序（AI 页工具清单）。 */
    fun toolDefs(mode: String): List<McpToolDef> =
        filterTools(mode).map { it.def }.sortedBy { it.name }

    /** 该模式下是否允许调用某工具；非法模式按只读安全处理。 */
    fun isAllowed(mode: String, tool: McpTool): Boolean = when (mode) {
        McpModes.READ_WRITE, McpModes.FULL -> true
        else -> tool.def.annotations.readOnlyHint
    }

    fun tool(name: String): McpTool? = toolsByName[name]

    fun kindOf(name: String): McpToolKind? = toolsByName[name]?.let(::toolKind)

    // ------------------------------------------------------------------
    // 限流 / 审计
    // ------------------------------------------------------------------

    /** 与外部 MCP 共用同一个限流器；被限流时记录一条 result 审计。 */
    fun checkRateLimit(
        name: String,
        kind: McpToolKind,
        requestId: String?,
        client: String?,
        mode: String?,
        argsSummary: String?
    ): RateDecision {
        val decision = rateLimiter.check(name, kind)
        if (!decision.allowed) {
            audit(
                requestId = requestId,
                client = client,
                tool = name,
                mode = mode,
                phase = "result",
                status = "rate_limited",
                errorCode = "RATE_LIMITED",
                argsSummary = argsSummary
            )
        }
        return decision
    }

    /** 追加一条审计；返回是否成功落盘（失败不抛异常）。 */
    fun audit(
        requestId: String?,
        client: String?,
        tool: String?,
        mode: String?,
        phase: String,
        status: String?,
        errorCode: String?,
        argsSummary: String?,
        confirmed: Boolean = false,
        durationMs: Long? = null
    ): Boolean = auditLog.record(
        McpAuditEntry(
            ts = nowProvider(),
            requestId = requestId,
            client = client,
            tool = tool,
            mode = mode,
            phase = phase,
            status = status,
            durationMs = durationMs,
            errorCode = errorCode,
            argsSummary = argsSummary,
            confirmed = confirmed
        )
    )

    // ------------------------------------------------------------------
    // 执行
    // ------------------------------------------------------------------

    /**
     * schema 校验后执行工具，把业务错误与内部错误映射为 [ToolCallOutcome]。
     * 不抛异常；内部错误只保留异常类名。
     */
    fun execute(
        tool: McpTool,
        arguments: Map<String, Any?>,
        ctx: ToolContext
    ): ToolCallOutcome {
        try {
            JsonSchemaValidator.validate(tool.def.inputSchema, arguments)
        } catch (e: JsonSchemaValidationException) {
            return ToolCallOutcome.InvalidArguments(e.message ?: "invalid arguments")
        }
        return try {
            ToolCallOutcome.Success(tool.call(arguments, ctx))
        } catch (e: McpToolException) {
            ToolCallOutcome.ToolError(e.code, e.message, e.retryable, e.details)
        } catch (e: Exception) {
            ToolCallOutcome.InternalError(e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // 审计摘要 / 结果状态
    // ------------------------------------------------------------------

    /**
     * 参数安全摘要：只记录允许的短字段与派生信息。
     * 不记录 query/正文/token/cursor 原值；未知字段只记 key 名。
     */
    fun argsSummary(args: Map<*, *>?): String? {
        if (args == null) return null
        val parts = ArrayList<String>()
        for ((rawKey, value) in args) {
            val key = rawKey as? String ?: continue
            when {
                key == "query" -> parts.add("queryLength=${(value as? String)?.length ?: 0}")
                key == "cursor" -> parts.add("cursorPresent=${value != null}")
                key == "ids" -> parts.add(idsSummary(value))
                key in SKIP_ARG_KEYS -> Unit
                key in SAFE_ARG_KEYS -> parts.add("$key=${safeArgValue(value)}")
                else -> parts.add(key)
            }
        }
        if (parts.isEmpty()) return null
        return parts.joinToString(", ").take(McpAuditLog.MAX_ARGS_SUMMARY_LENGTH)
    }

    /** 批量 id 的安全摘要：数量 + 最多 3 个截断 id（id 本身不敏感，但不记录全量长列表）。 */
    private fun idsSummary(value: Any?): String {
        val list = value as? List<*> ?: return "ids=<${value?.javaClass?.simpleName ?: "null"}>"
        val shown = list.take(3).joinToString(",") { item ->
            (item as? String)?.take(32) ?: "<${item?.javaClass?.simpleName ?: "null"}>"
        }
        val suffix = if (list.size > 3) ",…" else ""
        return "idsCount=${list.size} ids=[$shown$suffix]"
    }

    private fun safeArgValue(value: Any?): String = when (value) {
        null -> "null"
        is String -> value.take(64)
        is Number, is Boolean -> value.toString()
        is Map<*, *> -> "<object>"
        is List<*> -> "<list>"
        else -> "<${value.javaClass.simpleName}>"
    }

    /**
     * 从协议响应 JSON 推导审计状态：工具级 isError 优先，其次 JSON-RPC error；
     * 删除确认结果把 `structuredContent.data.confirmed` 与 finish status 映射进审计字段。
     */
    fun auditOutcome(json: String?, toolName: String?): AuditOutcome {
        if (json == null) return AuditOutcome("notification", null)
        val obj = try {
            Json.parse(json) as? Map<*, *>
        } catch (_: Exception) {
            null
        } ?: return AuditOutcome("error", "INVALID_RESPONSE")
        val result = obj["result"] as? Map<*, *>
        val structured = result?.get("structuredContent") as? Map<*, *>
        val structuredError = structured?.get("error") as? Map<*, *>
        val data = structured?.get("data") as? Map<*, *>
        val confirmed = data?.get("confirmed") as? Boolean ?: false
        val isError = result?.get("isError") == true || structured?.get("isError") == true
        if (isError) {
            val code = structuredError?.get("code") as? String
            return AuditOutcome("error", code ?: "TOOL_ERROR")
        }
        val rpcError = obj["error"] as? Map<*, *>
        if (rpcError != null) {
            val code = (rpcError["code"] as? Number)?.toInt()
            return AuditOutcome("error", code?.toString() ?: "JSON_RPC_ERROR")
        }
        return finishOutcome(toolName, data, confirmed) ?: AuditOutcome("ok", null, confirmed)
    }

    /** 进程内调用的审计状态：直接来自执行结果，语义与 [auditOutcome] 的 HTTP 版本一致。 */
    fun auditOutcome(outcome: ToolCallOutcome, toolName: String?): AuditOutcome = when (outcome) {
        is ToolCallOutcome.Success -> {
            val data = outcome.data as? Map<*, *>
            val confirmed = data?.get("confirmed") as? Boolean ?: false
            finishOutcome(toolName, data, confirmed) ?: AuditOutcome("ok", null, confirmed)
        }

        is ToolCallOutcome.ToolError -> AuditOutcome("error", outcome.code)
        is ToolCallOutcome.InvalidArguments -> AuditOutcome("error", "INVALID_ARGUMENTS")
        is ToolCallOutcome.InternalError -> AuditOutcome("error", "INTERNAL_ERROR")
    }

    private fun finishOutcome(
        toolName: String?,
        data: Map<*, *>?,
        confirmed: Boolean
    ): AuditOutcome? {
        if (toolName != DELETE_FINISH_TOOL) return null
        return when (data?.get("status") as? String) {
            "approved" -> AuditOutcome("ok", null, confirmed)
            "denied" -> AuditOutcome("denied", "CONFIRM_DENIED")
            "timeout" -> AuditOutcome("timeout", "CONFIRM_TIMEOUT")
            "cancelled" -> AuditOutcome("cancelled", "CANCELLED")
            "noop" -> AuditOutcome("noop", "NOOP")
            else -> null
        }
    }
}

/** 审计状态（status/errorCode/confirmed），由响应或执行结果推导。 */
internal data class AuditOutcome(
    val status: String,
    val errorCode: String?,
    val confirmed: Boolean = false
)
