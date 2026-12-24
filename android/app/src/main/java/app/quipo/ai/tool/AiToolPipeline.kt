package app.quipo.ai.tool

import app.quipo.ai.security.AiAuditEntry
import app.quipo.ai.security.AiAuditLog
import app.quipo.ai.security.AiRateLimiter
import app.quipo.ai.security.AiToolKind
import app.quipo.ai.security.RateDecision
import app.quipo.sync.Json

/** AI 工具权限模式（与 PC 的 MCP 模式同名同义）。 */
object AiModes {
    const val READ_ONLY = "read_only"
    const val READ_WRITE = "read_write"

    /** 旧设置文件的兼容别名，行为与 [READ_WRITE] 完全一致。 */
    const val FULL = "full"

    val ALL: Set<String> = setOf(READ_ONLY, READ_WRITE, FULL)

    fun isValid(mode: String): Boolean = mode in ALL
}

/** 审计状态（status/errorCode/confirmed），由执行结果推导。 */
data class AiAuditOutcome(
    val status: String,
    val errorCode: String?,
    val confirmed: Boolean = false
)

/**
 * 工具执行管线：权限过滤、限流、审计与执行映射。
 *
 * 与 PC 的 `ToolExecutionPipeline` + `McpHost.invokeInProcess` 等价，只是去掉了
 * JSON-RPC/HTTP 传输层。未来开放给手机本地 MCP server 时，协议层只需要复用本类。
 *
 * 线程模型：本类自身无锁；限流器与审计日志各自线程安全。工具调用是 `suspend` 的，
 * 删除确认等操作可以在不阻塞线程的情况下等待 UI 决定。
 */
class AiToolPipeline(
    tools: List<AiTool>,
    private val rateLimiter: AiRateLimiter,
    private val auditLog: AiAuditLog,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {

    private companion object {
        const val DELETE_FINISH_TOOL = "delete_finish"
        const val TIMETABLE_START_TOOL = "timetable_start_new"

        val SAFE_ARG_KEYS = setOf(
            "date", "zone", "scope", "listId", "done", "limit", "dueFrom", "dueTo",
            "includeBody", "type", "id", "habitId", "includeArchived", "includeTaskCount",
            "remindAtFrom", "remindAtTo", "timeoutMs", "verbose", "day", "epochDay",
            "taskId", "memoId", "listName", "from", "to", "offset", "expectedDone",
            "week", "weekday", "includeInactive", "semesterMonday", "totalWeeks",
            "showWeekends", "showInactiveCourses", "morningCount", "afternoonCount",
            "eveningCount", "periodMinutes", "breakMinutes", "resetToDefaults",
            "startPeriod", "endPeriod", "colorIndex", "courses"
        )
        val SKIP_ARG_KEYS = setOf(
            "text", "notes", "body", "content", "token", "authorization", "password", "secret"
        )
    }

    private val toolsByName: Map<String, AiTool> = tools.associateBy { it.def.name }

    // ------------------------------------------------------------------
    // 权限过滤
    // ------------------------------------------------------------------

    /** 按权限模式过滤工具（保持原始顺序）。 */
    fun filterTools(mode: String): List<AiTool> = when (mode) {
        AiModes.READ_ONLY -> toolsByName.values.filter { it.def.annotations.readOnlyHint }
        AiModes.READ_WRITE, AiModes.FULL -> toolsByName.values.toList()
        else -> toolsByName.values.filter { it.def.annotations.readOnlyHint }
    }

    /** 按权限模式过滤后的工具定义，按 name 排序（给模型看的工具清单）。 */
    fun toolDefs(mode: String): List<AiToolDef> =
        filterTools(mode).map { it.def }.sortedBy { it.name }

    /** 该模式下是否允许调用某工具；非法模式按只读安全处理。 */
    fun isAllowed(mode: String, tool: AiTool): Boolean = when (mode) {
        AiModes.READ_WRITE, AiModes.FULL -> true
        else -> tool.def.annotations.readOnlyHint
    }

    fun tool(name: String): AiTool? = toolsByName[name]

    fun toolNames(): Set<String> = toolsByName.keys

    fun kindOf(name: String): AiToolKind? = toolsByName[name]?.let(::toolKind)

    // ------------------------------------------------------------------
    // 限流 / 审计
    // ------------------------------------------------------------------

    fun checkRateLimit(
        name: String,
        kind: AiToolKind,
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
        AiAuditEntry(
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
     * schema 校验后执行工具，把业务错误与内部错误映射为 [AiToolCallOutcome]。
     * 不抛异常；内部错误只保留异常类名。
     */
    suspend fun execute(
        tool: AiTool,
        arguments: Map<String, Any?>,
        ctx: AiToolContext
    ): AiToolCallOutcome {
        try {
            JsonSchemaValidator.validate(tool.def.inputSchema, arguments)
        } catch (e: JsonSchemaValidationException) {
            return AiToolCallOutcome.InvalidArguments(e.message ?: "invalid arguments")
        }
        return try {
            AiToolCallOutcome.Success(tool.call(arguments, ctx))
        } catch (e: AiToolException) {
            AiToolCallOutcome.ToolError(e.code, e.message, e.retryable, e.details)
        } catch (e: Exception) {
            AiToolCallOutcome.InternalError(e.javaClass.simpleName)
        }
    }

    /**
     * 一次完整的进程内工具调用：未知工具 → 权限 → schema → 限流 → 审计 intent
     * （非只读 fail-closed）→ 执行 → 审计 result（非只读失败返回不可重试错误）。
     */
    suspend fun invokeInProcess(
        name: String,
        arguments: Map<String, Any?>,
        permissionMode: String,
        clientName: String = "AI 助手",
        clientVersion: String? = null,
        requestId: String? = null,
        nowMillis: Long,
        zone: java.time.ZoneId,
        origin: AiToolOrigin = AiToolOrigin.AI
    ): InProcessToolResult {
        val tool = tool(name) ?: return InProcessToolResult(
            ok = false,
            errorCode = "UNKNOWN_TOOL",
            errorMessage = "未知工具：$name"
        )
        if (!isAllowed(permissionMode, tool)) {
            return InProcessToolResult(
                ok = false,
                errorCode = "PERMISSION_DENIED",
                errorMessage = "当前权限不允许调用该工具"
            )
        }
        try {
            JsonSchemaValidator.validate(tool.def.inputSchema, arguments)
        } catch (e: JsonSchemaValidationException) {
            return InProcessToolResult(
                ok = false,
                errorCode = "INVALID_ARGUMENTS",
                errorMessage = safeMessage(e.message)
            )
        }

        val ctx = AiToolContext(
            requestId = requestId,
            nowMillis = nowMillis,
            zone = zone,
            clientName = clientName,
            clientVersion = clientVersion,
            origin = origin
        )
        val kind = toolKind(tool)
        val argsSummary = argsSummary(arguments)

        val decision = checkRateLimit(
            name = name,
            kind = kind,
            requestId = requestId,
            client = clientName,
            mode = permissionMode,
            argsSummary = argsSummary
        )
        if (!decision.allowed) {
            return InProcessToolResult(
                ok = false,
                errorCode = "RATE_LIMITED",
                errorMessage = "请求过于频繁，请稍后重试",
                retryable = true
            )
        }

        val intentAudited = audit(
            requestId = requestId,
            client = clientName,
            tool = name,
            mode = permissionMode,
            phase = "intent",
            status = null,
            errorCode = null,
            argsSummary = argsSummary
        )
        if (!intentAudited && kind != AiToolKind.READ) {
            return InProcessToolResult(
                ok = false,
                errorCode = "AUDIT_FAILED",
                errorMessage = "审计不可用，未执行该工具",
                retryable = true,
                auditFailed = true
            )
        }

        val started = nowProvider()
        val outcome = execute(tool, arguments, ctx)
        val auditOutcome = auditOutcome(outcome, name)
        val resultAudited = audit(
            requestId = requestId,
            client = clientName,
            tool = name,
            mode = permissionMode,
            phase = "result",
            status = auditOutcome.status,
            errorCode = auditOutcome.errorCode,
            argsSummary = argsSummary,
            confirmed = auditOutcome.confirmed,
            durationMs = (nowProvider() - started).coerceAtLeast(0L)
        )
        if (!resultAudited && kind != AiToolKind.READ) {
            return InProcessToolResult(
                ok = false,
                errorCode = "AUDIT_FAILED",
                errorMessage = "工具可能已执行，但审计结果无法记录",
                retryable = false,
                auditFailed = true
            )
        }

        return when (outcome) {
            is AiToolCallOutcome.Success -> InProcessToolResult(ok = true, data = outcome.data)
            is AiToolCallOutcome.ToolError -> InProcessToolResult(
                ok = false,
                errorCode = outcome.code,
                errorMessage = safeMessage(outcome.message ?: outcome.code),
                retryable = outcome.retryable
            )

            is AiToolCallOutcome.InvalidArguments -> InProcessToolResult(
                ok = false,
                errorCode = "INVALID_ARGUMENTS",
                errorMessage = safeMessage(outcome.message)
            )

            is AiToolCallOutcome.InternalError -> InProcessToolResult(
                ok = false,
                errorCode = "INTERNAL_ERROR",
                errorMessage = "工具执行失败",
                retryable = false
            )
        }
    }

    // ------------------------------------------------------------------
    // 审计摘要 / 结果状态
    // ------------------------------------------------------------------

    /** 参数安全摘要：只记录允许的短字段与派生信息；不记录 query/正文/token/cursor 原值。 */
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
        return parts.joinToString(", ").take(MAX_ARGS_SUMMARY_LENGTH)
    }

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

    /** 进程内调用结果对应的审计状态（删除确认结果单独映射）。 */
    fun auditOutcome(outcome: AiToolCallOutcome, toolName: String?): AiAuditOutcome = when (outcome) {
        is AiToolCallOutcome.Success -> {
            val data = outcome.data as? Map<*, *>
            val confirmed = data?.get("confirmed") as? Boolean ?: false
            finishOutcome(toolName, data, confirmed) ?: AiAuditOutcome("ok", null, confirmed)
        }

        is AiToolCallOutcome.ToolError -> AiAuditOutcome("error", outcome.code)
        is AiToolCallOutcome.InvalidArguments -> AiAuditOutcome("error", "INVALID_ARGUMENTS")
        is AiToolCallOutcome.InternalError -> AiAuditOutcome("error", "INTERNAL_ERROR")
    }

    private fun finishOutcome(
        toolName: String?,
        data: Map<*, *>?,
        confirmed: Boolean
    ): AiAuditOutcome? {
        val status = data?.get("status") as? String
        return when (toolName) {
            DELETE_FINISH_TOOL -> when (status) {
                "approved" -> AiAuditOutcome("ok", null, confirmed)
                "denied" -> AiAuditOutcome("denied", "CONFIRM_DENIED")
                "timeout" -> AiAuditOutcome("timeout", "CONFIRM_TIMEOUT")
                "cancelled" -> AiAuditOutcome("cancelled", "CANCELLED")
                "noop" -> AiAuditOutcome("noop", "NOOP")
                else -> null
            }

            TIMETABLE_START_TOOL -> when (status) {
                "approved" -> AiAuditOutcome("ok", null, confirmed)
                "denied" -> AiAuditOutcome("denied", "CONFIRM_DENIED")
                "timeout" -> AiAuditOutcome("timeout", "CONFIRM_TIMEOUT")
                "cancelled" -> AiAuditOutcome("cancelled", "CANCELLED")
                "noop" -> AiAuditOutcome("noop", "NOOP")
                "failed" -> AiAuditOutcome("error", data?.get("errorCode") as? String ?: "ARCHIVE_FAILED")
                else -> null
            }

            else -> null
        }
    }

    private fun toolKind(tool: AiTool): AiToolKind = when {
        tool.def.annotations.readOnlyHint -> AiToolKind.READ
        tool.def.annotations.destructiveHint -> AiToolKind.DESTRUCTIVE
        tool.def.annotations.openWorldHint -> AiToolKind.ACTION
        else -> AiToolKind.WRITE
    }

    /** 安全错误消息：去掉控制字符并截断，绝不回显堆栈。 */
    private fun safeMessage(message: String?): String? {
        if (message == null) return null
        return buildString {
            for (ch in message) {
                if (length >= 300) break
                append(if (ch.isISOControl()) ' ' else ch)
            }
        }.trim().takeIf { it.isNotEmpty() }
    }

    private val MAX_ARGS_SUMMARY_LENGTH = 300

    /** 进程内工具结果对应的模型可读 JSON（与 MCP 进程内桥一致）。 */
    fun contentForModel(result: InProcessToolResult): String = if (result.ok) {
        Json.write(linkedMapOf<String, Any?>("ok" to true, "data" to result.data))
    } else {
        Json.write(
            linkedMapOf<String, Any?>(
                "ok" to false,
                "error" to linkedMapOf<String, Any?>(
                    "code" to (result.errorCode ?: "TOOL_ERROR"),
                    "message" to (result.errorMessage ?: "工具执行失败"),
                    "retryable" to result.retryable
                )
            )
        )
    }
}
