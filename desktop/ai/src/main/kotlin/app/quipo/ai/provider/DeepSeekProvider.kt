package app.quipo.ai.provider

import app.quipo.ai.model.AiContentPart
import app.quipo.ai.model.AiMessage
import app.quipo.ai.model.AiProviderPreset
import app.quipo.ai.model.AiRole
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.model.ConnectionTestResult
import app.quipo.sync.Json
import java.io.BufferedReader
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.time.Duration
import java.util.Base64
import java.util.IdentityHashMap
import java.util.TreeMap
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * DeepSeek Flash 的 OpenAI 兼容 Chat Completions 适配器。
 *
 * 设计约束（`docs/ai-assistant-design.md` §五）：
 * - Base URL 与模型固定，UI 不可改；[baseUrl] 仅用于测试时指向本地假服务端；
 * - 流式 SSE，`thinking` + `reasoning_effort` 显式发送，不传 `temperature`/`top_p`/
 *   `parallel_tool_calls`；
 * - assistant 历史回放 `reasoning_content` 与 `tool_calls`，图片只放 user 消息；
 * - 错误统一映射为 [ProviderException]，中文提示且不泄露 Key/请求体。
 */
class DeepSeekProvider(
    private val baseUrl: String = "https://api.deepseek.com",
    httpClient: HttpClient? = null,
    private val requestTimeout: Duration = Duration.ofMinutes(5)
) : AiProvider {

    companion object {
        const val MODEL_ID = "deepseek-flash"
        const val DEFAULT_THINKING_MAX_TOKENS = 32_768
        const val DEFAULT_CHAT_MAX_TOKENS = 8_192
        private const val MAX_ERROR_BODY = 64 * 1024
        private const val MAX_CAUSE_DEPTH = 16
        private val CERTIFICATE_CLASS_MARKERS =
            listOf("certpath", "certificateexception", "validatorexception")
        private val UNREACHABLE_MARKERS = listOf("unreachable", "no route to host", "network is down")
        private val INTERRUPTED_MARKERS = listOf(
            "connection reset",
            "connection abort",
            "connection closed",
            "closed by peer",
            "unexpected end of stream",
            "broken pipe",
            "eof"
        )
    }

    override val preset: AiProviderPreset = AiProviderPreset()

    private val normalizedBaseUrl: String get() = baseUrl.trimEnd('/')

    private val client: HttpClient = httpClient ?: HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    // ------------------------------------------------------------------
    // 测试连接 / 模型列表
    // ------------------------------------------------------------------

    override fun listModels(apiKey: String): List<String> {
        val response = send(
            path = "/models",
            method = "GET",
            apiKey = apiKey,
            body = null,
            cancel = CancelFlag()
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
            body = null,
            cancel = CancelFlag()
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
        if (cancel.isCancelled) throw cancelled()
        val body = Json.write(buildRequestBody(request))
        val httpRequest = HttpRequest.newBuilder()
            .uri(java.net.URI("$normalizedBaseUrl/chat/completions"))
            .timeout(requestTimeout)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build()

        val future = client.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofInputStream())
        cancel.onCancel { future.cancel(true) }
        val response = await(future, cancel)
        if (response.statusCode() !in 200..299) {
            val errorBody = readLimited(response.body())
            throw mapHttpError(response.statusCode(), errorBody, apiKey)
        }
        val input = response.body()
        cancel.onCancel { runCatching { input.close() } }
        return try {
            parseSse(input, cancel, onDelta)
        } catch (e: ProviderException) {
            throw e
        } catch (e: IOException) {
            if (cancel.isCancelled) throw cancelled()
            throw networkError(e)
        } finally {
            runCatching { input.close() }
        }
    }

    private fun await(
        future: CompletableFuture<HttpResponse<InputStream>>,
        cancel: CancelFlag
    ): HttpResponse<InputStream> = try {
        future.get(requestTimeout.toMillis() + 5_000, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw cancelled()
    } catch (e: CancellationException) {
        throw cancelled()
    } catch (e: java.util.concurrent.TimeoutException) {
        future.cancel(true)
        throw ProviderException(
            errorCode = "timeout",
            retryable = true,
            userMessage = NetworkFailure.TIMEOUT.message
        )
    } catch (e: ExecutionException) {
        val cause = e.cause
        if (cancel.isCancelled || cause is CancellationException) throw cancelled()
        throw networkError(cause ?: e)
    }

    private fun parseSse(
        input: InputStream,
        cancel: CancelFlag,
        onDelta: (ChatDelta) -> Unit
    ): ChatResult {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = TreeMap<Int, ToolCallAccumulator>()
        var rawFinish: String? = null
        var usage: TokenUsage? = null
        var sawDone = false

        BufferedReader(input.reader(StandardCharsets.UTF_8)).use { reader ->
            while (true) {
                if (cancel.isCancelled) throw cancelled()
                val line = reader.readLine() ?: break
                if (line.isBlank() || line.startsWith(":")) continue
                if (!line.startsWith("data:")) continue
                val payload = line.substringAfter("data:").trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") {
                    sawDone = true
                    break
                }
                val chunk = runCatching { Json.parse(payload) as? Map<*, *> }.getOrNull() ?: continue
                (chunk["usage"] as? Map<*, *>)?.let { usage = parseUsage(it) }
                val choices = (chunk["choices"] as? List<*>).orEmpty()
                for (choiceAny in choices) {
                    val choice = choiceAny as? Map<*, *> ?: continue
                    val finish = choice["finish_reason"] as? String
                    if (!finish.isNullOrBlank()) rawFinish = finish
                    val delta = choice["delta"] as? Map<*, *> ?: continue
                    (delta["reasoning_content"] as? String)?.takeIf { it.isNotEmpty() }?.let {
                        reasoning.append(it)
                        onDelta(ChatDelta.ReasoningDelta(it))
                    }
                    (delta["content"] as? String)?.takeIf { it.isNotEmpty() }?.let {
                        content.append(it)
                        onDelta(ChatDelta.TextDelta(it))
                    }
                    val calls = (delta["tool_calls"] as? List<*>).orEmpty()
                    for (callAny in calls) {
                        val call = callAny as? Map<*, *> ?: continue
                        val index = (call["index"] as? Number)?.toInt() ?: toolCalls.size
                        val acc = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                        val id = call["id"] as? String
                        val function = call["function"] as? Map<*, *>
                        val name = function?.get("name") as? String
                        val arguments = function?.get("arguments") as? String
                        if (!id.isNullOrBlank()) acc.id = id
                        if (!name.isNullOrBlank()) acc.name = name
                        if (!arguments.isNullOrEmpty()) acc.arguments.append(arguments)
                        onDelta(
                            ChatDelta.ToolCallDelta(
                                index = index,
                                callId = id,
                                name = name,
                                argumentsDelta = arguments
                            )
                        )
                    }
                }
            }
        }
        if (cancel.isCancelled) throw cancelled()
        if (!sawDone && rawFinish == null) {
            throw ProviderException(
                errorCode = "stream_incomplete",
                retryable = true,
                userMessage = "连接中断，回答可能不完整，请重试"
            )
        }
        val calls = toolCalls.map { (index, acc) ->
            AiToolCall(
                id = acc.id?.takeIf { it.isNotBlank() } ?: "call_$index",
                name = acc.name.orEmpty(),
                argumentsJson = acc.arguments.toString().ifBlank { "{}" }
            )
        }.filter { it.name.isNotBlank() }
        val finishReason = mapFinishReason(rawFinish, calls.isNotEmpty())
        return ChatResult(
            content = content.toString(),
            reasoningContent = reasoning.toString().takeIf { it.isNotEmpty() },
            toolCalls = calls,
            finishReason = finishReason,
            rawFinishReason = rawFinish,
            usage = usage
        )
    }

    private class ToolCallAccumulator {
        var id: String? = null
        var name: String? = null
        val arguments = StringBuilder()
    }

    private fun parseUsage(map: Map<*, *>): TokenUsage = TokenUsage(
        promptTokens = intValue(map["prompt_tokens"]),
        completionTokens = intValue(map["completion_tokens"]),
        totalTokens = intValue(map["total_tokens"]),
        cacheHitTokens = intValue(map["prompt_cache_hit_tokens"]),
        cacheMissTokens = intValue(map["prompt_cache_miss_tokens"])
    )

    private fun intValue(value: Any?): Int = (value as? Number)?.toInt() ?: 0

    private fun mapFinishReason(raw: String?, hasToolCalls: Boolean): AiFinishReason = when (raw) {
        "stop" -> AiFinishReason.STOP
        "length" -> AiFinishReason.LENGTH
        "tool_calls" -> AiFinishReason.TOOL_CALLS
        "content_filter" -> AiFinishReason.CONTENT_FILTER
        "insufficient_system_resource" -> AiFinishReason.INSUFFICIENT_SYSTEM_RESOURCE
        "aborted" -> AiFinishReason.ABORTED
        "cancelled", "canceled" -> AiFinishReason.CANCELLED
        "error" -> AiFinishReason.ERROR
        null -> if (hasToolCalls) AiFinishReason.TOOL_CALLS else AiFinishReason.STOP
        else -> AiFinishReason.OTHER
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

    private fun send(
        path: String,
        method: String,
        apiKey: String,
        body: String?,
        cancel: CancelFlag
    ): String {
        val builder = HttpRequest.newBuilder()
            .uri(java.net.URI("$normalizedBaseUrl$path"))
            .timeout(requestTimeout)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
        if (body != null) {
            builder.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody())
        }
        val future = client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        cancel.onCancel { future.cancel(true) }
        val response = try {
            future.get(requestTimeout.toMillis() + 5_000, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw cancelled()
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            throw ProviderException(
                errorCode = "timeout",
                retryable = true,
                userMessage = NetworkFailure.TIMEOUT.message
            )
        } catch (e: ExecutionException) {
            throw networkError(e.cause ?: e)
        }
        if (response.statusCode() !in 200..299) {
            throw mapHttpError(response.statusCode(), response.body(), apiKey)
        }
        return response.body()
    }

    private fun readLimited(input: InputStream): String = try {
        String(input.readNBytes(MAX_ERROR_BODY), StandardCharsets.UTF_8)
    } catch (_: Exception) {
        ""
    } finally {
        runCatching { input.close() }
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

    /**
     * 传输层错误分类：沿 cause 链识别真实原因，不只按最外层异常类型。
     *
     * `internal` 仅为了让同模块测试能逐类断言；生产调用方仍只看到 [ProviderException]。
     */
    internal fun networkError(cause: Throwable): ProviderException {
        val chain = causeChain(cause)
        // 取消优先：断连/关流导致的异常在取消后一律视为「已停止生成」。
        if (chain.any { it is CancellationException }) return cancelled()
        val failure = classifyNetworkFailure(chain)
        return ProviderException(
            errorCode = failure.code,
            retryable = true,
            userMessage = failure.message,
            cause = cause
        )
    }

    private fun causeChain(root: Throwable): List<Throwable> {
        val chain = ArrayList<Throwable>()
        val seen = IdentityHashMap<Throwable, Boolean>()
        var current: Throwable? = root
        while (current != null && chain.size < MAX_CAUSE_DEPTH && seen.put(current, true) == null) {
            chain += current
            current = current.cause
        }
        return chain
    }

    private fun classifyNetworkFailure(chain: List<Throwable>): NetworkFailure {
        // 具体原因优先于泛化包装；每一类都在整条 cause 链里找，外层包装不能盖住内因。
        findSpecificFailure(chain)?.let { return it }
        if (chain.any { it is SSLException }) return NetworkFailure.TLS_HANDSHAKE
        if (chain.any { it is IOException }) return NetworkFailure.IO
        return NetworkFailure.UNKNOWN
    }

    /** 具体原因之间按表顺序：DNS＞超时＞证书＞拒绝＞不可达＞中断。 */
    private fun findSpecificFailure(chain: List<Throwable>): NetworkFailure? {
        if (chain.any { it is UnknownHostException }) return NetworkFailure.DNS
        // HttpConnectTimeoutException 是 HttpTimeoutException 的子类，一并覆盖。
        if (chain.any { it is SocketTimeoutException || it is HttpTimeoutException }) {
            return NetworkFailure.TIMEOUT
        }
        if (chain.any(::isCertificateFailure)) return NetworkFailure.TLS_CERTIFICATE
        if (chain.any { it is ConnectException }) return NetworkFailure.CONNECTION_REFUSED
        if (chain.any(::isUnreachable)) return NetworkFailure.NETWORK_UNREACHABLE
        if (chain.any(::isInterruptedConnection)) return NetworkFailure.CONNECTION_INTERRUPTED
        return null
    }

    private fun isCertificateFailure(t: Throwable): Boolean {
        if (t is SSLPeerUnverifiedException ||
            t is CertificateException ||
            t is CertPathValidatorException ||
            t is CertPathBuilderException
        ) {
            return true
        }
        // JVM 内部证书异常（如 sun.security.*）按类名安全识别，不依赖具体实现类。
        val name = t.javaClass.name.lowercase()
        return CERTIFICATE_CLASS_MARKERS.any { it in name }
    }

    private fun isUnreachable(t: Throwable): Boolean {
        if (t is NoRouteToHostException) return true
        if (t !is SocketException) return false
        val message = t.message.orEmpty().lowercase()
        return UNREACHABLE_MARKERS.any { it in message }
    }

    private fun isInterruptedConnection(t: Throwable): Boolean {
        if (t is EOFException) return true
        // SocketTimeoutException 也是 InterruptedIOException，但超时已在前面优先归类。
        if (t is InterruptedIOException) return true
        // 已被拒绝/不可达/超时筛掉的 SocketException 视为连接中断（重置、意外关闭等）。
        if (t is SocketException) return true
        if (t is IOException) {
            val message = t.message.orEmpty().lowercase()
            return INTERRUPTED_MARKERS.any { it in message }
        }
        return false
    }

    /** 用户可见文案与错误码；文案两端（Android/Desktop）逐字一致。 */
    private enum class NetworkFailure(val code: String, val message: String) {
        DNS("dns", "DNS 解析失败：无法解析 DeepSeek 域名，请检查网络或 DNS 设置后重试"),
        TIMEOUT("timeout", "与 DeepSeek 通信超时，请检查网络连通性或稍后重试"),
        TLS_CERTIFICATE(
            "tls_certificate",
            "DeepSeek HTTPS 证书校验失败，请检查系统时间、代理或证书设置后重试"
        ),
        TLS_HANDSHAKE("tls_handshake", "与 DeepSeek 的 TLS 握手失败，请检查代理或系统 TLS 设置后重试"),
        CONNECTION_REFUSED(
            "connection_refused",
            "连接被拒绝：DeepSeek 服务器未接受连接，请检查代理、防火墙或稍后重试"
        ),
        NETWORK_UNREACHABLE(
            "network_unreachable",
            "网络不可达：当前无法路由到 DeepSeek 服务器，请检查网络或代理设置后重试"
        ),
        CONNECTION_INTERRUPTED("connection_interrupted", "与 DeepSeek 的连接被中断，请检查网络或代理后重试"),
        IO("io", "与 DeepSeek 通信时发生 I/O 错误，请稍后重试"),
        UNKNOWN("unknown", "连接 DeepSeek 时发生未预期的错误，请稍后重试")
    }

    private fun cancelled(): ProviderException = ProviderException(
        errorCode = "cancelled",
        retryable = false,
        userMessage = "已停止生成"
    )
}
