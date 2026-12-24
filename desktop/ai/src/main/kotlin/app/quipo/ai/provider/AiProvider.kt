package app.quipo.ai.provider

import app.quipo.ai.model.AiMessage
import app.quipo.ai.model.AiProviderPreset
import app.quipo.ai.model.AiToolCall
import app.quipo.ai.model.AiToolSpec
import app.quipo.ai.model.ConnectionTestResult
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** 一次 Chat Completions 请求。 */
data class ChatRequest(
    val model: String,
    val messages: List<AiMessage>,
    val tools: List<AiToolSpec> = emptyList(),
    val thinkingEnabled: Boolean = true,
    val reasoningEffort: String = "high",
    val maxTokens: Int? = null
)

/** Provider 解析 SSE 时实时抛给 Agent 的增量。 */
sealed interface ChatDelta {
    data class TextDelta(val text: String) : ChatDelta
    data class ReasoningDelta(val text: String) : ChatDelta
    data class ToolCallDelta(
        val index: Int,
        val callId: String? = null,
        val name: String? = null,
        val argumentsDelta: String? = null
    ) : ChatDelta
}

enum class AiFinishReason {
    STOP,
    LENGTH,
    TOOL_CALLS,
    CONTENT_FILTER,
    INSUFFICIENT_SYSTEM_RESOURCE,
    ABORTED,
    CANCELLED,
    ERROR,
    OTHER
}

data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val cacheHitTokens: Int = 0,
    val cacheMissTokens: Int = 0
)

/** 一次流式请求的最终聚合结果。 */
data class ChatResult(
    val content: String,
    val reasoningContent: String?,
    val toolCalls: List<AiToolCall>,
    val finishReason: AiFinishReason,
    val rawFinishReason: String?,
    val usage: TokenUsage?
)

/**
 * 线程安全的取消标记。
 *
 * Provider 在阻塞的 HTTP/流读取处注册 [onCancel] 钩子（关闭流、取消 Future），
 * 因此 UI 的「停止」可以立即中断在途请求。
 */
class CancelFlag {
    private val cancelled = AtomicBoolean(false)
    private val hooks = CopyOnWriteArrayList<() -> Unit>()

    val isCancelled: Boolean get() = cancelled.get()

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        val snapshot = hooks.toList()
        hooks.clear()
        snapshot.forEach { hook -> runCatching { hook() } }
    }

    /** 注册取消钩子；若已取消则立即执行一次。 */
    fun onCancel(hook: () -> Unit) {
        if (cancelled.get()) {
            runCatching { hook() }
            return
        }
        hooks.add(hook)
        if (cancelled.get() && hooks.remove(hook)) runCatching { hook() }
    }
}

/**
 * 统一的 Provider 错误。
 *
 * [userMessage] 是可直接展示的中文原因，绝不包含 API Key、请求体或原始响应体；
 * [detail] 只用于安全诊断（HTTP 状态/错误码/截断后的服务端提示）。
 */
class ProviderException(
    val statusCode: Int? = null,
    val errorCode: String? = null,
    val retryable: Boolean = false,
    val userMessage: String,
    val detail: String? = null,
    cause: Throwable? = null
) : Exception(userMessage, cause)

/**
 * 服务商适配器接口。
 *
 * V1 只有 [DeepSeekProvider]；Agent、存储和 UI 只依赖本接口与标准模型，
 * 后续接入其他服务商时不需要改 Agent 循环。
 */
interface AiProvider {
    val preset: AiProviderPreset
    fun testConnection(apiKey: String): ConnectionTestResult
    fun listModels(apiKey: String): List<String>
    fun stream(
        request: ChatRequest,
        apiKey: String,
        cancel: CancelFlag,
        onDelta: (ChatDelta) -> Unit
    ): ChatResult
}
