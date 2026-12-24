package app.quipo.mcp.host

import app.quipo.mcp.protocol.McpProtocol
import app.quipo.mcp.protocol.ProtocolResponse
import app.quipo.mcp.protocol.TransportContext
import app.quipo.mcp.protocol.TransportKind
import app.quipo.sync.Json
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * `McpHost` 的环回 HTTP 传输（JDK `com.sun.net.httpserver.HttpServer`）。
 *
 * 安全顺序（设计稿 §4.5、§7.2）：
 * `Host -> Origin -> 路由/方法 -> body 大小 -> Content-Type -> Authorization -> 限流/审计 -> 协议`。
 * 只绑定 `127.0.0.1`；不发任何 CORS 头；401/403/404/405/413/415 使用空体，429 使用 JSON-RPC 错误体。
 */
internal class McpHttpServer(
    private val requestedPort: Int,
    private val tokenProvider: () -> String?,
    private val protocolProvider: () -> McpProtocol,
    private val modeProvider: () -> String,
    private val instanceNonce: String,
    private val nowProvider: () -> Long,
    private val zoneProvider: () -> ZoneId,
    private val pipeline: ToolExecutionPipeline,
    private val logger: (String) -> Unit
) : Closeable {

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val MAX_BODY_BYTES = 1024 * 1024
        const val WORKER_THREADS = 4
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        const val PATH_MCP = "/mcp"
        const val PATH_IDENTITY = "/mcp/identity"
        const val RATE_LIMITED_CODE = -32000
        const val INTERNAL_ERROR_CODE = -32603
        val UTF_8 = StandardCharsets.UTF_8

        val HEADER_NAME = Regex("[A-Za-z0-9-]{1,64}")
        val FORBIDDEN_RESPONSE_HEADERS = setOf(
            "content-length", "transfer-encoding", "connection", "host",
            "content-type", "cache-control", "date", "server", "upgrade", "keep-alive"
        )
    }

    private var server: HttpServer? = null
    private var executor: ExecutorService? = null
    private val slots = Semaphore(WORKER_THREADS)
    private val threadIndex = AtomicInteger()

    /** 实际监听端口；[bind] 之前为 -1。 */
    var port: Int = -1
        private set

    /** 绑定回环端口（配置端口被占用时回退到系统分配的临时端口）。 */
    fun bind() {
        check(server == null) { "already bound" }
        val http = try {
            if (requestedPort != 0) {
                HttpServer.create(InetSocketAddress(LOOPBACK, requestedPort), 0)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } ?: HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0)

        val exec = Executors.newFixedThreadPool(WORKER_THREADS) { runnable ->
            Thread(runnable, "mcp-http-${threadIndex.incrementAndGet()}").apply { isDaemon = true }
        }
        http.executor = exec
        http.createContext(PATH_IDENTITY) { exchange -> guarded(exchange) { handleIdentity(exchange) } }
        http.createContext(PATH_MCP) { exchange -> guarded(exchange) { handleMcp(exchange) } }
        server = http
        executor = exec
        port = http.address.port
    }

    fun start() {
        server?.start() ?: throw IllegalStateException("not bound")
    }

    override fun close() {
        val http = server
        server = null
        runCatching { http?.stop(0) }
        val exec = executor
        executor = null
        exec?.shutdown()
        if (exec != null) {
            try {
                if (!exec.awaitTermination(2, TimeUnit.SECONDS)) exec.shutdownNow()
            } catch (_: InterruptedException) {
                exec.shutdownNow()
                Thread.currentThread().interrupt()
            }
        }
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    private fun guarded(exchange: HttpExchange, block: () -> Unit) {
        val acquired = slots.tryAcquire()
        try {
            if (!acquired) {
                respondEmpty(exchange, 429)
                return
            }
            block()
        } catch (e: Exception) {
            logger("http handler error: ${e.javaClass.simpleName}")
            runCatching {
                respondJson(exchange, 500, linkedMapOf("error" to "internal error"))
            }
        } finally {
            if (acquired) slots.release()
            runCatching { exchange.close() }
        }
    }

    // ------------------------------------------------------------------
    // Host / Origin
    // ------------------------------------------------------------------

    /** 精确校验原始头：缺失/多值/不匹配一律拒绝（不使用逗号拼接后的值）。 */
    private fun hostAndOriginAllowed(exchange: HttpExchange): Boolean {
        val hostValues = exchange.requestHeaders["Host"] ?: return false
        if (hostValues.size != 1) return false
        val host = hostValues[0].trim()
        if (!matchesPort(host, "127.0.0.1") && !matchesPort(host, "localhost")) return false

        val originValues = exchange.requestHeaders["Origin"] ?: return true
        if (originValues.size != 1) return false
        val origin = originValues[0].trim()
        return origin.equals("http://127.0.0.1:$port", ignoreCase = true) ||
            origin.equals("http://localhost:$port", ignoreCase = true)
    }

    private fun matchesPort(value: String, host: String): Boolean =
        value.equals("$host:$port", ignoreCase = true)

    // ------------------------------------------------------------------
    // GET /mcp/identity
    // ------------------------------------------------------------------

    private fun handleIdentity(exchange: HttpExchange) {
        if (!hostAndOriginAllowed(exchange)) {
            respondEmpty(exchange, 403)
            return
        }
        if (exchange.requestURI.path != PATH_IDENTITY) {
            respondEmpty(exchange, 404)
            return
        }
        if (exchange.requestMethod != "GET") {
            respondEmpty(exchange, 405, allow = "GET")
            return
        }
        val token = tokenProvider()
        if (token == null) {
            respondJson(exchange, 500, linkedMapOf("error" to "unavailable"))
            return
        }
        val nonce = parseNonce(exchange.requestURI.rawQuery)
        if (nonce == null) {
            respondJson(exchange, 400, linkedMapOf("error" to "invalid nonce"))
            return
        }
        val hmac = try {
            McpIdentity.challenge(nonce, instanceNonce, token)
        } catch (e: Exception) {
            logger("identity: challenge failed: ${e.javaClass.simpleName}")
            respondJson(exchange, 500, linkedMapOf("error" to "unavailable"))
            return
        }
        respondJson(
            exchange,
            200,
            linkedMapOf(
                "pid" to ProcessHandle.current().pid(),
                "instanceNonce" to instanceNonce,
                "hmac" to hmac
            )
        )
    }

    /** 只接受一个 `nonce` 参数（URL 解码后通过 [McpIdentity.validNonce]）；重复/缺失/非法返回 null。 */
    private fun parseNonce(rawQuery: String?): String? {
        if (rawQuery.isNullOrEmpty()) return null
        var nonce: String? = null
        var count = 0
        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val rawKey = if (eq >= 0) part.substring(0, eq) else part
            val rawValue = if (eq >= 0) part.substring(eq + 1) else ""
            val key = try {
                URLDecoder.decode(rawKey, UTF_8)
            } catch (_: Exception) {
                return null
            }
            if (key != "nonce") continue
            val value = try {
                URLDecoder.decode(rawValue, UTF_8)
            } catch (_: Exception) {
                return null
            }
            count++
            nonce = value
        }
        if (count != 1) return null
        return nonce?.takeIf(McpIdentity::validNonce)
    }

    // ------------------------------------------------------------------
    // POST /mcp
    // ------------------------------------------------------------------

    private fun handleMcp(exchange: HttpExchange) {
        if (!hostAndOriginAllowed(exchange)) {
            respondEmpty(exchange, 403)
            return
        }
        if (exchange.requestURI.path != PATH_MCP) {
            respondEmpty(exchange, 404)
            return
        }
        if (exchange.requestMethod != "POST") {
            respondEmpty(exchange, 405, allow = "POST")
            return
        }

        // 1) body 大小：先看声明的 Content-Length，再按实际上限读取。
        val declaredLength = exchange.requestHeaders["Content-Length"]
            ?.firstOrNull()?.trim()?.toLongOrNull()
        if (declaredLength != null && declaredLength > MAX_BODY_BYTES) {
            respondEmpty(exchange, 413)
            return
        }
        val bodyBytes = try {
            exchange.requestBody.readNBytes(MAX_BODY_BYTES + 1)
        } catch (_: Exception) {
            null
        }
        if (bodyBytes == null || bodyBytes.isEmpty()) {
            respondEmpty(exchange, 400)
            return
        }
        if (bodyBytes.size > MAX_BODY_BYTES) {
            respondEmpty(exchange, 413)
            return
        }

        // 2) Content-Type 必须是 application/json（忽略参数）。
        val contentType = exchange.requestHeaders["Content-Type"]?.firstOrNull()
        if (mediaType(contentType) != "application/json") {
            respondEmpty(exchange, 415)
            return
        }

        // 3) Bearer token（常量时间比较）；失败不进入协议/工具/审计。
        if (!authorized(exchange)) {
            respondEmpty(exchange, 401)
            return
        }

        val bodyText = String(bodyBytes, UTF_8)
        val request = try {
            Json.parse(bodyText) as? Map<*, *>
        } catch (_: Exception) {
            null
        }
        val method = request?.get("method") as? String
        @Suppress("UNCHECKED_CAST")
        val params = request?.get("params") as? Map<String, Any?>
        val idPresent = request != null && request.containsKey("id")
        val id = request?.get("id")
        val toolName = params?.get("name") as? String
        val args = params?.get("arguments") as? Map<*, *>
        val argsSummary = if (method == "tools/call") pipeline.argsSummary(args) else null
        val requestId = safeRequestId(id)
        val clientInfo = clientInfo(params)
        val kind = if (method == "tools/call") toolName?.let(pipeline::kindOf) else null

        // 4) 限流（仅 tools/call、仅已知工具）：每个工具名独立桶。
        if (method == "tools/call" && idPresent && toolName != null && kind != null) {
            val decision = pipeline.checkRateLimit(
                name = toolName,
                kind = kind,
                requestId = requestId,
                client = clientInfo?.first,
                mode = modeProvider(),
                argsSummary = argsSummary
            )
            if (!decision.allowed) {
                respondJson(exchange, 429, rateLimitedBody(id, decision.retryAfterMs))
                return
            }
        }

        // 5) 审计 intent（执行前）。读工具审计失败可继续；写/破坏性/动作类必须 fail closed。
        if (method == "tools/call" && idPresent) {
            val audited = pipeline.audit(
                requestId = requestId,
                client = clientInfo?.first,
                tool = toolName,
                mode = modeProvider(),
                phase = "intent",
                status = null,
                errorCode = null,
                argsSummary = argsSummary
            )
            if (!audited && kind != null && kind != McpToolKind.READ) {
                logger("audit: intent record failed; refusing to execute non-read tool")
                respondJson(exchange, 500, auditFailedBody(id, retryable = true))
                return
            }
        }

        // 6) 协议处理。
        val headersLowercase = exchange.requestHeaders.entries.associate {
            it.key.lowercase() to it.value.joinToString(",")
        }
        val context = TransportContext(
            kind = TransportKind.HTTP,
            headers = headersLowercase,
            nowMillis = nowProvider(),
            zone = zoneProvider(),
            clientName = clientInfo?.first,
            clientVersion = clientInfo?.second
        )
        val started = nowProvider()
        val response = try {
            protocolProvider().handle(bodyText, context)
        } catch (e: Exception) {
            logger("protocol error: ${e.javaClass.simpleName}")
            respondJson(exchange, 500, linkedMapOf("error" to "internal error"))
            return
        }

        // 7) 审计 result（执行后）。写/破坏性/动作类结果无法落盘时返回明确错误（操作可能已发生）。
        if (method == "tools/call" && idPresent) {
            val outcome = pipeline.auditOutcome(response.json, toolName)
            val audited = pipeline.audit(
                requestId = requestId,
                client = clientInfo?.first,
                tool = toolName,
                mode = modeProvider(),
                phase = "result",
                status = outcome.status,
                errorCode = outcome.errorCode,
                argsSummary = argsSummary,
                confirmed = outcome.confirmed,
                durationMs = (nowProvider() - started).coerceAtLeast(0L)
            )
            if (!audited && kind != null && kind != McpToolKind.READ) {
                logger("audit: result record failed after non-read tool execution")
                respondJson(exchange, 500, auditFailedBody(id, retryable = false))
                return
            }
        }

        writeProtocolResponse(exchange, response)
    }

    private fun authorized(exchange: HttpExchange): Boolean {
        val values = exchange.requestHeaders["Authorization"] ?: return false
        if (values.size != 1) return false
        val raw = values[0]
        val space = raw.indexOf(' ')
        if (space <= 0) return false
        val scheme = raw.substring(0, space)
        val provided = raw.substring(space + 1)
        if (!scheme.equals("Bearer", ignoreCase = true)) return false
        if (provided.isEmpty()) return false
        if (provided.any { it == ' ' || it == '\t' }) return false
        val expected = tokenProvider() ?: return false
        return McpTokenStore.constantTimeEquals(expected, provided)
    }

    private fun mediaType(contentType: String?): String? =
        contentType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    // ------------------------------------------------------------------
    // 响应
    // ------------------------------------------------------------------

    private fun writeProtocolResponse(exchange: HttpExchange, response: ProtocolResponse) {
        val json = response.json
        if (json == null) {
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.sendResponseHeaders(202, -1)
            return
        }
        val bytes = json.toByteArray(UTF_8)
        exchange.responseHeaders.set("Content-Type", JSON_CONTENT_TYPE)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        for ((name, value) in response.headers) {
            if (!safeResponseHeader(name)) continue
            exchange.responseHeaders.set(name, sanitizeHeaderValue(value))
        }
        exchange.sendResponseHeaders(response.httpStatus, bytes.size.toLong())
        exchange.responseBody.write(bytes)
        exchange.responseBody.flush()
    }

    private fun respondEmpty(exchange: HttpExchange, status: Int, allow: String? = null) {
        if (allow != null) exchange.responseHeaders.set("Allow", allow)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(status, -1)
    }

    private fun respondJson(exchange: HttpExchange, status: Int, body: Map<String, Any?>) {
        val bytes = Json.write(body).toByteArray(UTF_8)
        exchange.responseHeaders.set("Content-Type", JSON_CONTENT_TYPE)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
        exchange.responseBody.flush()
    }

    private fun safeResponseHeader(name: String): Boolean {
        val lower = name.lowercase()
        if (lower in FORBIDDEN_RESPONSE_HEADERS) return false
        return HEADER_NAME.matches(name)
    }

    private fun sanitizeHeaderValue(value: String): String = buildString {
        for (ch in value) {
            if (length >= 512) break
            if (ch == '\r' || ch == '\n' || ch.isISOControl()) continue
            append(ch)
        }
    }

    // ------------------------------------------------------------------
    // 限流错误体 / 审计辅助
    // ------------------------------------------------------------------

    private fun rateLimitedBody(id: Any?, retryAfterMs: Long): Map<String, Any?> = linkedMapOf(
        "jsonrpc" to "2.0",
        "id" to safeIdValue(id),
        "error" to linkedMapOf<String, Any?>(
            "code" to RATE_LIMITED_CODE,
            "message" to "RATE_LIMITED",
            "data" to linkedMapOf<String, Any?>(
                "code" to "RATE_LIMITED",
                "retryable" to true,
                "retryAfterMs" to retryAfterMs
            )
        )
    )

    private fun safeIdValue(id: Any?): Any? = if (id is String || id is Number || id == null) id else null

    private fun safeRequestId(id: Any?): String? = when (id) {
        null -> "null"
        is String -> id
        is Number -> id.toString()
        else -> null
    }

    private fun clientInfo(params: Map<String, Any?>?): Pair<String?, String?>? {
        if (params == null) return null
        val meta = params["_meta"] as? Map<*, *>
        val info = (meta?.get(McpProtocol.META_CLIENT_INFO) ?: params["clientInfo"]) as? Map<*, *>
            ?: return null
        return (info["name"] as? String) to (info["version"] as? String)
    }

    /** 审计落盘失败时的安全错误体：不泄漏路径/堆栈；[retryable] 区分"未执行"与"可能已执行"。 */
    private fun auditFailedBody(id: Any?, retryable: Boolean): Map<String, Any?> = linkedMapOf(
        "jsonrpc" to "2.0",
        "id" to safeIdValue(id),
        "error" to linkedMapOf<String, Any?>(
            "code" to INTERNAL_ERROR_CODE,
            "message" to "AUDIT_FAILED",
            "data" to linkedMapOf<String, Any?>(
                "code" to "AUDIT_FAILED",
                "retryable" to retryable
            )
        )
    )
}
