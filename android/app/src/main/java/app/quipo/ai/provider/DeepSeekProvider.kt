package app.quipo.ai.provider

import app.quipo.ai.model.AiContentPart
import app.quipo.ai.model.AiMessage
import app.quipo.ai.model.AiProviderPreset
import app.quipo.ai.model.AiRole
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.model.ConnectionTestResult
import app.quipo.sync.Json
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.Base64
import java.util.IdentityHashMap
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * DeepSeek Flash 的 OpenAI 兼容 Chat Completions 适配器。
 *
 * 设计约束（与 PC 端 `ai` 模块一致）：
 * - Base URL 与模型固定，UI 不可改；[baseUrl] 仅用于测试时指向本地假服务端；
 * - 流式 SSE，`thinking` + `reasoning_effort` 显式发送，不传 `temperature`/`top_p`/
 *   `parallel_tool_calls`；
 * - assistant 历史回放 `reasoning_content` 与 `tool_calls`，图片只放 user 消息；
 * - 错误统一映射为 [ProviderException]，中文提示且不泄露 Key/请求体。
 *
 * HTTP 由 [AiHttpTransport] 抽象：生产用 [UrlConnectionAiHttpTransport]，
 * 单测注入假传输即可完全离线。
 */
class DeepSeekProvider(
    private val baseUrl: String = "https://api.deepseek.com",
    private val transport: AiHttpTransport = UrlConnectionAiHttpTransport(),
    private val requestTimeoutMs: Long = 300_000L
) : AiProvider {

    companion object {
        const val MODEL_ID = "deepseek-flash"
        const val DEFAULT_THINKING_MAX_TOKENS = 32_768
        const val DEFAULT_CHAT_MAX_TOKENS = 8_192
        private const val MAX_ERROR_BODY = 64 * 1024
    }

    override val preset: AiProviderPreset = AiProviderPreset()

    private val normalizedBaseUrl: String get() = baseUrl.trimEnd('/')

    // ------------------------------------------------------------------
    // 测试连接 / 模型列表
    // ------------------------------------------------------------------

    override fun listModels(apiKey: String): List<String> {
        val response = send(
            path = "/models",
            method = "GET",
            apiKey = apiKey,
            body = null
        )
        val map = parseObject(response)
            ?: throw ProviderException(
                statusCode = 200,
                errorCode = "invalid_response",
                retryable = false,
                userMessage = "DeepSeek 返回了无法识别的模型列表，请稍后重试"
            )
        return (map["data"] as? List<*>)
            .orEmpty()
            .mapNotNull { row -> (row as? Map<*, *>)?.get("id")?.toString()?.takeIf { it.isNotBlank() } }
    }

    override fun testConnection(apiKey: String): ConnectionTestResult {
        val models = try {
            listModels(apiKey)
        } catch (e: ProviderException) {
            return ConnectionTestResult(ok = false, message = e.userMessage, modelAvailable = false)
        }
        val modelAvailable = preset.modelId in models
        if (!modelAvailable) {
            return ConnectionTestResult(
                ok = false,
                message = "当前账户不可用 ${preset.modelDisplayName}（${preset.modelId}），请确认模型权限或稍后重试",
                modelAvailable = false
            )
        }
        val balance = try {
            readBalance(apiKey)
        } catch (e: ProviderException) {
            return ConnectionTestResult(ok = false, message = e.userMessage, modelAvailable = true)
        }
        if (!balance.available) {
            return ConnectionTestResult(
                ok = false,
                message = "账户余额不足，充值后才能对话",
                balanceText = balance.text,
                modelAvailable = true
            )
        }
        return ConnectionTestResult(
            ok = true,
            message = "连接成功，${preset.modelDisplayName} 可用",
            balanceText = balance.text,
            modelAvailable = true
        )
    }

    private data class Balance(val available: Boolean, val text: String?)

    private fun readBalance(apiKey: String): Balance {
        val response = send(
            path = "/user/balance",
            method = "GET",
            apiKey = apiKey,
            body = null
        )
        val map = parseObject(response) ?: return Balance(true, null)
        val available = map["is_available"] as? Boolean ?: true
        val infos = (map["balance_infos"] as? List<*>).orEmpty()
            .mapNotNull { it as? Map<*, *> }
        val text = infos.joinToString("；") { info ->
            val currency = info["currency"]?.toString().orEmpty()
            val total = info["total_balance"]?.toString().orEmpty()
            listOf(currency, total).filter { it.isNotBlank() }.joinToString(" ")
        }.takeIf { it.isNotBlank() }?.let { "余额：$it" }
            ?: if (available) "余额可用" else "余额不足"
        return Balance(available, text)
    }

    // ------------------------------------------------------------------
    // 流式对话
    // ------------------------------------------------------------------

    override fun stream(
        request: ChatRequest,
        apiKey: String,
        cancel: CancelFlag,
        onDelta: (ChatDelta) -> Unit
    ): ChatResult {
        if (cancel.isCancelled) throw cancelledProviderException()
        val body = Json.write(buildRequestBody(request))
        val httpResponse = try {
            transport.execute(
                AiHttpRequest(
                    method = "POST",
                    url = "$normalizedBaseUrl/chat/completions",
                    headers = mapOf(
                        "Authorization" to "Bearer $apiKey",
                        "Content-Type" to "application/json",
                        "Accept" to "text/event-stream"
                    ),
                    body = body,
                    timeoutMs = requestTimeoutMs
                ),
                cancel
            )
        } catch (e: ProviderException) {
            throw e
        } catch (e: Exception) {
            // 取消优先：断连/关流导致的异常在取消后一律视为「已停止生成」。
            if (cancel.isCancelled) throw cancelledProviderException()
            throw networkError(e)
        }

        return httpResponse.use { response ->
            if (response.statusCode !in 200..299) {
                val errorBody = runCatching { response.readBodyText(MAX_ERROR_BODY) }.getOrDefault("")
                throw mapHttpError(response.statusCode, errorBody, apiKey)
            }
            try {
                AiSseParser(cancel, onDelta).parse { response.readLine() }
            } catch (e: ProviderException) {
                throw e
            } catch (e: IOException) {
                if (cancel.isCancelled) throw cancelledProviderException()
                throw networkError(e)
            }
        }
    }

    // ------------------------------------------------------------------
    // 请求构造
    // ------------------------------------------------------------------

    internal fun buildRequestBody(request: ChatRequest): Map<String, Any?> {
        val thinking = request.thinkingEnabled
        val body = linkedMapOf<String, Any?>(
            "model" to request.model,
            "messages" to request.messages.map(::wireMessage),
            "thinking" to mapOf("type" to if (thinking) "enabled" else "disabled"),
            "stream" to true,
            "stream_options" to mapOf("include_usage" to true),
            "max_tokens" to (
                request.maxTokens
                    ?: if (thinking) DEFAULT_THINKING_MAX_TOKENS else DEFAULT_CHAT_MAX_TOKENS
                )
        )
        if (thinking) body["reasoning_effort"] = request.reasoningEffort
        if (request.tools.isNotEmpty()) {
            body["tools"] = request.tools.map { spec ->
                mapOf(
                    "type" to "function",
                    "function" to linkedMapOf(
                        "name" to spec.name,
                        "description" to spec.description,
                        "parameters" to spec.inputSchema
                    )
                )
            }
            body["tool_choice"] = "auto"
        }
        return body
    }

    private fun wireMessage(message: AiMessage): Map<String, Any?> {
        val text = message.content.filterIsInstance<AiContentPart.Text>()
            .joinToString("") { it.text }
        val images = message.content.filterIsInstance<AiContentPart.Image>()
        return when (message.role) {
            AiRole.SYSTEM -> linkedMapOf("role" to "system", "content" to text)
            AiRole.USER -> linkedMapOf("role" to "user", "content" to userContent(text, images))
            AiRole.TOOL -> linkedMapOf(
                "role" to "tool",
                "tool_call_id" to (message.toolCallId ?: ""),
                "content" to text
            )

            AiRole.ASSISTANT -> linkedMapOf<String, Any?>("role" to "assistant", "content" to text).apply {
                message.reasoningContent?.takeIf { it.isNotBlank() }?.let { put("reasoning_content", it) }
                if (message.toolCalls.isNotEmpty()) {
                    put(
                        "tool_calls",
                        message.toolCalls.map { call ->
                            linkedMapOf(
                                "id" to call.id,
                                "type" to "function",
                                "function" to linkedMapOf(
                                    "name" to call.name,
                                    "arguments" to call.argumentsJson
                                )
                            )
                        }
                    )
                }
            }
        }
    }

    private fun userContent(text: String, images: List<AiContentPart.Image>): Any {
        if (images.isEmpty()) return text
        val blocks = mutableListOf<Map<String, Any?>>()
        if (text.isNotEmpty()) blocks += mapOf("type" to "text", "text" to text)
        images.forEach { image ->
            blocks += mapOf(
                "type" to "image_url",
                "image_url" to mapOf(
                    "url" to "data:${image.mediaType};base64,${
                        Base64.getEncoder().encodeToString(image.bytes)
                    }",
                    "detail" to image.detail
                )
            )
        }
        return blocks
    }

    // ------------------------------------------------------------------
    // HTTP 辅助与错误映射
    // ------------------------------------------------------------------

    private fun send(path: String, method: String, apiKey: String, body: String?): String {
        val cancel = CancelFlag()
        val headers = linkedMapOf(
            "Authorization" to "Bearer $apiKey",
            "Accept" to "application/json"
        )
        if (body != null) headers["Content-Type"] = "application/json"
        val response = try {
            transport.execute(
                AiHttpRequest(
                    method = method,
                    url = "$normalizedBaseUrl$path",
                    headers = headers,
                    body = body,
                    timeoutMs = requestTimeoutMs
                ),
                cancel
            )
        } catch (e: ProviderException) {
            throw e
        } catch (e: Exception) {
            throw networkError(e)
        }
        return response.use { resp ->
            if (resp.statusCode !in 200..299) {
                val errorBody = runCatching { resp.readBodyText(MAX_ERROR_BODY) }.getOrDefault("")
                throw mapHttpError(resp.statusCode, errorBody, apiKey)
            }
            resp.readBodyText(MAX_ERROR_BODY)
        }
    }

    private fun parseObject(body: String): Map<String, Any?>? =
        runCatching { Json.parse(body) as? Map<String, Any?> }.getOrNull()

    private fun mapHttpError(status: Int, body: String, apiKey: String): ProviderException {
        val parsed = parseObject(body)
        val error = parsed?.get("error") as? Map<*, *>
        val code = (error?.get("code") ?: error?.get("type"))?.toString()?.takeIf { it.isNotBlank() }
        val rawMessage = error?.get("message")?.toString()
        val safeMessage = sanitize(rawMessage, apiKey)
        val lower = safeMessage.lowercase()

        val userMessage = when (status) {
            400 -> when {
                listOf("context", "length", "token").any { it in lower } ->
                    "对话上下文过长，请新建对话或减少内容后重试"
                listOf("image", "vision", "media").any { it in lower } ->
                    "图片无法处理，请更换图片或减少图片数量后重试"
                else -> "请求参数有误，请检查对话内容或图片后重试"
            }

            401 -> "API Key 无效或已失效，请检查 Key 后重试"
            402 -> "DeepSeek 账户余额不足，请充值后重试"
            408 -> "请求超时，请稍后重试"
            413 -> "图片或请求内容过大，请压缩图片或减少附件"
            422 -> "请求内容无法处理，请检查图片格式或减少图片后重试"
            429 -> "请求过于频繁，请稍后重试"
            500, 503, 504 -> "DeepSeek 服务暂时不可用，请稍后重试"
            else -> "DeepSeek 请求失败（HTTP $status），请稍后重试"
        }
        val retryable = status == 408 || status == 429 || status in 500..599
        val detail = buildString {
            append("HTTP ").append(status)
            if (!code.isNullOrBlank()) append(" ").append(code)
            if (safeMessage.isNotBlank()) append(": ").append(safeMessage)
        }.take(220)
        return ProviderException(
            statusCode = status,
            errorCode = code ?: "http_$status",
            retryable = retryable,
            userMessage = userMessage,
            detail = detail
        )
    }

    /** 只保留可安全展示的短提示；移除 Key、控制字符与可能的请求体片段。 */
    private fun sanitize(raw: String?, apiKey: String): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(apiKey, "[已隐藏]")
            .replace(Regex("(?i)bearer\\s+\\S+"), "Bearer [已隐藏]")
            .replace(Regex("[\\r\\n\\u0000-\\u001f]+"), " ")
            .trim()
            .take(160)
    }

    private fun networkError(cause: Throwable): ProviderException {
        val failure = classifyTransportFailure(cause)
        return ProviderException(
            errorCode = failure.code,
            retryable = true,
            userMessage = failure.userMessage,
            cause = cause
        )
    }
}

/**
 * 传输层失败类别。声明顺序即同级匹配优先级；用户可见文案与 RW01 规格逐字一致。
 *
 * [strong] 的类别比 [TLS_HANDSHAKE]/[IO]/[UNKNOWN] 更具体：外层包装（如
 * `SSLHandshakeException`）不得盖住因果链里已确认的 DNS、超时、证书、拒绝连接、
 * 网络不可达或连接中断。
 */
private enum class TransportFailure(
    val code: String,
    val userMessage: String,
    val strong: Boolean
) {
    DNS(
        "dns",
        "DNS 解析失败：无法解析 DeepSeek 域名，请检查网络或 DNS 设置后重试",
        true
    ),
    TIMEOUT(
        "timeout",
        "与 DeepSeek 通信超时，请检查网络连通性或稍后重试",
        true
    ),
    TLS_CERTIFICATE(
        "tls_certificate",
        "DeepSeek HTTPS 证书校验失败，请检查系统时间、代理或证书设置后重试",
        true
    ),
    TLS_HANDSHAKE(
        "tls_handshake",
        "与 DeepSeek 的 TLS 握手失败，请检查代理或系统 TLS 设置后重试",
        false
    ),
    CONNECTION_REFUSED(
        "connection_refused",
        "连接被拒绝：DeepSeek 服务器未接受连接，请检查代理、防火墙或稍后重试",
        true
    ),
    NETWORK_UNREACHABLE(
        "network_unreachable",
        "网络不可达：当前无法路由到 DeepSeek 服务器，请检查网络或代理设置后重试",
        true
    ),
    CONNECTION_INTERRUPTED(
        "connection_interrupted",
        "与 DeepSeek 的连接被中断，请检查网络或代理后重试",
        true
    ),
    IO(
        "io",
        "与 DeepSeek 通信时发生 I/O 错误，请稍后重试",
        false
    ),
    UNKNOWN(
        "unknown",
        "连接 DeepSeek 时发生未预期的错误，请稍后重试",
        false
    );

    companion object {
        fun of(t: Throwable): TransportFailure = when {
            t is UnknownHostException -> DNS
            t is SocketTimeoutException || isHttpTimeout(t) -> TIMEOUT
            isCertificateFailure(t) -> TLS_CERTIFICATE
            t is SSLException -> TLS_HANDSHAKE
            t is ConnectException -> CONNECTION_REFUSED
            t is NoRouteToHostException -> NETWORK_UNREACHABLE
            t is SocketException ->
                if (isUnreachableSocket(t)) NETWORK_UNREACHABLE else CONNECTION_INTERRUPTED
            t is IOException -> if (isInterruptedIo(t)) CONNECTION_INTERRUPTED else IO
            else -> UNKNOWN
        }
    }
}

/** 因果链最多看这么多层，防止异常链过长或成环。 */
private const val MAX_CAUSE_DEPTH = 16

/**
 * 沿 `cause` 链分类（防环、限深），先收集所有匹配再按优先级取最具体的一个。
 *
 * 只看异常类型/类名与可确认的错误信息，不拼接异常原文到用户文案。
 */
private fun classifyTransportFailure(cause: Throwable): TransportFailure {
    var bestStrong: TransportFailure? = null
    var bestWeak: TransportFailure? = null
    val seen = IdentityHashMap<Throwable, Boolean>()
    var current: Throwable? = cause
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        if (seen.put(current, true) != null) break
        val failure = TransportFailure.of(current)
        if (failure.strong) {
            if (bestStrong == null || failure.ordinal < bestStrong.ordinal) bestStrong = failure
        } else if (bestWeak == null || failure.ordinal < bestWeak.ordinal) {
            bestWeak = failure
        }
        current = current.cause
        depth++
    }
    return bestStrong ?: bestWeak ?: TransportFailure.UNKNOWN
}

/** `java.net.http` 的超时类型在 Android 上不一定存在，按类名识别即可。 */
private fun isHttpTimeout(t: Throwable): Boolean {
    val name = t.javaClass.name
    return name == "java.net.http.HttpTimeoutException" ||
        name == "java.net.http.HttpConnectTimeoutException"
}

/**
 * 证书路径/校验异常。除标准类型外，JVM 的 `sun.*` 实现只能用类名安全识别；
 * 只认明确的证书类名，不靠异常消息猜测。
 */
private fun isCertificateFailure(t: Throwable): Boolean {
    if (t is SSLPeerUnverifiedException ||
        t is CertificateException ||
        t is CertPathValidatorException ||
        t is CertPathBuilderException
    ) {
        return true
    }
    val name = t.javaClass.name
    return name.contains("CertPath") ||
        name.endsWith("CertificateException") ||
        name == "sun.security.validator.ValidatorException"
}

/** 无路由/网络不可达的 SocketException（不同平台的消息不同，仅按可确认关键词识别）。 */
private fun isUnreachableSocket(t: SocketException): Boolean {
    if (t is NoRouteToHostException) return true
    val message = t.message?.lowercase().orEmpty()
    return listOf("unreachable", "no route to host", "enetunreach", "ehostunreach")
        .any { it in message }
}

/** 可确认的连接重置/对端关闭/管道中断。 */
private fun isInterruptedIo(t: IOException): Boolean {
    if (t is EOFException || t is InterruptedIOException) return true
    val message = t.message?.lowercase().orEmpty()
    return listOf(
        "connection reset",
        "reset by peer",
        "broken pipe",
        "connection aborted",
        "unexpected end of stream",
        "connection closed",
        "closed by peer",
        "socket closed",
        "stream closed",
        "eof",
        "premature"
    ).any { it in message }
}
