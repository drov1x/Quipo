package app.quipo.mcp.host

import app.quipo.mcp.protocol.McpProtocol
import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.ServerInfo
import app.quipo.mcp.protocol.ToolAnnotations
import app.quipo.mcp.protocol.ToolCallOutcome
import app.quipo.mcp.protocol.ToolContext
import app.quipo.mcp.protocol.ToolInvoker
import app.quipo.mcp.protocol.ToolOrigin
import app.quipo.mcp.protocol.JsonSchemaValidationException
import app.quipo.mcp.protocol.JsonSchemaValidator
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * `McpHost` 的运行状态快照（设置页/桌面代理使用）。
 *
 * [port] 是实际监听端口（配置端口被占用时可能是回退的临时端口）；未运行时为 null。
 * [endpointUrl] 仅在运行中给出完整地址 `http://127.0.0.1:<port>/mcp`。
 * [dataDirError] 是最近一次数据目录校验失败的安全原因（成功/未校验为 null）。
 * [lastError] 是最近一次启动/设置失败的安全摘要，不包含异常堆栈或绝对路径之外的细节。
 */
data class McpHostStatus(
    val running: Boolean,
    val enabled: Boolean,
    val mode: String,
    val port: Int?,
    val endpointUrl: String?,
    val dataDir: String,
    val dataDirError: String?,
    val lastError: String?,
    val toolCount: Int,
    val startedAt: Long?
)

/**
 * 进程内工具调用结果（内置 AI 页使用，不经过回环 HTTP/token）。
 *
 * 字段语义与 MCP 的结构化工具结果一致：成功时 [data] 是工具返回值；失败时
 * [errorCode]/[errorMessage]/[retryable] 说明原因；[auditFailed] 表示审计不可用
 * （此时可能未执行或已执行但结果无法审计，见 [retryable]）。
 */
data class InProcessToolResult(
    val ok: Boolean,
    val data: Any? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val retryable: Boolean = false,
    val auditFailed: Boolean = false
)

/**
 * MCP 宿主：环回 HTTP 服务 + 工具目录 + 权限模式 + 限流 + 审计 + token/端点文件。
 *
 * 生命周期（设计稿 §4.4）：
 * - 构造只读取设置文件，不落盘、不监听；
 * - [start] 幂等：读取 `<dataDir>/mcp-settings.json`，仅在 `enabled=true` 且数据目录校验通过时监听；
 * - [close] 幂等：停止监听、关闭线程池、删除归属本实例的端点文件；之后再 [start] 可以重新开始。
 *
 * 协议逻辑全部在 [McpProtocol]；本类只做宿主边界（HTTP 安全、认证、限流、审计、
 * 权限过滤、端点与 token 管理），并把 [app.quipo.mcp.protocol.ProtocolResponse]
 * 的 `httpStatus`/`json` 原样返回给客户端。
 *
 * [auditLog] 默认落在 `<dataDir>/mcp-audit.jsonl`；可注入同一实例便于测试审计失败等边界，
 * `recentAudit`/`clearAudit` 始终使用它。
 */
class McpHost(
    private val dataDir: File,
    private val tools: List<McpTool>,
    private val appVersion: String = "0.1.0",
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
    private val rateLimitConfig: McpRateLimitConfig = McpRateLimitConfig.defaults(),
    private val auditLog: McpAuditLog =
        McpAuditLog(File(dataDir, McpAuditLog.FILE_NAME), nowProvider = nowProvider)
) : Closeable {

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val TOKEN_FILE_NAME = "mcp-token"
        const val LOG_DIR = "logs"
        const val LOG_FILE = "mcp.log"
        const val MAX_LOG_MESSAGE = 500
        const val MAX_ERROR_MESSAGE = 500
        const val IN_PROCESS_PROTOCOL_VERSION = "in-process"
    }

    private val settingsStore = McpSettingsStore(File(dataDir, McpSettingsStore.FILE_NAME))
    private val tokenStore = McpTokenStore(File(dataDir, TOKEN_FILE_NAME))
    private val endpointFile = McpEndpointFile(File(dataDir, McpEndpointFile.FILE_NAME))
    private val rateLimiter = McpRateLimiter(rateLimitConfig, nowProvider)
    private val pipeline = ToolExecutionPipeline(tools, rateLimiter, auditLog, nowProvider)
    private var settings: McpSettings = settingsStore.load()

    @Volatile
    private var protocol: McpProtocol = buildProtocol(settings)

    @Volatile
    private var currentMode: String = settings.mode

    @Volatile
    private var activeToken: String? = null

    private var httpServer: McpHttpServer? = null
    private var instanceNonce: String? = null
    private var startedAt: Long? = null
    private var dataDirError: String? = null
    private var lastError: String? = null

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    /** 读取设置并按需启动；已运行或 `enabled=false` 时安全 no-op。 */
    @Synchronized
    fun start() {
        if (httpServer != null) return
        settings = settingsStore.load()
        currentMode = settings.mode
        protocol = buildProtocol(settings)
        dataDirError = null
        if (!settings.enabled) {
            lastError = null
            return
        }
        val validation = McpDataDirGuard.validate(dataDir)
        if (!validation.ok) {
            dataDirError = validation.reason
            lastError = validation.reason
            return
        }
        val token = try {
            tokenStore.loadOrCreate()
        } catch (e: Exception) {
            lastError = "无法创建 MCP token（${e.javaClass.simpleName}）"
            logSafe("start: token creation failed: ${e.javaClass.simpleName}")
            return
        }
        activeToken = token
        val nonce = McpIdentity.newInstanceNonce()
        val started = nowProvider()
        val server = McpHttpServer(
            requestedPort = settings.port,
            tokenProvider = { activeToken },
            protocolProvider = { protocol },
            modeProvider = { currentMode },
            instanceNonce = nonce,
            nowProvider = nowProvider,
            zoneProvider = zoneProvider,
            pipeline = pipeline,
            logger = ::logSafe
        )
        try {
            server.bind()
            endpointFile.write(
                McpEndpoint(
                    pid = ProcessHandle.current().pid(),
                    port = server.port,
                    protocolVersions = McpProtocol.SUPPORTED_VERSIONS,
                    startedAt = started,
                    instanceNonce = nonce
                )
            )
            server.start()
        } catch (e: Exception) {
            runCatching { server.close() }
            runCatching { endpointFile.deleteIfOwned(ProcessHandle.current().pid(), nonce) }
            activeToken = null
            lastError = "MCP 服务启动失败（${e.javaClass.simpleName}）"
            logSafe("start: server failed: ${e.javaClass.simpleName}")
            return
        }
        httpServer = server
        instanceNonce = nonce
        startedAt = started
        lastError = null
    }

    /** 幂等关闭：停止监听、关闭线程池、删除本实例的端点文件；保留 token/设置/审计。 */
    @Synchronized
    override fun close() {
        stopInternal()
    }

    @Synchronized
    private fun stopInternal() {
        val server = httpServer
        httpServer = null
        val nonce = instanceNonce
        instanceNonce = null
        startedAt = null
        activeToken = null
        runCatching { server?.close() }
        if (nonce != null) {
            runCatching { endpointFile.deleteIfOwned(ProcessHandle.current().pid(), nonce) }
        }
    }

    // ------------------------------------------------------------------
    // 设置
    // ------------------------------------------------------------------

    @Synchronized
    fun settings(): McpSettings = settings

    /**
     * 校验并保存设置，必要时启停/重启服务。
     *
     * - 参数非法或 `enabled=true` 但数据目录校验失败时返回 failure，且不保存 `enabled=true`、不监听；
     * - 端口/模式变化或从关闭变为开启时重启；关闭时停止并删除端点文件。
     */
    @Synchronized
    fun updateSettings(newSettings: McpSettings): Result<McpSettings> {
        settingsStore.validate(newSettings)?.let { reason ->
            return Result.failure(IllegalArgumentException(reason))
        }
        if (newSettings.enabled) {
            val validation = McpDataDirGuard.validate(dataDir)
            if (!validation.ok) {
                dataDirError = validation.reason
                lastError = validation.reason
                return Result.failure(IllegalStateException(validation.reason))
            }
        }
        try {
            settingsStore.save(newSettings)
        } catch (e: Exception) {
            lastError = "无法保存 MCP 设置（${e.javaClass.simpleName}）"
            logSafe("updateSettings: save failed: ${e.javaClass.simpleName}")
            return Result.failure(e)
        }
        dataDirError = null
        val wasRunning = httpServer != null
        val oldSettings = settings
        settings = newSettings
        currentMode = newSettings.mode
        if (!newSettings.enabled) {
            stopInternal()
            protocol = buildProtocol(newSettings)
            lastError = null
            return Result.success(newSettings)
        }
        if (!wasRunning) {
            start()
        } else if (oldSettings.port != newSettings.port || oldSettings.mode != newSettings.mode) {
            stopInternal()
            start()
        } else {
            protocol = buildProtocol(newSettings)
        }
        return Result.success(settingsStore.load())
    }

    // ------------------------------------------------------------------
    // 状态 / token / 审计
    // ------------------------------------------------------------------

    @Synchronized
    fun status(): McpHostStatus {
        val server = httpServer
        val port = server?.port
        return McpHostStatus(
            running = server != null,
            enabled = settings.enabled,
            mode = settings.mode,
            port = port,
            endpointUrl = port?.let(::endpointUrlFor),
            dataDir = dataDir.absolutePath,
            dataDirError = dataDirError,
            lastError = lastError,
            toolCount = protocol.toolDefs().size,
            startedAt = startedAt
        )
    }

    /**
     * 当前 token，仅用于设置页显式显示/复制。
     *
     * 运行中返回内存中的 token；未运行时读取 `mcp-token` 文件。未启用且文件不存在时返回 null
     * （不会在 disabled 状态下隐式生成 token）。
     */
    @Synchronized
    fun token(): String? = activeToken ?: tokenStore.readOrNull()

    @Synchronized
    fun tokenMasked(): String = token()?.let(McpTokenStore::mask) ?: ""

    /**
     * 重新生成 token。
     *
     * 运行中立即生效：HTTP 线程每次都读取当前 token，旧 token 下一个请求即 401。
     * 未启用时也允许生成（供设置页提前准备），但仍要求数据目录校验通过，避免把秘密写到
     * 共享/云同步目录；校验失败返回 failure。写盘失败返回 failure。
     */
    @Synchronized
    fun resetToken(): Result<Unit> {
        val validation = McpDataDirGuard.validate(dataDir)
        if (!validation.ok) {
            dataDirError = validation.reason
            return Result.failure(IllegalStateException(validation.reason))
        }
        return try {
            val token = tokenStore.reset()
            if (httpServer != null) activeToken = token
            dataDirError = null
            Result.success(Unit)
        } catch (e: Exception) {
            lastError = "无法重置 MCP token（${e.javaClass.simpleName}）"
            Result.failure(e)
        }
    }

    fun recentAudit(limit: Int = 20): List<McpAuditEntry> = auditLog.recent(limit)

    fun clearAudit(): Result<Unit> =
        if (auditLog.clear()) Result.success(Unit)
        else Result.failure(java.io.IOException("无法清空 MCP 审计日志"))

    // ------------------------------------------------------------------
    // 进程内工具调用（内置 AI 页）
    // ------------------------------------------------------------------

    /**
     * 进程内可见的工具定义，按 [mode] 过滤并按 name 排序。
     *
     * 不依赖 [McpSettings]、也不要求 HTTP 服务已启动；非法模式按只读安全处理。
     */
    fun inProcessTools(mode: String): List<McpToolDef> = pipeline.toolDefs(mode)

    /**
     * 进程内调用一个工具，与外部 MCP 共用同一套权限过滤、限流、审计与执行映射。
     *
     * 顺序：未知工具 → 权限 → 参数 schema → 限流（共用同一限流器/桶）→ 审计 intent
     * （写/破坏/动作类 fail-closed）→ 执行 → 审计 result（写/破坏/动作类失败返回不可重试错误）。
     * 不抛异常：所有失败都映射为 [InProcessToolResult]。
     */
    fun invokeInProcess(
        name: String,
        arguments: Map<String, Any?>,
        permissionMode: String,
        clientName: String = "AI 助手",
        clientVersion: String? = null,
        requestId: String? = null
    ): InProcessToolResult {
        val tool = pipeline.tool(name)
            ?: return InProcessToolResult(
                ok = false,
                errorCode = "UNKNOWN_TOOL",
                errorMessage = "未知工具：$name"
            )
        if (!pipeline.isAllowed(permissionMode, tool)) {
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

        val ctx = ToolContext(
            requestId = requestId,
            protocolVersion = IN_PROCESS_PROTOCOL_VERSION,
            nowMillis = nowProvider(),
            zone = zoneProvider(),
            clientName = clientName,
            clientVersion = clientVersion,
            origin = ToolOrigin.AI
        )
        val kind = toolKind(tool)
        val argsSummary = pipeline.argsSummary(arguments)

        val decision = pipeline.checkRateLimit(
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

        val intentAudited = pipeline.audit(
            requestId = requestId,
            client = clientName,
            tool = name,
            mode = permissionMode,
            phase = "intent",
            status = null,
            errorCode = null,
            argsSummary = argsSummary
        )
        if (!intentAudited && kind != McpToolKind.READ) {
            return InProcessToolResult(
                ok = false,
                errorCode = "AUDIT_FAILED",
                errorMessage = "审计不可用，未执行该工具",
                retryable = true,
                auditFailed = true
            )
        }

        val started = nowProvider()
        val outcome = pipeline.execute(tool, arguments, ctx)
        val auditOutcome = pipeline.auditOutcome(outcome, name)
        val resultAudited = pipeline.audit(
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
        if (!resultAudited && kind != McpToolKind.READ) {
            return InProcessToolResult(
                ok = false,
                errorCode = "AUDIT_FAILED",
                errorMessage = "工具可能已执行，但审计结果无法记录",
                retryable = false,
                auditFailed = true
            )
        }

        return when (outcome) {
            is ToolCallOutcome.Success -> InProcessToolResult(ok = true, data = outcome.data)
            is ToolCallOutcome.ToolError -> InProcessToolResult(
                ok = false,
                errorCode = outcome.code,
                errorMessage = safeMessage(outcome.message ?: outcome.code),
                retryable = outcome.retryable
            )

            is ToolCallOutcome.InvalidArguments -> InProcessToolResult(
                ok = false,
                errorCode = "INVALID_ARGUMENTS",
                errorMessage = safeMessage(outcome.message)
            )

            is ToolCallOutcome.InternalError -> InProcessToolResult(
                ok = false,
                errorCode = "INTERNAL_ERROR",
                errorMessage = "工具执行失败",
                retryable = false
            )
        }
    }

    @Synchronized
    fun endpointUrl(): String? = httpServer?.port?.let(::endpointUrlFor)

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun endpointUrlFor(port: Int): String = "http://$LOOPBACK:$port/mcp"

    private fun buildProtocol(current: McpSettings): McpProtocol =
        McpProtocol(
            pipeline.filterTools(current.mode),
            ServerInfo("quipo", appVersion),
            invoker = ToolInvoker { tool, arguments, ctx -> pipeline.execute(tool, arguments, ctx) }
        )

    /** 安全错误消息：去掉控制字符并截断，绝不回显堆栈。 */
    private fun safeMessage(message: String?): String? {
        if (message == null) return null
        return buildString {
            for (ch in message) {
                if (length >= MAX_ERROR_MESSAGE) break
                append(if (ch == '\r' || ch == '\n' || ch.isISOControl()) ' ' else ch)
            }
        }
    }

    /** 追加安全诊断日志（不写 token/正文/绝对路径）；任何失败都忽略。 */
    private fun logSafe(message: String) {
        try {
            val dir = File(dataDir, LOG_DIR)
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return
            val clean = buildString {
                for (ch in message) {
                    if (length >= MAX_LOG_MESSAGE) break
                    append(if (ch == '\r' || ch == '\n' || ch == '\u2028' || ch == '\u2029' || ch.isISOControl()) ' ' else ch)
                }
            }
            val line = "[${Instant.ofEpochMilli(nowProvider())}] $clean\n"
            File(dir, LOG_FILE).appendText(line, Charsets.UTF_8)
        } catch (_: Exception) {
            // 日志失败不影响服务。
        }
    }
}

/**
 * 工具类别（决定限流桶）：破坏性优先；`sync_trigger` 或 openWorld 的非只读工具是 ACTION；
 * 只读是 READ；其余是 WRITE。
 */
internal fun toolKind(tool: McpTool): McpToolKind = toolKind(tool.def)

internal fun toolKind(def: McpToolDef): McpToolKind {
    val annotations: ToolAnnotations = def.annotations
    return when {
        annotations.destructiveHint -> McpToolKind.DESTRUCTIVE
        def.name == "sync_trigger" || (annotations.openWorldHint && !annotations.readOnlyHint) -> McpToolKind.ACTION
        annotations.readOnlyHint -> McpToolKind.READ
        else -> McpToolKind.WRITE
    }
}
